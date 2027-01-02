//! Bounded whole-photo GPU preview. Account for external buffers and optional
//! stage reuse at each phase. No high-resolution CPU renderer fallback.
mod cache;
#[cfg(feature="adreno-gpu")]
mod plan;
#[cfg(feature="adreno-gpu")]
mod optics;
pub(crate) use cache::{Cache, MAX_CACHE_BYTES};
use super::*;
pub const MAX_EDGE:u32=1536;
pub const ZOOM_MAX_EDGE:u32=3072;
pub(crate) fn extended_budget(mib:u32)->bool {
    mib==1024 || ((624..=768).contains(&mib) && mib%16==0)
}
const FULL_FRAME_BYTES_PER_PIXEL:u64=60;
#[derive(Clone,Copy,Debug,Default,Serialize)]
#[serde(rename_all="camelCase")]
pub struct PlanMetrics {
    pub abi:u32,pub estimated_peak_bytes:u64,pub external_bytes:u64,
    pub full_frame_reserve_bytes:u64,pub global_field_reserve_bytes:u64,
    pub core_width:u32,pub core_height:u32,pub halo:u32,
    pub expanded_width:u32,pub expanded_height:u32,
    pub cache_mode:&'static str, pub cache_reserve_bytes:u64, pub key_us:u64,
    pub prepass_field_bytes:u64, pub prepass_width:u32, pub prepass_height:u32,
    #[serde(skip_serializing_if="Option::is_none")]
    pub prepass_frame_reserve_bytes:Option<u64>,
    /// ABI 5 uses a zero-halo Front grid. The recorded tile halo applies
    /// to the suffix alone if a separate FilmLog prefix was admitted.
    #[serde(skip_serializing_if="Option::is_none")]
    pub source_halo:Option<u32>,
    #[serde(skip_serializing_if="Option::is_none")]
    pub film_log_work_bytes:Option<u64>,
    #[serde(skip_serializing_if="Option::is_none")]
    pub film_log_us:Option<u64>,
    pub negative_bytes:u64, pub linear_bytes:u64, pub optics_bytes:u64, pub prepass_us:u64,
    // Main tiles exclude the prepass. Setup includes the input upload.
    // The old per-stage counters cover the entire frame, including prepass.
    pub plan_us:u64, pub allocate_us:u64, pub tiles_us:u64, pub tile_setup_us:u64,
    pub tile_upload_us:u64, pub tile_wait_us:u64, pub tile_readback_us:u64,
    pub finish_us:u64, pub publish_us:u64,
    pub front_us:u64, pub halation_us:u64, pub film_density_us:u64, pub dir_us:u64,
    pub grain_us:u64, pub print_us:u64, pub scan_us:u64, pub output_us:u64, pub readback_us:u64,
}
fn error(code:&'static str)->EngineError {EngineError::new(code,"Refined preview unavailable within the bounded GPU contract; retain the lower-resolution preview")}
pub fn required_bytes(width:i32,height:i32)->Result<usize> {
    required_bytes_at_edge(width,height,MAX_EDGE)
}
fn required_bytes_at_edge(width:i32,height:i32,edge:u32)->Result<usize> {
    if width<=0 || height<=0 || width as u32>edge || height as u32>edge {return Err(error("INVALID_DIMENSIONS"));}
    Ok(width as usize*height as usize*12)
}
pub fn required_bytes_for_params(width:i32,height:i32,params:&MobileParams)->Result<usize> {
    params.validate()?;
    required_bytes_at_edge(width,height,params.zoom_refinement_edge.unwrap_or(MAX_EDGE))
}
/// 24 B/pixel native linear input + output, plus 36 B/pixel conservative
/// GPU-preview-only scanner/unsharp scratch and conversion/lifecycle allowance
/// (bounded above by the full frame even when tiles are much smaller). Actual external source/input and
/// destination allocations are charged additionally, including stride/capacity.
/// The optional cache is added separately after tile admission.
fn outside_bytes(width:u32,height:u32,external:u64)->Result<u64> {
    required_bytes_at_edge(width as i32,height as i32,ZOOM_MAX_EDGE)?;
    (width as u64*height as u64).checked_mul(FULL_FRAME_BYTES_PER_PIXEL)
        .and_then(|n|n.checked_add(external)).ok_or_else(||error("MEMORY_BUDGET_TOO_SMALL"))
}
pub fn preflight(width:i32,height:i32,params:&MobileParams,external:u64)->Result<()> {
    required_bytes_for_params(width,height,params)?;
    if let Some(p)=&params.pre_imaging {p.check_frame(width as u32,height as u32)?;}
    if params.mode!="preview" || !params.use_gpu {return Err(error("GPU_UNAVAILABLE"));}
    if params.auto_exposure && params.preview_metering.is_none() {return Err(error("INVALID_PARAMS"));}
    let outside=outside_bytes(width as u32,height as u32,external)?;
    if outside.checked_add(MEMORY_FIXED_ESTIMATE_BYTES).is_none_or(|n|n>=params.memory_budget_mi_b as u64*1024*1024) {return Err(error("MEMORY_BUDGET_TOO_SMALL"));}
    #[cfg(not(feature="adreno-gpu"))] return Err(error("GPU_UNAVAILABLE"));
    #[cfg(feature="adreno-gpu")] {
        gpu_completion_guard()?;
        if full_chain_gpu().is_none_or(|g|!g.is_healthy()) {return Err(error("GPU_UNAVAILABLE"));}
        Ok(())
    }
}
/// Fill a fresh display surface directly from the unmodified linear one.
/// Caller has already reserved the entire output. Each sRGB sample is read
/// once for exposure and written once, with no zero-fill or intermediate copy.
#[cfg(any(feature="adreno-gpu", test))]
fn finish_linear(src:&[f32], dst:&mut Vec<f32>, stride:usize, space:&str,
    exposure:f64, mut check:impl FnMut()->Result<()>) -> Result<()> {
    debug_assert!(dst.is_empty() && dst.capacity()>=src.len() && stride%3==0);
    for row in src.chunks(stride) {
        check()?;
        let start=dst.len();
        if space=="sRGB" {
            if exposure==1.0 {
                // Cache entries and tile cores have already been checked.
                dst.extend_from_slice(row);
            } else {
                dst.extend(row.iter().map(|&v|(v as f64*exposure) as f32));
                if !spektrafilm_gpu::finite_f32(&dst[start..]) {return Err(error("NONFINITE_OUTPUT"));}
            }
        } else {
            dst.extend_from_slice(row);
            finish_in_place(&mut dst[start..],space,exposure)?;
        }
    }
    Ok(())
}

#[cfg(any(feature="adreno-gpu", test))]
fn finish_in_place(dst: &mut [f32], space: &str, exposure: f64) -> Result<()> {
    if space == "sRGB" {
        if exposure == 1.0 { return Ok(()); }
        for v in dst.iter_mut() { *v = (*v as f64 * exposure) as f32; }
    } else {
        for out in dst.chunks_exact_mut(3) {
            let rgb = spektrafilm_core::output_color::to_linear_srgb([out[0] as f64, out[1] as f64, out[2] as f64], space);
            for c in 0..3 { out[c] = (rgb[c] * exposure) as f32; }
        }
    }
    if !spektrafilm_gpu::finite_f32(dst) { return Err(error("NONFINITE_OUTPUT")); }
    Ok(())
}

