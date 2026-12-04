import Foundation
import Network
import os

public enum OpalCastSessionState: Sendable, Equatable {
    case idle
    case connecting
    case connected
    case reconnecting(attempt: Int)
    case failed(String)
    case disconnected
}

public enum OpalCastSessionEvent: Sendable {
    case stateChanged(OpalCastSessionState)
    case verifiedPeerFingerprint(String)
    case frame(OpalCastFrame)
    case rttUpdated(Double)
    case error(OpalCastSessionError)
}

/// Manages an asynchronous OpalCast v1.1 transport connection over `Network.framework`.
/// Handles wired plaintext localhost and wireless TLS 1.2/1.3 with strict TOFU SHA-256 pinning,
/// streaming frame reassembly, ping/pong RTT telemetry, bounded send backpressure, and auto-reconnect.
public final class OpalCastSession: @unchecked Sendable {
    private static let heartbeatIntervalNs: UInt64 = 2_000_000_000 // 2 seconds timeout check cadence
    private static let activePingIntervalNs: UInt64 = 5_000_000_000 // 5 seconds RTT probe while streaming
    private static let idlePingThresholdNs: UInt64 = 4_000_000_000 // probe promptly after 4s silence
    private static let heartbeatTimeoutNs: UInt64 = 8_000_000_000 // 8 seconds
    private static let preAuthTimeoutNs: UInt64 = 75_000_000_000 // 75 seconds while awaiting phone consent
    private static let stalePingCutoffNs: UInt64 = 15_000_000_000 // 15 seconds
    private static let receiveChunkSize: Int = 256 * 1024 // 256 KiB
    private static let maxDroppableInFlightBytes: Int = 4 * 1024 * 1024 // 4 MiB
    private static let pacedInFlightLimitBytes: Int = 2 * 1024 * 1024 // 2 MiB
    private static let maxHardInFlightBytes: Int = 16 * 1024 * 1024 // 16 MiB OOM guard
    private static let maxReconnectAttempts: Int = 5
    private static let maxReconnectDelaySeconds: Double = 8.0

    private struct CapacityWaiter {
        let limit: Int
        let continuation: CheckedContinuation<Void, Never>
    }

    private struct MutableState {
        var endpoint: OpalCastEndpoint?
        var connection: NWConnection?
        var connectionGeneration: UInt64 = 0
        var sessionState: OpalCastSessionState = .idle
        var eventHandler: (@Sendable (OpalCastSessionEvent) -> Void)?
        var inFlightBytes: Int = 0
        var nextWaiterId: UInt64 = 1
        var capacityWaiters: [UInt64: CapacityWaiter] = [:]
        var nextPingId: UInt64 = 1
        var pendingPings: [UInt64: UInt64] = [:]
        var lastPingSentNs: UInt64 = 0
        var lastInboundActivityNs: UInt64 = 0
        var hasReceivedAuthResult: Bool = false
        var verifiedFingerprint: String?
        var tlsVerificationError: OpalCastSessionError?
        var reconnectAttempt: Int = 0
        var isExplicitDisconnect: Bool = false
        var heartbeatTask: Task<Void, Never>?
        var reconnectTask: Task<Void, Never>?
        var udpReceiver: OpalCastUdpMediaReceiver?
    }

    private let trustStore: TrustStore?
    private let networkQueue = DispatchQueue(label: "io.github.lengsukq.opaldesk.mac.session", qos: .userInteractive)
    private let state = OSAllocatedUnfairLock(initialState: MutableState())

    // Strictly confined to serial `networkQueue` (never accessed under `state` unfair lock).
    private var decoder = OpalCastStreamDecoder(skipUnknownFrameTypes: true)
    private var activeDecoderGeneration: UInt64 = 0

    public init(trustStore: TrustStore? = nil) {
        self.trustStore = trustStore
    }

    deinit {
        disconnect()
    }

