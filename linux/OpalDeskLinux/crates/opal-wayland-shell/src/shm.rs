//! Pure SHM frame validation before a `wl_shm` buffer attach.

use opal_contract::ShmFormat;
use opal_contract::ShmFrame;

/// Byte depth of the supported 32-bit SHM formats.
pub const SHM_BYTES_PER_PIXEL: u32 = 4;

/// Validate a [`ShmFrame`] before it is copied into a `wl_shm` pool buffer.
///
/// Checks that the stride covers the width for a 32-bit format and that the
/// data buffer actually holds `stride * height` bytes.
pub fn shm_frame_ok(frame: &ShmFrame) -> Result<(), &'static str> {
    match frame.format {
        ShmFormat::Argb8888 | ShmFormat::Xrgb8888 => {}
    }
    if frame.width == 0 || frame.height == 0 {
        return Err("zero-sized shm frame");
    }
    let min_stride = match frame.width.checked_mul(SHM_BYTES_PER_PIXEL) {
        Some(v) => v,
        None => return Err("shm frame width overflow"),
    };
    if frame.stride < min_stride {
        return Err("shm stride smaller than width * 4");
    }
    let needed = match frame.stride.checked_mul(frame.height) {
        Some(v) => v,
        None => return Err("shm frame size overflow"),
    };
    if (frame.data.len() as u64) < u64::from(needed) {
        return Err("shm frame data shorter than stride * height");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(width: u32, height: u32, stride: u32, data_len: usize) -> ShmFrame {
        ShmFrame {
            data: vec![0; data_len],
            width,
            height,
            stride,
            format: ShmFormat::Argb8888,
        }
    }

    #[test]
    fn accepts_exact_layout() {
        assert!(shm_frame_ok(&frame(640, 480, 640 * 4, 640 * 4 * 480)).is_ok());
        // Extra trailing bytes (e.g. decoder padding) are fine.
        assert!(shm_frame_ok(&frame(640, 480, 640 * 4, 640 * 4 * 480 + 16)).is_ok());
    }

    #[test]
    fn accepts_stride_with_padding() {
        assert!(shm_frame_ok(&frame(100, 10, 416, 4160)).is_ok());
    }

    #[test]
    fn rejects_stride_too_small() {
        assert_eq!(
            shm_frame_ok(&frame(640, 480, 2560 - 4, 100000)),
            Err("shm stride smaller than width * 4")
        );
    }

    #[test]
    fn rejects_short_data() {
        assert_eq!(
            shm_frame_ok(&frame(640, 480, 2560, 2560 * 479)),
            Err("shm frame data shorter than stride * height")
        );
    }

    #[test]
    fn rejects_zero_dimensions() {
        assert_eq!(
            shm_frame_ok(&frame(0, 10, 4, 40)),
            Err("zero-sized shm frame")
        );
        assert_eq!(
            shm_frame_ok(&frame(10, 0, 40, 0)),
            Err("zero-sized shm frame")
        );
    }

    #[test]
    fn xrgb_format_accepted() {
        let mut f = frame(64, 64, 256, 256 * 64);
        f.format = ShmFormat::Xrgb8888;
        assert!(shm_frame_ok(&f).is_ok());
    }
}
