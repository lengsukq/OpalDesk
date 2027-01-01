//! Frame-routing tests: RESIZE → IDR linkage, video routing through the
//! newest-frame slot into the presenter, decoder reconfiguration and the
//! audio pipeline lifecycle (config → degrade → re-arm).

mod common;

use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use common::*;
use opal_contract::{frame_type, ControlCommand, SessionEvent};
use opalcast_protocol::binary_payloads::decode_resize_config;

#[tokio::test]
async fn resize_config_triggers_idr_request() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let (handle, _events, link) = start_active_session(
        desktop_params(),
        fast_tuning(&clock),
        connector,
        mock_deps(presenter),
    )
    .await;

    // The contract mandates fps in fpsX100 units (60 fps → 6000).
    handle
        .command(ControlCommand::ResizeConfig {
            width: 800,
            height: 600,
            dpi: 240,
            fps: 6000,
            bitrate_kbps: 8000,
            display_mode: 0,
            rotation: 0,
        })
        .expect("session alive");

    let resize = link
        .wait_for_sent(|frame| frame.ty == frame_type::RESIZE_CONFIG, WAIT)
        .await
        .expect("RESIZE_CONFIG sent");
    let decoded = decode_resize_config(&resize.payload).expect("resize decodes");
    let ControlCommand::ResizeConfig {
        fps, width, height, ..
    } = decoded
    else {
        panic!("expected ResizeConfig, got {decoded:?}");
    };
    assert_eq!(
        (width, height, fps),
        (800, 600, 6000),
        "fps passes through as fpsX100"
    );

    // RESIZE 后自动 RequestIdr,且顺序在 RESIZE_CONFIG 之后。(Connected 后
    // 也会发一个 IDR——Wave 5 修复——所以必须找 RESIZE 之后的那个。)
    link.wait_for_sent(|frame| frame.ty == frame_type::REQUEST_IDR, WAIT)
        .await
        .expect("REQUEST_IDR sent");
    let sent = link.sent_snapshot();
    let resize_pos = sent
        .iter()
        .position(|frame| frame.ty == frame_type::RESIZE_CONFIG)
        .expect("resize already awaited above");
    let idr_after_resize = sent[resize_pos + 1..]
        .iter()
        .position(|frame| frame.ty == frame_type::REQUEST_IDR);
    assert!(idr_after_resize.is_some(), "IDR must follow RESIZE_CONFIG");

    handle.command(ControlCommand::Disconnect).expect("alive");
}

