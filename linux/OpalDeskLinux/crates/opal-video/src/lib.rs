//! Video decoding for the OpalDesk Linux client.
//!
//! Owner: Agent V (Wave 1) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.2.
//!
//! Responsibilities: AnnexB parsing and parameter-set extraction ([`annexb`]);
//! FFmpeg decoding with a VAAPI hardware backend (priority) and a
//! software/SHM fallback chosen at construction; `AV_FRAME_DATA_DRM_PRIME` →
//! dmabuf fd export into [`DmabufFrame`](opal_contract::DmabufFrame);
//! `sws_scale` → [`ShmFrame`](opal_contract::ShmFrame); single-slot
//! newest-frame semantics; the [`VideoDecoder`](opal_contract::VideoDecoder)
//! implementation with backend reporting.
//!
//! # Backend selection
//!
//! [`OpalVideoDecoder::new`] probes VAAPI once (`/dev/dri` present **and**
//! `av_hwdevice_ctx_create(AV_HWDEVICE_TYPE_VAAPI)` succeeding) and silently
//! falls back to the software backend otherwise;
//! [`OpalVideoDecoder::new_software`] always uses the deterministic software
//! path. `backend_name()` reports the effective backend (`"vaapi"` or
//! `"sw"`).
//!
//! # Low-latency behaviour (ported from `VideoDisplayRenderer.swift`)
//!
//! - the decoder never chases presentation timestamps (PTS are passed
//!   through as microseconds, frames are consumed as soon as they are
//!   complete);
//! - `AV_CODEC_FLAG_LOW_DELAY` + `has_b_frames = 0` + a single decode thread;
//! - frames are dropped until the first independently decodable picture
//!   (H.264 IDR / HEVC IDR or CRA) so a mid-GOP join produces no artifacts;
//! - a decode error flushes the codec context and re-arms the keyframe gate;
//!   the session layer reacts by requesting a fresh IDR from the device;
//! - all frames drained from one `decode()` call collapse into a single
//!   newest-frame slot (older frames are dropped immediately).

#![deny(missing_docs)]
#![allow(clippy::undocumented_unsafe_blocks)]

pub mod annexb;

use ffmpeg_sys_next as ffi;
use opal_contract::{
    DecodeError, DecodedFrame, DmabufFrame, ShmFormat, ShmFrame, VideoCodec, VideoDecoder,
    VideoStreamConfig,
};
use std::ffi::{c_char, c_int};
use std::os::fd::{BorrowedFd, RawFd};
use std::path::Path;
use std::ptr;

/// `DRM_FORMAT_MOD_INVALID` from `drm_fourcc.h`
/// (`fourcc_mod_code(NONE, DRM_FORMAT_RESERVED)`).
const DRM_FORMAT_MOD_INVALID: u64 = 0x00ff_ffff_ffff_ffff;
/// `DRM_FORMAT_MOD_LINEAR` from `drm_fourcc.h` (modifier value `0`).
const DRM_FORMAT_MOD_LINEAR: u64 = 0;
/// POSIX `EAGAIN` (Linux), i.e. `AVERROR(EAGAIN)` — the
/// `ffmpeg_sys_next::AVERROR` const fn exists, but `libc::EAGAIN` itself is
/// not reachable without adding the libc dependency (outside the allowed set).
const AVERROR_EAGAIN: c_int = -11;

/// Stable numeric FFmpeg constants (values are part of FFmpeg's public ABI and
/// identical in every supported major). Referencing the generated bindings for
/// these is avoided on purpose: `#define` flag groups can land in anonymous
/// `bindgen` enums whose names differ between FFmpeg 6.1 and 8 headers.
const AV_CODEC_FLAG_LOW_DELAY: c_int = 1 << 19;
const AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX: c_int = 1;
const AV_PKT_FLAG_KEY: c_int = 1;
const AV_LOG_ERROR: c_int = 16;
const AV_ERROR_MAX_STRING_SIZE: usize = 64;
/// `SWS_BILINEAR`; on FFmpeg 8 headers the bindgen output puts SWS_* flags
/// into a `SwsFlags` enum that does not exist on FFmpeg 6.1, so the value is
/// defined locally instead.
const SWS_BILINEAR: c_int = 2;
/// `AV_HWFRAME_MAP_READ` (see `hwcontext.h`; values stable across majors).
const AV_HWFRAME_MAP_READ: c_int = 1;
/// `AV_HWFRAME_MAP_DIRECT` (see `hwcontext.h`; values stable across majors).
const AV_HWFRAME_MAP_DIRECT: c_int = 8;
/// Bounded ring of decoded VAAPI frames kept referenced while their exported
/// dmabuf fd may still be read by the compositor (same intent as the macOS
/// renderer's `maxPendingDecodeFrames = 4` backlog window).
const MAX_IN_FLIGHT_DMABUF_FRAMES: usize = 4;

