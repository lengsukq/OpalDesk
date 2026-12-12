import Foundation
import OpalDeskCore

extension AppModel {
    func closePopoutsOutsideCastTarget(fingerprint: String) {
        let target = FingerprintUtil.normalize(fingerprint)
        for controller in popoutManager.controllers {
            let key = controller.deviceKey
            if target.isEmpty || !Self.castKeyMatchesFingerprint(key, target) {
                popoutManager.closeWindow(id: controller.id, sendDisconnect: true)
            }
        }
    }

    static func castKeyMatchesFingerprint(_ key: String, _ fingerprint: String) -> Bool {
        let raw = key.hasPrefix("fp:") ? String(key.dropFirst(3)) : key
        let normalized = FingerprintUtil.normalize(raw)
        return !normalized.isEmpty && normalized == FingerprintUtil.normalize(fingerprint)
    }

    func mayOpenPopout(on entry: PopoutHistoryEntry) -> Bool {
        guard !isCastTransitionInProgress else { return false }
        if let active = activeConnection, isAuthenticated || isConnectingFlow || activeSessionEndpoint != nil {
            if let fp = entry.certFingerprint, !fp.isEmpty, !active.fingerprint.isEmpty {
                return FingerprintUtil.normalize(fp) == FingerprintUtil.normalize(active.fingerprint)
            }
            switch active.transport {
            case .wiredUSB(let serial, _), .wirelessADB(let serial, _):
                return entry.adbSerial == serial
            default: return false
            }
        }
        // With no main stream, the first independent window owns the cast target.
        return popoutManager.controllers.allSatisfy { controller in
            controller.deviceKey == entry.deviceKey ||
            (entry.certFingerprint.map { Self.castKeyMatchesFingerprint(controller.deviceKey, $0) } ?? false)
        }
    }

    func backgroundManager(for fingerprint: String) -> CompanionConnectionManager {
        let id = FingerprintUtil.normalize(fingerprint)
        let result = deviceConnections.manager(for: id) {
            let manager = CompanionConnectionManager(trustStore: discovery.trustStore)
            // Auxiliary devices are management-only until the notification and
            // clipboard UI has explicit device-scoped actions.
            manager.clipboardSyncEnabled = false
            manager.notificationBridge.isEnabled = false
            manager.mediaBridge.isEnabled = false
            manager.setCallbacks(.init(
                onStateChanged: { [weak self] _ in
                    Task { @MainActor [weak self] in self?.refreshBackgroundDevices() }
                },
                onDeviceStateUpdated: { [weak self] _ in
                    Task { @MainActor [weak self] in self?.refreshBackgroundDevices() }
                },
                onNotificationEvent: { [weak self] _ in
                    Task { @MainActor [weak self] in self?.backgroundNotificationRevision &+= 1 }
                },
                onHostSharesChanged: { [weak self] in
                    Task { @MainActor [weak self] in self?.backgroundNotificationRevision &+= 1 }
                },
                onHostShareReceived: { [weak self] offer in
                    Task { @MainActor [weak self] in
                        guard let self, let manager = self.deviceConnections.existing(id), let snapshot = manager.scopedNotifications(),
                              manager.hostFileInvitations(generation: snapshot.generation, fingerprint: snapshot.fingerprint).contains(offer) else { return }
                        let title = OpalL10n.text("hub.device.share_incoming")
                        self.showToast(title, durationSeconds: 5)
                        if self.preferences.notificationsSyncEnabled {
                            await self.notificationBridge.postIncomingShareReminder(id: offer.id, title: title, device: manager.activeTarget?.deviceName ?? "OpalDesk")
                        }
                    }
                },
                onMediaStateChanged: { [weak self] _ in
                    Task { @MainActor [weak self] in self?.backgroundNotificationRevision &+= 1 }
                },
                onClipboardTextReceived: { [weak self] generation, seq, text in
                    Task { @MainActor [weak self] in
                        guard let self, self.ownsBackgroundClipboard(id, generation: generation) else { return }
                        self.clipboardSync.applyRemoteClipboard(seq: seq, text: text)
                    }
                },
                onClipboardImageReceived: { [weak self] generation, seq, png in
                    Task { @MainActor [weak self] in
                        guard let self, self.ownsBackgroundClipboard(id, generation: generation) else { return }
                        self.clipboardSync.applyRemoteClipboardImage(seq: seq, pngData: png)
                    }
                },
                onClipboardSubscriptionChanged: { [weak self] generation, granted in
                    Task { @MainActor [weak self] in
                        guard let self, !granted, self.backgroundClipboardFingerprint == id,
                              self.backgroundClipboardGeneration == generation else { return }
                        self.backgroundClipboardFingerprint = nil; self.backgroundClipboardGeneration = nil
                        self.updateClipboardSyncLifecycle()
                    }
                },
                onFileTransferAck: { [weak self] ack in
                    Task { @MainActor [weak self] in
                        self?.handleInboundFileTransferAck(ack, fromCompanion: true, deviceFingerprint: id)
                    }
                }
            ))
            return manager
        }
        result.clipboardSyncEnabled = id == backgroundClipboardFingerprint && preferences.clipboardSyncEnabled && !isAuthenticated
        result.setScopedClipboardEnabled(preferences.clipboardSyncEnabled)
        return result
    }

