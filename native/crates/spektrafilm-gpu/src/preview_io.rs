//! Typed views for one refined frame. The only constructor checks the entire
//! immutable source before any tile can use it. Its rows can be copied straight
//! into a GPU upload, including narrow windows that used to need packing.
#[derive(Clone, Copy)]
pub struct PreviewSource<'a> {
    data: &'a [f32],
    size: [u32; 2],
}

#[derive(Clone, Copy)]
pub struct PreviewInput<'a> {
    source: PreviewSource<'a>,
    rect: [u32; 4],
}

/// Unpublished destination. A failed tile invalidates the whole frame.
pub struct PreviewOutput<'a> {
    input: PreviewInput<'a>,
    core: [u32; 4],
    pixels: &'a mut [f32],
}

fn contains([x, y, w, h]: [u32; 4], [l, t, cw, ch]: [u32; 4]) -> bool {
    cw != 0 && ch != 0 && l >= x && t >= y
        && l.checked_add(cw).is_some_and(|end| end <= x + w)
        && t.checked_add(ch).is_some_and(|end| end <= y + h)
}

impl<'a> PreviewSource<'a> {
    pub fn new(data: &'a [f32], width: u32, height: u32) -> Option<Self> {
        let len = (width as usize).checked_mul(height as usize)?.checked_mul(3)?;
        (len != 0 && data.len() == len && crate::finite_f32(data))
            .then_some(Self { data, size: [width, height] })
    }

    /// Both rectangles are in absolute frame coordinates. Only the core is
    /// written. Every expanded sample, including discarded halo, is validated.
    pub fn tile<'b>(&'b self, rect: [u32; 4], core: [u32; 4], pixels: &'b mut [f32])
        -> Option<PreviewOutput<'b>> {
        let [width, height] = self.size;
        if pixels.len() != self.data.len() || !contains([0, 0, width, height], rect)
            || !contains(rect, core) { return None; }
        Some(PreviewOutput { input: PreviewInput { source: *self, rect }, core, pixels })
    }
}

impl PreviewInput<'_> {
    pub fn rect(&self) -> [u32; 4] { self.rect }
    pub fn size(&self) -> [u32; 2] { self.source.size }
    pub fn sample_count(&self) -> usize { self.rect[2] as usize * self.rect[3] as usize * 3 }

    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn write_upload(&self, dest: &mut [u8]) {
        let [x, y, w, h] = self.rect.map(|n| n as usize);
        let stride = self.source.size[0] as usize * 3;
        let rows = &self.source.data[y * stride..(y + h) * stride];
        assert_eq!(dest.len(), w * h * 12);
        if w * 3 == stride {
            dest.copy_from_slice(bytemuck::cast_slice(rows));
        } else {
            for (src, dst) in rows.chunks_exact(stride).zip(dest.chunks_exact_mut(w * 12)) {
                dst.copy_from_slice(bytemuck::cast_slice(&src[x * 3..(x+w) * 3]));
            }
        }
    }
}

impl<'a> PreviewOutput<'a> {
    pub fn input(&self) -> PreviewInput<'a> { self.input }

    #[cfg(feature = "wgpu-backend")]
    pub(crate) fn matches(&self, image: PreviewInput<'_>) -> bool {
        self.input.rect == image.rect && self.input.size() == image.size()
            && std::ptr::eq(self.input.source.data, image.source.data)
    }

    /// One pass over mapped memory. Check copied values in hot, private
    /// destination rows, so no core sample is read twice from GPU memory.
    #[cfg(any(test, feature = "wgpu-backend"))]
    pub(crate) fn read_mapped(&mut self, mapped: &[f32]) -> bool {
        if mapped.len() != self.input.sample_count() { return false; }
        let [left, top, w, _] = self.input.rect.map(|v| v as usize);
        let [x, y, cw, ch] = self.core.map(|v| v as usize);
        let stride = self.input.size()[0] as usize * 3;
        let offset = (x - left) * 3;
        let count = cw * 3;
        let (before, rest) = mapped.split_at((y - top) * w * 3);
        let (body, after) = rest.split_at(ch * w * 3);
        if !crate::finite_f32(before) { return false; }
        for (row, src) in body.chunks_exact(w * 3).enumerate() {
            let start = (y + row) * stride + x * 3;
            let dst = &mut self.pixels[start..start + count];
            let (l, tail) = src.split_at(offset);
            let (core, r) = tail.split_at(count);
            dst.copy_from_slice(core);
            if !crate::finite_f32(dst) || !crate::finite_f32(l) || !crate::finite_f32(r) { return false; }
        }
        crate::finite_f32(after)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
