import AppKit
import CoreGraphics
import Foundation
import ImageIO
@preconcurrency import MediaPlayer
import os

// MARK: - Testable NowPlaying & Remote Command Backend Protocol

/// Abstraction over macOS `MPNowPlayingInfoCenter` and `MPRemoteCommandCenter`,
/// allowing `MediaRemoteBridge` to be unit-tested deterministically under `swift test`.
public protocol NowPlayingBackend: Sendable {
    func updateNowPlaying(state: MediaStatePayload, artworkData: Data?)
    func clearNowPlaying()
    func registerCommands(onAction: @escaping @Sendable (MediaActionPayload) -> Void)
    func unregisterCommands()
}

/// No-op backend for headless/test environments or when system media bridge is disabled.
public final class NoopNowPlayingBackend: NowPlayingBackend, Sendable {
    public init() {}
    public func updateNowPlaying(state: MediaStatePayload, artworkData: Data?) {}
    public func clearNowPlaying() {}
    public func registerCommands(onAction: @escaping @Sendable (MediaActionPayload) -> Void) {}
    public func unregisterCommands() {}
}

/// Production macOS backend bridging Android `MediaSession` state into `MPNowPlayingInfoCenter`
/// and forwarding hardware media keys / Control Center actions from `MPRemoteCommandCenter`.
public final class SystemMediaPlayerBackend: NowPlayingBackend, @unchecked Sendable {
    @MainActor
    private final class MainThreadState {
        var commandTokens: [(command: MPRemoteCommand, token: Any)] = []
        var cachedArtworkBase64: String = ""
        var cachedArtwork: MPMediaItemArtwork?

        nonisolated init() {}
    }

    private let mainState = MainThreadState()

    public init() {}

    public func updateNowPlaying(state: MediaStatePayload, artworkData: Data?) {
        // Pre-decode CGImage off main thread (CGImage is immutable and Sendable).
        let decodedCGImage: CGImage? = artworkData.flatMap(Self.decodeCGImage(from:))
        let artworkKey = state.artworkBase64

        Self.runOnMain { [mainState] in
            let infoCenter = MPNowPlayingInfoCenter.default()
            var info: [String: Any] = [:]

            if !state.title.isEmpty {
                info[MPMediaItemPropertyTitle] = state.title
            }
            if !state.artist.isEmpty {
                info[MPMediaItemPropertyArtist] = state.artist
            } else if !state.appLabel.isEmpty {
                info[MPMediaItemPropertyArtist] = state.appLabel
            }
            if !state.album.isEmpty {
                info[MPMediaItemPropertyAlbumTitle] = state.album
            }
            if state.durationMs > 0 {
                info[MPMediaItemPropertyPlaybackDuration] = Double(state.durationMs) / 1000.0
            }
            if state.positionMs >= 0 {
                info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = Double(state.positionMs) / 1000.0
            }
            info[MPNowPlayingInfoPropertyPlaybackRate] = state.playing ? 1.0 : 0.0
            info[MPNowPlayingInfoPropertyDefaultPlaybackRate] = 1.0

            if !artworkKey.isEmpty {
                if mainState.cachedArtworkBase64 != artworkKey {
                    mainState.cachedArtworkBase64 = artworkKey
                    if let cgImage = decodedCGImage {
                        let size = CGSize(width: cgImage.width, height: cgImage.height)
                        mainState.cachedArtwork = MPMediaItemArtwork(boundsSize: size) { _ in
                            NSImage(cgImage: cgImage, size: size)
                        }
                    } else {
                        mainState.cachedArtwork = nil
                    }
                }
                if let artwork = mainState.cachedArtwork {
                    info[MPMediaItemPropertyArtwork] = artwork
                }
            } else {
                mainState.cachedArtworkBase64 = ""
                mainState.cachedArtwork = nil
            }

            infoCenter.nowPlayingInfo = info
            infoCenter.playbackState = state.playing ? .playing : .paused
        }
    }

