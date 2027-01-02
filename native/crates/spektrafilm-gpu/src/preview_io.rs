//! Typed views for a refined frame or a single original-image rectangle.
//! Both validate all supplied samples before uploading from the borrowed rows.
use crate::PreviewBands;

/// Hard ceiling for an explicitly prepaid, non-center original patch.
/// The ordinary region and whole-preview dispatch limits stay unchanged.
pub const ORIGINAL_PATCH_PIXELS: u64 = 1_310_720;

// The host can reuse the same two bounded workers for hashing, upload,
// mapped readback and RGBA. No driver handle leaves the submitting thread.
fn finite_source(data: &[f32]) -> bool {
    let n = data.len() / 3;
    let (a, rest) = data.split_at(n);
    let (b, c) = rest.split_at(n);
    let mut valid = [false; 3];
    let [x, y, z] = &mut valid;
    PreviewBands::for_pixels(n).run([(a, x), (b, y), (c, z)], |(src, ok)| {
        *ok = crate::finite_f32(src);
    });
    valid.into_iter().all(|v| v)
}

#[derive(Clone, Copy)]
pub struct PreviewSource<'a> {
    data: &'a [f32],
    camera_field: Option<&'a [f32]>,
    print_field: Option<&'a [f32]>,
    size: [u32; 2],
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Finish {
    Device,
    Export,
    // The region cache owns pre-gamut values. Its consumer applies the
    // same f64 gamut as export and exposure before a single f32 rounding.
    AtDisplay,
}

#[derive(Clone, Copy)]
pub struct PreviewInput<'a> {
    source: PreviewSource<'a>,
    rect: [u32; 4],
    // The source owns exactly rect and the destination owns exactly core.
    // Their logical coordinates still refer to the full-resolution image.
    local: bool,
    // Full-resolution regions use the same post-scan endpoint as the export plan.
    finish: Finish,
}

/// Reuse only the finite check of the exact immutable allocation. The field's
/// dimensions, footprint and mix strength still require per-tile validation.
#[derive(Clone, Copy)]
pub struct PreviewCameraField<'a>(&'a [f32]);

impl<'a> PreviewCameraField<'a> {
    pub fn new(field: &'a [f32]) -> Option<Self> {
        (!field.is_empty() && field.len() % 3 == 0 && finite_source(field)).then_some(Self(field))
    }
}

/// A long-lived camera check owns its container. Only immutable access to
/// the checked data is exposed. Taking the container invalidates the proof.
/// The projection is restricted to the full Vec, not an arbitrary crop.
pub struct CheckedPreviewFields<T> {
    owner:T,
    view:fn(&T)->Option<&Vec<f32>>,
    allocation:Option<(usize,usize)>,
    print:Option<(fn(&T)->Option<&Vec<f32>>,usize,usize)>,
}
impl<T> CheckedPreviewFields<T> {
    pub fn new(owner:T,view:fn(&T)->Option<&Vec<f32>>)->Option<Self> {
        let allocation=if let Some(v)=view(&owner) {
            PreviewCameraField::new(v)?;
            Some((v.as_ptr() as usize,v.len()))
        } else {None};
        Some(Self{owner,view,allocation,print:None})
    }
    pub fn with_print(mut self,view:fn(&T)->Option<&Vec<f32>>)->Option<Self> {
        self.print=if let Some(v)=view(&self.owner) {
            PreviewCameraField::new(v)?;
            Some((view,v.as_ptr() as usize,v.len()))
        } else {None};
        Some(self)
    }
    pub fn print_field(&self)->Option<PreviewCameraField<'_>> {
        let (view,ptr,len)=self.print?;
        let v=view(&self.owner)?;
        ((v.as_ptr() as usize,v.len())==(ptr,len)).then_some(PreviewCameraField(v))
    }
    pub fn camera_field(&self)->Option<PreviewCameraField<'_>> {
        let allocation=self.allocation?;
        let v=(self.view)(&self.owner)?;
        ((v.as_ptr() as usize,v.len())==allocation).then_some(PreviewCameraField(v))
    }
    pub fn take(&mut self)->T where T:Default {
        self.allocation=None;
        self.print=None;
        std::mem::take(&mut self.owner)
    }
}
impl<T> std::ops::Deref for CheckedPreviewFields<T> {
    type Target=T;
    fn deref(&self)->&T {&self.owner}
}

/// Unpublished destination. A failed tile invalidates the whole frame.
pub struct PreviewOutput<'a> {
    input: PreviewInput<'a>,
    core: [u32; 4],
    pixels: &'a mut [f32],
    pub(crate) supports_original_patch: bool,
    pub(crate) original_proof: bool,
    pub(crate) scatter_boxes: bool,
    core_only: bool,
}

fn contains([x, y, w, h]: [u32; 4], [l, t, cw, ch]: [u32; 4]) -> bool {
    cw != 0 && ch != 0 && l >= x && t >= y
        && l.checked_add(cw).is_some_and(|end| end <= x + w)
        && t.checked_add(ch).is_some_and(|end| end <= y + h)
}

impl<'a> PreviewSource<'a> {
    pub fn new(data: &'a [f32], width: u32, height: u32) -> Option<Self> {
        let len = (width as usize).checked_mul(height as usize)?.checked_mul(3)?;
        (len != 0 && data.len() == len && finite_source(data))
            .then_some(Self { data, size: [width, height], camera_field: None, print_field: None })
    }