/// Decide only definite budget or binding failures. An unavailable probe
/// leaves final admission to the authoritative render with actual strides.
#[cfg(feature="adreno-gpu")]
pub(crate) fn zoom_frame_fits(engine:&Engine,generation:u64,width:i32,height:i32,
    external:u64,params:&MobileParams)->Result<()> {
    if params.zoom_refinement_edge!=Some(ZOOM_MAX_EDGE){return Err(error("INVALID_PARAMS"));}
    preflight(width,height,params,external)?;
    let (width,height)=(width as u32,height as u32);
    let _interactive=crate::export_execution::interactive_work();
    check_cancellation(engine,generation)?;
    let prepared=cached_pipeline(engine,params,generation)?;
    let pitch=prepared.params.camera.pixel_size_um_override.unwrap_or_else(||
        spektrafilm_core::stages::filming::pixel_size_um(prepared.params.camera.film_format_mm,width,height));
    let mut runtime=prepared.params.clone();
    runtime.camera.pixel_size_um_override=Some(pitch);
    let pipe=prepared.as_ref().clone().with_params(runtime)
        .with_refined_camera_tiles(params.zoom_refinement_edge.is_none() && crate::preview_experiment::hd());
    let gpu=full_chain_gpu().filter(|g|g.is_healthy()).ok_or_else(||error("GPU_UNAVAILABLE"))?;
    plan::Stages::new(&pipe,width,height,pipe.gpu_preview_halo_pixels(pitch),params,
        gpu.max_storage_buffer_binding_size(),external)?;
    check_cancellation(engine,generation)
}

#[cfg(all(test,feature="adreno-gpu"))]
pub(crate) fn matrix_plan(pipe:&Pipeline,width:u32,height:u32,halo:u32,
    params:&MobileParams,binding:u64,external:u64)->Option<(usize,usize)> {
    // The production render and zoom probe both run preflight before
    // constructing a tile layout. A tile alone can fit when the final frame
    // cannot. Exercise that exact rejection without requiring a GPU to test
    // the geometry of otherwise valid plans.
    let budget=u64::from(params.memory_budget_mi_b)<<20;
    let floor=outside_bytes(width,height,external).ok()?.checked_add(MEMORY_FIXED_ESTIMATE_BYTES)?;
    if floor>=budget {
        assert_eq!(preflight(width as i32,height as i32,params,external).unwrap_err().code,
            "MEMORY_BUDGET_TOO_SMALL");
        return None;
    }
    let refined;
    let pipe=if params.zoom_refinement_edge.is_none() && crate::preview_experiment::hd() {
        refined=pipe.clone().with_refined_camera_tiles(true);
        &refined
    } else {pipe};
    let stages=plan::Stages::new(pipe,width,height,halo,params,binding,external).ok()?;
    let peak=stages.peak(&cache::Ticket::default());
    assert!(peak<=budget,"{width}x{height} peak={peak} budget={budget} floor={floor} external={external} halo={halo}");
    Some((stages.prepass.count,stages.main.count))
}

#[cfg(not(feature="adreno-gpu"))]
pub fn render(_engine:&Engine,_generation:u64,_input:&[f32],_width:u32,_height:u32,_params:&MobileParams,_external:u64)->Result<RenderOutput> {Err(error("GPU_UNAVAILABLE"))}
#[cfg(feature="adreno-gpu")]
pub fn render(engine:&Engine,generation:u64,input:&[f32],width:u32,height:u32,params:&MobileParams,external:u64)->Result<RenderOutput> {
    // The public linear API always returns independent, owned pixels.
    let (output, pending)=render_frame(engine,generation,input,width,height,params,external,false)?;
    debug_assert!(pending.is_none());
    Ok(output)
}

/// Bitmap callers consume the pixels synchronously. The returned output is
/// for diagnostics only: its vector may already belong to the passive lease.
#[cfg(any(target_os="android", all(test, feature="adreno-gpu")))]
#[allow(clippy::too_many_arguments)]
pub(crate) fn render_for_bitmap(
    engine:&Engine, generation:u64, input:std::borrow::Cow<'_,[f32]>, width:u32, height:u32,
    params:&MobileParams, external:u64, write:impl FnOnce(&[f32])->Result<()>,
) -> Result<RenderOutput> {
    #[cfg(not(feature="adreno-gpu"))]
    {
        let _=(engine,generation,input,width,height,params,external,write);
        Err(error("GPU_UNAVAILABLE"))
    }
    #[cfg(feature="adreno-gpu")]
    {
        let (mut output,pending)=render_frame(engine,generation,&input,width,height,params,external,true)?;
        // End the sealed direct-buffer borrow before locking the destination.
        // JNI also checks the address range before writing any pixels.
        drop(input);
        if let Some((bytes,elapsed))=commit_bitmap(engine,generation,params,&mut output.pixels,pending,write)? {
            output.preview_cache.retained_bytes=bytes;
            if let Some(plan)=&mut output.refined_plan { plan.publish_us=elapsed.as_micros() as u64; }
            // Bitmap encoding and lock time belong only to the JNI counters.
            output.elapsed_ms+=elapsed.as_secs_f64()*1000.;
            output.preview_cache.science_ms+=elapsed.as_secs_f64()*1000.;
        }
        Ok(output)
    }
}

#[cfg(feature="adreno-gpu")]
type Pending = Option<(cache::Ticket,cache::Surfaces)>;

#[cfg(all(feature="adreno-gpu", any(target_os="android",test)))]
fn commit_bitmap(
    engine:&Engine, generation:u64, params:&MobileParams, pixels:&mut Vec<f32>,
    pending:Pending, write:impl FnOnce(&[f32])->Result<()>,
) -> Result<Option<(u64,std::time::Duration)>> {
    check_cancellation(engine,generation)?;
    write(pixels)?;
    check_cancellation(engine,generation)?;
    let Some((ticket,mut surfaces))=pending else { return Ok(None) };
    // Only the checked, unmodified linear surface can change hands.
    // A failed write/unlock, cancellation or panic drops the candidate.
    // publish also rechecks the epoch after a possible trim/regrant.
    let start=Instant::now();
    if pixels.capacity()==pixels.len() {
        surfaces.linear=Some(std::mem::take(pixels));
    }
    let bytes=ticket.publish(engine,generation,params,surfaces);
    check_cancellation(engine,generation)?;
    Ok(Some((bytes,start.elapsed())))
}