    public var currentState: OpalCastSessionState {
        state.withLock { $0.sessionState }
    }

    public var verifiedPeerFingerprint: String? {
        state.withLock { $0.verifiedFingerprint }
    }

    public var inFlightByteCount: Int {
        state.withLock { $0.inFlightBytes }
    }

    public func connect(
        to endpoint: OpalCastEndpoint,
        onEvent: @escaping @Sendable (OpalCastSessionEvent) -> Void
    ) {
        disconnectInternal(emitDisconnected: false)

        state.withLock {
            $0.endpoint = endpoint
            $0.eventHandler = onEvent
            $0.isExplicitDisconnect = false
            $0.reconnectAttempt = 0
            $0.tlsVerificationError = nil
            $0.verifiedFingerprint = nil
        }

        startConnection(endpoint: endpoint)
    }

    public func disconnect() {
        disconnectInternal(emitDisconnected: true)
    }

    /// Sends an OpalCast frame. Set `allowDropOnCongestion: true` for high-frequency pointer moves
    /// so backpressure never stalls interactive latency. Non-droppable frames are guarded by a hard
    /// 16 MiB in-flight memory cap.
    public func send(_ frame: OpalCastFrame, allowDropOnCongestion: Bool = false) {
        let encoded: Data
        do {
            encoded = try frame.encode()
        } catch {
            OpalDeskLog.session.error("Failed to encode frame type=\(frame.type.rawValue): \(error.localizedDescription, privacy: .public)")
            emit(.error(.protocolError(error.localizedDescription)))
            return
        }

        enum EnqueueDecision {
            case send(NWConnection)
            case droppedLowPriority
            case bufferOverflow(currentBytes: Int)
            case notConnected
        }

        let decision: EnqueueDecision = state.withLock { s in
            guard s.sessionState == .connected, let conn = s.connection else {
                return .notConnected
            }
            let projected = s.inFlightBytes + encoded.count
            if allowDropOnCongestion && projected > Self.maxDroppableInFlightBytes {
                return .droppedLowPriority
            }
            if !allowDropOnCongestion && projected > Self.maxHardInFlightBytes {
                return .bufferOverflow(currentBytes: s.inFlightBytes)
            }
            s.inFlightBytes = projected
            return .send(conn)
        }

        switch decision {
        case .notConnected, .droppedLowPriority:
            return
        case .bufferOverflow(let currentBytes):
            OpalDeskLog.session.error("Send buffer overflow: inFlight=\(currentBytes) incoming=\(encoded.count) limit=\(Self.maxHardInFlightBytes)")
            emit(.error(.sendBufferOverflow))
            return
        case .send(let connection):
            dispatchSend(encoded, over: connection)
        }
    }

    /// Sends a bulk frame (e.g. file transfer chunk) after awaiting in-flight buffer capacity,
    /// preventing unbounded memory growth on slow networks.
    public func sendPaced(_ frame: OpalCastFrame) async {
        await waitForSendCapacity(limit: Self.pacedInFlightLimitBytes)
        guard !Task.isCancelled else { return }
        send(frame, allowDropOnCongestion: false)
    }