/// `DRM_FOURCC_NV12` (`fourcc_code('N', 'V', '1', '2')`).
const DRM_FOURCC_NV12: u32 = 0x3231_564E;
/// `DRM_FOURCC_R8` (`fourcc_code('R', '8', ' ', ' ')`) — 8-bit Y-plane layer
/// format used by some VAAPI drivers (Intel iHD) in DRM prime descriptors.
const DRM_FOURCC_R8: u32 = 0x2020_3852;
/// `DRM_FOURCC_GR88` (`fourcc_code('G', 'R', '8', '8')`) — interleaved UV-plane
/// layer format paired with `DRM_FOURCC_R8` in those descriptors.
const DRM_FOURCC_GR88: u32 = 0x3838_5247;

/// Converts the raw pixel-format value stored in `AVFrame.format` (typed
/// `c_int` in the generated bindings) into the `AVPixelFormat` enum type
/// expected by `sws_getContext`.
#[inline]
fn pixel_format_from_raw(raw: c_int) -> ffi::AVPixelFormat {
    const _: () =
        assert!(std::mem::size_of::<ffi::AVPixelFormat>() == std::mem::size_of::<c_int>());
    unsafe { std::mem::transmute::<c_int, ffi::AVPixelFormat>(raw) }
}

/// Decode backend actually in use by an [`OpalVideoDecoder`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Backend {
    /// FFmpeg VAAPI hardware decoding, frames exported as dmabuf fds.
    Vaapi,
    /// FFmpeg software decoding, frames converted to ARGB8888 SHM buffers.
    Software,
}

impl Backend {
    /// Stable [`VideoDecoder::backend_name`] string.
    fn name(self) -> &'static str {
        match self {
            Backend::Vaapi => "vaapi",
            Backend::Software => "sw",
        }
    }

    /// The contract error variant matching this backend.
    fn error(self, message: String) -> DecodeError {
        match self {
            Backend::Vaapi => DecodeError::Hw(message),
            Backend::Software => DecodeError::Sw(message),
        }
    }
}

/// Cache key for the lazily created `SwsContext` (recreated on any change).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct SwsSpec {
    format: c_int,
    width: u32,
    height: u32,
}

/// FFmpeg-backed [`VideoDecoder`] with VAAPI-first backend selection.
///
/// Construction probes the hardware backend once; [`VideoDecoder::configure`]
/// (re)opens the codec context for the negotiated stream. The decoder owns
/// all FFmpeg objects and is safe to move between threads (`Send`).
pub struct OpalVideoDecoder {
    backend: Backend,
    hw_device_ctx: *mut ffi::AVBufferRef,
    codec_ctx: *mut ffi::AVCodecContext,
    packet: *mut ffi::AVPacket,
    frame: *mut ffi::AVFrame,
    sws_ctx: *mut ffi::SwsContext,
    sws_spec: Option<SwsSpec>,
    codec: Option<VideoCodec>,
    awaiting_keyframe: bool,
    /// Referenced VAAPI frames whose exported dmabuf fds may still be in use.
    in_flight: Vec<*mut ffi::AVFrame>,
}

// All FFmpeg objects are owned exclusively by this struct and never shared;
// moving it to another thread is sound (FFmpeg decode state is per-context).
unsafe impl Send for OpalVideoDecoder {}

impl Default for OpalVideoDecoder {
    fn default() -> Self {
        Self::new()
    }
}