#[cfg(feature="adreno-gpu")]
#[allow(clippy::too_many_arguments)]
fn render_frame(engine:&Engine,generation:u64,input:&[f32],width:u32,height:u32,params:&MobileParams,
    external:u64,bitmap:bool)->Result<(RenderOutput,Pending)> {
    use spektrafilm_core::pipeline::DiffusionScatteredFields;
    preflight(width as i32,height as i32,params,external)?;
    let source=spektrafilm_gpu::PreviewSource::new(input,width,height).ok_or_else(||error("INVALID_PIXELS"))?;
    check_cancellation(engine,generation)?;
    let _interactive=crate::export_execution::interactive_work();
    // The separately charged quick-frame cache is not borrowed or republished.
    let start=Instant::now();let before=engine.prepared_spectral_cache.stats();
    let prepared=cached_pipeline(engine,params,generation)?;
    // Resolve full-grid pitch once, not by cloning/rebuilding the gamut table
    // for every prepass/main tile. Never mutate the cached quick-frame pipeline.
    let pitch=prepared.params.camera.pixel_size_um_override.unwrap_or_else(||spektrafilm_core::stages::filming::pixel_size_um(prepared.params.camera.film_format_mm,width,height));
    let mut runtime=prepared.params.clone();runtime.camera.pixel_size_um_override=Some(pitch);
    let pipe=prepared.as_ref().clone().with_params(runtime)
        .with_refined_camera_tiles(params.zoom_refinement_edge.is_none() && crate::preview_experiment::hd());
    let after=engine.prepared_spectral_cache.stats();
    let prepared_spectral=PreparedAssetFrameMetrics {pipeline_prepare_ms:start.elapsed().as_secs_f64()*1000.,
        front_hits:after.hits.saturating_sub(before.hits),front_misses:after.misses.saturating_sub(before.misses),
        front_build_nanoseconds:after.build_nanoseconds.saturating_sub(before.build_nanoseconds),
        calibration_hits:after.calibration_hits.saturating_sub(before.calibration_hits),
        calibration_misses:after.calibration_misses.saturating_sub(before.calibration_misses),
        calibration_build_nanoseconds:after.calibration_build_nanoseconds.saturating_sub(before.calibration_build_nanoseconds),cache:after};
    let planning=Instant::now();
    let gpu=full_chain_gpu().filter(|g|g.is_healthy()).ok_or_else(||error("GPU_UNAVAILABLE"))?;
    let source_halo=pipe.gpu_preview_halo_pixels(pitch);
    let stages=plan::Stages::new(&pipe,width,height,source_halo,params,gpu.max_storage_buffer_binding_size(),external)?;
    let halo=stages.halo;
    let separate=stages.film_log_peak.is_some();
    let layout=stages.main;
    let plan=layout.tile;
    let prepass=stages.prepass.tile;
    let plan_us=planning.elapsed().as_micros() as u64;
    let key_start=Instant::now();
    // A change in print light can change enlarger diffusion. Retain only
    // pre-brightness RGB for that route.
    let allow_negative = !separate && pipe.gpu_diffusion_plans(width,height).1.is_none()
        && !pipe.params.gpu_render_mode.is_reference();
    let mut ticket=cache::acquire(engine,gpu,params,input,width,height,&stages,&pipe,allow_negative);
    let estimated_peak=stages.peak(&ticket);
    if estimated_peak>u64::from(params.memory_budget_mi_b)<<20 {return Err(error("MEMORY_BUDGET_TOO_SMALL"));}
    let key_us=key_start.elapsed().as_micros() as u64;
    let mut mode=ticket.mode();
    let prepare_ms=start.elapsed().as_secs_f64()*1000.;
    let science=Instant::now();
    let submits=gpu.thread_submits();
    let timings=gpu.thread_preview_ms();
    let transfer=gpu.thread_transfer_ms();
    let exposure=2f64.powf(params.brightness_ev);
    // Match the exact identity branch of finish_linear. No exposure,
    // gamut conversion, clamping or rounding may enter the cache.
    let direct=bitmap && ticket.linear_bytes!=0 && exposure==1. && params.output_color_space=="sRGB";
    let mut prepass_us=0;
    let mut film_log_us=separate.then_some(0);
    let (mut allocate_us,mut finish_us,mut tiles_us)=(0,0,0);
    let mut tile_transfer=[0u64;3];
    let mut tile_wait_us=0;
    check_cancellation(engine,generation)?;
    let attempt=std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<_> {
        let mut surfaces=std::mem::take(&mut ticket.prior);
        if direct {
            if let Some(linear)=surfaces.linear.take() { return Ok((linear,surfaces)); }
        }
        let allocate=Instant::now();
        // ABI 5 charges native input alone during Front. Retire any
        // recycled workspace first. A linear hit skips both GPU passes.
        let defer_output=stages.pointwise && surfaces.linear.is_none();
        let mut pixels=if defer_output {
            drop(ticket.workspace.take());
            Vec::new()
        } else {ticket.workspace.take().unwrap_or_default()};
        let stride=width as usize*3;
        if !defer_output && pixels.is_empty() {
            pixels.try_reserve_exact(input.len()).map_err(|_|error("MEMORY_BUDGET_TOO_SMALL"))?;
            if surfaces.linear.is_none() {initialize_frame(&mut pixels, input.len());}
        }
        allocate_us=allocate.elapsed().as_micros() as u64;
        if let Some(linear)=&surfaces.linear {
            let finish=Instant::now();
            finish_linear(linear,&mut pixels,stride,&params.output_color_space,exposure,
                ||check_cancellation(engine,generation))?;
            finish_us=finish.elapsed().as_micros() as u64;
            return Ok((pixels,surfaces));
        }
        let previous=surfaces.negative.take();
        let replay=previous.is_some();
        let limit=u64::from(prepass.expanded_width)*u64::from(prepass.expanded_rows);
        let read=|x:u32,y:u32,w:u32,h:u32|->Option<Vec<f32>> {
            if u64::from(w)*u64::from(h)>limit || check_cancellation(engine,generation).is_err(){return None;}
            let mut out=Vec::new();out.try_reserve_exact(w as usize*h as usize*3).ok()?;
            for yy in y..y+h {let begin=((yy*width+x)*3)as usize;out.extend_from_slice(&input[begin..begin+w as usize*3]);}
            Some(out)
        };
        // A drained, preempted zoom can report None at a controlled GPU
        // checkpoint. Preserve the completion guard ahead of cancellation.
        let interrupted=||check_cancellation(engine,generation).err()
            .unwrap_or_else(||error("GPU_EXECUTION_FAILED"));
        let field_start=Instant::now();
        let fields=if replay {
            DiffusionScatteredFields::default()
        } else if let Some(reused)=surfaces.optics.take().zip(ticket.optics_key)
            .and_then(|(old,key)| old.reuse(key)) {
            mode="optics";
            reused
        } else if crate::preview_experiment::fields() && stages.pointwise {
            pipe.diffusion_scattered_fields_gpu_preview_bounded_optimized([width,height],[prepass.width,prepass.rows],limit,
                read,||check_cancellation(engine,generation).is_ok(),gpu).ok_or_else(interrupted)?
        } else {
            pipe.diffusion_scattered_fields_gpu_preview_bounded([width,height],[prepass.width,prepass.rows],limit,
                read,||check_cancellation(engine,generation).is_ok(),gpu).ok_or_else(interrupted)?
        };
        prepass_us=field_start.elapsed().as_micros() as u64;
        check_cancellation(engine,generation)?;
        let psf=pipe.gpu_halation_working_bytes(width,height).ok_or_else(||error("MEMORY_BUDGET_TOO_SMALL"))?;
        if !stages.fields_fit(&fields,psf) {
            return Err(error("MEMORY_BUDGET_TOO_SMALL"));
        }
        // No cache scope in the diffusion prepass. A replay must be confirmed
        // before the first tile so missing camera data cannot reach cold RGB.
        let log=if separate {
            if replay || ticket.negative_bytes!=0 {return Err(error("GPU_EXECUTION_FAILED"));}
            let started=Instant::now();
            let result=crate::wide_preview::film_log(&pipe,gpu,&fields,[width,height],input,
                &mut ||check_cancellation(engine,generation).is_ok()).ok_or_else(interrupted)?;
            film_log_us=Some(started.elapsed().as_micros() as u64);
            check_cancellation(engine,generation)?;
            if result.len()!=input.len() || result.capacity()>input.len() {
                return Err(error("MEMORY_BUDGET_TOO_SMALL"));
            }
            Some(result)
        } else {None};
        if defer_output {
            let allocate=Instant::now();
            pixels.try_reserve_exact(input.len()).map_err(|_|error("MEMORY_BUDGET_TOO_SMALL"))?;
            initialize_frame(&mut pixels, input.len());
            allocate_us+=allocate.elapsed().as_micros() as u64;
        }
        let tile_start=Instant::now();
        let before_transfer=gpu.thread_transfer_ms();
        let before_wait=gpu.thread_batch_ms()[0];
        // The immutable camera scatter is shared by all main tiles. Keep
        // checking each footprint, without rescanning an entire field per tile.
        let source=if let Some(data)=log.as_deref() {
            spektrafilm_gpu::PreviewSource::new(data,width,height).ok_or_else(||error("NONFINITE_OUTPUT"))?
        } else {match fields.camera.as_ref().filter(|f|f.disk.is_none()) {
            Some(f)=>source.with_camera_field(&f.field).ok_or_else(||error("GPU_EXECUTION_FAILED"))?,
            None=>source,
        }};
        let scope=gpu.preview_tile_scope_sized(layout.count,ticket.negative_bytes,previous,
            plan.expanded_width as usize * plan.expanded_rows as usize);
        if scope.replaying()!=replay {return Err(error("GPU_EXECUTION_FAILED"));}
        let session=pipe.export_session();
        for y in (0..height).step_by(plan.rows as usize) {for x in (0..width).step_by(plan.width as usize) {
            check_cancellation(engine,generation)?;
            let endx=(x+plan.width).min(width);let endy=(y+plan.rows).min(height);
            let left=x.saturating_sub(halo);let top=y.saturating_sub(halo);
            let w=endx.saturating_add(halo).min(width)-left;let h=endy.saturating_add(halo).min(height)-top;
            if w>plan.expanded_width||h>plan.expanded_rows{return Err(error("MEMORY_BUDGET_TOO_SMALL"));}
            // Upload directly from the checked frame. Read only the valid core
            // into our private output, with full expanded-tile validation.
            let mut tile=source.tile([left,top,w,h],[x,y,endx-x,endy-y],&mut pixels)
                .ok_or_else(||error("INVALID_DIMENSIONS"))?;
            let check=||check_cancellation(engine,generation).is_ok();
            if separate {
                // The input already includes the global camera scatter
                // and complete optical support. Never apply it twice.
                session.preview_from_log_into(&mut tile,gpu,None,check)
            } else {
                session.preview_into(&mut tile,gpu,Some(&fields),check)
            }.ok_or_else(interrupted)?;
            check_cancellation(engine,generation)?;
        }}
        check_cancellation(engine,generation)?;
        // Never overlap the second full-frame surface with the tile pool.
        surfaces.negative=scope.finish();
        drop(log);
        tiles_us=tile_start.elapsed().as_micros() as u64;
        let after_transfer=gpu.thread_transfer_ms();
        tile_transfer=std::array::from_fn(|i|((after_transfer[i]-before_transfer[i])*1000.).round() as u64);
        tile_wait_us=((gpu.thread_batch_ms()[0]-before_wait)*1000.).round() as u64;
        let finish=Instant::now();
        if !replay {
            surfaces.optics=ticket.optics_key.and_then(|key|optics::Optics::capture(key,fields))
                .filter(|o|o.bytes()<=ticket.optics_bytes);
        } else {drop(fields);}
        if direct {
            finish_us=finish.elapsed().as_micros() as u64;
            return Ok((pixels,surfaces));
        }
        // Only allocate the second full frame after retiring all tile scratch.
        // Retain the tiled output as-is. A failed optional reserve must not
        // fail the render or allow a partially filled cache entry.
        let mut display=Vec::new();
        if ticket.linear_bytes!=0 && pixels.capacity()==pixels.len()
            && display.try_reserve_exact(pixels.len()).is_ok() {
            finish_linear(&pixels,&mut display,stride,&params.output_color_space,exposure,
                ||check_cancellation(engine,generation))?;
            surfaces.linear=Some(std::mem::replace(&mut pixels,display));
        } else if exposure!=1.0 || params.output_color_space!="sRGB" {
            for row in pixels.chunks_exact_mut(stride) {
                check_cancellation(engine,generation)?;
                finish_in_place(row,&params.output_color_space,exposure)?;
            }
        }
        finish_us=finish.elapsed().as_micros() as u64;
        Ok((pixels,surfaces))
    }));
    // Quarantine and cancellation take precedence over any rendering error or
    // caught panic. Never start a CPU fallback or a second high-res GPU attempt.
    check_cancellation(engine,generation)?;
    // A retired device is eligible for ordinary DETAIL only after the
    // completion guard above. Preserve explicit data errors and cancellation.
    if !gpu.is_healthy() && !matches!(&attempt,Ok(Err(e)) if e.code!="GPU_EXECUTION_FAILED") {
        gpu_completion_guard()?;
        return Err(error("GPU_UNAVAILABLE"));
    }
    let (pixels, candidate)=attempt.map_err(|_|error("GPU_EXECUTION_FAILED"))??;
    let batches=gpu.thread_submits().saturating_sub(submits);
    if (batches==0) != (mode=="brightness") {return Err(error("GPU_EXECUTION_FAILED"));}
    let after = gpu.thread_preview_ms();
    let us = |i: usize| ((after[i] - timings[i])*1000.).round() as u64;
    let mut plan_metrics=PlanMetrics {
        abi:if stages.pointwise {5}else if params.zoom_staged_budget_abi==Some(1){4}else{3},
        source_halo:stages.pointwise.then_some(source_halo),
        film_log_work_bytes:stages.pointwise.then_some(if separate {crate::wide_preview::WORK_BYTES}else{0}),
        film_log_us,
        estimated_peak_bytes:estimated_peak, external_bytes:external,
        full_frame_reserve_bytes:width as u64*height as u64*FULL_FRAME_BYTES_PER_PIXEL,
        prepass_frame_reserve_bytes:stages.prepass_frame_reserve_bytes,
        prepass_width:prepass.width,prepass_height:prepass.rows,prepass_field_bytes:stages.prepass_fields,
        negative_bytes:ticket.negative_bytes,linear_bytes:ticket.linear_bytes,optics_bytes:ticket.optics_bytes,prepass_us,
        global_field_reserve_bytes:stages.main_fields,core_width:plan.width,core_height:plan.rows,halo,
        expanded_width:plan.expanded_width,expanded_height:plan.expanded_rows,
        cache_mode:mode,cache_reserve_bytes:ticket.reserve,key_us,
        plan_us,allocate_us,tiles_us,tile_setup_us:tile_transfer[0],tile_upload_us:tile_transfer[1],
        tile_readback_us:tile_transfer[2],tile_wait_us,finish_us,publish_us:0,
        front_us:us(0),halation_us:us(1),film_density_us:us(2),dir_us:us(3),grain_us:us(4),
        print_us:us(5),scan_us:us(6),output_us:us(7),
        readback_us:((gpu.thread_transfer_ms()[2]-transfer[2])*1000.).round() as u64,
    };
    let (retained_bytes,pending)=if direct {
        (0,Some((ticket,candidate)))
    } else {
        let publishing=Instant::now();
        let bytes=ticket.publish(engine,generation,params,candidate);
        plan_metrics.publish_us=publishing.elapsed().as_micros() as u64;
        check_cancellation(engine,generation)?;
        (bytes,None)
    };
    let mut diagnostics=resident_diagnostics(gpu,batches,"tiled-chain");
    if mode=="brightness" {
        diagnostics.accelerated_stage="refined-linear-cache";
        diagnostics.reason="refined_linear_cache".into();
    }
    Ok((RenderOutput{refined_plan:Some(plan_metrics),prepared_spectral,
        preview_cache:PreviewStageMetrics{hit:mode=="brightness",retained_bytes,prepare_ms,
            science_ms:science.elapsed().as_secs_f64()*1000.,..PreviewStageMetrics::default()},
        metered_ev:params.preview_metering.as_ref().map(|m|m.ev),gpu:diagnostics,pixels,
        elapsed_ms:start.elapsed().as_secs_f64()*1000.,warnings:preview_warnings()},pending))
}
#[cfg(test)] mod tests {
    use super::*;
    #[test] fn preview_row_preserves_f64_order_negative_values_and_highlights() {
        let input=[-0.0f32,-0.45,3.2,0.0001,0.4,1.2,1.0,0.125,0.7];
        let mut out=Vec::with_capacity(9);
        for space in ["sRGB","Display P3","Adobe RGB (1998)"] {
            for ev in [-2.,0.,0.75] {
                let scale=2f64.powf(ev);
                out.clear();
                finish_linear(&input,&mut out,3,space,scale,||Ok(())).unwrap();
                for (v,actual) in input.chunks_exact(3).zip(out.chunks_exact(3)) {
                    let rgb=spektrafilm_core::output_color::to_linear_srgb([v[0] as f64,v[1] as f64,v[2] as f64],space);
                    for c in 0..3 {assert_eq!(actual[c].to_bits(),((rgb[c]*scale)as f32).to_bits());}
                }
            }
        }
        out.clear();
        assert_eq!(finish_linear(&[f32::MAX;3],&mut out,3,"sRGB",2.,||Ok(())).unwrap_err().code,"NONFINITE_OUTPUT");
        out.clear();
        let mut rows=0;
        let err=finish_linear(&input,&mut out,3,"sRGB",1.,||{
            rows+=1;
            if rows==2 {Err(error("CANCELLED"))} else {Ok(())}
        }).unwrap_err();
        assert_eq!(err.code,"CANCELLED");
        assert_eq!(out,&input[..3]);
    }
    #[test] fn explicit_zoom_keeps_legacy_cap_and_validates_mode() {
        let mut p=MobileParams::default();
        assert!(required_bytes_for_params(2048,1536,&p).is_err());
        p.zoom_refinement_edge=Some(2048);
        assert_eq!(required_bytes_for_params(2048,1536,&p).unwrap(),2048*1536*12);
        assert!(required_bytes_for_params(2049,1,&p).is_err());
        p.zoom_refinement_edge=Some(3072);
        assert_eq!(required_bytes_for_params(3072,1024,&p).unwrap(),3072*1024*12);
        assert!(required_bytes(2048,1).is_err());
        for edge in [0,1536,2049,4096] {p.zoom_refinement_edge=Some(edge);assert!(p.validate().is_err());}
        p.zoom_refinement_edge=Some(2048);p.mode="export".into();assert!(p.validate().is_err());
        p.mode="preview".into();p.use_gpu=false;assert!(p.validate().is_err());
    }
    #[test] fn zoom_full_frame_memory_is_not_exempt_from_budget() {
        let mut p=MobileParams::default();p.zoom_refinement_edge=Some(3072);p.memory_budget_mi_b=512;
        // Even before halo/global fields, square 3072 cannot fit the unchanged budget.
        assert_eq!(preflight(3072,3072,&p,3072*3072*16).unwrap_err().code,"MEMORY_BUDGET_TOO_SMALL");
        assert_eq!(outside_bytes(2048,1536,2048*1536*16).unwrap(),2048*1536*76);
        assert!(outside_bytes(3072,3072,u64::MAX).is_err());
        p.memory_budget_mi_b=640;
        p.zoom_staged_budget_abi=Some(1);
        assert!(p.validate().is_ok());
        assert_eq!(outside_bytes(3072,3072,3072*3072*8).unwrap()+MEMORY_FIXED_ESTIMATE_BYTES,708<<20);
        assert_eq!(preflight(3072,3072,&p,3072*3072*8).unwrap_err().code,"MEMORY_BUDGET_TOO_SMALL");
    }
    #[test]
    fn extra_budgets_are_reserved_for_the_explicit_maximum_zoom() {
        for budget in [513,608,623,624,625,639,640,641,656,720,736,752,767,768,769,784,1008,1023,1024,1025] {
            let mut p=MobileParams::default();
            p.memory_budget_mi_b=budget;
            assert!(p.validate().is_err());
            p.zoom_refinement_edge=Some(2048);
            assert!(p.validate().is_err());
            p.zoom_refinement_edge=Some(3072);
            assert_eq!(p.validate().is_ok(),matches!(budget,768|1024));
            p.zoom_staged_budget_abi=Some(1);
            assert_eq!(p.validate().is_ok(),matches!(budget,624|640|656|720|736|752|768|1024));
            assert!(p.check_preview_budget(64).is_err());
            p.mode="export".into();
            assert!(p.validate().is_err());
            #[cfg(feature="adreno-gpu")]
            assert!(crate::gpu_export::tile_plan(2304,3072,184,budget,128<<20,0).is_err());
        }
        let stamp=r#"{"zoomRefinementEdge":3072,"zoomGeneration":42,"memoryBudgetMiB":768}"#;
        let p=MobileParams::parse(stamp).unwrap();
        assert_eq!(p.zoom_generation,Some(42));
        assert!(!serde_json::to_string(&p).unwrap().contains("zoomGeneration"));
        assert!(MobileParams::parse(r#"{"zoomGeneration":0}"#).is_err());
    }
    #[test]
    fn staged_zoom_negotiation_is_strict_uncached_and_round_trips() {
        for budget in (624..=768).step_by(16).chain([1024]) {
            let mut p=MobileParams::default();
            p.zoom_refinement_edge=Some(3072);
            p.memory_budget_mi_b=budget;
            p.zoom_staged_budget_abi=Some(1);
            let json=serde_json::to_string(&p).unwrap();
            let parsed=MobileParams::parse(&json).unwrap();
            assert_eq!(parsed.zoom_staged_budget_abi,Some(1));
            assert_eq!(parsed.memory_budget_mi_b,budget);
            assert!(required_bytes_for_params(2304,3072,&p).is_ok());
            p.zoom_refinement_edge=Some(2048);
            assert!(p.validate().is_err());
            p.zoom_refinement_edge=Some(3072);
            p.use_gpu=false;
            assert!(p.validate().is_err());
            p.use_gpu=true;
            p.preview_source=Some(PreviewSourceIdentity{
                source_revision:"fixture".into(),mapping_revision:"map".into(),data_revision:"data".into()});
            assert!(p.validate().is_err());
        }
        for bad in [
            r#"{"zoomRefinementEdge":3072,"zoomStagedBudgetAbi":1,"memoryBudgetMiB":512}"#,
            r#"{"zoomRefinementEdge":3072,"zoomStagedBudgetAbi":2,"memoryBudgetMiB":768}"#,
            r#"{"zoomRefinementEdge":3072,"zoomStagedBudgetAbi":"1","memoryBudgetMiB":736}"#,
            r#"{"zoomRefinementEdge":3072,"memoryBudgetMiB":752}"#,
            r#"{"zoomStagedBudgetAbi":1,"memoryBudgetMiB":736}"#,
        ] {assert!(MobileParams::parse(bad).is_err(),"{bad}");}
    }
    #[cfg(feature="adreno-gpu")]
    #[test]
    fn zoom_tile_envelope_never_lifts_normal_export_or_binding_limits() {
        let (w,h,halo)=(2304,3072,184);
        let arrays=76*u64::from(w)*u64::from(h);
        let fields=64<<20;
        for budget in [736,752,768,1024] {
            let plan=crate::gpu_export::zoom_tile_plan(w,h,halo,budget,128<<20,arrays+fields).unwrap();
            let pixels=u64::from(plan.expanded_width)*u64::from(plan.expanded_rows);
            assert!(pixels<=1024*1024);
            assert_eq!(plan.estimated_bytes,arrays+fields+MEMORY_FIXED_ESTIMATE_BYTES+272*pixels);
            assert!(plan.estimated_bytes<=u64::from(budget)<<20);
            assert!(crate::gpu_export::zoom_tile_plan(w,h,halo,budget,1024,arrays+fields).is_err());
            assert!(crate::gpu_export::zoom_tile_plan(w,h,halo,budget,128<<20,u64::MAX).is_err());
        }
    }
    #[test] fn refined_geometry_is_separate_from_legacy(){assert_eq!(required_bytes(1536,1536).unwrap(),1536*1536*12);assert!(super::super::required_bytes(1536,1536).is_err());for (w,h) in [(0,1),(1,0),(1537,1),(1,1537),(-1,1)]{assert!(required_bytes(w,h).is_err());}}
    #[test] fn external_buffers_and_overflow_are_charged(){assert_eq!(outside_bytes(1536,1536,1536*1536*16).unwrap(),1536*1536*76);assert!(outside_bytes(1,1,u64::MAX).is_err());}
    #[cfg(feature="adreno-gpu")]
    #[test] fn tile_admission_includes_all_full_frame_buffers() {
        for (w,h) in [(1536u32,1536u32),(1536,512),(512,1536)] {
            let outside=outside_bytes(w,h,w as u64*h as u64*16).unwrap();
            for budget in [128u32,256,384,512] {
                if let Ok(plan)=crate::gpu_export::tile_plan(w,h,32,budget,128*1024*1024,outside) {
                    assert!(plan.estimated_bytes<=budget as u64*1024*1024);
                    assert_eq!(plan.estimated_bytes,MEMORY_FIXED_ESTIMATE_BYTES+outside+272*plan.expanded_width as u64*plan.expanded_rows as u64);
                }
            }
        }
        let outside=outside_bytes(1536,1536,1536*1536*16).unwrap();
        assert!(crate::gpu_export::tile_plan(1536,1536,32,256,128*1024*1024,outside).is_err());
        assert!(crate::gpu_export::tile_plan(1536,1536,32,384,128*1024*1024,outside).is_ok());
        assert!(crate::gpu_export::tile_plan(1536,1536,1536,384,128*1024*1024,outside).is_err());
    }
    #[cfg(feature="adreno-gpu")]
    fn actual_refined_frame(width:u32,height:u32,diffusion:bool) {
        assert_eq!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"),"Explicit required-GPU validation only");
        assert!(full_chain_gpu().is_some_and(|g|g.is_healthy()),"Required GPU unavailable");
        let path=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id=create(path.to_str().unwrap()).unwrap();let engine=get(id).unwrap();
        let lock=engine.render_lock.lock().unwrap();
        let mut p=MobileParams::default();p.memory_budget_mi_b=512;
        if width.max(height)>MAX_EDGE {
            p.zoom_refinement_edge=Some(2048);
            p.pre_imaging=Some(PreImaging{version:1,frame_width:width,frame_height:height,
                photo_width:width-248,photo_height:height-165,metering_width:6000,metering_height:4000,metering_path:None});
            assert_eq!(p.runtime().camera.pixel_size_um_override,Some((35000.0/(width-248)as f64)as f32));
        }
        p.highlight_boost_ev=0.4;p.scan_glare_percent=0.7;p.scan_blur=0.5;p.scan_sharpen_amount=0.3;
        if diffusion {p.diffusion_filter="glimmerglass".into();p.print_diffusion_filter="black_pro_mist".into();p.diffusion_strength=0.8;p.print_diffusion_strength=0.8;}
        let input:Vec<f32>=(0..width*height*3).map(|i|if i%113==0{2.0}else{0.02+((i*13+i/(width*3)*7)%251)as f32/300.}).collect();
        let external=width as u64*height as u64*16;
        cancel(id);
        let cancelled=render(&engine,0,&input,width,height,&p,external).err().unwrap();
        assert_eq!(cancelled.code,"CANCELLED");
        let generation=engine.cancel_generation.load(Ordering::Acquire);
        let result=render(&engine,generation,&input,width,height,&p,external).unwrap();
        assert_eq!(result.pixels.len(),width as usize*height as usize*3);
        assert!(result.pixels.iter().all(|v|v.is_finite()));
        assert!(result.gpu.active && result.gpu.gpu_batches>0);assert_eq!(result.gpu.cpu_fallbacks,0);
        let plan=result.refined_plan.unwrap();assert!(plan.estimated_peak_bytes<=512*1024*1024);
        assert_eq!(plan.external_bytes,external);assert_eq!(result.preview_cache.retained_bytes,0);
        assert!(full_chain_gpu().unwrap().is_healthy());
        eprintln!("actual refined {width}x{height} diffusion={diffusion} ms={} batches={} plan={plan:?}",result.elapsed_ms,result.gpu.gpu_batches);
        drop(lock);destroy(id);
    }
    #[cfg(feature="adreno-gpu")]
    #[test]
    #[ignore="Explicit 3072 GPU execution, run alone"]
    fn actual_zoom_3072_portra_mist_and_cancel_reentry() {
        assert_eq!(std::env::var("FILMROOM_REQUIRE_GPU_SMOKE").as_deref(),Ok("1"));
        let path=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id=create(path.to_str().unwrap()).unwrap();
        let engine=get(id).unwrap();
        let lock=engine.render_lock.lock().unwrap();
        let mut baseline:Option<Vec<f32>>=None;
        for (w,h,budget) in [(2304u32,3072u32,768u32),(2304,3072,736),
            (3072,2048,1024),(3072,2304,1024),(3072,3072,1024)] {
            let mut p=MobileParams::default();
            p.zoom_refinement_edge=Some(3072);
            p.diffusion_filter="black_pro_mist".into();
            p.diffusion_strength=1.54;
            p.print_exposure_ev=-0.12;
            p.metering="average".into();
            p.auto_exposure=true;
            p.preview_metering=Some(PreviewMetering{
                algorithm:PREVIEW_METERING_ALGORITHM.into(),source_revision:"photo".into(),
                mapping_revision:"full".into(),data_revision:"bundled".into(),owner:"fixture".into(),
                method:p.metering.clone(),width:256,height:192,ev:2.1253903,
            });
            let external=u64::from(w)*u64::from(h)*16;
            let stale=engine.cancel_generation.load(Ordering::Acquire);
            p.memory_budget_mi_b=512;
            let probe=|generation:u64,p:&MobileParams|zoom_frame_fits(&engine,generation,w as i32,h as i32,external,p);
            assert_eq!(probe(stale,&p).unwrap_err().code,"MEMORY_BUDGET_TOO_SMALL");
            p.memory_budget_mi_b=budget;
            if budget!=768 {p.zoom_staged_budget_abi=Some(1);}
            cancel(id);
            assert_eq!(probe(stale,&p).unwrap_err().code,"CANCELLED");
            let generation=engine.cancel_generation.load(Ordering::Acquire);
            probe(generation,&p).unwrap();
            let input:Vec<f32>=(0..w*h*3).map(|i|if i%211==0{1.4}else{0.02+(i%149)as f32/500.}).collect();
            let output=render_for_bitmap(&engine,generation,input.as_slice().into(),w,h,&p,external,|pixels|{
                assert_eq!(pixels.len(),input.len());
                assert!(pixels.iter().all(|v|v.is_finite()));
                assert!(pixels.windows(2).any(|w|w[0]!=w[1]));
                Ok(())
            }).unwrap();
            let plan=output.refined_plan.unwrap();
            assert!(output.gpu.active && output.gpu.gpu_batches>0);
            assert_eq!(output.gpu.cpu_fallbacks,0);
            assert_eq!(plan.external_bytes,external);
            assert!(plan.estimated_peak_bytes>512<<20 && plan.estimated_peak_bytes<=u64::from(budget)<<20);
            assert_eq!(plan.cache_reserve_bytes,0);
            assert_eq!(plan.cache_mode,"off");
            assert_eq!(output.metered_ev,Some(2.1253903));
            // At 3072 square the camera field crosses the staged threshold.
            // Retain the exact old ABIs for all other geometries in this test.
            if w==h {
                assert_eq!(plan.abi,5);
                assert_eq!(plan.prepass_frame_reserve_bytes,Some(u64::from(w)*u64::from(h)*12));
                assert_eq!(plan.source_halo,Some(plan.halo));
                assert_eq!(plan.film_log_work_bytes,Some(0));
                assert!(plan.film_log_us.is_none());
            } else {
                assert_eq!(plan.abi,if budget==768 {3}else{4});
            }
            if budget==768 {
                baseline=Some(output.pixels);
            } else if budget==736 {
                let prior=baseline.take().unwrap();
                assert_eq!(prior.len(),output.pixels.len());
                let differences=prior.iter().zip(&output.pixels).filter(|(a,b)|a.to_bits()!=b.to_bits()).count();
                eprintln!("zoom 768 vs 736: {} RGB samples, {differences} bit differences",prior.len());
                assert_eq!(differences,0);
            }
            eprintln!("zoom {w}x{h} budget={budget} peak={} batches={} ms={:.1} halo={} prepass={}x{} main={}x{} prepass_us={} tiles_us={}",
                plan.estimated_peak_bytes,output.gpu.gpu_batches,output.elapsed_ms,plan.halo,
                plan.prepass_width,plan.prepass_height,plan.core_width,plan.core_height,plan.prepass_us,plan.tiles_us);
        }
        drop(lock);
        destroy(id);
    }
    #[cfg(feature="adreno-gpu")]
    #[test]
    #[ignore="requires a serialized full-size Vulkan execution window"]
    fn real_gpu_wide_hd_bitmap_cancel_reentry_and_stage_timings() {
        use std::{sync::atomic::AtomicBool,time::Duration};
        let gpu=full_chain_gpu().filter(|g|g.is_healthy()).expect("Vulkan required");
        let path=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id=create(path.to_str().unwrap()).unwrap();
        let engine=get(id).unwrap();
        let lock=engine.render_lock.lock().unwrap();
        for (w,h,budget) in [(1536u32,2048u32,512u32),(2304,3072,768)] {
            let full=u64::from(w)*u64::from(h);
            let external=16*full;
            let input:Vec<f32>=(0..w*h*3).map(|i|
                if i%337==0 {2.} else {0.02+((i*13+i/(w*3)*7)%251) as f32/300.}).collect();
            for (stock,paper,route,mm) in [
                ("cinestill_800t","kodak_2383","print",35.),
                ("kodak_trix","kodak_2302","direct",8.),
                ("kodak_portra_400","kodak_portra_endura","print",120.),
            ] {
                let mut p=MobileParams::default();
                p.zoom_refinement_edge=Some(h);
                p.zoom_staged_budget_abi=(h==3072).then_some(1);
                p.memory_budget_mi_b=budget;
                p.film_stock=stock.into();
                p.paper_stock=paper.into();
                p.output_route=route.into();
                p.film_format_mm=mm;
                p.diffusion_filter="black_pro_mist".into();
                if h==2048 {
                    set_refined_cache_budget(id,MAX_CACHE_BYTES).unwrap();
                    p.preview_source=Some(PreviewSourceIdentity{source_revision:"wide-test".into(),
                        mapping_revision:"1536x2048".into(),data_revision:"bundled".into()});
                }
                // Cancel after the first real submission, without assuming
                // anything about shader compile time or machine speed.
                let stale=engine.cancel_generation.load(Ordering::Acquire);
                let initial=gpu.submits();
                let done=AtomicBool::new(false);
                let cancelled=std::thread::scope(|s| {
                    let watcher=s.spawn(|| {
                        let start=Instant::now();
                        while gpu.submits()==initial && !done.load(Ordering::Acquire) {
                            assert!(start.elapsed()<Duration::from_secs(120));
                            std::thread::sleep(Duration::from_millis(1));
                        }
                        if !done.load(Ordering::Acquire) {cancel(id);}
                    });
                    let result=render_for_bitmap(&engine,stale,input.as_slice().into(),w,h,&p,external,
                        |_|panic!("cancelled frame reached bitmap publication"));
                    done.store(true,Ordering::Release);
                    watcher.join().unwrap();
                    result
                });
                assert_eq!(cancelled.err().unwrap().code,"CANCELLED");
                assert!(gpu.submits()>initial && gpu.is_healthy());
                let generation=engine.cancel_generation.load(Ordering::Acquire);
                if h==3072 {zoom_frame_fits(&engine,generation,w as i32,h as i32,external,&p).unwrap();}
                let before=gpu.thread_submits();
                let mut samples=Vec::new();
                let output=render_for_bitmap(&engine,generation,input.as_slice().into(),w,h,&p,external,|rgb| {
                    assert_eq!(rgb.len(),input.len());
                    assert!(rgb.iter().all(|v|v.is_finite()) && rgb.windows(2).any(|v|v[0]!=v[1]));
                    samples.extend(rgb.iter().step_by(8191).copied());
                    Ok(())
                }).unwrap_or_else(|e|panic!("{stock} {mm}mm {w}x{h} failed: {e:?}"));
                let plan=output.refined_plan.unwrap();
                let submits=gpu.thread_submits()-before;
                assert_eq!(plan.abi,5);
                assert_eq!(plan.external_bytes,external);
                assert_eq!(plan.prepass_frame_reserve_bytes,Some(12*full));
                assert!(plan.estimated_peak_bytes<=u64::from(budget)<<20);
                assert!(gpu.is_healthy() && output.gpu.active && submits>0);
                assert_eq!(output.gpu.gpu_batches,submits);
                assert_eq!(output.gpu.cpu_fallbacks,0);
                let split=mm!=120.;
                assert_eq!(plan.film_log_work_bytes,Some(if split {crate::wide_preview::WORK_BYTES}else{0}));
                assert_eq!(plan.film_log_us.is_some(),split);
                assert_eq!(plan.source_halo.unwrap()>plan.halo,split);
                let front=w.div_ceil(plan.prepass_width)*h.div_ceil(plan.prepass_height);
                let main=w.div_ceil(plan.core_width)*h.div_ceil(plan.core_height);
                let expanded=|n:u32,step:u32|(0..n).step_by(step as usize).map(|x|
                    u64::from((x+step+plan.halo).min(n)-x.saturating_sub(plan.halo))).sum::<u64>();
                let work=expanded(w,plan.core_width)*expanded(h,plan.core_height);
                eprintln!("wide HD {stock} {mm}mm {w}x{h} budget={budget} peak={} submits={submits} elapsed_ms={:.1} halo={}->{} front_grid={front} front_us={} log_pixels={} log_us={} main_tiles={main} expanded_pixels={work} tiles_us={} finish_us={} cache={}",
                    plan.estimated_peak_bytes,output.elapsed_ms,plan.source_halo.unwrap(),plan.halo,
                    plan.prepass_us,if split {full}else{0},plan.film_log_us.unwrap_or(0),plan.tiles_us,
                    plan.finish_us,plan.cache_mode);
                if plan.linear_bytes!=0 {
                    assert_eq!(plan.cache_mode,"miss");
                    p.brightness_ev=0.5;
                    let hit=render_for_bitmap(&engine,generation,input.as_slice().into(),w,h,&p,external,|rgb|{
                        for (v,&prior) in rgb.iter().step_by(8191).zip(&samples) {
                            assert_eq!(v.to_bits(),((prior as f64*2f64.powf(0.5)) as f32).to_bits());
                        }
                        Ok(())
                    }).unwrap();
                    assert_eq!(hit.refined_plan.unwrap().cache_mode,"brightness");
                    assert_eq!(hit.gpu.gpu_batches,0);
                }
                set_refined_cache_budget(id,0).unwrap();
            }
        }
        drop(lock);
        destroy(id);
    }
    #[cfg(feature="adreno-gpu")]
    #[test]
    #[ignore="explicit full-size A/B, requires a serialized Vulkan queue"]
    fn real_gpu_wide_hd_legacy_and_candidate_agree_on_every_pixel() {
        let gpu=full_chain_gpu().filter(|g|g.is_healthy()).expect("Vulkan required");
        let path=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let srgb=|v:f32|{
            let x=f64::from(v.clamp(0.,1.));
            ((if x<=0.0031308{x*12.92}else{1.055*x.powf(1./2.4)-0.055})*255.+0.5) as u8
        };
        for (w,h,mm,mist) in [(1152u32,1536u32,18.08,true),(1536,1153,18.64,false),
                (1536,2048,35.,true),(2304,3072,35.,true)] {
            let full=u64::from(w)*u64::from(h);
            let input:Vec<f32>=(0..w*h*3).map(|i| {
                let x=i/3%w;
                if x%512==0 && i%5==0 {2.7}
                else if i%89==0 {0.} else {0.005+((i*13+i/(w*3)*7)%251) as f32/300.}
            }).collect();
            let mut p=MobileParams::default();
            if h>1536 { p.zoom_refinement_edge=Some(h); }
            p.zoom_staged_budget_abi=(h==3072).then_some(1);
            p.memory_budget_mi_b=if h==3072 {768}else{512};
            p.film_stock="cinestill_800t".into();
            p.paper_stock="kodak_2383".into();
            p.film_format_mm=mm;
            p.diffusion_filter=if mist {"black_pro_mist"} else {"off"}.into();
            p.diffusion_strength=0.5;
            let run=|mask|crate::preview_experiment::with_mask(mask,|| {
                let id=create(path.to_str().unwrap()).unwrap();
                let engine=get(id).unwrap();
                let lock=engine.render_lock.lock().unwrap();
                let generation=engine.cancel_generation.load(Ordering::Acquire);
                let mut image=Vec::new();
                let before=gpu.thread_submits();
                let frame=render_for_bitmap(&engine,generation,input.as_slice().into(),w,h,&p,16*full,
                    |rgb|{image.extend_from_slice(rgb);Ok(())}).unwrap();
                let plan=frame.refined_plan.unwrap();
                assert!(frame.gpu.active && frame.gpu.cpu_fallbacks==0 && gpu.is_healthy());
                assert!(plan.estimated_peak_bytes<=u64::from(p.memory_budget_mi_b)<<20);
                if w.max(h)==1536 {assert_eq!(plan.abi,if mask==0{3}else{5});}
                assert_eq!(image.len(),input.len());
                drop(lock);destroy(id);
                (image,gpu.thread_submits()-before,plan.film_log_us)
            });
            // Retain the historical unsplit control and compare the new
            // in-place scatter against the already staged HD implementation.
            let (prior,p0,t0)=run(63);
            let (new,b,t1)=run(127);
            assert!(t1.is_some());
            let (mut worst,mut sum,mut delta)=(0f32,0f64,0u8);
            for (&x,&y) in prior.iter().zip(&new) {
                assert!(x.is_finite() && y.is_finite());
                worst=worst.max((x-y).abs());
                sum+=f64::from((x-y).abs());
                delta=delta.max(srgb(x).abs_diff(srgb(y)));
            }
            let avg=sum/prior.len() as f64;
            eprintln!("SETTLED_HD {w}x{h} {mm} mist={mist} submits={p0}->{b} log_us={t0:?}->{t1:?} max={worst} mean={avg} srgb={delta}");
            assert!(worst<0.002 && avg<0.00002 && delta<=1);
            drop(prior);
            let (old,a,_)=run(0);
            let (mut max,mut total,mut levels)=(0f32,0f64,0u8);
            for (&x,&y) in old.iter().zip(&new) {
                assert!(x.is_finite() && y.is_finite());
                let d=(x-y).abs();
                max=max.max(d);total+=f64::from(d);
                levels=levels.max(srgb(x).abs_diff(srgb(y)));
            }
            let mean=total/old.len() as f64;
            eprintln!("A/B HD {w}x{h} {mm} mist={mist} submits={a}->{b} max={max} mean={mean} srgb={levels}");
            assert!(max<0.002 && mean<0.00002 && levels<=1);
        }
    }
    #[cfg(feature="adreno-gpu")]
    #[test] #[ignore="Serial full-density 1536 camera, including the HD-only arm"]
    fn actual_1536_saturated_camera_fits_without_a_pointwise_suffix() {
        let path=Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let id=create(path.to_str().unwrap()).unwrap();
        let engine=get(id).unwrap();
        let lock=engine.render_lock.lock().unwrap();
        let generation=engine.cancel_generation.load(Ordering::Acquire);
        let mut p=MobileParams::default();
        p.memory_budget_mi_b=512;
        p.film_stock="cinestill_800t".into();
        p.paper_stock="kodak_2383".into();
        p.film_format_mm=120.;
        p.diffusion_filter="black_pro_mist".into();
        p.diffusion_strength=0.5;
        let n=1536*1536;
        let input:Vec<f32>=(0..n*3).map(|i|0.003+(i%173) as f32/150.).collect();
        let run=|mask|crate::preview_experiment::with_mask(mask,||
            render(&engine,generation,&input,1536,1536,&p,16*n as u64));
        assert_eq!(run(0).err().unwrap().code,"MEMORY_BUDGET_TOO_SMALL");
        let mut expected=None;
        for mask in [8,31] {
            let result=run(mask).unwrap();
            let plan=result.refined_plan.unwrap();
            assert!(result.gpu.active && result.gpu.cpu_fallbacks==0);
            assert_eq!(plan.abi,3);
            assert!((189<<20..193<<20).contains(&plan.prepass_field_bytes));
            assert!(plan.estimated_peak_bytes<=512<<20);
            assert_eq!(result.pixels.len(),n*3);
            assert!(result.pixels.iter().all(|x|x.is_finite()));
            if let Some(old)=expected.as_ref() {assert!(old==&result.pixels);}
            eprintln!("FULL_CAMERA mask={mask} peak={} prepass={} samples={}",
                plan.estimated_peak_bytes,plan.prepass_field_bytes,result.pixels.len());
            expected=Some(result.pixels);
        }
        drop(lock);
        destroy(id);
    }

    #[cfg(feature="adreno-gpu")]
    #[test] #[ignore="Explicit 1536 GPU execution, run alone after bounded unit/oracle tests"]
    fn actual_1536_square_bounded_gpu_and_cancel_reentry(){actual_refined_frame(1536,1536,false);}
    #[cfg(feature="adreno-gpu")]
    #[test] #[ignore="Explicit 1536 dual-diffusion GPU execution, run alone"]
    fn actual_1536_dual_diffusion_bounded_gpu(){actual_refined_frame(1536,1024,true);}
    #[cfg(feature="adreno-gpu")]
    #[test] #[ignore="Explicit higher-resolution GPU execution, run alone"]
    fn actual_zoom_2048_bounded_gpu_and_cancel_reentry(){actual_refined_frame(2048,1365,false);}
    #[cfg(feature="adreno-gpu")]
    #[test] #[ignore="Explicit higher-resolution dual diffusion GPU execution, run alone"]
    fn actual_zoom_2048_dual_diffusion_bounded_gpu(){actual_refined_frame(2048,1365,true);}
    #[test] fn low_budget_and_missing_shared_ae_fail_before_gpu(){let mut p=MobileParams::default();p.memory_budget_mi_b=128;assert_eq!(preflight(1536,1536,&p,0).unwrap_err().code,"MEMORY_BUDGET_TOO_SMALL");p.auto_exposure=true;assert_eq!(preflight(512,512,&p,0).unwrap_err().code,"INVALID_PARAMS");}
}

/// The caller has already reserved all storage against the preview budget.
/// Entries joined by run_many are disjoint, including the short last stripe.
#[cfg(feature="adreno-gpu")]
fn initialize_frame(pixels: &mut Vec<f32>, len: usize) {
    let bands = Bands::for_pixels(len / 3);
    if len < 3 * 1024 * 1024 || bands.stripes() <= 1 || !pixels.is_empty() {
        pixels.resize(len, 0.0);
        return;
    }
    let spare = &mut pixels.spare_capacity_mut()[..len];
    let stripes = spare.chunks_mut(len.div_ceil(bands.stripes())).collect();
    bands.run_many(stripes, |stripe| stripe.fill(std::mem::MaybeUninit::new(0.0)));
    // SAFETY: every entry in spare[..len] was initialized. A panic skips set_len.
    unsafe { pixels.set_len(len) };
}