    func updateDeviceConnections(_ peers: [DiscoveredBonjourDevice]) {
        for id in deviceConnections.fingerprints {
            if backgroundAdbForwards[id] == nil &&
                discovery.trustStore.find(byFingerprint: id)?.authToken.isEmpty != false {
                deviceConnections.remove(id)
            }
        }
        guard preferences.companionAutoConnectEnabled, !backgroundConnectionsSuppressed else {
            refreshBackgroundDevices()
            return
        }
        var seen: Set<String> = []
        for peer in peers {
            guard let trusted = discovery.trustStore.find(byFingerprint: peer.fingerprintPrefix),
                  !trusted.authToken.isEmpty,
                  !manuallyDisconnectedBackgroundDevices.contains(trusted.certFingerprint),
                  seen.insert(trusted.certFingerprint).inserted else { continue }
            let manager = backgroundManager(for: trusted.certFingerprint)
            // One discovery set per manager, so retries cannot select another host.
            manager.updateDiscoveredDevices([peer])
            if !manager.autoConnectEnabled { manager.setAutoConnectEnabled(true) }
        }
        refreshBackgroundDevices()
    }

    public func disconnectBackgroundDevice(_ fingerprint: String) {
        let id = FingerprintUtil.normalize(fingerprint)
        manuallyDisconnectedBackgroundDevices.insert(id)
        deviceConnections.remove(id)
        backgroundAdbForwards.removeValue(forKey: id)
        backgroundAdbRetryAfter.removeValue(forKey: id)
        cleanupUnusedPopoutAdbForwards()
        refreshBackgroundDevices()
    }

    /// ADB authorization is scoped to the explicitly selected serial. Probe
    /// identity over a non-video session, then open the normal companion role.
    public func connectBackgroundAdbDevice(_ device: AdbDevice) async {
        await connectBackgroundAdbDevice(device, expectedIdentity: nil)
    }

    private func connectBackgroundAdbDevice(_ device: AdbDevice, expectedIdentity: String?) async {
        guard device.isReady, connectingBackgroundAdbSerials.insert(device.serial).inserted else { return }
        let epoch = backgroundAdbEpoch
        defer {
            connectingBackgroundAdbSerials.remove(device.serial)
            pendingBackgroundAdbForwards.removeValue(forKey: device.serial)
            cleanupUnusedPopoutAdbForwards()
        }
        do {
            // A forward may have vanished from the ADB server after unplugging.
            // Never remove a prior forward that is still leased by a cast/popout.
            let forward = try await discovery.adbManager.ensureForward(serial: device.serial, reuseExisting: expectedIdentity == nil)
            pendingBackgroundAdbForwards[device.serial] = forward
            guard epoch == backgroundAdbEpoch else { return }
            let endpoint = OpalCastEndpoint(target: .hostPort(host: "127.0.0.1", port: forward.localPort),
                security: .wiredLocalhostPlaintext, autoReconnect: false)
            let identity = try await RemoteAppCatalogFetcher().fetchApps(
                endpoint: endpoint, transportHint: device.isWirelessAdb ? .wifiAdb : .usb,
                clientId: discovery.trustStore.clientId, authToken: "",
                trustStore: discovery.trustStore, identityOnly: true, onStatus: { _ in })
            guard epoch == backgroundAdbEpoch else { return }
            let id = Self.adbManagementID(serial: device.serial, fingerprint: identity.verifiedFingerprint)
            if let expectedIdentity {
                guard id == expectedIdentity,
                      backgroundAdbForwards[expectedIdentity]?.serial == device.serial,
                      !manuallyDisconnectedBackgroundDevices.contains(expectedIdentity) else { return }
            }
            // Do not persist the USB-only identity as network trust. The ADB
            // forward, not a synthetic certificate identifier, grants access.
            let name = identity.deviceName.isEmpty ? device.displayName : identity.deviceName
            let trusted = discovery.trustStore.find(byFingerprint: id) ??
                TrustedDevice(id: id, deviceName: name, model: device.model, certFingerprint: id, authToken: "")
            for oldID in backgroundAdbForwards.keys.sorted()
                where oldID != id && backgroundAdbForwards[oldID]?.serial == device.serial {
                deviceConnections.remove(oldID)
                backgroundAdbForwards.removeValue(forKey: oldID)
            }
            backgroundAdbForwards[id] = forward
            connectBackgroundDevice(trusted, endpoint: endpoint)
            if expectedIdentity == nil { selectFileDevice(id) }
        } catch {
            if expectedIdentity == nil {
                bannerError = error.localizedDescription
                showToast(error.localizedDescription)
            }
        }
    }