    /// Retain the checked slice, never just its address. The immutable borrow
    /// lasts through the last tile using this view and cannot cross an edit.
    pub fn with_camera_field<'b>(&'b self, field: &'b [f32]) -> Option<PreviewSource<'b>> {
        if field.is_empty() || !finite_source(field) { return None; }
        Some(PreviewSource { data: self.data, size: self.size, camera_field: Some(field), print_field: self.print_field })
    }

    /// Both rectangles are in absolute frame coordinates. Only the core is
    /// written. Every expanded sample, including discarded halo, is validated.
    pub fn tile<'b>(&'b self, rect: [u32; 4], core: [u32; 4], pixels: &'b mut [f32])
        -> Option<PreviewOutput<'b>> {
        let [width, height] = self.size;
        if pixels.len() != self.data.len() || !contains([0, 0, width, height], rect)
            || !contains(rect, core) { return None; }
        Some(PreviewOutput { input: PreviewInput { source: *self, rect, local: false, finish: Finish::Device },
            core, pixels, supports_original_patch: false, original_proof: false, scatter_boxes: false, core_only: false })
    }
}

impl PreviewInput<'_> {
    pub(crate) fn checked_field(&self, values: &[f32]) -> bool {
        self.source.camera_field.is_some_and(|field| std::ptr::eq(field, values))
            || self.source.print_field.is_some_and(|field| std::ptr::eq(field, values))
    }

    pub fn needs_export_finish(&self) -> bool { self.local && self.finish != Finish::Device }

    pub fn rect(&self) -> [u32; 4] { self.rect }
    pub fn size(&self) -> [u32; 2] { self.source.size }
    pub fn sample_count(&self) -> usize { self.rect[2] as usize * self.rect[3] as usize * 3 }

    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn write_upload(&self, dest: &mut [u8]) {
        let [left, top, w, h] = self.rect.map(|n| n as usize);
        let (x, y, stride) = if self.local { (0, 0, w * 3) }
            else { (left, top, self.source.size[0] as usize * 3) };
        let rows = &self.source.data[y * stride..(y + h) * stride];
        assert_eq!(dest.len(), w * h * 12);
        let n = h / 3;
        let (a, rest) = rows.split_at(n * stride);
        let (b, c) = rest.split_at(n * stride);
        let (i, rest) = dest.split_at_mut(n * w * 12);
        let (j, k) = rest.split_at_mut(n * w * 12);
        PreviewBands::for_pixels(w * h).run([(a, i), (b, j), (c, k)], |(src, out)| {
            if w * 3 == stride {
                out.copy_from_slice(bytemuck::cast_slice(src));
            } else {
                for (row, dst) in src.chunks_exact(stride).zip(out.chunks_exact_mut(w * 12)) {
                    dst.copy_from_slice(bytemuck::cast_slice(&row[x * 3..(x+w) * 3]));
                }
            }
        });
    }
}

impl<'a> PreviewOutput<'a> {
    /// Process a tightly packed original-image window without materializing the
    /// whole frame. Both rectangles use absolute [x, y, width, height]. Input
    /// includes every halo, output is a private, tightly packed RGB core.
    pub fn for_region(data: &'a [f32], full: [u32; 2], rect: [u32; 4],
        core: [u32; 4], pixels: &'a mut [f32]) -> Option<Self> {
        Self::checked_region(data, full, rect, core, pixels, 1024 * 1024, false)
    }

    /// Reduce only the globally aligned 4x4 cells owned by this scatter
    /// tile. Only the frame boundary can truncate a cell. Halos contribute
    /// to scatter before reduction and still undergo a finite check.
    pub fn for_scatter_boxes(data: &'a [f32], full: [u32; 2], rect: [u32; 4],
        core: [u32; 4], pixels: &'a mut [f32]) -> Option<Self> {
        let [x, y, w, h] = core;
        if x % 4 != 0 || y % 4 != 0 || (w % 4 != 0 && x.checked_add(w)? != full[0])
            || (h % 4 != 0 && y.checked_add(h)? != full[1]) { return None; }
        Self::checked_region(data, full, rect, core, pixels, 1024 * 1024, true)
    }

    /// The first tile both validates the chain and supplies the visible center.
    /// Preserve its original range and bindings independently of fill geometry.
    pub fn for_original_proof(data: &'a [f32], full: [u32; 2], rect: [u32; 4],
        core: [u32; 4], pixels: &'a mut [f32]) -> Option<Self> {
        let mut tile = Self::for_region(data, full, rect, core, pixels)?;
        tile.original_proof = true;
        Some(tile)
    }

    /// An optional fill after an eligible proof. The caller reserves all
    /// expanded pixels before constructing the view. The backend checks
    /// the optical and compact-finish requirements again before upload.
    pub fn for_original_patch(data: &'a [f32], full: [u32; 2], rect: [u32; 4],
        core: [u32; 4], pixels: &'a mut [f32]) -> Option<Self> {
        if core[2] > 514 || core[3] > 514 ||
            rect[2] > u16::MAX as u32 || rect[3] > u16::MAX as u32 { return None; }
        Self::checked_region(data, full, rect, core, pixels, ORIGINAL_PATCH_PIXELS, false)
    }

