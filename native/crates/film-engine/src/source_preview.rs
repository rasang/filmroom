//! Display-only history preview. Same clamped pixel centres, f32 bilinear
//! interpolation and sRGB rounding as LinearSpool.preview. No full-frame map.
use std::{fs::File, io::{self, Read, Seek, SeekFrom}, path::Path, sync::OnceLock};

fn srgb8(v: f32) -> u8 {
    // The 255 half-step boundaries in linear light. Binary search never
    // approximates a sample by a nearby LUT entry.
    static EDGES: OnceLock<[f64;255]> = OnceLock::new();
    let edges = EDGES.get_or_init(|| std::array::from_fn(|i| {
        let x = (i as f64 + 0.5) / 255.;
        if x <= 0.04045 { x / 12.92 } else { ((x + 0.055) / 1.055).powf(2.4) }
    }));
    edges.partition_point(|&x| x <= f64::from(v)) as u8
}

pub(super) fn coord(i: usize, src: usize, dst: usize) -> (usize,usize,f32) {
    let x = ((i as f64 + 0.5) * src as f64 / dst as f64 - 0.5).clamp(0., (src-1) as f64);
    let a = x as usize;
    (a, (a+1).min(src-1), (x-a as f64) as f32)
}

pub(super) fn rows(path: &Path, [w,h]: [usize;2], [tw,th]: [usize;2], y: usize, count: usize,
                   mut put: impl FnMut(usize, &[u8])) -> io::Result<()> {
    let invalid=||io::Error::from(io::ErrorKind::InvalidInput);
    if w==0 || h==0 || w.max(h)>40000 || tw==0 || th==0 || tw.max(th)>2560
        || count==0 || count>128 || y.checked_add(count).is_none_or(|end|end>th) {return Err(invalid());}
    let mut file=File::open(path)?;
    let meta=file.metadata()?;
    if !meta.is_file() || meta.len()!=w as u64*h as u64*12 {return Err(invalid());}
    let mut a=vec![0u8;w*12];
    let mut b=a.clone();
    let mut line=vec![255;tw*4];
    let xs:Vec<_>=(0..tw).map(|i|coord(i,w,tw)).collect();
    for j in y..y+count {
        let (lo,hi,t)=coord(j,h,th);
        file.seek(SeekFrom::Start((lo*w*12) as u64))?;
        file.read_exact(&mut a)?;
        if lo==hi {b.copy_from_slice(&a);} else {file.read_exact(&mut b)?;}
        for (&(l,r,s),pixel) in xs.iter().zip(line.chunks_exact_mut(4)) {
            for c in 0..3 {
                let get=|data:&[u8],x:usize| {
                    let k=12*x+4*c;
                    f32::from_le_bytes(data[k..k+4].try_into().unwrap())
                };
                let p=get(&a,l)*(1.-s)+get(&a,r)*s;
                let q=get(&b,l)*(1.-s)+get(&b,r)*s;
                let v=p*(1.-t)+q*t;
                if !v.is_finite() {return Err(invalid());}
                pixel[c]=srgb8(v);
            }
        }
        put(j,&line);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn display_rounding_matches_double_transfer() {
        for i in -500..1100000 {
            let x=i as f32/1000000.;
            let v=(x as f64).clamp(0.,1.);
            let srgb=if v<=0.0031308 {12.92*v} else {1.055*v.powf(1./2.4)-0.055};
            assert_eq!(srgb8(x),(srgb*255.).round() as u8);
        }
    }
    #[test]
    fn row_contract_and_nonfinite_rejection(){
        let path=std::env::temp_dir().join(format!("preview-{}-rows",std::process::id()));
        let f=|v:&[f32]|std::fs::write(&path,v.iter().flat_map(|s|s.to_le_bytes()).collect::<Vec<_>>()).unwrap();
        f(&[0.,0.,0.,1.,1.,1.]);
        let mut buf=Vec::new();
        rows(&path,[2,1],[1,1],0,1,|_,b|buf.extend_from_slice(b)).unwrap();
        assert_eq!(buf,[188,188,188,255]);
        assert!(rows(&path,[2,1],[1,1],1,1,|_,_|panic!()).is_err());
        f(&[0.,0.,0.,f32::NAN,1.,1.]);
        assert!(rows(&path,[2,1],[1,1],0,1,|_,_|panic!()).is_err());
        std::fs::remove_file(path).unwrap();
    }
}