impl OpalVideoDecoder {
    /// Creates a decoder, preferring the VAAPI hardware backend.
    ///
    /// Probing order: `/dev/dri` must exist **and**
    /// `av_hwdevice_ctx_create(AV_HWDEVICE_TYPE_VAAPI)` must succeed; any
    /// failure silently falls back to the software backend (reported via
    /// `backend_name()`).
    pub fn new() -> Self {
        let mut decoder = Self {
            backend: Backend::Software,
            hw_device_ctx: ptr::null_mut(),
            codec_ctx: ptr::null_mut(),
            packet: ptr::null_mut(),
            frame: ptr::null_mut(),
            sws_ctx: ptr::null_mut(),
            sws_spec: None,
            codec: None,
            awaiting_keyframe: true,
            in_flight: Vec::new(),
        };
        decoder.packet = unsafe { ffi::av_packet_alloc() };
        decoder.frame = unsafe { ffi::av_frame_alloc() };
        if decoder.packet.is_null() || decoder.frame.is_null() {
            eprintln!("OPALDESK_LINUX_VIDEO_BACKEND sw (FFmpeg object allocation failed)");
            return decoder;
        }

        quiet_ffmpeg_logging();
        if Self::vaapi_device_available() {
            let mut device: *mut ffi::AVBufferRef = ptr::null_mut();
            let ret = unsafe {
                ffi::av_hwdevice_ctx_create(
                    &mut device,
                    ffi::AVHWDeviceType::AV_HWDEVICE_TYPE_VAAPI,
                    ptr::null(),
                    ptr::null_mut(),
                    0,
                )
            };
            if ret == 0 && !device.is_null() {
                decoder.hw_device_ctx = device;
                decoder.backend = Backend::Vaapi;
            } else {
                eprintln!(
                    "OPALDESK_LINUX_VIDEO_VAAPI_FALLBACK reason=av_hwdevice_ctx_create({})",
                    err_str(ret)
                );
            }
        } else {
            eprintln!("OPALDESK_LINUX_VIDEO_VAAPI_FALLBACK reason=no_drm_device (/dev/dri absent)");
        }
        eprintln!("OPALDESK_LINUX_VIDEO_BACKEND {}", decoder.backend.name());
        decoder
    }

    /// Creates a decoder that always uses the software backend (deterministic
    /// output, no GPU dependency — used by tests and headless environments).
    pub fn new_software() -> Self {
        let mut decoder = Self {
            backend: Backend::Software,
            hw_device_ctx: ptr::null_mut(),
            codec_ctx: ptr::null_mut(),
            packet: ptr::null_mut(),
            frame: ptr::null_mut(),
            sws_ctx: ptr::null_mut(),
            sws_spec: None,
            codec: None,
            awaiting_keyframe: true,
            in_flight: Vec::new(),
        };
        decoder.packet = unsafe { ffi::av_packet_alloc() };
        decoder.frame = unsafe { ffi::av_frame_alloc() };
        eprintln!("OPALDESK_LINUX_VIDEO_BACKEND {}", decoder.backend.name());
        decoder
    }

    /// Whether the hardware backend was selected at construction.
    pub fn is_hardware(&self) -> bool {
        self.backend == Backend::Vaapi
    }

    /// Fast gate for VAAPI probing: a DRM device node must exist.
    fn vaapi_device_available() -> bool {
        cfg!(target_os = "linux") && Path::new("/dev/dri").exists()
    }

    // ===== codec context lifecycle =====

    /// Frees the codec context and the scaler.
    ///
    /// `avcodec_free_context` also frees `extradata` (allocated with
    /// `av_mallocz`) and unrefs the context's `hw_device_ctx` reference.
    fn free_codec_context(&mut self) {
        self.release_in_flight_frames();
        unsafe {
            if !self.codec_ctx.is_null() {
                let mut ctx = self.codec_ctx;
                self.codec_ctx = ptr::null_mut();
                ffi::avcodec_free_context(&mut ctx);
            }
            if !self.sws_ctx.is_null() {
                ffi::sws_freeContext(self.sws_ctx);
                self.sws_ctx = ptr::null_mut();
            }
        }
        self.sws_spec = None;
        self.codec = None;
    }

