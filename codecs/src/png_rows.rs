//! Preserve Android's double-precision transfer and color profile policy.
//! The caller supplies its exact LinearTransfer8 thresholds. The native
//! operation owns no streams, handles or JNI references across a worker.
use rayon::prelude::*;

pub(crate) const BUCKETS: usize = 24 * 256;
const START: u32 = (127 - 24) * 256;
const MAX_INPUT: usize = 2 * 1024 * 1024;

pub(crate) fn lengths(width: usize, rows: usize) -> Option<(usize, usize)> {
    if !(1..=16384).contains(&width) || !(1..=32).contains(&rows) {
        return None;
    }
    let n = width * rows * 12;
    (n <= MAX_INPUT).then_some((n, rows * (width * 3 + 1)))
}

pub(crate) fn convert(
    input: &[i8], width: usize, rows: usize, cuts: &[f32; 257], first: &[i8; BUCKETS],
    output: &mut [i8],
) -> bool {
    if lengths(width, rows) != Some((input.len(), output.len()))
        || cuts[1] < f32::from_bits(START << 15) || cuts[255] > 1.
        || cuts[256] != f32::INFINITY || !cuts.windows(2).all(|v| v[0] < v[1])
    {
        return false;
    }
    let row = |(raw, dst): (&[i8], &mut [i8])| {
        dst[0] = 0; // PNG filter None
        for (b, slot) in raw.chunks_exact(4).zip(&mut dst[1..]) {
            let value = f32::from_le_bytes([b[0] as u8, b[1] as u8, b[2] as u8, b[3] as u8]);
            if !value.is_finite() { return false; }
            *slot = if value < cuts[1] {
                0
            } else if value >= cuts[255] {
                -1
            } else {
                // Thresholds bound the positive exponent; the last cut
                // (+infinity) terminates even for an invalid first-code hint.
                let key = ((value.to_bits() >> 15) - START) as usize;
                let mut code = first[key] as u8 as usize;
                if value < cuts[code] { return false; }
                while value >= cuts[code + 1] { code += 1; }
                code as i8
            };
        }
        true
    };
    let stride = width * 3 + 1;
    if rows > 1 && input.len() >= 128 * 1024 {
        if let Some((pool, _)) = super::parallel::shared_pool() {
            return pool.install(|| input.par_chunks_exact(width * 12)
                .zip(output.par_chunks_exact_mut(stride)).all(row));
        }
    }
    input.chunks_exact(width * 12).zip(output.chunks_exact_mut(stride)).all(row)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_cut_codes_and_filter_byte_for_every_row() {
        let mut cuts = std::array::from_fn(|i| i as f32 / 256.);
        cuts[256] = f32::INFINITY;
        let first = std::array::from_fn(|key|
            (f32::from_bits((key as u32 + START) << 15) * 256.) as u8 as i8);
        let (w, rows) = (1023, 16);
        let mut raw = vec![];
        let mut reference = vec![];
        for row in 0..rows {
            reference.push(0);
            for col in 0..w {
                let code = 1 + (row * w + col) % 255;
                for delta in [-1, 0, 1] {
                    let v = f32::from_bits(cuts[code].to_bits().wrapping_add_signed(delta));
                    raw.extend(v.to_le_bytes().map(|b| b as i8));
                    reference.push((code - usize::from(delta < 0)) as i8);
                }
            }
        }
        let mut out = vec![5; reference.len()];
        assert!(convert(&raw, w, rows, &cuts, &first, &mut out));
        assert_eq!(reference, out);
        raw[..4].copy_from_slice(&f32::NAN.to_le_bytes().map(|b| b as i8));
        assert!(!convert(&raw, w, rows, &cuts, &first, &mut out));
        assert!(!convert(&raw[1..], w, rows, &cuts, &first, &mut out));
        assert!(lengths(0, 3).is_none());
        assert!(lengths(16384, 32).is_none());
        assert!(lengths(usize::MAX, usize::MAX).is_none());
    }
}
