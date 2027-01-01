//! SessionManager tests: desktop single slot, replacement, close semantics
//! and the merged global event stream with session attribution.

mod common;

use std::time::Duration;

use common::*;
use opal_contract::SessionEvent;
use opalcast_session::{SessionManager, SessionState};

fn manager_deps() -> opalcast_session::SessionDeps {
    let (presenter, _presented) = presenter_recorder();
    mock_deps(presenter)
}

#[tokio::test]
async fn desktop_is_a_single_replacing_slot() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let manager: SessionManager<common::MockTransport> =
        SessionManager::with_tuning(fast_tuning(&clock));

    let first = manager
        .create_desktop(desktop_params(), connector.clone(), manager_deps())
        .expect("first desktop");
    let second = manager
        .create_desktop(desktop_params(), connector.clone(), manager_deps())
        .expect("second desktop replaces the first");

    assert_ne!(first.id, second.id);
    assert_eq!(manager.desktop_session().unwrap().id, second.id);
    // The replaced session is told to disconnect and terminates promptly.
    assert!(
        first.wait_closed(Duration::from_secs(3)),
        "replaced desktop session terminated"
    );
    assert_eq!(first.state(), SessionState::Closed);

    manager.close_all();
    assert!(
        second.wait_closed(Duration::from_secs(3)),
        "close_all disconnects the current desktop"
    );
}

#[tokio::test]
async fn close_by_id_and_unknown_id() {
    let clock = MockClock::new();
    let connector = MockConnector::always_err();
    let manager: SessionManager<common::MockTransport> =
        SessionManager::with_tuning(fast_tuning(&clock));
    let handle = manager
        .create_desktop(desktop_params(), connector.clone(), manager_deps())
        .expect("desktop spawns");
    assert!(manager.get(handle.id).is_some());
    assert!(manager.close(handle.id));
    assert!(manager.get(handle.id).is_none());
    assert!(!manager.close(handle.id));
    assert!(!manager.close(987654));
    assert!(handle.wait_closed(Duration::from_secs(3)));
}

#[tokio::test]
async fn global_event_stream_attributes_sessions() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let manager: SessionManager<common::MockTransport> =
        SessionManager::with_tuning(fast_tuning(&clock));

    let mut global = manager.take_global_events().expect("global stream once");
    assert!(
        manager.take_global_events().is_none(),
        "global stream is single-consumer"
    );

    let desktop = manager
        .create_desktop(desktop_params(), connector.clone(), manager_deps())
        .expect("desktop");

    let link0 = connector.wait_link(0, LINK_WAIT).await.expect("first link");
    link0.push_auth_ok("L0");
    assert!(
        wait_until(|| !desktop.auth_token().is_empty(), WAIT).await,
        "session authenticated"
    );

    let envelope = wait_event(
        &mut global,
        |envelope| matches!(envelope.event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("Connected envelope");
    let SessionEvent::Connected(auth) = &envelope.event else {
        unreachable!()
    };
    assert_eq!(envelope.session_id, desktop.id);
    assert_eq!(
        envelope.app_package, None,
        "desktop sessions carry no app package"
    );
    assert_eq!(auth.auth_token, "L0");

    manager.close_all();
    assert!(
        desktop.wait_closed(Duration::from_secs(3)),
        "session terminated"
    );
}

/// Two managers in one process do not share session ids.
#[tokio::test]
async fn session_ids_are_process_unique() {
    let clock = MockClock::new();
    let connector = MockConnector::hanging();
    let manager_a: SessionManager<common::MockTransport> =
        SessionManager::with_tuning(fast_tuning(&clock));
    let manager_b: SessionManager<common::MockTransport> =
        SessionManager::with_tuning(fast_tuning(&clock));
    let a = manager_a
        .create_desktop(desktop_params(), connector.clone(), manager_deps())
        .expect("a spawns");
    let b = manager_b
        .create_desktop(desktop_params(), connector.clone(), manager_deps())
        .expect("b spawns");
    assert_ne!(a.id, b.id);
    manager_a.close_all();
    manager_b.close_all();
}
