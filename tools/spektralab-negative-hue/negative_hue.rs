// SPDX-License-Identifier: GPL-3.0-or-later
// Direct Rust translation of SpektraLab's Vulkan Negative Hue and C++ double oracle.
// Source: https://github.com/JamesQiu2005/SpektraLab/tree/8c8a8802ad4a09e55e679a3f1262ceec449f8ba2/engine
// See README.md for provenance, GPL text and validation.
#![allow(clippy::neg_cmp_op_on_partial_ord)]
pub const N: usize = 1024;
pub const NH: usize = 120;
pub const NL: usize = 48;
pub const S: usize = 160;
pub type Vec3 = [f64; 3];

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Pixel {
    pub xyz: Vec3,
    pub copied_optical: bool,
}

/// Borrow the exact packed f32 tables used by the upstream shader.
/// A pixel's inputs are original grained negative CMY and pre-CAT optical print XYZ.
pub struct NegativeHue<'a> {
    p: &'a [f32; 60],
    layers: &'a [f32],
    gamut: &'a [f32],
    map: &'a [f32],
}

impl<'a> NegativeHue<'a> {
    pub fn new(p: &'a [f32; 60], layers: &'a [f32], gamut: &'a [f32], map: &'a [f32]) -> Option<Self> {
        (layers.len() == N*3*2 && gamut.len() == NH*NL && map.len() == S*S*2
         && [p.as_slice(), layers, gamut, map].into_iter().flatten().all(|v| v.is_finite())
         && (p[40] == 0. || (p[41] >= 1. && p[41].fract() == 0. && p[41] < 4294967296.0)))
            .then_some(Self { p, layers, gamut, map })
    }

    fn uniform(&self, i: usize) -> f64 { f64::from(self.p[i]) }

    fn read_layer(&self, c: usize, v: f64) -> [f64; 2] {
        let f = ((v - self.uniform(4+c))*self.uniform(36+c)).clamp(0., (N-1) as f64);
        let j = (f as usize).min(N-2);
        let t = f-j as f64;
        let a = (j*3+c)*2;
        let b = a+6;
        std::array::from_fn(|k| lerp(self.layers[a+k], self.layers[b+k], t))
    }

