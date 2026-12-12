import Foundation
import os

// MARK: - Inbound Frame Dispatch & Subcomponent Wiring

extension CompanionConnectionManager {
    func handleInboundFrame(_ frame: OpalCastFrame, generation: UInt64) {
        switch frame.type {
        case .authResult:
            do {
                let auth = try AuthResultPayload.decode(from: frame.payload)
                handleAuthResult(auth, generation: generation)
            } catch {
                Self.logger.error("Failed to decode companion AUTH_RESULT: \(error.localizedDescription, privacy: .public)")
            }

        case .deviceState:
            do {
                let deviceState = try DeviceStatePayload.decode(from: frame.payload)
                handleDeviceState(deviceState, generation: generation)
            } catch {
                Self.logger.error("Failed to decode companion DEVICE_STATE: \(error.localizedDescription, privacy: .public)")
            }

        case .clipboardPush:
            handleClipboardPushFrame(frame, generation: generation)

        case .notificationEvent:
            if frame.payload.count <= 4096,
               let event = try? JSONSerialization.jsonObject(with: frame.payload) as? [String: Any],
               event["action"] as? String == "clipboard_subscription" {
                let granted = event["active"] as? Bool == true
                let receivedKey = event["key"] as? String
                let callback = state.withLock { s -> (@Sendable (UInt64, Bool) -> Void)? in
                    guard s.isAuthenticated, s.activeGeneration == generation, let key = s.clipboardSubscriptionKey,
                          receivedKey == key else { return nil }
                    s.clipboardAutoGranted = granted
                    if !granted { s.clipboardSubscriptionKey = nil; s.clipboardSyncEnabled = false }
                    return s.callbacks.onClipboardSubscriptionChanged
                }
                callback?(generation, granted); return
            }
            if let invitation = HostFileInvitation.decode(frame.payload) {
                let callbacks = state.withLock { s -> ((@Sendable () -> Void)?, (@Sendable (HostFileInvitation) -> Void)?)? in
                    guard s.isAuthenticated, s.activeGeneration == generation, let target = s.activeTarget,
                          s.deviceManagementFingerprint == target.certFingerprint else { return nil }
                    s.hostShares.removeAll { $0.expiresAt <= Date() }
                    guard s.hostShares.count < 8, !s.hostShares.contains(where: { $0.id == invitation.id }) else { return nil }
                    s.hostShares.append(invitation)
                    return (s.callbacks.onHostSharesChanged, s.callbacks.onHostShareReceived)
                }
                callbacks?.0?()
                callbacks?.1?(invitation)
                if callbacks != nil {
                    Task { [weak self] in
                        try? await Task.sleep(for: .seconds(max(0, invitation.expiresAt.timeIntervalSinceNow)))
                        guard let self else { return }
                        let changed = self.state.withLock { s -> (@Sendable () -> Void)? in
                            guard s.activeGeneration == generation, s.hostShares.contains(invitation) else { return nil }
                            s.hostShares.removeAll { $0 == invitation }
                            return s.callbacks.onHostSharesChanged
                        }
                        changed?()
                    }
                }
                return
            }
            do {
                let event = try NotificationEventPayload.decode(from: frame.payload)
                let result = state.withLock { s -> (Bool, Bool, (@Sendable (NotificationEventPayload) -> Void)?) in
                    guard s.isAuthenticated, s.activeGeneration == generation else { return (false, false, nil) }
                    if s.deviceManagementFingerprint == s.activeTarget?.certFingerprint {
                        switch event.action {
                        case .snapshot:
                            s.scopedNotificationItems = event.items.filter { !$0.key.isEmpty }
                        case .posted:
                            for item in event.items where !item.key.isEmpty {
                                s.scopedNotificationItems.removeAll { $0.key == item.key }
                                s.scopedNotificationItems.append(item)
                            }
                        case .removed:
                            let key = event.key ?? event.items.first?.key
                            s.scopedNotificationItems.removeAll { $0.key == key }
                        }
                        var seen = Set<String>()
                        s.scopedNotificationItems = Array(s.scopedNotificationItems.sorted {
                            $0.postTimeMs > $1.postTimeMs
                        }.filter { seen.insert($0.key).inserted }.prefix(60))
                    }
                    return (true, !s.isMainSessionActive, s.callbacks.onNotificationEvent)
                }
                guard result.0 else { return }
                if result.1 { notificationBridge.handleEvent(event) }
                let callback = result.2
                callback?(event)
            } catch {
                Self.logger.error("Failed to decode NOTIFICATION_EVENT: \(error.localizedDescription, privacy: .public)")
            }

        case .mediaState:
            do {
                let media = try MediaStatePayload.decode(from: frame.payload)
                let result = state.withLock { s -> (Bool, Bool, (@Sendable (MediaStatePayload) -> Void)?) in
                    guard s.isAuthenticated, s.activeGeneration == generation else { return (false, false, nil) }
                    if s.deviceManagementFingerprint == s.activeTarget?.certFingerprint {
                        var scoped = media; scoped.artworkBase64 = ""; s.scopedMedia = scoped
                    }
                    return (true, !s.isMainSessionActive, !s.isMainSessionActive || s.deviceManagementFingerprint != nil ? s.callbacks.onMediaStateChanged : nil)
                }
                guard result.0 else { return }
                if result.1 { mediaBridge.applyRemoteMediaState(media) }
                result.2?(media)
            } catch {
                Self.logger.error("Failed to decode MEDIA_STATE: \(error.localizedDescription, privacy: .public)")
            }

        case .fileOpResponse:
            do {
                let resp = try FileOpResponsePayload.decode(from: frame.payload)
                scopedFileClient(generation: generation)?.handleFileOpResponse(resp)
            } catch {
                Self.logger.error("Failed to decode FILE_OP_RESPONSE: \(error.localizedDescription, privacy: .public)")
            }

        case .filePullChunk:
            do {
                let chunk = try FilePullChunkPayload.decode(from: frame.payload)
                scopedFileClient(generation: generation)?.handleFilePullChunk(chunk)
            } catch {
                Self.logger.error("Failed to decode FILE_PULL_CHUNK: \(error.localizedDescription, privacy: .public)")
            }

        case .apkInstallStatus:
            do {
                let status = try ApkInstallStatusPayload.decode(from: frame.payload)
                scopedFileClient(generation: generation)?.handleApkInstallStatus(status)
                let callback = state.withLock { $0.callbacks.onApkInstallStatus }
                callback?(status)
            } catch {
                Self.logger.error("Failed to decode APK_INSTALL_STATUS: \(error.localizedDescription, privacy: .public)")
            }

        case .callState:
            guard !isMainSessionActive else { return }
            do {
                let callState = try CallStatePayload.decode(from: frame.payload)
                callBridge.handleCallState(callState)
                let callback = state.withLock { $0.callbacks.onCallStateChanged }
                callback?(callState)
            } catch {
                Self.logger.error("Failed to decode CALL_STATE: \(error.localizedDescription, privacy: .public)")
            }

        case .fileTransferAck:
            do {
                let ack = try FileTransferAckPayload.decode(from: frame.payload)
                let callback = state.withLock { $0.callbacks.onFileTransferAck }
                callback?(ack)
            } catch {
                Self.logger.error("Failed to decode companion FILE_TRANSFER_ACK: \(error.localizedDescription, privacy: .public)")
            }

        case .appList:
            do {
                let list = try AppListPayload.decode(from: frame.payload)
                let callback = state.withLock { $0.callbacks.onAppListReceived }
                callback?(list.apps)
            } catch {
                Self.logger.error("Failed to decode companion APP_LIST: \(error.localizedDescription, privacy: .public)")
            }

        default:
            break
        }
    }

