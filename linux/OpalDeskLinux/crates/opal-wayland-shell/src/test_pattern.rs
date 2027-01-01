//! Built-in animated test pattern for decoder-less bring-up.
//!
//! Renders an ARGB8888 (wl_shm memory layout: B, G, R, A bytes, alpha
//! premultiplied — alpha is always 0xFF here) frame with:
//!
//! - a horizontal red and vertical green gradient,
//! - a moving darker bar driven by the frame number,
//! - the frame number rendered as 3x5 bitmap digits in the top-left corner.
//!
//! Pure Rust, no Wayland involvement, so it can be unit-tested in CI.

/// 3x5 bitmap glyphs for digits 0-9 (row-major, 3 bits per row).
const DIGIT_GLYPHS: [[u8; 5]; 10] = [
    [0b111, 0b101, 0b101, 0b101, 0b111], // 0
    [0b010, 0b110, 0b010, 0b010, 0b111], // 1
    [0b111, 0b001, 0b111, 0b100, 0b111], // 2
    [0b111, 0b001, 0b111, 0b001, 0b111], // 3
    [0b101, 0b101, 0b111, 0b001, 0b001], // 4
    [0b111, 0b100, 0b111, 0b001, 0b111], // 5
    [0b111, 0b100, 0b111, 0b101, 0b111], // 6
    [0b111, 0b001, 0b010, 0b010, 0b010], // 7
    [0b111, 0b101, 0b111, 0b101, 0b111], // 8
    [0b111, 0b101, 0b111, 0b001, 0b111], // 9
];

/// Overlay digit scale in buffer pixels per glyph pixel.
const DIGIT_SCALE: u32 = 3;
/// Overlay origin in buffer pixels.
const DIGIT_ORIGIN: (u32, u32) = (8, 8);

/// Source of animated test-pattern frames.
#[derive(Debug)]
pub struct TestPatternSource {
    width: u32,
    height: u32,
    frame_no: u64,
}

impl TestPatternSource {
    /// Create a source producing `width x height` frames.
    pub fn new(width: u32, height: u32) -> Self {
        TestPatternSource {
            width: width.max(1),
            height: height.max(1),
            frame_no: 0,
        }
    }

    /// Update the frame size (e.g. after a debounced window resize).
    pub fn resize(&mut self, width: u32, height: u32) {
        self.width = width.max(1);
        self.height = height.max(1);
    }

    /// Current frame width.
    pub fn width(&self) -> u32 {
        self.width
    }

    /// Current frame height.
    pub fn height(&self) -> u32 {
        self.height
    }

    /// Number of frames rendered so far (the next `render_*` call will draw
    /// this value, then increment it).
    pub fn frame_number(&self) -> u64 {
        self.frame_no
    }

    /// Render one frame into `buf` (ARGB8888, row stride `stride` bytes).
    ///
    /// The stride may exceed `width * 4`; padding bytes are zeroed. Returns
    /// the frame number that was rendered (and increments the counter).
    ///
    /// `buf` must hold at least `stride * height` bytes.
    pub fn render_argb8888(&mut self, buf: &mut [u8], stride: usize) -> u64 {
        let frame_no = self.frame_no;
        let (w, h) = (self.width, self.height);
        let buf_len = buf.len();
        let bar_x = ((frame_no % u64::from(w.max(1))) as u32).min(w.saturating_sub(1));
        let bar_width = (w / 32).max(1);

        for y in 0..h {
            let row = &mut buf[y as usize * stride..((y as usize + 1) * stride).min(buf_len)];
            for x in 0..w {
                let px = (x as usize) * 4;
                if px + 4 > row.len() {
                    break;
                }
                let mut r = ((x * 255) / w.max(1)) as u8;
                let mut g = ((y * 255) / h.max(1)) as u8;
                let mut b = (((x + y) * 255) / (w + h).max(1)) as u8;
                if x >= bar_x && x < bar_x + bar_width {
                    // Moving dark bar: deterministic frame-driven motion.
                    r /= 4;
                    g /= 4;
                    b = b.saturating_add(80);
                }
                row[px] = b;
                row[px + 1] = g;
                row[px + 2] = r;
                row[px + 3] = 0xFF;
            }
            // Zero the stride padding.
            for pad in row.iter_mut().skip(w as usize * 4) {
                *pad = 0;
            }
        }

        self.draw_frame_number(buf, stride, frame_no);
        self.frame_no += 1;
        frame_no
    }