    /// Opens a fresh codec context for `cfg`.
    fn open_codec(&mut self, cfg: &VideoStreamConfig) -> Result<(), DecodeError> {
        let codec_id = match cfg.codec {
            VideoCodec::H264 => ffi::AVCodecID::AV_CODEC_ID_H264,
            VideoCodec::Hevc => ffi::AVCodecID::AV_CODEC_ID_HEVC,
        };
        let decoder = unsafe { ffi::avcodec_find_decoder(codec_id) };
        if decoder.is_null() {
            return Err(DecodeError::Config(format!(
                "no FFmpeg decoder for {:?}",
                cfg.codec
            )));
        }

        let ctx = unsafe { ffi::avcodec_alloc_context3(decoder) };
        if ctx.is_null() {
            return Err(self.backend.error("avcodec_alloc_context3 failed".into()));
        }
        self.codec_ctx = ctx;

        unsafe {
            // Low-latency session profile: no reordering, no frame threads,
            // timestamps in microseconds (we never chase PTS).
            (*ctx).thread_count = 1;
            (*ctx).flags |= AV_CODEC_FLAG_LOW_DELAY;
            (*ctx).has_b_frames = 0;
            (*ctx).pkt_timebase = ffi::AVRational {
                num: 1,
                den: 1_000_000,
            };
            // Error concealment OFF (local zero constant — no bindgen flag
            // symbol dependency). FFmpeg's default concealment synthesizes
            // gray/black frames whenever references are missing (e.g. after
            // a flush or packet loss), and presenting those fake frames is
            // exactly the "black screen" failure mode. With concealment off
            // a broken picture makes the decoder error out instead, and
            // `decode()` reports no frame — the shell keeps showing the last
            // good frame (freeze instead of black) until the session layer's
            // IDR request restores a clean reference chain.
            (*ctx).error_concealment = 0;

            if !cfg.csd_annexb.is_empty() {
                let size = cfg.csd_annexb.len();
                let extradata = ffi::av_mallocz(size) as *mut u8;
                if extradata.is_null() {
                    return Err(self.backend.error("av_mallocz(extradata) failed".into()));
                }
                std::ptr::copy_nonoverlapping(cfg.csd_annexb.as_ptr(), extradata, size);
                // Ownership moves to the context: avcodec_free_context frees it.
                (*ctx).extradata = extradata;
                (*ctx).extradata_size = size as c_int;
            }

            if self.backend == Backend::Vaapi {
                if !self.has_vaapi_hw_config(decoder) {
                    return Err(DecodeError::Hw(format!(
                        "FFmpeg build has no VAAPI hwaccel for {:?}",
                        cfg.codec
                    )));
                }
                let reference = ffi::av_buffer_ref(self.hw_device_ctx);
                if reference.is_null() {
                    return Err(DecodeError::Hw("av_buffer_ref(hw_device) failed".into()));
                }
                (*ctx).hw_device_ctx = reference;
                (*ctx).get_format = Some(get_format_vaapi);
            }

            let ret = ffi::avcodec_open2(ctx, decoder, ptr::null_mut());
            if ret < 0 {
                return Err(self
                    .backend
                    .error(format!("avcodec_open2: {}", err_str(ret))));
            }
        }
        self.codec = Some(cfg.codec);
        Ok(())
    }

    /// Whether the codec exposes a VAAPI hwaccel usable via `hw_device_ctx`.
    fn has_vaapi_hw_config(&self, decoder: *const ffi::AVCodec) -> bool {
        unsafe {
            for id in 0..32 {
                let config = ffi::avcodec_get_hw_config(decoder, id);
                if config.is_null() {
                    break;
                }
                if (*config).methods & AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX != 0
                    && (*config).device_type == ffi::AVHWDeviceType::AV_HWDEVICE_TYPE_VAAPI
                {
                    return true;
                }
            }
        }
        false
    }

    // ===== per-frame pipeline =====

    /// Sends one AnnexB access unit to the decoder.
    fn send_packet(&mut self, annexb: &[u8], pts_us: u64, is_keyframe: bool) -> c_int {
        let packet = self.packet;
        let ctx = self.codec_ctx;
        unsafe {
            ffi::av_packet_unref(packet);
            // Borrowed packet: avcodec_send_packet references/copies the data,
            // and we reset the borrowed pointers right after the call.
            (*packet).data = annexb.as_ptr() as *mut u8;
            (*packet).size = annexb.len() as c_int;
            (*packet).pts = pts_us as i64;
            (*packet).dts = pts_us as i64;
            if is_keyframe {
                (*packet).flags |= AV_PKT_FLAG_KEY;
            }
            let ret = ffi::avcodec_send_packet(ctx, packet);
            ffi::av_packet_unref(packet);
            ret
        }
    }