#[tokio::test]
async fn video_routes_through_slot_to_presenter() {
    let clock = MockClock::new();
    let registry: Arc<Mutex<Vec<Arc<MockDecoderCounters>>>> = Arc::new(Mutex::new(Vec::new()));
    let mut tuning = fast_tuning(&clock);
    tuning.forward_raw_video = true;
    let connector = MockConnector::always_ok(41234);
    let (presenter, presented) = presenter_recorder();
    let mut deps = mock_deps(presenter);
    deps.decoder_factory = Some(mock_decoder_factory(registry.clone()));

    let (handle, mut events, link) =
        start_active_session(desktop_params(), tuning, connector, deps).await;

    // ---- VIDEO_CONFIG → decoder configure + event
    link.push_video_config(clock.now_us(), 64, 48);
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::VideoConfigChanged(_)),
        WAIT,
    )
    .await
    .expect("VideoConfigChanged");
    let SessionEvent::VideoConfigChanged(config) = event else {
        unreachable!()
    };
    assert_eq!(
        (config.width, config.height, config.fps_x100),
        (64, 48, 6000)
    );
    assert!(
        wait_until(
            || registry
                .lock()
                .unwrap()
                .first()
                .map(|c| c.configure.load(Ordering::SeqCst))
                == Some(1),
            WAIT
        )
        .await,
        "decoder configured once"
    );

    // ---- VIDEO_FRAME ×3, spaced so the decode thread keeps up: every frame
    // survives the bounded slot and reaches the presenter + raw forward. The
    // first frame carries the keyframe flag: the awaiting-key gate (web
    // parity) starts latched after the auth reset, so deltas before the
    // first key are dropped by design.
    link.push_frame_flags(
        frame_type::VIDEO_FRAME,
        opal_contract::flag::VIDEO_KEYFRAME,
        clock.now_us(),
        vec![0x67, 0x42, 0xFF],
    );
    tokio::time::sleep(Duration::from_millis(30)).await;
    for i in 0..2u8 {
        link.push_frame(frame_type::VIDEO_FRAME, clock.now_us(), vec![0x67, 0x42, i]);
        tokio::time::sleep(Duration::from_millis(30)).await;
    }
    assert!(
        wait_until(|| presented.lock().unwrap().len() == 3, WAIT).await,
        "presenter called for every spaced frame"
    );
    assert!(
        wait_until(
            || registry
                .lock()
                .unwrap()
                .first()
                .map(|c| c.decode.load(Ordering::SeqCst))
                == Some(3),
            WAIT
        )
        .await,
        "decoder invoked 3 times"
    );
    for _ in 0..3 {
        let event = wait_event(
            &mut events,
            |event| matches!(event, SessionEvent::VideoFrame(_)),
            WAIT,
        )
        .await
        .expect("raw VideoFrame forward");
        assert!(matches!(event, SessionEvent::VideoFrame(_)));
    }

    // ---- burst: the newest-wins slot drops stale frames by design but the
    // pipeline must keep presenting and never stall.
    let before = presented.lock().unwrap().len();
    for i in 0..8u8 {
        link.push_frame(frame_type::VIDEO_FRAME, clock.now_us(), vec![0x67, 0x43, i]);
    }
    assert!(
        wait_until(|| presented.lock().unwrap().len() > before, WAIT).await,
        "burst still delivers the newest frame"
    );
    let decode_count = registry
        .lock()
        .unwrap()
        .first()
        .map(|c| c.decode.load(Ordering::SeqCst));
    assert!(
        decode_count.unwrap_or(0) >= 4,
        "at least one burst frame decoded"
    );

    // ---- decode failure → flush + one MORE RequestIdr (the pipeline also
    // requests one right after a successful configure, so compare counts)
    let counters = registry.lock().unwrap()[0].clone();
    let idr_before = link.sent_of_type(frame_type::REQUEST_IDR).len();
    counters.fail.store(true, Ordering::SeqCst);
    link.push_frame(frame_type::VIDEO_FRAME, clock.now_us(), vec![0x68, 0x01]);
    assert!(
        wait_until(
            || link.sent_of_type(frame_type::REQUEST_IDR).len() > idr_before,
            WAIT
        )
        .await,
        "RequestIdr after decode failure"
    );
    assert!(
        counters.flush.load(Ordering::SeqCst) >= 1,
        "decoder flushed after failure"
    );
    counters.fail.store(false, Ordering::SeqCst);

    // ---- second VIDEO_CONFIG → reconfigure with the new generation
    link.push_video_config(clock.now_us(), 96, 54);
    assert!(
        wait_until(|| counters.configure.load(Ordering::SeqCst) >= 2, WAIT).await,
        "decoder reconfigured for the new config generation"
    );

    handle.command(ControlCommand::Disconnect).expect("alive");
}

/// Wave 5 real-device fix: the daemon re-sends the same VIDEO_CONFIG
/// periodically. A duplicate must NOT reset the decoder (a reset drops the
/// H.264 reference chain and blacks out every following P frame until the
/// next IDR — the reported black-screen root cause).
#[tokio::test]
async fn duplicate_video_config_skips_decoder_reset() {
    let clock = MockClock::new();
    let registry: Arc<Mutex<Vec<Arc<MockDecoderCounters>>>> = Arc::new(Mutex::new(Vec::new()));
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let mut deps = mock_deps(presenter);
    deps.decoder_factory = Some(mock_decoder_factory(registry.clone()));

    let (handle, mut events, link) =
        start_active_session(desktop_params(), fast_tuning(&clock), connector, deps).await;

    // First config: decoder configures exactly once.
    link.push_video_config(clock.now_us(), 64, 48);
    assert!(
        wait_until(
            || registry
                .lock()
                .unwrap()
                .first()
                .map(|c| c.configure.load(Ordering::SeqCst))
                == Some(1),
            WAIT
        )
        .await,
        "decoder configured once"
    );
    let configure_after_first = registry.lock().unwrap()[0].configure.load(Ordering::SeqCst);
    let flush_after_first = registry.lock().unwrap()[0].flush.load(Ordering::SeqCst);

    // The same config arrives again (daemon periodic resend): no reset, no
    // reconfigure, no extra flush, and no duplicate VideoConfigChanged.
    link.push_video_config(clock.now_us(), 64, 48);
    tokio::time::sleep(Duration::from_millis(150)).await;
    let configure_after_duplicate = registry.lock().unwrap()[0].configure.load(Ordering::SeqCst);
    let flush_after_duplicate = registry.lock().unwrap()[0].flush.load(Ordering::SeqCst);
    assert_eq!(
        configure_after_duplicate, configure_after_first,
        "duplicate config must not reconfigure the decoder"
    );
    assert_eq!(
        flush_after_duplicate, flush_after_first,
        "duplicate config must not flush the decoder (reference chain survives)"
    );

    let mut config_events = 0usize;
    while let Ok(Some(event)) = tokio::time::timeout(Duration::from_millis(30), events.recv()).await
    {
        if matches!(event, SessionEvent::VideoConfigChanged(_)) {
            config_events += 1;
        }
    }
    assert_eq!(
        config_events, 1,
        "only the first config is forwarded to the front-end"
    );

    // A genuinely different config still reconfigures.
    link.push_video_config(clock.now_us(), 96, 54);
    assert!(
        wait_until(
            || registry
                .lock()
                .unwrap()
                .first()
                .map(|c| c.configure.load(Ordering::SeqCst))
                == Some(2),
            WAIT
        )
        .await,
        "real config change still reconfigures"
    );

    handle.command(ControlCommand::Disconnect).expect("alive");
}

