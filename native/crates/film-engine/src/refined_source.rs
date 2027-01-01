//! Linear RAW preview only. Resample the sealed little-endian spool straight
//! into a private f32 destination. The owner publishes it only on success.
use std::{fs::File, io, path::Path};
#[cfg(not(unix))]
use std::io::{Read, Seek, SeekFrom};

fn invalid() -> io::Error { io::ErrorKind::InvalidInput.into() }

pub(super) fn samples([w,h]: [i32;2], [tw,th]: [i32;2]) -> io::Result<usize> {
    if !(1..=30_000).contains(&w) || !(1..=30_000).contains(&h)
        || w*h>150_000_000 || !(1..=3072).contains(&tw) || !(1..=3072).contains(&th)
        || tw>w || th>h { return Err(invalid()); }
    Ok((tw*th*3) as usize)
}

fn read_rows(file: &mut File, offset: usize, rows: &mut [f32]) -> io::Result<()> {
    let bytes = bytemuck::cast_slice_mut(rows);
    #[cfg(unix)]
    {
        use std::os::unix::fs::FileExt;
        file.read_exact_at(bytes, offset as u64)?;
    }
    #[cfg(not(unix))]
    {
        file.seek(SeekFrom::Start(offset as u64))?;
        file.read_exact(bytes)?;
    }
    #[cfg(target_endian = "big")]
    for v in rows { *v=f32::from_bits(u32::from_le(v.to_bits())); }
    Ok(())
}

// Dense grids have no holes between the two-row footprints. Read only
// their union and carry the shared boundary row forward. Sparse grids keep
// the original pair reads, avoiding extra bytes from the intervening rows.
// Reserve the largest permitted x-coordinate table in the same scratch budget.
const X_TABLE:usize=3072*std::mem::size_of::<(usize,usize,f32,f32)>();
fn band_size(width:usize, height:usize, output:usize)->usize {
    if height>output*2 {return 1;}
    ((1024*1024-X_TABLE)/(width*12*2)).clamp(1,8)
}