    /// Drains all complete frames, collapsing them into the single newest
    /// slot (`newest`); older frames are dropped on the spot.
    fn drain_frames(
        &mut self,
        mut newest: Option<DecodedFrame>,
    ) -> Result<Option<DecodedFrame>, DecodeError> {
        unsafe {
            loop {
                let ret = ffi::avcodec_receive_frame(self.codec_ctx, self.frame);
                if ret == AVERROR_EAGAIN || ret == ffi::AVERROR_EOF {
                    break;
                }
                if ret < 0 {
                    // Corrupt picture (missing references / damaged NALs):
                    // no frame for this unit, keep the last good one. Never
                    // output a concealment frame, never fail the whole call.
                    self.decode_failure(ret);
                    break;
                }
                if (*self.frame).width > 0 && (*self.frame).height > 0 {
                    // Single-slot semantics: the previous value is dropped here.
                    newest = Some(self.take_frame()?);
                }
                ffi::av_frame_unref(self.frame);
            }
        }
        Ok(newest)
    }

    /// Handles one decoder error for the current access unit: flushes the
    /// broken state and re-arms the keyframe gate, then lets the caller
    /// return `Ok(None)` for the unit (no concealment frame ever leaves the
    /// decoder; the presented picture freezes on the last good frame until
    /// the session layer's IDR request arrives).
    fn decode_failure(&mut self, code: c_int) {
        unsafe {
            if !self.codec_ctx.is_null() {
                ffi::avcodec_flush_buffers(self.codec_ctx);
            }
        }
        self.awaiting_keyframe = true;
        eprintln!(
            "OPALDESK_LINUX_VIDEO_DECODE_FLUSH backend={} reason={} — frame skipped, \
             awaiting IDR",
            self.backend.name(),
            err_str(code)
        );
    }

    /// Converts the decoded frame in `self.frame` to a contract frame
    /// (VAAPI → dmabuf, anything else → ARGB8888 SHM).
    fn take_frame(&mut self) -> Result<DecodedFrame, DecodeError> {
        let frame = self.frame;
        let width = unsafe { (*frame).width } as u32;
        let height = unsafe { (*frame).height } as u32;
        if unsafe { (*frame).format } == ffi::AVPixelFormat::AV_PIX_FMT_VAAPI as c_int {
            self.export_dmabuf(width, height)
        } else {
            self.convert_to_shm(width, height)
        }
    }