    public func clearNowPlaying() {
        Self.runOnMain { [mainState] in
            mainState.cachedArtworkBase64 = ""
            mainState.cachedArtwork = nil
            let infoCenter = MPNowPlayingInfoCenter.default()
            infoCenter.nowPlayingInfo = nil
            infoCenter.playbackState = .stopped
        }
    }

    public func registerCommands(onAction: @escaping @Sendable (MediaActionPayload) -> Void) {
        Self.runOnMain { [mainState] in
            Self.unregisterTokensLocked(mainState)
            let center = MPRemoteCommandCenter.shared()

            @MainActor
            func bind(_ command: MPRemoteCommand, payload: MediaActionPayload) {
                command.isEnabled = true
                let token = command.addTarget { _ in
                    onAction(payload)
                    return .success
                }
                mainState.commandTokens.append((command, token))
            }

            bind(center.playCommand, payload: .play())
            bind(center.pauseCommand, payload: .pause())
            bind(center.togglePlayPauseCommand, payload: .toggle())
            bind(center.nextTrackCommand, payload: .next())
            bind(center.previousTrackCommand, payload: .previous())
            bind(center.stopCommand, payload: .stop())

            let seekCommand = center.changePlaybackPositionCommand
            seekCommand.isEnabled = true
            let seekToken = seekCommand.addTarget { event in
                guard let posEvent = event as? MPChangePlaybackPositionCommandEvent else {
                    return .commandFailed
                }
                let ms = max(0, Int64((posEvent.positionTime * 1000.0).rounded()))
                onAction(.seek(positionMs: ms))
                return .success
            }
            mainState.commandTokens.append((seekCommand, seekToken))
        }
    }

    public func unregisterCommands() {
        Self.runOnMain { [mainState] in
            Self.unregisterTokensLocked(mainState)
        }
    }

    private static func runOnMain(_ work: @escaping @MainActor () -> Void) {
        if Thread.isMainThread {
            MainActor.assumeIsolated {
                work()
            }
        } else {
            DispatchQueue.main.async {
                MainActor.assumeIsolated {
                    work()
                }
            }
        }
    }

    @MainActor
    private static func unregisterTokensLocked(_ mainState: MainThreadState) {
        for entry in mainState.commandTokens {
            entry.command.removeTarget(entry.token)
            entry.command.isEnabled = false
        }
        mainState.commandTokens.removeAll()
    }

    private static func decodeCGImage(from data: Data) -> CGImage? {
        guard !data.isEmpty,
              let source = CGImageSourceCreateWithData(data as CFData, nil)
        else { return nil }
        return CGImageSourceCreateImageAtIndex(source, 0, nil)
    }
}

// MARK: - MediaRemoteBridge

/// Mirrors Android active media playback (`0x1A MEDIA_STATE`) into macOS Now Playing
/// and forwards remote control commands back to Android as `0x32 MEDIA_ACTION`.
public final class MediaRemoteBridge: Sendable {
    private struct MutableState {
        var isEnabled: Bool = true
        var isStarted: Bool = false
        var commandsRegistered: Bool = false
        var currentState: MediaStatePayload?
        var onMediaAction: (@Sendable (MediaActionPayload) -> Void)?
        var onStateChanged: (@Sendable (MediaStatePayload?) -> Void)?
    }

    private enum CommandTransition {
        case none
        case register
        case unregister
    }

    private let backend: any NowPlayingBackend
    private let state = OSAllocatedUnfairLock(initialState: MutableState())

    /// Uses `SystemMediaPlayerBackend` inside a real `.app` bundle and falls back safely to
    /// `NoopNowPlayingBackend` in non-bundle contexts unless an explicit `backend` is injected.
    public init(backend: (any NowPlayingBackend)? = nil) {
        if let backend {
            self.backend = backend
        } else if NotificationBridgeManager.isRunningInAppBundle() {
            self.backend = SystemMediaPlayerBackend()
        } else {
            self.backend = NoopNowPlayingBackend()
        }
    }

