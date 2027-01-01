//! Pure dmabuf attachment planning: capability tracking and plane layout.
//!
//! The actual Wayland traffic (`zwp_linux_dmabuf_v1.create_params` etc.) is
//! driven from `shell.rs`; this module decides **whether** and **how** a
//! [`DmabufFrame`](opal_contract::DmabufFrame) may be attached, so the
//! negotiation rules are unit-testable without a compositor.

use opal_contract::DmabufFrame;

/// DRM format modifier: linear layout (`DRM_FORMAT_MOD_LINEAR`).
pub const DRM_FORMAT_MOD_LINEAR: u64 = 0;
/// DRM format modifier: driver-implicit layout (`DRM_FORMAT_MOD_INVALID`).
pub const DRM_FORMAT_MOD_INVALID: u64 = 0x00ff_ffff_ffff_ffff;

/// Build a DRM fourcc code from its four ASCII characters
/// (little-endian, e.g. `fourcc_code(b'A', b'R', b'2', b'4') == 0x34325241`).
pub const fn fourcc_code(a: u8, b: u8, c: u8, d: u8) -> u32 {
    (a as u32) | ((b as u32) << 8) | ((c as u32) << 16) | ((d as u32) << 24)
}

/// DRM fourcc codes relevant for OpalDesk decoded frames.
pub mod fourcc {
    use super::fourcc_code;

    /// `AR24` — ARGB8888.
    pub const AR24: u32 = fourcc_code(b'A', b'R', b'2', b'4');
    /// `XR24` — XRGB8888.
    pub const XR24: u32 = fourcc_code(b'X', b'R', b'2', b'4');
    /// `AB24` — ABGR8888.
    pub const AB24: u32 = fourcc_code(b'A', b'B', b'2', b'4');
    /// `XB24` — XBGR8888.
    pub const XB24: u32 = fourcc_code(b'X', b'B', b'2', b'4');
    /// `BG24` — BGRX8888.
    pub const BG24: u32 = fourcc_code(b'B', b'G', b'2', b'4');
    /// `RB24` — RGBX8888.
    pub const RB24: u32 = fourcc_code(b'R', b'B', b'2', b'4');
    /// `NV12` — two-plane YUV 4:2:0 (single memory, plane 1 offset reported
    /// by the daemon as `DmabufFrame::plane1_offset`).
    pub const NV12: u32 = fourcc_code(b'N', b'V', b'1', b'2');
    /// `NV21` — two-plane YUV 4:2:0 (VU order).
    pub const NV21: u32 = fourcc_code(b'N', b'V', b'2', b'1');
}

/// Number of planes for a fourcc. Unknown formats are treated as single
/// plane (matching the single-plane [`DmabufFrame`] contract).
pub fn plane_count(fourcc: u32) -> u32 {
    match fourcc {
        fourcc::NV12 | fourcc::NV21 => 2,
        _ => 1,
    }
}

/// Advertised dmabuf format/modifier pairs, accumulated from either
/// `zwp_linux_dmabuf_v1.modifier` events (version 2-3) or the v4+ feedback
/// format table.
#[derive(Debug, Clone, Default)]
pub struct DmabufCaps {
    /// Bound `zwp_linux_dmabuf_v1` interface version (`0` = unbound).
    pub version: u32,
    /// All advertised `(fourcc, modifier)` pairs.
    pub pairs: Vec<(u32, u64)>,
}

impl DmabufCaps {
    /// Create empty capabilities for the given dmabuf interface version.
    pub fn new(version: u32) -> Self {
        DmabufCaps {
            version,
            pairs: Vec::new(),
        }
    }

    /// Record one advertised pair.
    pub fn add_pair(&mut self, fourcc: u32, modifier: u64) {
        if !self.pairs.contains(&(fourcc, modifier)) {
            self.pairs.push((fourcc, modifier));
        }
    }

    /// Whether the compositor advertised `(fourcc, modifier)` support.
    ///
    /// A frame with `DRM_FORMAT_MOD_INVALID` may also be attached when the
    /// bare format was advertised (implicit driver modifier).
    pub fn supports(&self, fourcc: u32, modifier: u64) -> bool {
        if self.version == 0 || self.pairs.is_empty() {
            return false;
        }
        if self.pairs.contains(&(fourcc, modifier)) {
            return true;
        }
        modifier == DRM_FORMAT_MOD_INVALID && self.pairs.iter().any(|(f, _)| *f == fourcc)
    }
}