    /// Exports a VAAPI surface as a dmabuf fd by mapping the decoded frame
    /// to `AV_PIX_FMT_DRM_PRIME` (single fd, NV12 layer with a contiguous Y
    /// plane followed by the UV plane — layout confirmed for the Wayland
    /// shell integration).
    ///
    /// The historical `AV_FRAME_DATA_DRM_PRIME` side-data export was
    /// deprecated in FFmpeg 7.1 and removed in FFmpeg 8; `av_hwframe_map`
    /// onto a `DRM_PRIME` frame (descriptor pointer in `data[0]`) is the
    /// portable path across FFmpeg 6.1..8.
    fn export_dmabuf(&mut self, width: u32, height: u32) -> Result<DecodedFrame, DecodeError> {
        let mapped = unsafe { ffi::av_frame_alloc() };
        if mapped.is_null() {
            return Err(DecodeError::Hw("av_frame_alloc(mapped) failed".into()));
        }
        let ret = unsafe {
            (*mapped).format = ffi::AVPixelFormat::AV_PIX_FMT_DRM_PRIME as c_int;
            ffi::av_hwframe_map(
                mapped,
                self.frame,
                AV_HWFRAME_MAP_READ | AV_HWFRAME_MAP_DIRECT,
            )
        };
        if ret < 0 {
            let mut frame = mapped;
            unsafe { ffi::av_frame_free(&mut frame) };
            return Err(DecodeError::Hw(format!(
                "av_hwframe_map(DRM_PRIME): {}",
                err_str(ret)
            )));
        }
        let result = unsafe {
            let descriptor = &*((*mapped).data[0] as *const ffi::AVDRMFrameDescriptor);
            if descriptor.nb_objects < 1 || descriptor.nb_layers < 1 {
                Err(DecodeError::Hw("malformed DRM_PRIME descriptor".into()))
            } else {
                let object = &descriptor.objects[0];
                let layer0 = &descriptor.layers[0];
                // Normalize the descriptor to the contract's single-fd NV12
                // view. Two shapes exist in the wild:
                //   1. one NV12 layer with two planes (classic drivers);
                //   2. Intel iHD: two layers R8 (Y) + GR88 (UV) over the same
                //      BO — reassembled into an NV12 fourcc below.
                // The UV offset is always read from the descriptor (contract
                // v1.2 `plane1_offset`), never derived from height — VAAPI
                // drivers align the surface height (e.g. 120 -> 128: the UV
                // plane starts at 32768, not 30720, on 160x120 streams).
                let layer1 = &descriptor.layers[1];
                let (fourcc, stride, offset, plane1_offset) = if descriptor.nb_layers >= 2
                    && layer0.format == DRM_FOURCC_R8
                    && layer1.format == DRM_FOURCC_GR88
                {
                    (
                        DRM_FOURCC_NV12,
                        layer0.planes[0].pitch as u32,
                        layer0.planes[0].offset as u32,
                        layer1.planes[0].offset as u32,
                    )
                } else {
                    (
                        layer0.format,
                        layer0.planes[0].pitch as u32,
                        layer0.planes[0].offset as u32,
                        if layer0.nb_planes > 1 {
                            layer0.planes[1].offset as u32
                        } else {
                            0
                        },
                    )
                };
                BorrowedFd::borrow_raw(object.fd as RawFd)
                    .try_clone_to_owned()
                    .map_err(|e| DecodeError::Hw(format!("dup(dmabuf fd) failed: {e}")))
                    .map(|fd| {
                        let modifier = if object.format_modifier == DRM_FORMAT_MOD_INVALID {
                            DRM_FORMAT_MOD_LINEAR
                        } else {
                            object.format_modifier
                        };
                        DecodedFrame::Dmabuf(DmabufFrame {
                            fd,
                            width,
                            height,
                            stride,
                            offset,
                            plane1_offset,
                            fourcc,
                            modifier,
                        })
                    })
            }
        };
        let mut frame = mapped;
        unsafe { ffi::av_frame_free(&mut frame) };
        // Keep the decoded surface referenced so the VA pool cannot recycle
        // (and thereby mutate) the buffer behind the exported fd while the
        // compositor is still reading it.
        if result.is_ok() && self.backend == Backend::Vaapi {
            self.retain_surface_frame();
        }
        result
    }

    /// Retains one reference to the decoded VAAPI frame in a bounded ring so
    /// the underlying VA surface is not recycled while the exported dmabuf is
    /// in flight; the oldest entry is released first.
    fn retain_surface_frame(&mut self) {
        let retained = unsafe { ffi::av_frame_alloc() };
        if retained.is_null() {
            return;
        }
        let ret = unsafe { ffi::av_frame_ref(retained, self.frame) };
        if ret != 0 {
            let mut frame = retained;
            unsafe { ffi::av_frame_free(&mut frame) };
            return;
        }
        self.in_flight.push(retained);
        while self.in_flight.len() > MAX_IN_FLIGHT_DMABUF_FRAMES {
            let oldest = self.in_flight.remove(0);
            let mut frame = oldest;
            unsafe { ffi::av_frame_free(&mut frame) };
        }
    }

    /// Releases all retained in-flight surface references.
    fn release_in_flight_frames(&mut self) {
        for frame in self.in_flight.drain(..) {
            let mut retained = frame;
            unsafe { ffi::av_frame_free(&mut retained) };
        }
    }

