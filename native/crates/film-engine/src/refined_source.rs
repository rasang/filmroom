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
const X_TABLE:usize=3072*std::mem::size_of::<(usize,usize,f32)>();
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
    xs: &[(usize, usize, f32)],
    dst: &mut [f32],
    active: &mut impl FnMut() -> bool,
) -> Option<io::Result<()>> {
    use rayon::prelude::*;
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
    unsafe {
        let advice = if th.saturating_mul(2) >= h {
            libc::MADV_SEQUENTIAL
        } else {
            libc::MADV_RANDOM
        };
        let _ = libc::madvise(ptr, file_bytes, advice);
    }
    // SAFETY: pointer alignment and file_bytes == w*h*12 (multiple of 4) were verified above.
    let src = unsafe { std::slice::from_raw_parts(ptr as *const f32, file_bytes / 4) };
    let stride = w * 3;
    let out_stride = tw * 3;
    const CHUNK_ROWS: usize = 64;
    let parallel = rayon::current_num_threads() > 1;
    for (chunk_idx, chunk) in dst.chunks_mut(CHUNK_ROWS * out_stride).enumerate() {
        if !active() {
            return Some(Err(io::ErrorKind::Interrupted.into()));
        }
        let y0 = chunk_idx * CHUNK_ROWS;
        let nonfinite = AtomicBool::new(false);
        let process_row = |(dy, row): (usize, &mut [f32])| {
            let y = y0 + dy;
            let (lo, hi, t) = super::source_preview::coord(y, h, th);
            let a = &src[lo * stride..(lo + 1) * stride];
            let b = &src[hi * stride..(hi + 1) * stride];
            for (&(l, r, s), out) in xs.iter().zip(row.chunks_exact_mut(3)) {
                for c in 0..3 {
                    let p = a[l + c] * (1. - s) + a[r + c] * s;
                    let q = b[l + c] * (1. - s) + b[r + c] * s;
                    out[c] = p * (1. - t) + q * t;
                }
            }
            if !spektrafilm_gpu::finite_f32(row) {
                nonfinite.store(true, Ordering::Relaxed);
            }
        };
        if parallel && chunk.len() >= out_stride * 4 {
            chunk.par_chunks_exact_mut(out_stride).enumerate().for_each(process_row);
        } else {
            chunk.chunks_exact_mut(out_stride).enumerate().for_each(process_row);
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
        (3*a,3*b,t)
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
        for (&(l,r,s),out) in xs.iter().zip(row.chunks_exact_mut(3)) {
            for c in 0..3 {
                let p=a[l+c]*(1.-s)+a[r+c]*s;
                let q=b[l+c]*(1.-s)+b[r+c]*s;
                out[c]=p*(1.-t)+q*t;
            }
        }
        if !spektrafilm_gpu::finite_f32(row) { return Err(invalid()); }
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
                            (61,63,31,32),(97,103,15,16),(53,57,1,1),(41,88,17,44),(57,89,24,44),(51,141,31,137),(153,150,123,104)] {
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