#[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
fn resample_mmap(
    file: &File,
    w: usize,
    h: usize,
    tw: usize,
    th: usize,
    xs: &[(usize, usize, f32, f32)],
    dst: &mut [f32],
    active: &mut impl FnMut() -> bool,
) -> Option<io::Result<()>> {
    use spektrafilm_gpu::PreviewBands;
    use std::os::fd::AsRawFd;
    use std::sync::atomic::{AtomicBool, Ordering};

    if th < 64 || w.saturating_mul(h) < 262_144 {
        return None;
    }
    let file_bytes = w.checked_mul(h)?.checked_mul(12)?;
    if file_bytes == 0 || file_bytes > isize::MAX as usize {
        return None;
    }
    let ptr = unsafe {
        libc::mmap(
            std::ptr::null_mut(),
            file_bytes,
            libc::PROT_READ,
            libc::MAP_PRIVATE,
            file.as_raw_fd(),
            0,
        )
    };
    if ptr == libc::MAP_FAILED || ptr.is_null() {
        return None;
    }
    if (ptr as usize) % std::mem::align_of::<f32>() != 0 {
        unsafe { libc::munmap(ptr, file_bytes) };
        return None;
    }
    struct Guard(*mut libc::c_void, usize);
    impl Drop for Guard {
        fn drop(&mut self) {
            unsafe {
                // Keep clean file-backed pages in the kernel page cache for subsequent
                // zoom tiers and 1:1 detail; munmap alone releases process RSS.
                let _ = libc::munmap(self.0, self.1);
            }
        }
    }
    let _guard = Guard(ptr, file_bytes);
    // Restrict read-ahead to dense downsampling. Sparse grids still read
    // adjacent row pairs, so MADV_RANDOM would serialize many small faults.
    let dense = th * 4 >= h;
    if dense {
        unsafe { libc::madvise(ptr, file_bytes, libc::MADV_SEQUENTIAL); }
    }
    let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    let page = if page > 0 {page as usize} else {0};
    let mut retired = 0;
    // SAFETY: pointer alignment and file_bytes == w*h*12 (multiple of 4) were verified above.
    let src = unsafe { std::slice::from_raw_parts(ptr as *const f32, file_bytes / 4) };
    let stride = w * 3;
    let out_stride = tw * 3;
    const CHUNK_ROWS: usize = 64;
    let bands = PreviewBands::for_pixels(tw * th);
    let row_offset = |y| super::source_preview::coord(y, h, th).0 * stride * 4;
    let advise = |start: usize, end: usize, mode| {
        if start < end && end <= file_bytes && page > 0 {
            // This read-only mapping remains live for the entire loop.
            let aligned = start - start % page;
            unsafe { libc::madvise(ptr.add(aligned), end - aligned, mode); }
        }
    };
    // Coalesce overlapping page-aligned row pairs. Prime chunk zero too:
    // otherwise the first sparse rows are entirely demand faulted.
    let prefetch = |first: usize| {
        if dense || page == 0 { return; }
        let mut range: Option<(usize, usize)> = None;
        for y in first..(first + CHUNK_ROWS).min(th) {
            let start = row_offset(y);
            let end = (start + 2 * stride * 4).min(file_bytes);
            let base = start / page * page;
            if let Some((a, b)) = range {
                if base <= b.div_ceil(page) * page {
                    range = Some((a, b.max(end)));
                    continue;
                }
                advise(a, b, libc::MADV_WILLNEED);
            }
            range = Some((base, end));
        }
        if let Some((a, b)) = range { advise(a, b, libc::MADV_WILLNEED); }
    };
    for (chunk_idx, chunk) in dst.chunks_mut(CHUNK_ROWS * out_stride).enumerate() {
        if !active() {
            return Some(Err(io::ErrorKind::Interrupted.into()));
        }
        let y0 = chunk_idx * CHUNK_ROWS;
        let next = y0 + chunk.len() / out_stride;
        if y0 == 0 { prefetch(0); }
        prefetch(next);
        let nonfinite = AtomicBool::new(false);
        let rows_per = (next-y0).div_ceil(bands.stripes());
        let work = chunk.chunks_mut(rows_per*out_stride).enumerate().collect();
        bands.run_many(work, |(index, strip)| {
            for (dy,row) in strip.chunks_exact_mut(out_stride).enumerate() {
                let y = y0 + index*rows_per + dy;
                let (lo,hi,t) = super::source_preview::coord(y, h, th);
                let a = &src[lo * stride..(lo+1)*stride];
                let b = &src[hi * stride..(hi+1)*stride];
                if !sample_row(a,b,xs,t,row) { nonfinite.store(true, Ordering::Relaxed); }
            }
        });
        // All bands are joined. Retire whole consumed pages in bounded windows
        // without dropping the shared boundary row from the next interval.
        if next < th && page > 0 {
            let offset = row_offset(next) / page * page;
            if offset.saturating_sub(retired) >= 16*1024*1024 {
                advise(retired, offset, libc::MADV_DONTNEED);
                retired = offset;
            }
        }
        if nonfinite.load(Ordering::Relaxed) {
            return Some(Err(invalid()));
        }
    }
    if !active() {
        return Some(Err(io::ErrorKind::Interrupted.into()));
    }
    Some(Ok(()))
}

/// Both the mapped and read-at paths use the exact old interpolation order.
/// Include the zero-weight neighbours: 0 * NaN must still reject the frame.
#[inline]
fn sample_row(a: &[f32], b: &[f32], xs: &[(usize,usize,f32,f32)], t:f32, row:&mut [f32]) -> bool {
    let inv_t = 1. - t;
    let mut finite = true;
    for (&(l,r,inv_s,s), out) in xs.iter().zip(row.chunks_exact_mut(3)) {
        #[cfg(all(target_arch="aarch64", target_feature="neon"))]
        if l.max(r).saturating_add(4) <= a.len().min(b.len()) {
            use core::arch::aarch64::*;
            // SAFETY: both unaligned four-float loads fit in *each* source
            // row. The extra lane never reaches output or validation. At
            // the right edge the three-component scalar path remains exact.
            let mut lanes = [0f32; 4];
            unsafe {
                let blend = |src: &[f32]| {
                    let left = vld1q_f32(src.as_ptr().add(l));
                    let right = vld1q_f32(src.as_ptr().add(r));
                    vaddq_f32(vmulq_n_f32(left, inv_s), vmulq_n_f32(right, s))
                };
                let v = vaddq_f32(vmulq_n_f32(blend(a), inv_t), vmulq_n_f32(blend(b), t));
                vst1q_f32(lanes.as_mut_ptr(), v);
            }
            out.copy_from_slice(&lanes[..3]);
            finite &= lanes[0].is_finite() && lanes[1].is_finite() && lanes[2].is_finite();
            continue;
        }
        let (al,ar) = (&a[l..l+3], &a[r..r+3]);
        let (bl,br) = (&b[l..l+3], &b[r..r+3]);
        for c in 0..3 {
            let p = al[c]*inv_s + ar[c]*s;
            let q = bl[c]*inv_s + br[c]*s;
            let v = p*inv_t + q*t;
            finite &= v.is_finite();
            out[c] = v;
        }
    }
    finite
}