    func handleAuthResult(_ auth: AuthResultPayload, generation: UInt64) {
        // Never let an old transport result invalidate or re-identify a newer
        // connection. A registry slot is bound to the identity it was created for.
        let expectedIdentity = state.withLock { s -> String? in
            guard s.activeGeneration == generation else { return nil }
            return s.deviceManagementFingerprint ?? ""
        }
        guard let expectedIdentity else { return }
        let reportedIdentity = FingerprintUtil.normalize(transport.verifiedPeerFingerprint ?? auth.certFingerprint)
        let mismatchedIdentity = !expectedIdentity.isEmpty && !reportedIdentity.isEmpty &&
            reportedIdentity != FingerprintUtil.normalize(expectedIdentity)
        guard auth.ok && !mismatchedIdentity else {
            invalidateDeviceFileChannel(reason: "Device authentication failed")
            let reason = mismatchedIdentity ? "Device identity mismatch" :
                (auth.message.isEmpty ? "后台伴侣认证失败，授权可能已在手机端撤销" : auth.message)
            let (onState, onError, mainActive): (
                (@Sendable (CompanionConnectionState) -> Void)?,
                (@Sendable (String) -> Void)?,
                Bool
            ) = state.withLock { s in
                guard s.activeGeneration == generation else { return (nil, nil, s.isMainSessionActive) }
                s.activeGeneration &+= 1
                s.isAuthenticated = false
                s.connectionState = .failed(reason)
                if let target = s.activeTarget, !target.certFingerprint.isEmpty {
                    s.authRejectedTokenByFingerprint[target.certFingerprint] = target.authToken
                }
                return (s.callbacks.onStateChanged, s.callbacks.onError, s.isMainSessionActive)
            }
            transport.disconnect()
            if !mainActive {
                fileBrowserClient.handleSessionDisconnected(reason: reason)
                mediaBridge.stop()
                callBridge.handleSessionDisconnected()
            }
            onError?(reason)
            onState?(.failed(reason))
            return
        }

        let (resolvedTarget, onState): (
            CompanionTargetDevice?,
            (@Sendable (CompanionConnectionState) -> Void)?
        ) = state.withLock { s in
            guard s.activeGeneration == generation, var target = s.activeTarget else {
                return (nil, nil)
            }
            if !auth.deviceName.isEmpty {
                target.deviceName = auth.deviceName
            }
            let verifiedFp = FingerprintUtil.normalize(
                transport.verifiedPeerFingerprint ?? (auth.certFingerprint.isEmpty ? target.certFingerprint : auth.certFingerprint)
            )
            if !verifiedFp.isEmpty {
                target.certFingerprint = verifiedFp
            }
            if !auth.authToken.isEmpty {
                target.authToken = auth.authToken
            }
            s.activeTarget = target
            s.isAuthenticated = true
            s.scopedNotificationItems.removeAll()
            s.hostShares.removeAll()
            s.clipboardAutoGranted = false; s.clipboardSubscriptionKey = nil
            s.scopedMedia = nil
            s.deviceState = DeviceStatePayload()
            s.scopedClipboardText = nil
            s.scopedClipboardPNG = nil
            s.scopedClipboardSequence = 0
            s.connectionState = .connected(deviceName: target.deviceName)
            s.backoffByFingerprint.removeValue(forKey: target.certFingerprint)
            s.authRejectedTokenByFingerprint.removeValue(forKey: target.certFingerprint)
            return (target, s.callbacks.onStateChanged)
        }

        guard let resolvedTarget else { return }

        // Persist refreshed permanent token if Android rotated it.
        if auth.permanent && !auth.authToken.isEmpty && !resolvedTarget.certFingerprint.isEmpty {
            let updated = TrustedDevice(
                id: resolvedTarget.deviceId,
                deviceName: resolvedTarget.deviceName,
                model: resolvedTarget.model,
                certFingerprint: resolvedTarget.certFingerprint,
                authToken: auth.authToken,
                lastHost: resolvedTarget.lastHost,
                lastPort: resolvedTarget.lastPort
            )
            do {
                try trustStore.upsert(updated)
            } catch {
                Self.logger.warning("Failed to persist refreshed companion token: \(error.localizedDescription, privacy: .public)")
            }
        }

        onState?(.connected(deviceName: resolvedTarget.deviceName))
        if let snapshot = scopedNotifications() {
            _ = sendScopedNotification(.sync(), fingerprint: snapshot.fingerprint, generation: snapshot.generation)
            _ = sendScopedNotification(.init(op: .shareReady), fingerprint: snapshot.fingerprint, generation: snapshot.generation)
            _ = sendScopedNotification(.init(op: .deviceStatus), fingerprint: snapshot.fingerprint, generation: snapshot.generation)
        } else if !isMainSessionActive { _ = syncNotifications() }
    }