    /// True only after a successful render with a compatible original
    /// pipeline. This is independent of the caller's memory admission.
    pub fn supports_original_patch(&self) -> bool { self.supports_original_patch }

    fn checked_region(data: &'a [f32], full: [u32; 2], rect: [u32; 4],
        core: [u32; 4], pixels: &'a mut [f32], limit: u64, scatter_boxes: bool) -> Option<Self> {
        let tile = Self::packed_region(data, full, rect, core, pixels, limit, scatter_boxes)?;
        finite_source(data).then_some(tile)
    }

    /// A checked CPU window owns its proof. Device-only inputs cannot be
    /// reinterpreted as a borrowed source. The private detail output owns
    /// only its core. Exclude discarded halo from that result's readback.
    pub fn for_checked_region(input: &'a crate::ExportInput, full: [u32; 2],
        rect: [u32; 4], core: [u32; 4], pixels: &'a mut [f32], proof: bool, patch: bool) -> Option<Self> {
        if !input.all_finite() || patch && (proof || core[2] > 514 || core[3] > 514 ||
            rect[2] > u16::MAX as u32 || rect[3] > u16::MAX as u32) { return None; }
        let limit = if patch { ORIGINAL_PATCH_PIXELS } else { 1024 * 1024 };
        let mut tile = Self::packed_region(input.cpu_data()?, full, rect, core, pixels, limit, false)?;
        tile.original_proof = proof;
        tile.core_only = !proof && !cfg!(feature = "resource-audit");
        Some(tile)
    }

    fn packed_region(data: &'a [f32], full: [u32; 2], rect: [u32; 4],
        core: [u32; 4], pixels: &'a mut [f32], limit: u64, scatter_boxes: bool) -> Option<Self> {
        let area = |r: [u32; 4]| u64::from(r[2]) * u64::from(r[3]);
        let out = if scatter_boxes {
            u64::from(core[2].div_ceil(4)) * u64::from(core[3].div_ceil(4))
        } else { area(core) };
        if full[0].checked_mul(full[1])? == 0 || !contains([0, 0, full[0], full[1]], rect)
            || !contains(rect, core) || area(rect) > limit
            || data.len() != area(rect) as usize * 3 || pixels.len() != out as usize * 3
            { return None; }
        let source = PreviewSource { data, size: full, camera_field: None, print_field: None };
        Some(Self { input: PreviewInput { source, rect, local: true, finish: Finish::Export },
            core, pixels, supports_original_patch: false, original_proof: false, scatter_boxes, core_only: false })
    }

    pub fn set_camera_field(&mut self, field: PreviewCameraField<'a>) {
        self.input.source.camera_field = Some(field.0);
    }

    pub fn set_print_field(&mut self, field: PreviewCameraField<'a>) {
        self.input.source.print_field = Some(field.0);
    }

    pub fn use_device_finish(&mut self) { self.input.finish = Finish::Device; }

    pub fn finish_at_display(&mut self) {
        if self.input.local && !self.scatter_boxes { self.input.finish = Finish::AtDisplay; }
    }

    pub fn keeps_pre_gamut(&self) -> bool { self.input.finish == Finish::AtDisplay }

    /// Only a private, tightly packed original region can be finished on CPU.
    pub fn export_core_mut(&mut self) -> Option<&mut [f32]> {
        (self.input.needs_export_finish() && !self.scatter_boxes).then_some(self.pixels)
    }

    pub fn input(&self) -> PreviewInput<'a> { self.input }

    /// Only original-image rectangles own an independent output. Whole-frame
    /// previews can capture a negative containing the entire expanded tile.
    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn region_core(&self) -> Option<[u32; 4]> {
        let [x, y, w, h] = self.core;
        self.input.local.then(|| [x - self.input.rect[0], y - self.input.rect[1], w, h])
    }

    /// Keep the original-image flag separate from finish packing. A
    /// strided HD tile still writes into the full-frame destination and
    /// must never opt into original-image optics or larger GPU patches.
    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn finish_core(&self) -> Option<[u32; 4]> {
        self.region_core().or_else(|| {
            let [fw, fh] = self.input.size();
            let [x, y, w, h] = self.core;
            ((2049..=3072).contains(&fw.max(fh)) && self.input.sample_count() <= 3*1024*1024)
                .then(|| [x - self.input.rect[0], y - self.input.rect[1], w, h])
        })
    }

    #[cfg(feature = "wgpu-backend")]
    pub(crate) fn matches(&self, image: PreviewInput<'_>) -> bool {
        self.input.rect == image.rect && self.input.size() == image.size() && self.input.local == image.local
            && std::ptr::eq(self.input.source.data, image.source.data)
    }

    /// One pass over mapped memory. Check copied values in hot, private
    /// destination rows, so no core sample is read twice from GPU memory.
    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn read_mapped(&mut self, mapped: &[f32]) -> bool {
        if self.scatter_boxes || mapped.len() != self.input.sample_count() { return false; }
        self.read_window(mapped, self.input.rect)
    }

    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn read_scatter_boxes(&mut self, mapped: &[f32]) -> bool {
        if !self.scatter_boxes || self.pixels.len() != mapped.len()
            || mapped.iter().any(|&v| !v.is_finite() || v == f32::MAX) { return false; }
        self.pixels.copy_from_slice(mapped);
        true
    }

