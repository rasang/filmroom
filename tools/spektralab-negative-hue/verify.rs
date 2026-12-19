// SPDX-License-Identifier: GPL-3.0-or-later
mod negative_hue;
use negative_hue::{NegativeHue, Vec3, N,NH,NL,S};

fn take<T: std::str::FromStr>(it: &mut std::str::SplitWhitespace<'_>) -> T
where T::Err: std::fmt::Debug { it.next().expect("truncated fixture").parse().unwrap() }
fn vec3(it:&mut std::str::SplitWhitespace<'_>)->Vec3 { std::array::from_fn(|_| take(it)) }

fn main() {
    let mut checked=0;
    for path in std::env::args().skip(1) {
        let data=std::fs::read_to_string(&path).unwrap();
        let mut it=data.split_whitespace();
        let p:[f32;60]=std::array::from_fn(|_|take(&mut it));
        let layers:Vec<f32>=(0..N*3*2).map(|_|take(&mut it)).collect();
        let gamut:Vec<f32>=(0..NL*NH).map(|_|take(&mut it)).collect();
        let map:Vec<f32>=(0..S*S*2).map(|_|take(&mut it)).collect();
        assert!(NegativeHue::new(&p,&layers[..10],&gamut,&map).is_none());
        let hue=NegativeHue::new(&p,&layers,&gamut,&map).unwrap();
        let (mut count,mut copied,mut above_nominal,mut worst_cpp,mut worst_vk)=(0usize,0usize,0usize,0f64,0f64);
        while let Some(i)=it.next() {
            let i:usize=i.parse().unwrap();
            let bypass=take::<u8>(&mut it)==1;
            let negative=vec3(&mut it);
            let optical=vec3(&mut it);
            let cpp=vec3(&mut it);
            let vk=vec3(&mut it);
            let got=hue.process(i,negative,optical);
            assert_eq!(got.copied_optical,bypass,"{path} case {i}");
            for c in 0..3 {
                let rust=got.xyz[c];
                assert!(rust.is_finite());
                if bypass {
                    assert_eq!(rust.to_bits(),optical[c].to_bits(),"{path} case {i} copied");
                    assert_eq!(rust.to_bits(),cpp[c].to_bits(),"{path} case {i} C++ copied");
                    assert_eq!(rust.to_bits(),vk[c].to_bits(),"{path} case {i} Vulkan copied");
                } else {
                    let err_cpp=(rust-cpp[c]).abs()/cpp[c].abs().max(1.);
                    let err_vk=(rust-vk[c]).abs()/cpp[c].abs().max(1.);
                    assert!(err_cpp<1e-12,"{path} case {i} c{c} Rust/C++ {err_cpp:e}");
                    above_nominal+=usize::from(err_vk>2e-5);
                    assert!(err_vk<1e-4,"{path} case {i} c{c} Rust/Vulkan {err_vk:e}");
                    worst_cpp=worst_cpp.max(err_cpp);
                    worst_vk=worst_vk.max(err_vk);
                }
            }
            count+=1;
            copied+=usize::from(bypass);
        }
        assert!(count>0);
        checked+=count;
        println!("{path}: {count} cases, {copied} copies, max C++ {worst_cpp:.4e}, max Vulkan {worst_vk:.4e}, >2e-5 channels {above_nominal}");
    }
    assert!(checked>0);
    println!("Verified {checked} source-independent pixels.");
}