    func handleDeviceState(_ incoming: DeviceStatePayload, generation: UInt64) {
        let newTopApp = HostTopAppState(
            packageName: incoming.hostTopAppPackage,
            appLabel: incoming.hostTopAppLabel
        )
        let (onDeviceState, topAppChanged, onTopApp): (
            (@Sendable (DeviceStatePayload) -> Void)?,
            Bool,
            (@Sendable (HostTopAppState) -> Void)?
        ) = state.withLock { s in
            guard s.isAuthenticated, s.activeGeneration == generation else { return (nil, false, nil) }
            s.deviceState = incoming
            let changed = (s.hostTopApp != newTopApp)
            if changed {
                s.hostTopApp = newTopApp
            }
            return (s.callbacks.onDeviceStateUpdated, changed, s.callbacks.onHostTopAppChanged)
        }

        onDeviceState?(incoming)
        if topAppChanged {
            onTopApp?(newTopApp)
        }
    }

    func handleClipboardPushFrame(_ frame: OpalCastFrame, generation: UInt64) {
        let isPng = (frame.flags & OpalCastProtocol.flagClipboardImagePng) != 0
        if isPng {
            let payload: ClipboardImagePushPayload
            do {
                payload = try ClipboardImagePushPayload.decode(from: frame.payload)
            } catch {
                Self.logger.error("Failed to decode companion image CLIPBOARD_PUSH: \(error.localizedDescription, privacy: .public)")
                return
            }
            guard !payload.pngData.isEmpty else { return }
            let callback: (@Sendable (UInt64, Int64, Data) -> Void)? = state.withLock { s in
                guard s.activeGeneration == generation, s.isAuthenticated else { return nil }
                if s.scopedClipboardEnabled, s.deviceManagementFingerprint == s.activeTarget?.certFingerprint,
                   Self.validScopedClipboardPNG(payload.pngData) {
                    s.scopedClipboardPNG = payload.pngData
                    s.scopedClipboardText = nil
                }
                guard s.clipboardSyncEnabled, s.deviceManagementFingerprint == nil || s.clipboardAutoGranted, !s.isMainSessionActive else { return nil }
                return s.callbacks.onClipboardImageReceived
            }
            callback?(generation, payload.seq, payload.pngData)
        } else {
            let payload: ClipboardPushPayload
            do {
                payload = try ClipboardPushPayload.decode(from: frame.payload)
            } catch {
                Self.logger.error("Failed to decode companion text CLIPBOARD_PUSH: \(error.localizedDescription, privacy: .public)")
                return
            }
            let callback: (@Sendable (UInt64, Int64, String) -> Void)? = state.withLock { s in
                guard s.activeGeneration == generation, s.isAuthenticated else { return nil }
                if s.scopedClipboardEnabled, s.deviceManagementFingerprint == s.activeTarget?.certFingerprint,
                   payload.text.utf8.count <= 256 * 1024 {
                    s.scopedClipboardText = payload.text.isEmpty ? nil : payload.text
                    s.scopedClipboardPNG = nil
                }
                guard s.clipboardSyncEnabled, s.deviceManagementFingerprint == nil || s.clipboardAutoGranted, !s.isMainSessionActive else { return nil }
                return s.callbacks.onClipboardTextReceived
            }
            callback?(generation, payload.seq, payload.text)
        }
    }

    func wireSubcomponents() {
        let router: @Sendable (OpalCastFrame) -> Bool = { [weak self] frame in
            self?.routeControlFrame(frame) ?? false
        }

        fileBrowserClient.setFrameSender(router)
        callBridge.setFrameSender(router)
        notificationBridge.setFrameSender(router)

        notificationBridge.updateCallbacks { cb in
            if cb.onDismissNotification == nil {
                cb.onDismissNotification = { [weak self] key in
                    _ = self?.dismissNotification(key: key)
                }
            }
            if cb.onReplyNotification == nil {
                cb.onReplyNotification = { [weak self] key, replyText in
                    _ = self?.replyToNotification(key: key, text: replyText)
                }
            }
        }
    }
}