    /// Converts a software frame to ARGB8888 via `sws_scale`
    /// (byte order B,G,R,A == `wl_shm` `FORMAT_ARGB8888` on little-endian).
    fn convert_to_shm(&mut self, width: u32, height: u32) -> Result<DecodedFrame, DecodeError> {
        let spec = SwsSpec {
            format: unsafe { (*self.frame).format },
            width,
            height,
        };
        if self.sws_spec != Some(spec) || self.sws_ctx.is_null() {
            unsafe {
                if !self.sws_ctx.is_null() {
                    ffi::sws_freeContext(self.sws_ctx);
                }
                self.sws_ctx = ffi::sws_getContext(
                    spec.width as c_int,
                    spec.height as c_int,
                    pixel_format_from_raw(spec.format),
                    spec.width as c_int,
                    spec.height as c_int,
                    ffi::AVPixelFormat::AV_PIX_FMT_BGRA,
                    SWS_BILINEAR,
                    ptr::null_mut(),
                    ptr::null_mut(),
                    ptr::null(),
                );
            }
            self.sws_spec = if self.sws_ctx.is_null() {
                None
            } else {
                Some(spec)
            };
            if self.sws_ctx.is_null() {
                return Err(DecodeError::Sw("sws_getContext failed".into()));
            }
        }

        let stride = (width as usize)
            .checked_mul(4)
            .ok_or_else(|| DecodeError::Sw("stride overflow".into()))?;
        let mut data = vec![
            0u8;
            stride
                .checked_mul(height as usize)
                .ok_or_else(|| DecodeError::Sw("buffer overflow".into()))?
        ];
        let frame = self.frame;
        unsafe {
            let src_pointers: [*const u8; 4] = [
                (*frame).data[0],
                (*frame).data[1],
                (*frame).data[2],
                (*frame).data[3],
            ];
            let src_strides: [c_int; 4] = [
                (*frame).linesize[0],
                (*frame).linesize[1],
                (*frame).linesize[2],
                (*frame).linesize[3],
            ];
            let mut dst_pointers: [*mut u8; 4] = [
                data.as_mut_ptr(),
                ptr::null_mut(),
                ptr::null_mut(),
                ptr::null_mut(),
            ];
            let dst_strides: [c_int; 4] = [stride as c_int, 0, 0, 0];
            let ret = ffi::sws_scale(
                self.sws_ctx,
                src_pointers.as_ptr(),
                src_strides.as_ptr(),
                0,
                (*frame).height,
                dst_pointers.as_mut_ptr(),
                dst_strides.as_ptr(),
            );
            if ret < 0 {
                return Err(DecodeError::Sw(format!("sws_scale: {}", err_str(ret))));
            }
        }
        Ok(DecodedFrame::Shm(ShmFrame {
            data,
            width,
            height,
            stride: stride as u32,
            format: ShmFormat::Argb8888,
        }))
    }
}

impl VideoDecoder for OpalVideoDecoder {
    fn configure(&mut self, cfg: &VideoStreamConfig) -> Result<(), DecodeError> {
        if cfg.width == 0 || cfg.height == 0 {
            return Err(DecodeError::Config("width/height must be non-zero".into()));
        }
        self.free_codec_context();
        self.awaiting_keyframe = true;
        self.open_codec(cfg)
    }

    fn decode(&mut self, annexb: &[u8], pts_us: u64) -> Result<Option<DecodedFrame>, DecodeError> {
        if self.codec_ctx.is_null() {
            return Err(DecodeError::Config(
                "decode called before configure()".into(),
            ));
        }
        let codec = self
            .codec
            .expect("codec metadata must exist while codec_ctx is open");
        let ranges = annexb::split_nal_ranges(annexb, codec);
        if ranges.is_empty() {
            return Ok(None);
        }
        let is_keyframe = annexb::contains_keyframe(&ranges, codec);
        // Mid-GOP join: drop non-key frames until the stream resyncs on an
        // independently decodable picture (VideoDisplayRenderer behaviour).
        if self.awaiting_keyframe && !is_keyframe {
            return Ok(None);
        }

        let ret = self.send_packet(annexb, pts_us, is_keyframe);
        if ret < 0 {
            // EAGAIN cannot occur because every call drains to EAGAIN first.
            // Corrupt access unit (missing references / damaged NALs):
            // skip it — the last good frame stays on screen instead of a
            // concealment/black frame.
            self.decode_failure(ret);
            return Ok(None);
        }
        // The keyframe was accepted by the decoder; normal operation resumes.
        if is_keyframe {
            self.awaiting_keyframe = false;
        }
        self.drain_frames(None)
    }

    fn flush(&mut self) {
        unsafe {
            if !self.codec_ctx.is_null() {
                ffi::avcodec_flush_buffers(self.codec_ctx);
            }
        }
        self.release_in_flight_frames();
        self.awaiting_keyframe = true;
    }

    fn backend_name(&self) -> &'static str {
        self.backend.name()
    }
}

impl Drop for OpalVideoDecoder {
    fn drop(&mut self) {
        self.free_codec_context();
        unsafe {
            if !self.frame.is_null() {
                ffi::av_frame_free(&mut self.frame);
            }
            if !self.packet.is_null() {
                ffi::av_packet_free(&mut self.packet);
            }
            if !self.hw_device_ctx.is_null() {
                ffi::av_buffer_unref(&mut self.hw_device_ctx);
            }
        }
    }
}