    /// The packed finish is relative to the expanded tile. Validate the
    /// complete mapped window, including the unreturned grain halo.
    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn read_compact(&mut self, mapped: &[f32], window: [u32; 4]) -> bool {
        let [left, top, w, h] = self.input.rect;
        let Some(core) = self.finish_core() else { return false; };
        if self.scatter_boxes || !contains([0, 0, w, h], window) || !contains(window, core)
            || mapped.len() != window[2] as usize * window[3] as usize * 3 { return false; }
        self.read_window(mapped, [left + window[0], top + window[1], window[2], window[3]])
    }

    #[cfg(any(test, feature = "wgpu-backend"))]
    fn read_window(&mut self, mapped: &[f32], rect: [u32; 4]) -> bool {
        let [left, top, w, _] = rect.map(|v| v as usize);
        let [core_x, core_y, cw, ch] = self.core.map(|v| v as usize);
        let (x, y, stride) = if self.input.local { (0, 0, cw * 3) }
            else { (core_x, core_y, self.input.size()[0] as usize * 3) };
        let offset = (core_x - left) * 3;
        let count = cw * 3;
        if self.core_only {
            let first = (core_y - top) * w * 3;
            let source = &mapped[first..first + ch * w * 3];
            let bands = PreviewBands::for_pixels(cw * ch);
            let mut valid = vec![false; bands.stripes().min(ch)];
            let rows = ch.div_ceil(valid.len());
            let jobs = source.chunks(rows * w * 3).zip(self.pixels.chunks_mut(rows * count))
                .zip(valid.iter_mut()).collect();
            bands.run_many(jobs, |((src, dst), ok)| {
                for (row, out) in src.chunks_exact(w * 3).zip(dst.chunks_exact_mut(count)) {
                    out.copy_from_slice(&row[offset..offset + count]);
                }
                *ok = crate::finite_f32(dst);
            });
            let chunks = ch.div_ceil(rows);
            return valid[..chunks].iter().all(|&ok| ok);
        }
        copy_checked_window(mapped, w, core_y - top, offset, count,
            &mut self.pixels[y * stride..(y + ch) * stride], stride, x * 3)
    }
}

/// Copy the requested rows directly from the mapping. All dimensions have
/// been checked against the containing rectangle before splitting the jobs.
#[cfg(any(test, feature = "wgpu-backend"))]
#[allow(clippy::too_many_arguments)]
fn copy_checked_window(mapped: &[f32], w: usize, top_skip: usize, offset: usize,
    count: usize, rows: &mut [f32], stride: usize, dest_offset: usize) -> bool {
    let ch = rows.len() / stride;
    let (before, rest) = mapped.split_at((top_skip) * w * 3);
    let (body, after) = rest.split_at(ch * w * 3);
    // Split only whole rows. The outer workers also validate the top
    // and bottom halos, which never enter the destination. All three
    // results must be available before the caller can unmap or publish.
    let n = ch / 3;
    let (a, rest) = body.split_at(n * w * 3);
    let (b, c) = rest.split_at(n * w * 3);
    let (i, rest) = rows.split_at_mut(n * stride);
    let (j, k) = rest.split_at_mut(n * stride);
    let mut valid = [false; 3];
    let [u, v, z] = &mut valid;
    PreviewBands::for_pixels(mapped.len() / 3).run(
        [(a, i, before, u), (b, j, &[][..], v), (c, k, after, z)],
        |(src, out, halo, ok)| {
            if !crate::finite_f32(halo) { return; }
            for (row, dst) in src.chunks_exact(w * 3).zip(out.chunks_exact_mut(stride)) {
                let dst = &mut dst[dest_offset..dest_offset + count];
                let (l, tail) = row.split_at(offset);
                let (core, r) = tail.split_at(count);
                dst.copy_from_slice(core);
                if !crate::finite_f32(dst) || !crate::finite_f32(l) || !crate::finite_f32(r) {
                    return;
                }
            }
            *ok = true;
        },
    );
    valid.into_iter().all(|v| v)
}