    /// Index is shader-local row-major. For an image strip, p[42] carries its global row origin.
    pub fn process(&self, i: usize, negative: Vec3, optical: Vec3) -> Pixel {
        let bypass = Pixel { xyz: optical, copied_optical: true };
        let p = |i| self.uniform(i);
        if p(40) != 0. {
            let cw = p(41) as usize;
            let u = ((i%cw) as f64 + 0.5)*p(43)-p(50);
            let v = ((i/cw) as f64 + p(42) + 0.5)*p(43)-p(51);
            let s = p(44)*u + p(45)*v + p(48);
            let t = p(46)*u + p(47)*v + p(49);
            if !(t>=p(53) && t<=f64::from(self.p[53]+self.p[55]) &&
                ((s>=p(52) && s<=f64::from(self.p[52]+self.p[54])) ||
                 (p(56)>0. && s>=f64::from(self.p[52]+self.p[56]) && s<=f64::from(self.p[52]+self.p[56]+self.p[54])))) {
                return bypass;
            }
        }
        let r = [self.read_layer(0,negative[0]), self.read_layer(1,negative[1]), self.read_layer(2,negative[2])];
        let e: Vec3 = std::array::from_fn(|c| 10f64.powf(r[c][0]+p(27+c))*p(c));
        let esum = e[0]+e[1]+e[2];
        if !(esum>0.) { return bypass; }
        let lab = from_xyz(mul(&self.p[9..18], optical));
        let fx=(e[0]/esum).clamp(0.,1.)*(S-1) as f64;
        let fy=(e[1]/esum).clamp(0.,1.)*(S-1) as f64;
        let mx=(fx as usize).min(S-2);
        let my=(fy as usize).min(S-2);
        let tx=fx-mx as f64;
        let ty=fy-my as f64;
        let m00=(mx*S+my)*2;
        let m10=m00+S*2;
        let lr: [f64;2]=std::array::from_fn(|k| {
            let a=lerp(self.map[m00+k],self.map[m00+2+k],ty);
            let b=lerp(self.map[m10+k],self.map[m10+2+k],ty);
            a+(b-a)*tx
        });
        let co=lab[1].hypot(lab[2]);
        let cr=lr[0].hypot(lr[1]);
        if !(co>1e-7) || !(cr>1e-9) { return bypass; }
        let cat=cr*lab[0]*p(3);
        let t=((cat-p(30))*p(31)).clamp(0.,1.);
        let ubar=(e[0]*r[0][1]+e[1]*r[1][1]+e[2]*r[2][1])/esum;
        let ku=p(32)*ubar;
        let w=(t*t*(3.-2.*t)/(1.+ku*ku)-p(7))/f64::from(1.0f32-self.p[7]);
        if !(w>0.) { return bypass; }
        let od=[lab[1]/co,lab[2]/co];
        let vd=[od[0]+w*(lr[0]/cr-od[0]),od[1]+w*(lr[1]/cr-od[1])];
        let vl=vd[0].hypot(vd[1]);
        if !(vl>1e-6) { return bypass; }
        let mut a=co*vd[0]/vl;
        let mut b=co*vd[1]/vl;
        let fl=((lab[0]-p(34))*p(35)).clamp(0.,(NL-1) as f64);
        let l0=(fl as usize).min(NL-2);
        let tl=fl-l0 as f64;
        let mut fh=b.atan2(a)*(NH as f64/std::f64::consts::TAU);
        fh-=(fh/NH as f64).floor()*NH as f64;
        let h0=fh as usize%NH;
        let h1=(h0+1)%NH;
        let th=fh-fh.floor();
        let ga=lerp(self.gamut[l0*NH+h0],self.gamut[l0*NH+h1],th);
        let gb=lerp(self.gamut[(l0+1)*NH+h0],self.gamut[(l0+1)*NH+h1],th);
        let cmax=(ga+(gb-ga)*tl).max(1e-4);
        let un=co/cmax;
        let knee=p(33);
        if un>knee {
            let x=(un-knee)/(1.-knee);
            let kn=knee+(1.-knee)*x/(1.+x*x).sqrt();
            let scale=1.-w*(1.-kn/un);
            a*=scale;
            b*=scale;
        }
        Pixel {xyz:mul(&self.p[18..27],to_xyz([lab[0],a,b])).map(|v| v.max(1e-10)),copied_optical:false}
    }
}

fn lerp(a: f32, b: f32, t: f64) -> f64 { f64::from(a)+f64::from(b-a)*t }

fn mul(m: &[f32], v: Vec3) -> Vec3 {
    std::array::from_fn(|i| f64::from(m[3*i])*v[0]+f64::from(m[3*i+1])*v[1]+f64::from(m[3*i+2])*v[2])
}
fn from_xyz([x,y,z]: Vec3) -> Vec3 {
    let l=(0.8189330101*x+0.3618667424*y-0.1288597137*z).max(0.).cbrt();
    let m=(0.0329845436*x+0.9293118715*y+0.0361456387*z).max(0.).cbrt();
    let s=(0.0482003018*x+0.2643662691*y+0.6338517070*z).max(0.).cbrt();
    [0.2104542553*l+0.7936177850*m-0.0040720468*s,
     1.9779984951*l-2.4285922050*m+0.4505937099*s,
     0.0259040371*l+0.7827717662*m-0.8086757660*s]
}
fn to_xyz([l,a,b]: Vec3) -> Vec3 {
    let u=l+0.3963377774*a+0.2158037573*b;
    let v=l-0.1055613458*a-0.0638541728*b;
    let w=l-0.0894841775*a-1.2914855480*b;
    let (u,v,w)=(u*u*u,v*v*v,w*w*w);
    [1.2270138511*u-0.5577999807*v+0.2812561490*w,
     -0.0405801784*u+1.1122568696*v-0.0716766787*w,
     -0.0763812845*u-0.4214819784*v+1.5861632204*w]
}