    func retryBackgroundAdbDevices() async {
        let now = Date()
        let candidates = backgroundAdbForwards.filter { id, forward in
            !manuallyDisconnectedBackgroundDevices.contains(id) &&
                !connectingBackgroundAdbSerials.contains(forward.serial) &&
                deviceConnections.existing(id)?.connectionState.isActiveOrAttempting != true &&
                (backgroundAdbRetryAfter[id] ?? .distantPast) <= now
        }
        guard !candidates.isEmpty else { return }
        for id in candidates.keys { backgroundAdbRetryAfter[id] = now.addingTimeInterval(20) }
        guard let devices = try? await discovery.adbManager.listDevices(),
              !Task.isCancelled, !backgroundConnectionsSuppressed else { return }
        for (id, forward) in candidates {
            guard backgroundAdbForwards[id] == forward,
                  deviceConnections.existing(id)?.connectionState.isActiveOrAttempting != true,
                  let device = devices.first(where: { $0.serial == forward.serial && $0.isReady }) else { continue }
            await connectBackgroundAdbDevice(device, expectedIdentity: id)
        }
    }

    static func adbManagementID(serial: String, fingerprint: String) -> String {
        if let id = DeviceFinderMountRegistry.validID(fingerprint) { return id }
        return FingerprintUtil.sha256Hex(of: Data(("opalcast-adb:" + serial).utf8))
    }

    func isForwardPortUsedByBackground(_ port: UInt16) -> Bool {
        backgroundAdbForwards.values.contains { $0.localPort == port } ||
            pendingBackgroundAdbForwards.values.contains { $0.localPort == port }
    }

    func releaseBackgroundAdbForwards() {
        backgroundAdbEpoch &+= 1
        backgroundAdbForwards.removeAll()
        backgroundAdbRetryAfter.removeAll()
        cleanupUnusedPopoutAdbForwards()
    }

    public var backgroundOnlineCount: Int {
        backgroundDevices.filter { $0.state.isConnected }.count
    }

    public func isCastingDevice(_ fingerprint: String) -> Bool {
        let id = FingerprintUtil.normalize(fingerprint)
        if isAuthenticated, let active = activeConnection,
           FingerprintUtil.normalize(active.fingerprint) == id { return true }
        return popoutManager.controllers.contains { Self.castKeyMatchesFingerprint($0.deviceKey, id) }
    }

    /// Canvas drops address the cast device; standalone file tools address the
    /// selected management device. Never choose an unrelated online peer.
    func scopedChannelForFileDrop() -> DeviceFileChannel? {
        if isAuthenticated, let active = activeConnection {
            let id = FingerprintUtil.normalize(active.fingerprint)
            guard !id.isEmpty else { return nil }
            if let channel = deviceConnections.existing(id)?.openDeviceFileChannel(fingerprint: id) {
                return channel
            }
            // Compatibility for a cast-only device without a background channel.
            // This client must be the selected one for RPC/ACK routing.
            if let channel = deviceFileChannel, channel.fingerprint == id, channel.isConnected {
                return channel
            }
            return DeviceFileChannel(session: session, fingerprint: id,
                                     deviceName: active.deviceName, isCompanion: false)
        }
        ensureFileDeviceSelection()
        return deviceFileChannel
    }

    @discardableResult
    func connectBackgroundDevice(_ peer: DiscoveredBonjourDevice) -> Bool {
        guard let trusted = discovery.trustStore.find(byFingerprint: peer.fingerprintPrefix),
              !trusted.authToken.isEmpty else { return false }
        backgroundConnectionsSuppressed = false
        manuallyDisconnectedBackgroundDevices.remove(trusted.certFingerprint)
        let manager = backgroundManager(for: trusted.certFingerprint)
        if manager.activeTarget?.certFingerprint != trusted.certFingerprint ||
            !manager.connectionState.isActiveOrAttempting {
            guard manager.connect(to: peer) else { return false }
        }
        refreshBackgroundDevices()
        return true
    }

    func connectBackgroundDevice(_ trusted: TrustedDevice, endpoint: OpalCastEndpoint) {
        backgroundConnectionsSuppressed = false
        manuallyDisconnectedBackgroundDevices.remove(trusted.certFingerprint)
        let manager = backgroundManager(for: trusted.certFingerprint)
        if !manager.connectionState.isActiveOrAttempting {
            manager.connect(to: trusted, endpoint: endpoint)
        }
        refreshBackgroundDevices()
    }

    func refreshBackgroundDevices() {
        backgroundDevices = deviceConnections.snapshots()
        if backgroundClipboardFingerprint != nil { updateClipboardSyncLifecycle() }
        retireDisconnectedFinderMounts()
        // Retire only jobs whose own transport lease is no longer valid.
        for id in deviceUploadChannels.keys.sorted() {
            if deviceUploadChannels[id]?.isConnected == false { cancelFileTransfer(id) }
        }
        reconcileFileDeviceChannel()
    }
}