    /// Suspends until `inFlightBytes < limit`, the session leaves `.connected`, or the task is cancelled.
    public func waitForSendCapacity(limit: Int = 2 * 1024 * 1024) async {
        let clampedLimit = max(limit, 1)
        let waiterId: UInt64 = state.withLock { s in
            let id = s.nextWaiterId
            s.nextWaiterId &+= 1
            return id
        }

        await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                let shouldResumeImmediately: Bool = state.withLock { s in
                    if Task.isCancelled || s.sessionState != .connected || s.inFlightBytes < clampedLimit {
                        return true
                    }
                    s.capacityWaiters[waiterId] = CapacityWaiter(limit: clampedLimit, continuation: continuation)
                    return false
                }
                if shouldResumeImmediately {
                    continuation.resume()
                }
            }
        } onCancel: { [weak self] in
            guard let self else { return }
            let waiter = self.state.withLock { $0.capacityWaiters.removeValue(forKey: waiterId) }
            waiter?.continuation.resume()
        }
    }

    // MARK: - Internal Connection Lifecycle

    private func dispatchSend(_ encoded: Data, over connection: NWConnection) {
        let byteCount = encoded.count
        connection.send(content: encoded, completion: .contentProcessed { [weak self] error in
            guard let self else { return }
            let (isCurrent, readyWaiters): (Bool, [CheckedContinuation<Void, Never>]) = self.state.withLock { s in
                guard s.connection === connection else { return (false, []) }
                s.inFlightBytes = max(0, s.inFlightBytes - byteCount)
                let ready = Self.popSatisfiedWaiters(from: &s)
                return (!s.isExplicitDisconnect, ready)
            }
            for continuation in readyWaiters {
                continuation.resume()
            }
            if isCurrent, let error {
                self.handleConnectionFailure(error: error)
            }
        })
    }

    private func startConnection(
        endpoint: OpalCastEndpoint,
        expectedReconnectGeneration: UInt64? = nil
    ) {
        if case let .tlsPinned(expected) = endpoint.security {
            let normalized = FingerprintUtil.normalize(expected)
            guard normalized.count >= FingerprintUtil.minimumPrefixHexLength else {
                OpalDeskLog.session.error("Rejected TLS connect without valid fingerprint pin")
                transition(to: .failed(OpalCastSessionError.missingExpectedFingerprint.localizedDescription))
                emit(.error(.missingExpectedFingerprint))
                return
            }
        }

        let params = OpalCastTLSConfiguration.makeParameters(
            for: endpoint,
            trustStore: trustStore,
            verifyQueue: networkQueue,
            onVerified: { [weak self] actualHex in
                guard let self else { return }
                self.state.withLock { $0.verifiedFingerprint = actualHex }
                self.emit(.verifiedPeerFingerprint(actualHex))
            },
            onVerificationError: { [weak self] tlsError in
                self?.state.withLock { $0.tlsVerificationError = tlsError }
            }
        )
        let connection = NWConnection(to: endpoint.nwEndpoint, using: params)

        let installResult: (generation: UInt64, staleWaiters: [CheckedContinuation<Void, Never>])? = state.withLock { s in
            if let expectedGen = expectedReconnectGeneration {
                guard !s.isExplicitDisconnect, s.connectionGeneration == expectedGen else {
                    return nil
                }
            } else if s.isExplicitDisconnect {
                return nil
            }
            s.connectionGeneration &+= 1
            s.connection = connection
            s.inFlightBytes = 0
            s.pendingPings.removeAll()
            s.tlsVerificationError = nil
            return (s.connectionGeneration, Self.popAllWaiters(from: &s))
        }
        guard let installResult else {
            connection.cancel()
            return
        }
        let generation = installResult.generation
        for continuation in installResult.staleWaiters {
            continuation.resume()
        }

        transition(to: .connecting)

        connection.stateUpdateHandler = { [weak self] newState in
            guard let self else { return }
            self.handleConnectionState(newState, connection: connection, generation: generation)
        }

        connection.start(queue: networkQueue)
    }

    private func handleConnectionState(
        _ newState: NWConnection.State,
        connection: NWConnection,
        generation: UInt64
    ) {
        let isCurrent: Bool = state.withLock { $0.connection === connection && $0.connectionGeneration == generation }
        guard isCurrent else { return }

        switch newState {
        case .ready:
            decoder.reset()
            activeDecoderGeneration = generation
            state.withLock {
                $0.reconnectAttempt = 0
                $0.hasReceivedAuthResult = false
                $0.lastInboundActivityNs = DispatchTime.now().uptimeNanoseconds
            }
            transition(to: .connected)
            startHeartbeat()
            receiveNextChunk(from: connection, generation: generation)

        case .failed(let error):
            handleConnectionFailure(error: error)

        case .waiting(let error):
            // Surface TLS certificate verification failures immediately without retrying.
            if let tlsError = state.withLock({ $0.tlsVerificationError }) {
                abortWithFatalError(tlsError)
            } else if case .posix(.ECONNREFUSED) = error {
                handleConnectionFailure(error: error)
            }

        case .cancelled:
            let wasExplicit = state.withLock { $0.isExplicitDisconnect }
            if wasExplicit {
                transition(to: .disconnected)
            }

        default:
            break
        }
    }

    private func receiveNextChunk(from connection: NWConnection, generation: UInt64) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: Self.receiveChunkSize) { [weak self] content, _, isComplete, error in
            guard let self else { return }

            let isStillCurrent: Bool = self.state.withLock {
                $0.connection === connection && $0.connectionGeneration == generation && !$0.isExplicitDisconnect
            }
            guard isStillCurrent else { return }

            if let data = content, !data.isEmpty {
                self.processIncomingData(data, generation: generation)
            }

            if let error {
                self.handleConnectionFailure(error: error)
                return
            }

            if isComplete {
                self.handleRemoteEOF()
                return
            }

            let shouldContinue: Bool = self.state.withLock {
                $0.connection === connection && $0.connectionGeneration == generation && !$0.isExplicitDisconnect
            }
            if shouldContinue {
                self.receiveNextChunk(from: connection, generation: generation)
            }
        }
    }

    private func processIncomingData(_ data: Data, generation: UInt64) {
        let nowNs = DispatchTime.now().uptimeNanoseconds
        state.withLock { $0.lastInboundActivityNs = nowNs }

        // Runs exclusively on serial `networkQueue` — zero lock held during stream decoding/allocation.
        if activeDecoderGeneration != generation {
            decoder.reset()
            activeDecoderGeneration = generation
        }
        decoder.append(data)

        let result: Result<[OpalCastFrame], Error> = Result {
            try decoder.decodeAvailableFrames()
        }

        switch result {
        case .success(let frames):
            for frame in frames {
                if frame.type == .authResult {
                    state.withLock {
                        $0.hasReceivedAuthResult = true
                        $0.lastInboundActivityNs = DispatchTime.now().uptimeNanoseconds
                    }
                    configureUdpMediaIfNegotiated(from: frame.payload, generation: generation)
                }
                if frame.type == .pong {
                    handlePongFrame(frame)
                }
                emit(.frame(frame))
            }

        case .failure(let error):
            OpalDeskLog.session.error("Protocol decode error: \(error.localizedDescription, privacy: .public)")
            abortWithFatalError(.protocolError(error.localizedDescription))
        }
    }

    private func configureUdpMediaIfNegotiated(from authPayload: Data, generation: UInt64) {
        guard let auth = try? AuthResultPayload.decode(from: authPayload),
              auth.ok,
              let rawPort = auth.udpMediaPort,
              rawPort > 0, rawPort <= Int(UInt16.max),
              let sessionId = auth.udpSessionId,
              let keyB64 = auth.udpKeyBase64,
              let keyData = Data(base64Encoded: keyB64),
              keyData.count == OpalUdpProtocol.aes128KeySize
        else {
            return
        }
        let resolvedHost: String? = state.withLock { s in
            guard s.connectionGeneration == generation,
                  !s.isExplicitDisconnect,
                  let endpoint = s.endpoint,
                  endpoint.security != .wiredLocalhostPlaintext
            else {
                return nil
            }
            if case .hostPort(let host, _) = endpoint.target { return host }
            if case .hostPort(let nwHost, _) = s.connection?.currentPath?.remoteEndpoint {
                return "\(nwHost)"
            }
            return nil
        }
        guard let remoteHost = resolvedHost, !remoteHost.isEmpty else { return }
        do {
            let receiver = try OpalCastUdpMediaReceiver(
                host: remoteHost,
                port: UInt16(rawPort),
                sessionId: sessionId,
                keyData: keyData,
                onFrame: { [weak self] frame in
                    guard let self else { return }
                    // Funnel recovered UDP media frames onto `networkQueue` so they stay serialized
                    // with TCP `VIDEO_CONFIG` / `AUDIO_CONFIG` frames and respect connection generation.
                    self.networkQueue.async { [weak self] in
                        guard let self else { return }
                        let isCurrent: Bool = self.state.withLock { s in
                            guard s.connectionGeneration == generation, !s.isExplicitDisconnect else {
                                return false
                            }
                            s.lastInboundActivityNs = DispatchTime.now().uptimeNanoseconds
                            return true
                        }
                        guard isCurrent else { return }
                        self.emit(.frame(frame))
                    }
                }
            )
            let installed: (accepted: Bool, previous: OpalCastUdpMediaReceiver?) = state.withLock { s in
                guard s.connectionGeneration == generation, !s.isExplicitDisconnect else {
                    return (false, nil)
                }
                let old = s.udpReceiver
                s.udpReceiver = receiver
                return (true, old)
            }
            installed.previous?.stop()
            if installed.accepted {
                receiver.start()
            } else {
                receiver.stop()
            }
        } catch {
            OpalDeskLog.session.warning("UDP media receiver init failed, falling back to TCP/TLS: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func handlePongFrame(_ frame: OpalCastFrame) {
        let pong: PingPongPayload
        do {
            pong = try PingPongPayload.decode(from: frame.payload)
        } catch {
            OpalDeskLog.session.warning("Failed to decode PONG payload: \(error.localizedDescription, privacy: .public)")
            return
        }

        let nowNs = DispatchTime.now().uptimeNanoseconds
        let sentNs: UInt64? = state.withLock { s in
            let sent = s.pendingPings.removeValue(forKey: pong.pingId)
            let cutoff = nowNs > Self.stalePingCutoffNs ? nowNs - Self.stalePingCutoffNs : 0
            s.pendingPings = s.pendingPings.filter { $0.value >= cutoff }
            return sent
        }
        if let sentNs, nowNs >= sentNs {
            let rttMs = Double(nowNs - sentNs) / 1_000_000.0
            emit(.rttUpdated(rttMs))
        }
    }

    private func startHeartbeat() {
        let task = Task { [weak self] in
            while !Task.isCancelled {
                do {
                    try await Task.sleep(nanoseconds: Self.heartbeatIntervalNs)
                } catch {
                    break
                }
                guard !Task.isCancelled, let self else { break }
                let nowNs = DispatchTime.now().uptimeNanoseconds
                enum HeartbeatDecision {
                    case sendPing(UInt64)
                    case timedOut(NWConnection?)
                    case skip
                }
                let decision: HeartbeatDecision = self.state.withLock { s in
                    guard s.sessionState == .connected else { return .skip }
                    let timeoutLimit = s.hasReceivedAuthResult ? Self.heartbeatTimeoutNs : Self.preAuthTimeoutNs
                    if s.lastInboundActivityNs > 0,
                       nowNs >= s.lastInboundActivityNs,
                       nowNs - s.lastInboundActivityNs > timeoutLimit {
                        return .timedOut(s.connection)
                    }
                    // Do not send PINGs while awaiting interactive phone-side pairing approval.
                    guard s.hasReceivedAuthResult else { return .skip }
                    // While downlink video is actively flowing, relax PING cadence from 2s to 5s
                    // to reduce unnecessary Wi-Fi TX wakeups while preserving 8s dead-peer detection.
                    let sinceInbound = (s.lastInboundActivityNs > 0 && nowNs >= s.lastInboundActivityNs)
                        ? (nowNs - s.lastInboundActivityNs) : Self.idlePingThresholdNs
                    let sinceLastPing = (s.lastPingSentNs > 0 && nowNs >= s.lastPingSentNs)
                        ? (nowNs - s.lastPingSentNs) : Self.activePingIntervalNs
                    if sinceInbound < Self.idlePingThresholdNs && sinceLastPing < Self.activePingIntervalNs {
                        return .skip
                    }
                    let id = s.nextPingId
                    s.nextPingId &+= 1
                    s.lastPingSentNs = nowNs
                    s.pendingPings[id] = nowNs
                    return .sendPing(id)
                }
                switch decision {
                case .sendPing(let pingId):
                    self.send(.ping(pingId))
                case .timedOut(let timedOutConn):
                    let stillCurrent = self.state.withLock { $0.connection === timedOutConn }
                    if stillCurrent {
                        OpalDeskLog.session.warning("OpalCast heartbeat timeout (>8s without peer traffic)")
                        self.handleConnectionFailure(error: .posix(.ETIMEDOUT))
                    }
                    return
                case .skip:
                    break
                }
            }
        }
        let previous = state.withLock { s -> Task<Void, Never>? in
            let prev = s.heartbeatTask
            s.heartbeatTask = task
            return prev
        }
        previous?.cancel()
    }

    private func handleRemoteEOF() {
        OpalDeskLog.session.info("Remote OpalCast peer closed connection (EOF)")
        let shouldReconnect = shouldAttemptReconnect()
        cleanupActiveConnection()
        if shouldReconnect {
            scheduleReconnect()
        } else {
            transition(to: .disconnected)
        }
    }

    private func handleConnectionFailure(error: NWError) {
        if let tlsError = state.withLock({ $0.tlsVerificationError }) {
            abortWithFatalError(tlsError)
            return
        }

        let wasExplicit = state.withLock { $0.isExplicitDisconnect }
        guard !wasExplicit else { return }

        OpalDeskLog.session.warning("OpalCast connection error: \(error.localizedDescription, privacy: .public)")
        let sessionError = OpalCastSessionError.connectionFailed(error.localizedDescription)
        emit(.error(sessionError))

        let shouldReconnect = shouldAttemptReconnect()
        cleanupActiveConnection()

        if shouldReconnect {
            scheduleReconnect()
        } else {
            transition(to: .failed(sessionError.localizedDescription))
        }
    }

    private func abortWithFatalError(_ error: OpalCastSessionError) {
        cleanupActiveConnection()
        state.withLock { $0.isExplicitDisconnect = true }
        emit(.error(error))
        transition(to: .failed(error.localizedDescription))
    }

    private func shouldAttemptReconnect() -> Bool {
        state.withLock { s in
            guard !s.isExplicitDisconnect,
                  s.tlsVerificationError == nil,
                  let endpoint = s.endpoint,
                  endpoint.autoReconnect,
                  s.reconnectAttempt < Self.maxReconnectAttempts
            else {
                return false
            }
            return true
        }
    }

    private func scheduleReconnect() {
        let scheduled: (attempt: Int, endpoint: OpalCastEndpoint, expectedGeneration: UInt64)? = state.withLock { s in
            guard !s.isExplicitDisconnect, let endpoint = s.endpoint else { return nil }
            s.reconnectAttempt += 1
            return (s.reconnectAttempt, endpoint, s.connectionGeneration)
        }
        guard let scheduled else { return }

        transition(to: .reconnecting(attempt: scheduled.attempt))
        let delaySeconds = min(Double(1 << (scheduled.attempt - 1)), Self.maxReconnectDelaySeconds)
        OpalDeskLog.session.info("Scheduling reconnect attempt \(scheduled.attempt) in \(delaySeconds, privacy: .public)s")

        let task = Task { [weak self] in
            do {
                try await Task.sleep(nanoseconds: UInt64(delaySeconds * 1_000_000_000))
            } catch {
                return
            }
            guard !Task.isCancelled, let self else { return }
            self.startConnection(
                endpoint: scheduled.endpoint,
                expectedReconnectGeneration: scheduled.expectedGeneration
            )
        }

        let taskToCancel: Task<Void, Never>? = state.withLock { s in
            guard !s.isExplicitDisconnect, s.connectionGeneration == scheduled.expectedGeneration else {
                return task
            }
            let prev = s.reconnectTask
            s.reconnectTask = task
            return prev
        }
        taskToCancel?.cancel()
    }

    private func cleanupActiveConnection() {
        teardownConnection(explicitDisconnect: false, emitDisconnected: false)
    }

    private func disconnectInternal(emitDisconnected: Bool) {
        teardownConnection(explicitDisconnect: true, emitDisconnected: emitDisconnected)
    }

    private func teardownConnection(explicitDisconnect: Bool, emitDisconnected: Bool) {
        struct TornDownResources {
            let connection: NWConnection?
            let heartbeat: Task<Void, Never>?
            let udpReceiver: OpalCastUdpMediaReceiver?
            let reconnect: Task<Void, Never>?
            let handler: (@Sendable (OpalCastSessionEvent) -> Void)?
            let waiters: [CheckedContinuation<Void, Never>]
            let tornGeneration: UInt64
        }

        let resources: TornDownResources = state.withLock { s in
            let conn = s.connection
            let hb = s.heartbeatTask
            let udp = s.udpReceiver
            let rc = explicitDisconnect ? s.reconnectTask : nil
            let ev = emitDisconnected ? s.eventHandler : nil
            s.connectionGeneration &+= 1
            let tornGen = s.connectionGeneration
            s.connection = nil
            s.heartbeatTask = nil
            s.udpReceiver = nil
            s.inFlightBytes = 0
            s.pendingPings.removeAll()
            s.hasReceivedAuthResult = false
            if explicitDisconnect {
                s.isExplicitDisconnect = true
                s.reconnectTask = nil
                s.sessionState = .disconnected
                s.eventHandler = nil
            }
            return TornDownResources(
                connection: conn,
                heartbeat: hb,
                udpReceiver: udp,
                reconnect: rc,
                handler: ev,
                waiters: Self.popAllWaiters(from: &s),
                tornGeneration: tornGen
            )
        }
        let tornGen = resources.tornGeneration
        networkQueue.async { [weak self] in
            guard let self else { return }
            if self.activeDecoderGeneration < tornGen {
                self.decoder.reset()
                self.activeDecoderGeneration = tornGen
            }
        }
        for continuation in resources.waiters {
            continuation.resume()
        }
        resources.heartbeat?.cancel()
        resources.udpReceiver?.stop()
        resources.reconnect?.cancel()
        resources.connection?.stateUpdateHandler = nil
        resources.connection?.cancel()
        resources.handler?(.stateChanged(.disconnected))
    }

    private func transition(to newState: OpalCastSessionState) {
        state.withLock { $0.sessionState = newState }
        emit(.stateChanged(newState))
    }

    private func emit(_ event: OpalCastSessionEvent) {
        let handler = state.withLock { $0.eventHandler }
        handler?(event)
    }

    private static func popSatisfiedWaiters(from state: inout MutableState) -> [CheckedContinuation<Void, Never>] {
        guard !state.capacityWaiters.isEmpty else { return [] }
        var ready: [CheckedContinuation<Void, Never>] = []
        let keys = state.capacityWaiters.compactMap { id, waiter in
            state.inFlightBytes < waiter.limit ? id : nil
        }
        for key in keys {
            if let removed = state.capacityWaiters.removeValue(forKey: key) {
                ready.append(removed.continuation)
            }
        }
        return ready
    }

    private static func popAllWaiters(from state: inout MutableState) -> [CheckedContinuation<Void, Never>] {
        guard !state.capacityWaiters.isEmpty else { return [] }
        let continuations = state.capacityWaiters.values.map(\.continuation)
        state.capacityWaiters.removeAll()
        return continuations
    }
}