#[cfg(any(test, all(feature = "wgpu-backend", not(feature = "resource-audit"))))]
pub(crate) fn read_export_core(mapped: &[f32], size: [u32; 2], core: [u32; 4],
    mut out: Vec<f32>) -> Option<Vec<f32>> {
    let [width,height] = size;
    let len = (width as usize).checked_mul(height as usize)?.checked_mul(3)?;
    if mapped.len() != len || !contains([0,0,width,height],core) { return None; }
    let [x,y,w,h] = core.map(|v| v as usize);
    let count = w * 3;
    let samples = count * h;
    if out.capacity() < samples { out = vec![0.; samples]; }
    else { out.resize(samples, 0.); }
    copy_checked_window(mapped, width as usize, y, x * 3, count, &mut out, count, 0)
        .then_some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn export_crop_reuses_capacity_and_checks_all_four_halos() {
        let mut src: Vec<_> = (0..5 * 7 * 3).map(|i| i as f32).collect();
        src[24] = -0.;
        let dst = Vec::with_capacity(30);
        let ptr = dst.as_ptr();
        let copy = |s: &[f32], out| read_export_core(s, [7,5], [1,1,3,3], out);
        let result = copy(&src, dst).unwrap();
        assert_eq!(ptr, result.as_ptr());
        let expected: Vec<_> = [24,45,66].into_iter()
            .flat_map(|start| src[start..start+9].iter().map(|v| v.to_bits())).collect();
        assert_eq!(result.iter().map(|v| v.to_bits()).collect::<Vec<_>>(), expected);
        assert!(copy(&src[1..], Vec::new()).is_none());
        assert!(read_export_core(&src,[7,5],[6,0,2,1], Vec::new()).is_none());
        for pos in 0..src.len() {
            let old = std::mem::replace(&mut src[pos], f32::NAN);
            assert!(copy(&src, Vec::new()).is_none(), "sample {pos}");
            src[pos] = old;
        }
    }

    #[test]
    fn original_point_span_preserves_the_first_proof_independent_of_geometry() {
        let input = [0.5; 12 * 16 * 3];
        let mut out = [0.; 4 * 6 * 3];
        let full = [80, 60];
        let rect = [4, 12, 12, 16];
        let core = [8, 14, 4, 6];
        let proof = PreviewOutput::for_original_proof(&input, full, rect, core, &mut out).unwrap();
        assert!(proof.original_proof);
        assert_eq!(proof.region_core(), Some([4, 2, 4, 6]));
        assert!(!PreviewOutput::for_region(&input, full, rect, core, &mut out).unwrap().original_proof);
        assert!(!PreviewOutput::for_original_patch(&input, full, rect, core, &mut out).unwrap().original_proof);
        assert!(PreviewOutput::for_original_proof(&input, full, rect, [1, 2, 4, 6], &mut out).is_none());
    }

    #[test]
    fn original_camera_check_owns_the_allocation_and_is_consumed_before_editing() {
        let mut checked=CheckedPreviewFields::new(vec![0.5;12],|v|Some(v)).unwrap();
        let field=checked.camera_field().unwrap();
        assert!(std::ptr::eq(&checked[..],field.0));
        let mut pixels=checked.take();
        assert!(checked.camera_field().is_none());
        pixels[11]=f32::NAN;
        assert!(CheckedPreviewFields::new(pixels,|v|Some(v)).is_none());
        assert!(CheckedPreviewFields::new(vec![0.;11],|v|Some(v)).is_none());
    }

    #[test]
    fn original_patch_requires_explicit_admission_and_checks_both_bounds() {
        let full = [8192, 6144];
        let rect = [31, 59, 1280, 1024];
        let core = [400, 300, 514, 514];
        let mut input = vec![0.25; 1280 * 1025 * 3];
        let mut out = vec![0.; 514 * 514 * 3];
        assert!(PreviewOutput::for_original_patch(&input, full,
            [31, 59, 1280, 1025], core, &mut out).is_none());
        input.truncate(ORIGINAL_PATCH_PIXELS as usize * 3);
        assert!(PreviewOutput::for_region(&input, full, rect, core, &mut out).is_none());
        let tile = PreviewOutput::for_original_patch(&input, full, rect, core, &mut out).unwrap();
        assert_eq!(tile.input().sample_count(), 1280 * 1024 * 3);
        assert!(!tile.supports_original_patch());
        for bad in [[400, 300, 515, 1], [400, 300, 1, 515]] {
            assert!(PreviewOutput::for_original_patch(&input, full, rect, bad, &mut out[..515*3]).is_none());
        }
        assert!(PreviewOutput::for_original_patch(&input, [65536, 20],
            [0, 0, 65536, 20], [0, 0, 1, 1], &mut out[..3]).is_none());
        *input.last_mut().unwrap() = f32::NAN;
        assert!(PreviewOutput::for_original_patch(&input, full, rect, core, &mut out).is_none());
    }

    #[test]
    fn original_region_upload_and_core_keep_absolute_coordinates_and_all_sample_bits() {
        let full = [8192, 6144];
        for (rect, core) in [
            ([0, 0, 17, 13], [0, 0, 9, 12]),
            ([8191, 6143, 1, 1], [8191, 6143, 1, 1]),
            ([8155, 6123, 37, 21], [8163, 6126, 29, 18]),
            ([3039, 2091, 903, 651], [3225, 2258, 512, 473]),
        ] {
            let [left, top, w, h] = rect;
            let [x, y, cw, ch] = core;
            let input: Vec<f32> = (0..w*h*3).map(|i| if i%17==0 { -0. } else { i as f32-42. }).collect();
            let mut upload = vec![f32::NAN; input.len()];
            let mut output = vec![f32::NAN; (cw*ch*3) as usize];
            let mut tile = PreviewOutput::for_region(&input, full, rect, core, &mut output).unwrap();
            assert_eq!(tile.input().size(), full);
            assert_eq!(tile.input().rect(), rect);
            tile.input().write_upload(bytemuck::cast_slice_mut(&mut upload));
            assert!(input.iter().zip(&upload).all(|(a,b)| a.to_bits() == b.to_bits()));
            assert!(tile.read_mapped(&upload));
            for row in 0..ch {
                let index = (((y-top+row)*w+x-left)*3) as usize;
                let start = (row*cw*3) as usize;
                assert!(output[start..start+(cw*3) as usize].iter().zip(&input[index..])
                    .all(|(a,b)| a.to_bits() == b.to_bits()));
            }
        }
    }

    #[test]
    fn original_region_reads_only_a_checked_compact_finish_window() {
        let input = [0.; 10 * 9 * 3];
        let mut output = [0.; 3 * 2 * 3];
        let mut tile = PreviewOutput::for_region(&input, [6000, 4000],
            [5000, 1750, 10, 9], [5004, 1752, 3, 2], &mut output).unwrap();
        assert_eq!(tile.region_core(), Some([4, 2, 3, 2]));
        let window = [2, 1, 6, 5];
        let pixels = std::array::from_fn::<f32, 90, _>(|i| i as f32);
        for bad in [[5,1,6,5], [3,3,6,5], [4,0,6,3], [0,0,6,5], [u32::MAX,0,6,5]] {
            assert!(!tile.read_compact(&pixels, bad));
        }
        assert!(!tile.read_compact(&pixels[..89], window));
        for i in 0..pixels.len() {
            let mut bad = pixels;
            bad[i] = f32::INFINITY;
            assert!(!tile.read_compact(&bad, window));
        }
        assert!(tile.read_compact(&pixels, window));
        assert_eq!(&output[..9], &pixels[24..33]);
        assert_eq!(&output[9..], &pixels[42..51]);
        let source = PreviewSource::new(&input, 10, 9).unwrap();
        let mut whole = [0.; 10 * 9 * 3];
        let mut regular = source.tile([0, 0, 10, 9], [4, 2, 3, 2], &mut whole).unwrap();
        assert!(regular.region_core().is_none());
        assert!(!regular.read_compact(&pixels, window));
    }

    #[test]
    fn compact_hd_readback_keeps_absolute_stride_and_validates_the_entire_grain_halo() {
        let input = vec![1.; 3072 * 9 * 3];
        let source = PreviewSource::new(&input, 3072, 9).unwrap();
        let mut out = vec![-1.; 3072 * 9 * 3];
        let mut tile = source.tile([2888,1,10,8],[2892,3,3,2],&mut out).unwrap();
        assert!(tile.region_core().is_none());
        assert_eq!(tile.finish_core(),Some([4,2,3,2]));
        let window = [2,1,6,5];
        let pixels = std::array::from_fn::<f32,90,_>(|i| i as f32);
        assert!(!tile.read_compact(&pixels,[2,3,6,5]));
        assert!(!tile.read_compact(&pixels[..89],window));
        for i in 0..pixels.len() {
            let mut invalid = pixels;
            invalid[i] = f32::NAN;
            assert!(!tile.read_compact(&invalid,window));
        }
        assert!(tile.read_compact(&pixels,window));
        let mut expected = vec![-1.; 3072*9*3];
        for row in 0..2 {
            let to = ((3+row)*3072+2892)*3;
            let from = (row+1)*18+6;
            expected[to..to+9].copy_from_slice(&pixels[from..from+9]);
        }
        assert_eq!(out,expected);
    }

    #[test]
    fn scatter_boxes_reject_misalignment_crossed_modes_and_invalid_halos() {
        let full = [14, 17];
        let rect = [2, 3, 12, 14];
        let src = [1.; 12 * 14 * 3];
        let core = [4, 4, 10, 13];
        let mut dst = [0.; 3 * 4 * 3];
        for bad in [[3, 4, 10, 13], [4, 5, 10, 12], [4, 4, 9, 13], [4, 4, 10, 11]] {
            assert!(PreviewOutput::for_scatter_boxes(&src, full, rect, bad, &mut dst).is_none());
        }
        assert!(PreviewOutput::for_scatter_boxes(&src, full, rect, core, &mut dst[..35]).is_none());
        let mut bad = src;
        bad[0] = f32::NAN;
        assert!(PreviewOutput::for_scatter_boxes(&bad, full, rect, core, &mut dst).is_none());
        let mut out = PreviewOutput::for_scatter_boxes(&src, full, rect, core, &mut dst).unwrap();
        assert_eq!(out.region_core(), Some([2, 1, 10, 13]));
        assert!(!out.read_mapped(&src));
        assert!(!out.read_compact(&src, [0, 0, 12, 14]));
        assert!(!out.read_scatter_boxes(&src));
        for invalid in [f32::MAX, f32::NAN, f32::NEG_INFINITY] {
            let mut box_values = [0.; 36];
            box_values[35] = invalid;
            assert!(!out.read_scatter_boxes(&box_values));
        }
        assert!(out.read_scatter_boxes(&[1.5; 36]));
        assert_eq!(dst, [1.5; 36]);
    }

    #[test]
    fn original_region_rejects_malformed_frames_and_checks_the_entire_halo() {
        let full = [6000, 4000];
        let rect = [5000, 1750, 5, 4];
        let core = [5001, 1751, 3, 2];
        let input = [1.0; 60];
        let mut output = [0.0; 18];
        for bad in [[0, 0], [u32::MAX, 2], [5004, 4000], [6000, 1753]] {
            assert!(PreviewOutput::for_region(&input, bad, rect, core, &mut output).is_none());
        }
        for bad in [[5000, 1750, 5, 0], [u32::MAX, 0, 5, 4], [5000, 1750, u32::MAX, 4]] {
            assert!(PreviewOutput::for_region(&input, full, bad, core, &mut output).is_none());
        }
        for bad in [[4999, 1751, 3, 2], [5003, 1751, 3, 2], [5001, 1753, 3, 2]] {
            assert!(PreviewOutput::for_region(&input, full, rect, bad, &mut output).is_none());
        }
        assert!(PreviewOutput::for_region(&input[..59], full, rect, core, &mut output).is_none());
        assert!(PreviewOutput::for_region(&input, full, rect, core, &mut output[..17]).is_none());
        let over = vec![1.; 1025*1024*3];
        assert!(PreviewOutput::for_region(&over, full, [0,0,1025,1024], [0,0,3,2], &mut output).is_none());
        for i in 0..input.len() {
            let mut bad = input;
            bad[i] = f32::NAN;
            assert!(PreviewOutput::for_region(&bad, full, rect, core, &mut output).is_none());
            let mut tile = PreviewOutput::for_region(&input, full, rect, core, &mut output).unwrap();
            assert!(!tile.read_mapped(&bad));
        }
        let field = [0.25; 12];
        assert!(PreviewCameraField::new(&[f32::INFINITY; 3]).is_none());
        assert!(PreviewCameraField::new(&field[..11]).is_none());
        let checked = PreviewCameraField::new(&field).unwrap();
        let mut tile = PreviewOutput::for_region(&input, full, rect, core, &mut output).unwrap();
        tile.set_camera_field(checked);
        assert!(tile.input().checked_field(&field));
        assert!(!tile.input().checked_field(&field[3..]));
    }

    #[test]
    fn checked_detail_region_carries_validation_and_only_returns_complete_core() {
        let full = [6000, 4000];
        let rect = [5000, 1750, 5, 4];
        let core = [5001, 1751, 3, 2];
        let input = crate::ExportInput::from(vec![1.0; 60]);
        let mut output = [0.; 18];
        let mut pixels = [2.; 60];
        pixels[0] = f32::NAN;
        let bad = crate::ExportInput::from(pixels.to_vec());
        assert!(PreviewOutput::for_checked_region(&bad, full, rect, core, &mut output, false, true).is_none());
        assert!(PreviewOutput::for_checked_region(&input, full, rect, core, &mut output, true, true).is_none());
        let mut tile = PreviewOutput::for_checked_region(&input, full, rect, core, &mut output, true, false).unwrap();
        assert!(!tile.read_mapped(&pixels));
        let mut tile = PreviewOutput::for_checked_region(&input, full, rect, core, &mut output, false, false).unwrap();
        assert_eq!(tile.read_mapped(&pixels), !cfg!(feature = "resource-audit"));
        pixels[20] = f32::INFINITY;
        assert!(!tile.read_mapped(&pixels));
        pixels.fill(-0.);
        assert!(tile.read_mapped(&pixels));
        assert!(output.iter().all(|v| v.to_bits() == (-0f32).to_bits()));
    }

    #[test]
    fn preview_windows_upload_only_borrowed_rows_and_return_only_core() {
        let mut src: Vec<_> = (0..7*5*3).map(|i| i as f32 - 42.).collect();
        src[42] = -0.;
        let frame = PreviewSource::new(&src, 7, 5).unwrap();
        for (rect, core) in [
            ([0, 0, 7, 5], [0, 0, 7, 5]), ([0, 1, 7, 3], [0, 2, 7, 1]),
            ([1, 0, 5, 4], [2, 1, 3, 2]), ([3, 3, 4, 2], [4, 4, 3, 1]),
            ([0, 4, 1, 1], [0, 4, 1, 1]), ([0, 0, 6, 5], [0, 0, 4, 3]),
        ] {
            let [x, y, w, h] = rect.map(|v| v as usize);
            let [l, t, cw, ch] = core.map(|v| v as usize);
            let mut out = vec![-200.; src.len()];
            let mut tile = frame.tile(rect, core, &mut out).unwrap();
            let mut packed = vec![0f32; w*h*3];
            tile.input().write_upload(bytemuck::cast_slice_mut(&mut packed));
            for (i, row) in packed.chunks_exact(w*3).enumerate() {
                let start = ((y+i)*7+x)*3;
                assert_eq!(row, &src[start..start+w*3]);
            }
            assert!(tile.read_mapped(&packed));
            for (i, &v) in out.iter().enumerate() {
                let inside = (l..l+cw).contains(&(i/3%7)) && (t..t+ch).contains(&(i/21));
                assert_eq!(v.to_bits(), if inside { src[i] } else { -200. }.to_bits());
            }
        }
    }

    #[test]
    fn original_camera_check_and_print_proofs_are_independent_and_invalidated_on_take() {
        let attach=|b|CheckedPreviewFields::new((vec![1f32;12],vec![b;9]),|f|Some(&f.0))?
            .with_print(|f|Some(&f.1));
        assert!(attach(f32::NAN).is_none());
        let mut fields=attach(4.).unwrap();
        let mut out=[0.;3];
        let mut tile=PreviewOutput::for_region(&[1.;3],[1,1],[0,0,1,1],[0,0,1,1],&mut out).unwrap();
        tile.set_camera_field(fields.camera_field().unwrap());
        tile.set_print_field(fields.print_field().unwrap());
        assert!(tile.input().checked_field(&fields.0));
        assert!(tile.input().checked_field(&fields.1));
        assert!(!tile.input().checked_field(&fields.1[3..]));
        assert!(!tile.input().checked_field(&fields.1.clone()));
        let _=fields.take();
        assert!(fields.print_field().is_none() && fields.camera_field().is_none());
    }

    #[test]
    fn field_borrow_requires_the_same_entire_finite_slice_and_never_skips_shape_checks() {
        let src = [1.; 12];
        let frame = PreviewSource::new(&src, 2, 2).unwrap();
        let mut bad = src;
        bad[11] = f32::NAN;
        assert!(frame.with_camera_field(&bad).is_none());
        let values = [0.5; 12];
        let view = frame.with_camera_field(&values).unwrap();
        let mut dst = [0.; 12];
        let tile = view.tile([0,0,2,2], [0,0,2,2], &mut dst).unwrap();
        let input = tile.input();
        assert!(input.checked_field(&values));
        assert!(!input.checked_field(&values[..9]));
        assert!(!input.checked_field(&values[3..]));
        let copy = values;
        assert!(!input.checked_field(&copy));
        let mut field = crate::DiffusionScatteredGpu {
            field: &values, crop: [0,0,2,2], small_w: 2, small_h: 2,
            d: 1, band_x0: 0, band_y0: 0, p_s: 0.6,
        };
        assert!(field.valid_for_input(2, 2, Some(input)));
        field.p_s = f32::INFINITY;
        assert!(!field.valid_for_input(2, 2, Some(input)));
        field.p_s = 0.6;
        field.crop[2] = 1;
        assert!(!field.valid_for_input(2, 2, Some(input)));
        field.crop[2] = 2;
        field.field = &bad;
        assert!(!field.valid_for_input(2, 2, Some(input)));
    }

    #[test]
    fn large_odd_tiles_preserve_core_bits_and_check_every_strip_and_halo() {
        let (w, h) = (903usize, 651usize);
        let mut src: Vec<_> = (0..w*h*3).map(|i| match i % 13 {
            0 => -0.0, 1 => -0.015, 2 => 5.25, _ => i as f32,
        }).collect();
        for index in [0, w*h, w*h*2, w*h*3-1] {
            let saved = src[index];
            src[index] = f32::NAN;
            assert!(PreviewSource::new(&src, w as u32, h as u32).is_none());
            src[index] = saved;
        }
        let frame = PreviewSource::new(&src, w as u32, h as u32).unwrap();
        for (x, y, tw, th) in [(0, 0, w, h), (2, 3, w-5, h-7)] {
            let rect = [x, y, tw, th].map(|v| v as u32);
            let core = [x+1, y+4, tw-4, th-9].map(|v| v as u32);
            let mut output = vec![-10.; src.len()];
            let mut tile = frame.tile(rect, core, &mut output).unwrap();
            let mut data = vec![0f32; tw*th*3];
            tile.input().write_upload(bytemuck::cast_slice_mut(&mut data));
            for j in 0..th {
                let i = ((y+j)*w+x)*3;
                assert!(data[j*tw*3..(j+1)*tw*3].iter().zip(&src[i..]).all(|(a,b)| a.to_bits()==b.to_bits()));
            }
            for row in [0, 4, 4+(th-9)/3, 4+2*((th-9)/3), th-6, th-1] {
                for col in [0, 1, tw-4, tw-1] {
                    let i = (row*tw+col)*3+2;
                    let v = data[i];
                    data[i] = f32::INFINITY;
                    assert!(!tile.read_mapped(&data));
                    data[i] = v;
                }
            }
            assert!(tile.read_mapped(&data));
            for (i, &v) in output.iter().enumerate() {
                let inside = (x+1..x+tw-3).contains(&(i/3%w)) && (y+4..y+th-5).contains(&(i/3/w));
                assert_eq!(v.to_bits(), if inside { src[i].to_bits() } else { (-10f32).to_bits() });
            }
        }
    }

    #[test]
    fn preview_rejects_nonfinite_core_and_halo_and_invalid_windows() {
        let mut src = [0f32; 5*4*3];
        let mut dst = src;
        src[0] = f32::NAN;
        assert!(PreviewSource::new(&src, 5, 4).is_none());
        src[0] = 0.;
        assert!(PreviewSource::new(&src, 4, 4).is_none());
        assert!(PreviewSource::new(&src, u32::MAX, u32::MAX).is_none());
        let frame = PreviewSource::new(&src, 5, 4).unwrap();
        let rect = [1, 0, 4, 4];
        let core = [2, 1, 2, 2];
        assert!(frame.tile(rect, core, &mut dst[..12]).is_none());
        for invalid in [[0, 0, 0, 1], [0, 0, 6, 1], [1, 0, u32::MAX, 4], [u32::MAX, 0, 1, 1]] {
            assert!(frame.tile(invalid, core, &mut dst).is_none());
            assert!(frame.tile(rect, invalid, &mut dst).is_none());
        }
        assert!(frame.tile(rect, [0, 0, 5, 4], &mut dst).is_none());
        let mut tile = frame.tile(rect, core, &mut dst).unwrap();
        let mut values = [1f32; 4*4*3];
        assert!(!tile.read_mapped(&values[1..]));
        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            for i in 0..values.len() {
                values[i] = bad;
                assert!(!tile.read_mapped(&values));
                values[i] = 1.;
            }
        }
        assert!(tile.read_mapped(&values));
    }
}