// ===== FFmpeg helpers =====

/// `get_format` callback that pins `AV_PIX_FMT_VAAPI` whenever the codec
/// offers it, falling back to the first (software) format otherwise.
unsafe extern "C" fn get_format_vaapi(
    _ctx: *mut ffi::AVCodecContext,
    formats: *const ffi::AVPixelFormat,
) -> ffi::AVPixelFormat {
    let mut index = 0isize;
    loop {
        let format = *formats.offset(index);
        if format == ffi::AVPixelFormat::AV_PIX_FMT_NONE {
            break;
        }
        if format == ffi::AVPixelFormat::AV_PIX_FMT_VAAPI {
            return format;
        }
        index += 1;
    }
    *formats
}

/// Silence FFmpeg's per-frame bitstream chatter on stderr (once per process;
/// the log level is process-wide state in libavutil).
fn quiet_ffmpeg_logging() {
    use std::sync::Once;
    static ONCE: Once = Once::new();
    ONCE.call_once(|| unsafe {
        ffi::av_log_set_level(AV_LOG_ERROR);
    });
}

/// Human readable FFmpeg error string (`av_strerror`).
fn err_str(code: c_int) -> String {
    let mut buffer = [0u8; AV_ERROR_MAX_STRING_SIZE];
    let ok = unsafe { ffi::av_strerror(code, buffer.as_mut_ptr() as *mut c_char, buffer.len()) };
    if ok == 0 {
        let end = buffer
            .iter()
            .position(|&byte| byte == 0)
            .unwrap_or(buffer.len());
        String::from_utf8_lossy(&buffer[..end]).into_owned()
    } else {
        format!("ffmpeg error {code}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use opal_contract::VideoStreamConfig;

    fn base_config(codec: VideoCodec) -> VideoStreamConfig {
        VideoStreamConfig {
            codec,
            width: 160,
            height: 120,
            dpi: 160,
            rotation: 0,
            fps_x100: 1000,
            display_mode: 0,
            csd_annexb: Vec::new(),
        }
    }

    #[test]
    fn backend_names_are_reported() {
        let sw = OpalVideoDecoder::new_software();
        assert_eq!(sw.backend_name(), "sw");
        assert!(!sw.is_hardware());

        let probed = OpalVideoDecoder::new();
        let expected = if probed.is_hardware() { "vaapi" } else { "sw" };
        assert_eq!(probed.backend_name(), expected);
    }

    #[test]
    fn configure_rejects_zero_dimensions() {
        let mut decoder = OpalVideoDecoder::new_software();
        let mut cfg = base_config(VideoCodec::H264);
        cfg.width = 0;
        assert!(matches!(
            decoder.configure(&cfg),
            Err(DecodeError::Config(_))
        ));
        cfg.width = 160;
        cfg.height = 0;
        assert!(matches!(
            decoder.configure(&cfg),
            Err(DecodeError::Config(_))
        ));
    }

    #[test]
    fn decode_before_configure_is_a_config_error() {
        let mut decoder = OpalVideoDecoder::new_software();
        assert!(matches!(
            decoder.decode(&[], 0),
            Err(DecodeError::Config(_))
        ));
        assert!(matches!(
            decoder.decode(&[0, 0, 0, 1, 0x65, 0x88], 0),
            Err(DecodeError::Config(_))
        ));
    }

    #[test]
    fn flush_is_safe_before_configure() {
        let mut decoder = OpalVideoDecoder::new_software();
        decoder.flush();
        assert_eq!(decoder.backend_name(), "sw");
    }

    #[test]
    fn empty_annexb_yields_no_frame_after_configure() {
        // Configure a minimal (but valid) config without CSD: the decoder
        // must accept the configuration even though no frames will decode.
        let mut decoder = OpalVideoDecoder::new_software();
        let cfg = base_config(VideoCodec::H264);
        decoder.configure(&cfg).expect("configure h264");
        assert!(matches!(decoder.decode(&[], 0), Ok(None)));
        // Parameter-set-only payload without any VCL NAL drains nothing.
        let sps = [0u8, 0, 0, 1, 0x67, 0x42, 0xC0, 0x1E];
        assert!(matches!(decoder.decode(&sps, 0), Ok(None)));
    }
}