#[tokio::test]
async fn audio_pipeline_configures_degrades_and_rearms() {
    let clock = MockClock::new();
    let sinks: Arc<Mutex<Vec<Arc<MockSinkState>>>> = Arc::new(Mutex::new(Vec::new()));
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let mut deps = mock_deps(presenter);
    deps.audio_sink_factory = Some(mock_sink_factory(sinks.clone()));

    let (handle, mut events, link) =
        start_active_session(desktop_params(), fast_tuning(&clock), connector, deps).await;

    // ---- AUDIO_CONFIG (AAC-LC 48 kHz stereo ASC)
    let config = opal_contract::AudioStreamConfig {
        codec: opal_contract::AudioCodec::AacLc,
        sample_rate: 48000,
        channels: 2,
        audio_specific_config: vec![0x11, 0x90],
    };
    link.push_frame(
        frame_type::AUDIO_CONFIG,
        clock.now_us(),
        opalcast_protocol::binary_payloads::encode_audio_config(&config),
    );
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::AudioConfigChanged(_)),
        WAIT,
    )
    .await
    .expect("AudioConfigChanged");
    let SessionEvent::AudioConfigChanged(cfg) = event else {
        unreachable!()
    };
    assert_eq!((cfg.sample_rate, cfg.channels), (48000, 2));

    assert!(
        wait_until(|| sinks.lock().unwrap().len() == 1, WAIT).await,
        "one sink built"
    );
    let sink = sinks.lock().unwrap()[0].clone();
    assert_eq!(sink.configure_calls.load(Ordering::SeqCst), 1);

    // ---- 35 malformed AAC frames → 30 consecutive decode errors → degrade
    // (symphonia is error-tolerant for most garbage, but all-zero blocks are
    // rejected by opal-audio with a Backend error)
    for _ in 0..35 {
        link.push_frame(frame_type::AUDIO_FRAME, clock.now_us(), vec![0x00; 64]);
        // Space the pushes: the bounded queue (16) must not eat the burst
        // before the audio thread accumulates 30 consecutive errors.
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(
        wait_until(|| sink.flush_calls.load(Ordering::SeqCst) >= 1, WAIT).await,
        "sink flushed on degrade"
    );
    assert_eq!(
        sink.write_calls.load(Ordering::SeqCst),
        0,
        "malformed frames never reach the sink"
    );
    assert_eq!(sink.configure_calls.load(Ordering::SeqCst), 1);

    // ---- next AUDIO_CONFIG re-arms the pipeline with a fresh sink
    link.push_frame(
        frame_type::AUDIO_CONFIG,
        clock.now_us(),
        opalcast_protocol::binary_payloads::encode_audio_config(&config),
    );
    assert!(
        wait_until(|| sinks.lock().unwrap().len() == 2, WAIT).await,
        "second config builds a fresh pipeline"
    );
    let second = sinks.lock().unwrap()[1].clone();
    assert_eq!(second.configure_calls.load(Ordering::SeqCst), 1);

    handle.command(ControlCommand::Disconnect).expect("alive");
}