    deinit {
        stop()
    }

    public var isEnabled: Bool {
        get { state.withLock { $0.isEnabled } }
        set {
            let (transition, publishedState): (CommandTransition, MediaStatePayload?) = state.withLock { s in
                s.isEnabled = newValue
                let t = Self.computeCommandTransition(&s)
                let pub: MediaStatePayload? = (newValue && s.currentState?.active == true) ? s.currentState : nil
                return (t, pub)
            }
            applyCommandTransition(transition)
            if let publishedState {
                backend.updateNowPlaying(state: publishedState, artworkData: publishedState.artworkData)
            } else {
                backend.clearNowPlaying()
            }
        }
    }

    public var currentState: MediaStatePayload? {
        state.withLock { $0.currentState }
    }

    public func setOnStateChanged(_ handler: (@Sendable (MediaStatePayload?) -> Void)?) {
        state.withLock { $0.onStateChanged = handler }
    }

    /// Arms media action routing; `MPRemoteCommandCenter` targets are only registered while
    /// `isEnabled && currentState?.active == true` so macOS hardware media keys are never hijacked when idle or disabled.
    public func start(onMediaAction: @escaping @Sendable (MediaActionPayload) -> Void) {
        let transition: CommandTransition = state.withLock { s in
            s.onMediaAction = onMediaAction
            s.isStarted = true
            return Self.computeCommandTransition(&s)
        }
        applyCommandTransition(transition)
    }

    /// Unregisters all remote command handlers and clears macOS Now Playing metadata.
    public func stop() {
        let (transition, onChanged): (CommandTransition, (@Sendable (MediaStatePayload?) -> Void)?) = state.withLock { s in
            s.isStarted = false
            s.onMediaAction = nil
            s.currentState = nil
            let t = Self.computeCommandTransition(&s)
            return (t, s.onStateChanged)
        }
        applyCommandTransition(transition)
        backend.clearNowPlaying()
        onChanged?(nil)
    }

    /// Applies an inbound `0x1A MEDIA_STATE` update from Android.
    public func applyRemoteMediaState(_ payload: MediaStatePayload) {
        let (enabled, publishedState, transition, onChanged): (
            Bool,
            MediaStatePayload?,
            CommandTransition,
            (@Sendable (MediaStatePayload?) -> Void)?
        ) = state.withLock { s in
            let next: MediaStatePayload? = payload.active ? payload : nil
            s.currentState = next
            let t = Self.computeCommandTransition(&s)
            return (s.isEnabled, next, t, s.onStateChanged)
        }

        applyCommandTransition(transition)
        if enabled, let publishedState {
            backend.updateNowPlaying(state: publishedState, artworkData: publishedState.artworkData)
        } else {
            backend.clearNowPlaying()
        }
        onChanged?(publishedState)
    }

    /// Triggers a playback control action (from Mac UI buttons or unit tests).
    public func sendAction(_ action: MediaActionPayload) {
        dispatchCommandAction(action)
    }

    private static func computeCommandTransition(_ s: inout MutableState) -> CommandTransition {
        let shouldBeRegistered = s.isStarted && s.isEnabled && (s.currentState?.active == true)
        if shouldBeRegistered && !s.commandsRegistered {
            s.commandsRegistered = true
            return .register
        }
        if !shouldBeRegistered && s.commandsRegistered {
            s.commandsRegistered = false
            return .unregister
        }
        return .none
    }

    private func applyCommandTransition(_ transition: CommandTransition) {
        switch transition {
        case .none:
            break
        case .register:
            backend.registerCommands { [weak self] action in
                self?.dispatchCommandAction(action)
            }
        case .unregister:
            backend.unregisterCommands()
        }
    }

    private func dispatchCommandAction(_ action: MediaActionPayload) {
        let handler: (@Sendable (MediaActionPayload) -> Void)? = state.withLock { s in
            guard s.isEnabled else { return nil }
            return s.onMediaAction
        }
        handler?(action)
    }
}