    /// Render one frame into a freshly allocated [`ShmFrame`]
    /// (ARGB8888, tightly packed stride).
    pub fn render_shm(&mut self) -> opal_contract::ShmFrame {
        let stride = self.width.saturating_mul(4);
        let mut data = vec![0u8; stride as usize * self.height as usize];
        let frame_no = self.render_argb8888(&mut data, stride as usize);
        let _ = frame_no;
        opal_contract::ShmFrame {
            data,
            width: self.width,
            height: self.height,
            stride,
            format: opal_contract::ShmFormat::Argb8888,
        }
    }

    /// Stamp the frame number digits onto the buffer (white).
    fn draw_frame_number(&mut self, buf: &mut [u8], stride: usize, frame_no: u64) {
        let digits: Vec<u32> = frame_no
            .to_string()
            .chars()
            .filter_map(|c| c.to_digit(10))
            .collect();
        if digits.is_empty() {
            return;
        }
        let glyph_w = 3 * DIGIT_SCALE;
        let glyph_h = 5 * DIGIT_SCALE;
        // Skip the overlay when it would not fit.
        let total_w = DIGIT_ORIGIN.0 + (glyph_w + DIGIT_SCALE) * digits.len() as u32;
        let total_h = DIGIT_ORIGIN.1 + glyph_h;
        if total_w > self.width || total_h > self.height {
            return;
        }

        let mut x_off = DIGIT_ORIGIN.0;
        for digit in digits {
            let glyph = &DIGIT_GLYPHS[digit as usize];
            for (row, bits) in glyph.iter().enumerate() {
                for col in 0..3u32 {
                    if bits & (0b100 >> col) == 0 {
                        continue;
                    }
                    for dy in 0..DIGIT_SCALE {
                        for dx in 0..DIGIT_SCALE {
                            let px = x_off + col * DIGIT_SCALE + dx;
                            let py = DIGIT_ORIGIN.1 + row as u32 * DIGIT_SCALE + dy;
                            if px >= self.width || py >= self.height {
                                continue;
                            }
                            let idx = py as usize * stride + px as usize * 4;
                            if idx + 4 <= buf.len() {
                                buf[idx] = 0xFF;
                                buf[idx + 1] = 0xFF;
                                buf[idx + 2] = 0xFF;
                                buf[idx + 3] = 0xFF;
                            }
                        }
                    }
                }
            }
            x_off += glyph_w + DIGIT_SCALE;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use opal_contract::ShmFormat;

    #[test]
    fn renders_deterministic_gradient() {
        let mut src = TestPatternSource::new(32, 16);
        let stride = 32 * 4;
        let mut a = vec![0u8; stride * 16];
        let mut b = vec![0u8; stride * 16];

        let n = src.render_argb8888(&mut a, stride);
        assert_eq!(n, 0);
        let m = src.render_argb8888(&mut b, stride);
        assert_eq!(m, 1);
        assert_eq!(src.frame_number(), 2);

        // Deterministic modulo the animated bar + frame number overlay:
        // compare a far corner unaffected by both.
        let idx = (15 * stride) + 31 * 4;
        assert_eq!(&a[idx..idx + 4], &b[idx..idx + 4]);
        assert_eq!(a[idx + 3], 0xFF, "alpha opaque");
        // Gradient is computed with integer math: r(x,y) = x*255/w.
        assert_eq!(a[3 * 4 + 2], (3 * 255 / 32) as u8, "r at x=3,y=0");
        assert_eq!(a[3 * 4 + 1], 0, "g at x=3,y=0");
    }

    #[test]
    fn moving_bar_changes_pixels_between_frames() {
        let mut src = TestPatternSource::new(128, 32);
        let stride = 128 * 4;
        let mut a = vec![0u8; stride * 32];
        let mut b = vec![0u8; stride * 32];
        src.render_argb8888(&mut a, stride);
        src.render_argb8888(&mut b, stride);
        assert_ne!(a, b, "the moving bar must animate the pattern");
    }

    #[test]
    fn frame_number_overlay_is_drawn() {
        let mut src = TestPatternSource::new(96, 48);
        let stride = 96 * 4;
        let mut buf = vec![0u8; stride * 48];
        src.render_argb8888(&mut buf, stride);
        // The digit block covers (8,8)..(8+4*(9+3), 8+15); expect white pixels.
        let white = buf[8 * stride + 8 * 4 + 2]; // r byte of the first glyph pixel
        assert_eq!(white, 0xFF);
        let alpha = buf[8 * stride + 8 * 4 + 3];
        assert_eq!(alpha, 0xFF);
    }

    #[test]
    fn overlay_skipped_when_too_small() {
        let mut src = TestPatternSource::new(16, 12);
        let stride = 16 * 4;
        let mut buf = vec![0u8; stride * 12];
        let n = src.render_argb8888(&mut buf, stride);
        assert_eq!(n, 0);
        // No white pixels anywhere (digits would not fit).
        assert!(buf
            .as_chunks::<4>()
            .0
            .iter()
            .all(|p| p[0] != 0xFF || p[1] != 0xFF || p[2] != 0xFF));
    }

    #[test]
    fn stride_padding_is_zeroed_and_ignored() {
        let mut src = TestPatternSource::new(4, 4);
        let stride = 4 * 4 + 16; // 16 bytes padding
        let mut buf = vec![0xAA; stride * 4];
        src.render_argb8888(&mut buf, stride);
        for y in 0..4usize {
            for pad in &buf[y * stride + 16..(y + 1) * stride] {
                assert_eq!(*pad, 0, "padding at row {y} must be zeroed");
            }
        }
    }

    #[test]
    fn render_shm_produces_contract_frame() {
        let mut src = TestPatternSource::new(64, 32);
        let f = src.render_shm();
        assert_eq!(f.width, 64);
        assert_eq!(f.height, 32);
        assert_eq!(f.stride, 256);
        assert_eq!(f.format, ShmFormat::Argb8888);
        assert_eq!(f.data.len(), 256 * 32);
        assert!(super::super::shm::shm_frame_ok(&f).is_ok());
    }

    #[test]
    fn resize_changes_output_size() {
        let mut src = TestPatternSource::new(64, 32);
        src.resize(128, 64);
        assert_eq!(src.width(), 128);
        assert_eq!(src.height(), 64);
        let f = src.render_shm();
        assert_eq!(f.width, 128);
        assert_eq!(f.height, 64);
    }

    #[test]
    fn tiny_sizes_do_not_panic() {
        let mut src = TestPatternSource::new(1, 1);
        let mut buf = vec![0u8; 4];
        let n = src.render_argb8888(&mut buf, 4);
        assert_eq!(n, 0);
        src.resize(2, 3);
        let mut buf = vec![0u8; 8 * 3];
        let _ = src.render_argb8888(&mut buf, 8);
    }

    #[test]
    fn frame_number_digits_render() {
        let mut src = TestPatternSource::new(128, 32);
        let stride = 128 * 4;
        let mut buf = vec![0u8; stride * 32];
        // Render up to frame 123 and verify the digit overlay changes with
        // the number: the second frame shows "1" whose glyph is thinner
        // than "0", so column patterns must differ.
        src.render_argb8888(&mut buf, stride);
        let col0_frame0: Vec<u8> = (0..5usize)
            .map(|row| buf[(8 + row * 3) * stride + 8 * 4 + 2])
            .collect();
        let mut buf2 = vec![0u8; stride * 32];
        src.render_argb8888(&mut buf2, stride);
        let col0_frame1: Vec<u8> = (0..5usize)
            .map(|row| buf2[(8 + row * 3) * stride + 8 * 4 + 2])
            .collect();
        assert_ne!(col0_frame0, col0_frame1, "glyph '0' vs '1' differ");
    }
}