/// One dmabuf plane passed to `zwp_linux_buffer_params_v1.add`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Plane {
    /// Plane index (0-based).
    pub index: u32,
    /// Byte offset of the plane inside the dmabuf.
    pub offset: u32,
    /// Row stride of the plane in bytes.
    pub stride: u32,
}

/// The full attachment plan for one frame: fourcc, modifier and planes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaneLayout {
    /// DRM fourcc of the buffer.
    pub format: u32,
    /// DRM format modifier to negotiate.
    pub modifier: u64,
    /// Planes (in index order) to `add` on the buffer params object.
    pub planes: Vec<Plane>,
}

/// Plan the dmabuf attachment for a decoded frame.
///
/// Returns `None` when the compositor does not support the frame's
/// `(fourcc, modifier)` pair — the caller must drop the frame and fall back
/// to the SHM path.
///
/// Plane layout (contract v1.2: the daemon reports the offsets, nobody
/// derives them):
///
/// - Single-plane formats use the frame's `offset`/`stride` as-is.
/// - Two-plane formats (NV12/NV21) are single-memory buffers: plane 0 at
///   `offset`/`stride`, plane 1 at `plane1_offset`/`stride`. The offsets
///   come straight from the DRM prime descriptor, so aligned surfaces
///   (e.g. 1080 decoded rows in a 1088-row allocation) are handled by the
///   daemon's `plane1_offset` — never by multiplying `stride * height`.
/// - Anything else is attached as a single plane with the frame's
///   `offset`/`stride`.
pub fn attach_plan(caps: &DmabufCaps, frame: &DmabufFrame) -> Option<PlaneLayout> {
    if !caps.supports(frame.fourcc, frame.modifier) {
        return None;
    }
    let count = plane_count(frame.fourcc);
    let mut planes = Vec::with_capacity(count as usize);
    planes.push(Plane {
        index: 0,
        offset: frame.offset,
        stride: frame.stride,
    });
    if count >= 2 {
        planes.push(Plane {
            index: 1,
            offset: frame.plane1_offset,
            stride: frame.stride,
        });
    }
    Some(PlaneLayout {
        format: frame.fourcc,
        modifier: frame.modifier,
        planes,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(fourcc: u32, modifier: u64) -> DmabufFrame {
        // A real (never read) fd: the frame contract owns an fd, so tests
        // mint one from /dev/null and let it close on drop.
        let file = std::fs::File::open("/dev/null").expect("open /dev/null in test");
        DmabufFrame {
            fd: file.into(),
            width: 640,
            height: 480,
            stride: 640,
            offset: 0,
            plane1_offset: 0,
            fourcc,
            modifier,
        }
    }

    #[test]
    fn fourcc_codes_match_drm() {
        assert_eq!(fourcc::AR24, 0x3432_5241);
        assert_eq!(fourcc::XR24, 0x3432_5258);
        assert_eq!(fourcc::NV12, 0x3231_564e);
    }

    #[test]
    fn caps_support_rules() {
        let mut caps = DmabufCaps::new(3);
        assert!(
            !caps.supports(fourcc::AR24, DRM_FORMAT_MOD_LINEAR),
            "empty caps reject"
        );

        caps.add_pair(fourcc::AR24, DRM_FORMAT_MOD_LINEAR);
        caps.add_pair(fourcc::NV12, 0x0100_0000_0000_0002);
        assert!(caps.supports(fourcc::AR24, DRM_FORMAT_MOD_LINEAR));
        assert!(!caps.supports(fourcc::XR24, DRM_FORMAT_MOD_LINEAR));
        assert!(
            !caps.supports(fourcc::AR24, 0x0123),
            "unadvertised modifier"
        );

        // INVALID modifier attaches when the format is advertised at all.
        assert!(caps.supports(fourcc::AR24, DRM_FORMAT_MOD_INVALID));
        assert!(!caps.supports(fourcc::XR24, DRM_FORMAT_MOD_INVALID));
        // Duplicates are not recorded twice.
        caps.add_pair(fourcc::AR24, DRM_FORMAT_MOD_LINEAR);
        assert_eq!(caps.pairs.len(), 2);
    }

    #[test]
    fn caps_empty_version_rejects_everything() {
        let caps = DmabufCaps::new(0);
        assert!(!caps.supports(fourcc::AR24, DRM_FORMAT_MOD_LINEAR));
    }

    #[test]
    fn plan_single_plane_rgba() {
        let mut caps = DmabufCaps::new(3);
        caps.add_pair(fourcc::AR24, DRM_FORMAT_MOD_LINEAR);
        let f = frame(fourcc::AR24, DRM_FORMAT_MOD_LINEAR);
        let plan = attach_plan(&caps, &f).expect("linear AR24 supported");
        assert_eq!(plan.format, fourcc::AR24);
        assert_eq!(plan.modifier, DRM_FORMAT_MOD_LINEAR);
        assert_eq!(
            plan.planes,
            vec![Plane {
                index: 0,
                offset: 0,
                stride: 640
            }]
        );
    }

    #[test]
    fn plan_nv12_two_planes_single_memory() {
        let mut caps = DmabufCaps::new(3);
        caps.add_pair(fourcc::NV12, DRM_FORMAT_MOD_LINEAR);
        let mut f = frame(fourcc::NV12, DRM_FORMAT_MOD_LINEAR);
        f.stride = 768;
        f.offset = 64;
        f.plane1_offset = 64 + 768 * 480;
        let plan = attach_plan(&caps, &f).expect("linear NV12 supported");
        assert_eq!(plan.planes.len(), 2);
        assert_eq!(
            plan.planes[0],
            Plane {
                index: 0,
                offset: 64,
                stride: 768
            }
        );
        assert_eq!(
            plan.planes[1],
            Plane {
                index: 1,
                offset: 64 + 768 * 480,
                stride: 768
            }
        );
    }

    #[test]
    fn plan_nv12_aligned_surface_height() {
        // VAAPI aligns surface heights (e.g. 1080 decoded rows in a
        // 1088-row allocation). The chroma plane offset therefore differs
        // from `offset + stride * height`; contract v1.2 reports it as
        // `plane1_offset` and the plan must use it verbatim.
        let mut caps = DmabufCaps::new(4);
        caps.add_pair(fourcc::NV12, 0x0100_0000_0000_0002);
        let mut f = frame(fourcc::NV12, 0x0100_0000_0000_0002);
        f.width = 1920;
        f.height = 1080;
        f.stride = 1920;
        f.offset = 0;
        // 1088 aligned rows of luma, then the 544-row chroma plane.
        f.plane1_offset = 1920 * 1088;
        let derived = f.offset + f.stride * f.height; // what the old formula would compute
        assert_ne!(
            derived, f.plane1_offset,
            "test must exercise the aligned case"
        );
        let plan = attach_plan(&caps, &f).expect("NV12 pair supported");
        assert_eq!(plan.planes.len(), 2);
        assert_eq!(
            plan.planes[1],
            Plane {
                index: 1,
                offset: 1920 * 1088,
                stride: 1920
            },
            "plane1 must use plane1_offset, not stride * height"
        );
        assert_eq!(plan.planes[1].offset, 2_088_960);
        assert_ne!(plan.planes[1].offset, derived);
    }

    #[test]
    fn plan_nv21_uses_reported_plane1_offset() {
        let mut caps = DmabufCaps::new(3);
        caps.add_pair(fourcc::NV21, DRM_FORMAT_MOD_LINEAR);
        let mut f = frame(fourcc::NV21, DRM_FORMAT_MOD_LINEAR);
        f.plane1_offset = 0x1234_5678;
        let plan = attach_plan(&caps, &f).expect("linear NV21 supported");
        assert_eq!(plan.planes[1].offset, 0x1234_5678);
    }

    #[test]
    fn plan_rejects_unsupported_pair() {
        let mut caps = DmabufCaps::new(4);
        caps.add_pair(fourcc::AR24, DRM_FORMAT_MOD_LINEAR);
        let f = frame(fourcc::NV12, DRM_FORMAT_MOD_LINEAR);
        assert_eq!(attach_plan(&caps, &f), None);
    }

    #[test]
    fn plane_count_classification() {
        assert_eq!(plane_count(fourcc::XR24), 1);
        assert_eq!(plane_count(fourcc::NV12), 2);
        assert_eq!(plane_count(fourcc::NV21), 2);
        assert_eq!(
            plane_count(0x1234_5678),
            1,
            "unknown formats default to one plane"
        );
    }
}