pub(super) fn resample(
    path:&Path, source:[i32;2], target:[i32;2], dst:&mut [f32], mut active:impl FnMut()->bool,
) -> io::Result<()> {
    if dst.len()!=samples(source,target)? { return Err(invalid()); }
    let [w,h]=source.map(|i|i as usize);
    let [tw,th]=target.map(|i|i as usize);
    let mut file=File::open(path)?;
    let metadata=file.metadata()?;
    if !metadata.is_file() || metadata.len()!=(w*h*12) as u64 { return Err(invalid()); }
    let stride=w*3;
    let xs: Vec<_>=(0..tw).map(|i| {
        let (a,b,t)=super::source_preview::coord(i,w,tw);
        (3*a,3*b,1.-t,t)
    }).collect();
    #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit"), target_endian = "little"))]
    if let Some(res) = resample_mmap(&file, w, h, tw, th, &xs, dst, &mut active) {
        return res;
    }
    let band=band_size(w,h,th);
    let mut rows=vec![0f32;2*band*stride];
    let mut window=0..0;
    for (y,row) in dst.chunks_exact_mut(tw*3).enumerate() {
        if y%8==0 && !active() { return Err(io::ErrorKind::Interrupted.into()); }
        let (lo,hi,t)=super::source_preview::coord(y,h,th);
        if hi>=window.end {
            let last=(y+band).min(th)-1;
            let end=super::source_preview::coord(last,h,th).1+1;
            // At most one row overlaps because upsampling is forbidden.
            let carry=usize::from(lo<window.end);
            if carry==1 {
                let offset=(lo-window.start)*stride;
                rows.copy_within(offset..offset+stride,0);
            }
            read_rows(&mut file,(lo+carry)*stride*4,&mut rows[carry*stride..(end-lo)*stride])?;
            window=lo..end;
        }
        let top=(lo-window.start)*stride;
        let bottom=(hi-window.start)*stride;
        let a=&rows[top..top+stride];
        let b=&rows[bottom..bottom+stride];
        // Preserve LinearSpool.rows' f64 pixel centres, f32 operation order,
        // zero-weight neighbours, negative values and unclipped highlights.
        if !sample_row(a,b,&xs,t,row) { return Err(invalid()); }
    }
    if !active() { return Err(io::ErrorKind::Interrupted.into()); }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dense_reads_never_cross_holes_or_the_scratch_cap() {
        for width in [1,4096,6144,8192,30000] {
            for height in 1..=96 {
                for output in 1..=height {
                    let band=band_size(width,height,output);
                    assert!(2*band*width*12+X_TABLE<=1024*1024);
                    for y in (0..output).step_by(band) {
                        let (first,mut end,_)=super::super::source_preview::coord(y,height,output);
                        for i in y+1..(y+band).min(output) {
                            let (lo,hi,_)=super::super::source_preview::coord(i,height,output);
                            assert!(lo<=end+1);
                            end=hi;
                        }
                        assert!(end-first+1<=2*band);
                    }
                }
            }
        }
        assert_eq!(band_size(6144,8192,2048),1);
        assert!(band_size(8192,6144,3072)>1);
    }

    #[test]
    fn source_matches_clamped_linear_interpolation_bit_for_bit() {
        let path=std::env::temp_dir().join(format!("refined-{}-rows",std::process::id()));
        for (w,h,tw,th) in [(1,1,1,1),(1,19,1,8),(59,1,41,1),(11,13,11,13),(39,41,34,30),
                            (61,63,31,32),(97,103,15,16),(53,57,1,1),(41,88,17,44),(57,89,24,44),(51,141,31,137),(153,150,123,104),
                            (512,512,256,64),(513,517,257,129),(1025,1027,301,259)] {
            let src:Vec<f32>=(0..w*h*3).map(|i|match i%7 {
                0=>-0.0,1=>-0.38,2=>4.2,3=>f32::from_bits(1),_=> (i%99) as f32/88.0,
            }).collect();
            std::fs::write(&path,src.iter().flat_map(|v|v.to_le_bytes()).collect::<Vec<_>>()).unwrap();
            let mut got=vec![f32::NAN;tw*th*3];
            resample(&path,[w as i32,h as i32],[tw as i32,th as i32],&mut got,||true).unwrap();
            for y in 0..th { for x in 0..tw {
                let fx=((x as f64+0.5)*w as f64/tw as f64-0.5).clamp(0.,(w-1) as f64);
                let fy=((y as f64+0.5)*h as f64/th as f64-0.5).clamp(0.,(h-1) as f64);
                let (l,t)=(fx.floor() as usize,fy.floor() as usize);
                let (r,b)=((l+1).min(w-1),(t+1).min(h-1));
                let (tx,ty)=((fx-l as f64) as f32,(fy-t as f64) as f32);
                for c in 0..3 {
                    let at=|x:usize,y:usize|src[(y*w+x)*3+c];
                    let a=at(l,t)*(1.-tx)+at(r,t)*tx;
                    let z=at(l,b)*(1.-tx)+at(r,b)*tx;
                    assert_eq!(got[(y*tw+x)*3+c].to_bits(),(a*(1.-ty)+z*ty).to_bits());
                }
            }}
        }
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn large_source_rejects_invalid_neighbors_and_stops_between_strips() {
        let path=std::env::temp_dir().join(format!("refined-{}-mapped",std::process::id()));
        let mut src = vec![0.25f32; 513*513*3];
        let mut dst = vec![0.; src.len()];
        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            src[3] = bad;
            std::fs::write(&path,bytemuck::cast_slice(&src)).unwrap();
            assert!(resample(&path,[513,513],[513,513],&mut dst,||true).is_err());
        }
        src[3] = 4.0;
        std::fs::write(&path,bytemuck::cast_slice(&src)).unwrap();
        let mut calls = 0;
        let error=resample(&path,[513,513],[513,513],&mut dst,||{calls+=1; calls<2}).unwrap_err();
        assert_eq!(error.kind(),std::io::ErrorKind::Interrupted);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn rejects_truncation_zero_weight_nan_cancellation_and_bad_bounds() {
        let path=std::env::temp_dir().join(format!("refined-{}-invalid",std::process::id()));
        assert!(samples([0,5],[1,1]).is_err());
        assert!(samples([5,5],[6,1]).is_err());
        assert!(samples([4096,4096],[3073,1]).is_err());
        assert!(samples([30_000,30_000],[1,1]).is_err());
        let mut input=[0u8;108];
        for n in [107,108,109] {
            let mut wrong=vec![0u8;n];
            if n==108 {wrong[104..].copy_from_slice(&f32::NAN.to_le_bytes());}
            std::fs::write(&path,wrong).unwrap();
            assert!(resample(&path,[3,3],[1,1],&mut [0.;3],||true).is_err());
        }
        input[0..4].copy_from_slice(&2.5f32.to_le_bytes());
        std::fs::write(&path,input).unwrap();
        assert!(resample(&path,[3,3],[1,1],&mut [0.;2],||true).is_err());
        std::fs::write(&path,[0u8;12*16]).unwrap();
        let mut out=[-1.;16*3];
        let mut calls=0;
        let err=resample(&path,[1,16],[1,16],&mut out,||{calls+=1;calls==1}).unwrap_err();
        assert_eq!(err.kind(),io::ErrorKind::Interrupted);
        assert_eq!(&out[..24],&[0.;24]);
        assert_eq!(&out[24..],&[-1.;24]);
        std::fs::remove_file(path).unwrap();
    }
}
