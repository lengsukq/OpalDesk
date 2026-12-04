import OpalDeskCore
import Foundation
import Observation
import os

/// Coordinates seamless Wireless ADB -> native Wi-Fi TLS 1.3 auto-upgrade:
/// probes LAN TLS reachability before touching the live ADB tunnel, stages safe fallback,
/// migrates open popout windows BEFORE removing obsolete ADB forwards, and silently reverts on failure.
@MainActor
@Observable
public final class WifiUpgradeCoordinator {
    private static let tlsProbeTimeoutSeconds: Double = 3.5

    public private(set) var isUpgradingToWifiTls: Bool = false

    @ObservationIgnored
    private var hasRequestedWifiUpgrade: Bool = false
    @ObservationIgnored
    private var upgradeProbeTask: Task<Void, Never>?
    @ObservationIgnored
    private var fallbackAdbForward: AdbForwardHandle?
    @ObservationIgnored
    private var fallbackAdbTransport: ActiveTransportKind?

    public init() {}

    /// Returns `true` when this coordinator is retaining `port` as a live fallback during a Wi-Fi upgrade.
    public func isRetainingForwardPort(_ port: UInt16) -> Bool {
        fallbackAdbForward?.localPort == port
    }

    /// Resets upgrade state and returns any fallback ADB forward that still needs removal.
    @discardableResult
    public func reset() -> [AdbForwardHandle] {
        upgradeProbeTask?.cancel()
        upgradeProbeTask = nil
        isUpgradingToWifiTls = false
        hasRequestedWifiUpgrade = false

        var remaining: [AdbForwardHandle] = []
        if let fallback = fallbackAdbForward {
            remaining.append(fallback)
            fallbackAdbForward = nil
        }
        fallbackAdbTransport = nil
        return remaining
    }

    /// Initiates a one-time `REQUEST_WIFI_UPGRADE` from an authenticated wireless ADB session.
    public func requestUpgradeIfEligible(
        transport: ActiveTransportKind?,
        session: OpalCastSession
    ) {
        guard case .wirelessADB = transport, !hasRequestedWifiUpgrade else { return }
        hasRequestedWifiUpgrade = true
        OpalDeskLog.app.info("Requesting native Wi-Fi TLS upgrade from wireless ADB session")
        session.send(.requestWifiUpgrade())
    }

    /// Probes the advertised Wi-Fi TLS endpoint and stages handoff only after verifying the TLS pin.
    public func handleUpgradeReady(
        _ ready: WifiUpgradeReadyPayload,
        currentConnection: ActiveConnectionInfo?,
        fallbackDeviceName: String,
        fallbackModel: String,
        isEligibleForHandoff: @escaping @MainActor () -> Bool,
        currentAdbForward: @escaping @MainActor () -> AdbForwardHandle?,
        discovery: DiscoveryCoordinator,
        onStageHandoff: @escaping @MainActor (
            _ host: String,
            _ port: UInt16,
            _ verifiedFingerprint: String,
            _ authToken: String,
            _ endpoint: OpalCastEndpoint
        ) -> Void
    ) {
        guard case .wirelessADB = currentConnection?.transport else { return }
        guard ready.ok,
              !ready.host.isEmpty,
              let port = ready.validPort,
              !ready.authToken.isEmpty
        else {
            OpalDeskLog.app.info("Ignoring WIFI_UPGRADE_READY (ok=\(ready.ok), message=\(ready.message, privacy: .public))")
            return
        }

        let normalizedExpectedFp = FingerprintUtil.normalize(ready.certFingerprint)
        guard normalizedExpectedFp.count >= FingerprintUtil.minimumPrefixHexLength else {
            OpalDeskLog.app.warning("Ignoring WIFI_UPGRADE_READY with invalid certificate fingerprint")
            return
        }

        let deviceName = currentConnection?.deviceName ?? fallbackDeviceName
        let deviceModel = currentConnection?.model ?? fallbackModel

        // Persist trust credentials immediately so subsequent wireless connections require zero PIN.
        discovery.upsertTrustedDevice(
            deviceName: deviceName,
            model: deviceModel,
            certFingerprint: normalizedExpectedFp,
            authToken: ready.authToken,
            lastHost: ready.host,
            lastPort: port
        )

        // Probe LAN TLS reachability & verify certificate pin BEFORE touching the live wireless ADB session.
        upgradeProbeTask?.cancel()
        upgradeProbeTask = Task { [weak self] in
            guard let self else { return }
            do {
                let actualFullFp = try await OpalCastSession.probeCertificateFingerprint(
                    host: ready.host,
                    port: port,
                    timeoutSeconds: Self.tlsProbeTimeoutSeconds
                )
                guard !Task.isCancelled else { return }
                guard FingerprintUtil.matches(actualFullHex: actualFullFp, expected: normalizedExpectedFp) else {
                    OpalDeskLog.app.warning(
                        "Wi-Fi TLS probe fingerprint mismatch for \(ready.host, privacy: .public):\(port); keeping wireless ADB"
                    )
                    return
                }
                guard isEligibleForHandoff() else { return }

                // Update TrustStore with the verified full 64-char SHA-256 fingerprint.
                discovery.upsertTrustedDevice(
                    deviceName: deviceName,
                    model: deviceModel,
                    certFingerprint: actualFullFp,
                    authToken: ready.authToken,
                    lastHost: ready.host,
                    lastPort: port
                )

                // Retain the live ADB forward as a silent fallback until TLS AUTH_RESULT succeeds.
                self.fallbackAdbForward = currentAdbForward()
                self.fallbackAdbTransport = currentConnection?.transport
                self.isUpgradingToWifiTls = true

                let tlsEndpoint = OpalCastEndpoint(
                    target: .hostPort(host: ready.host, port: port),
                    security: .tlsPinned(expectedFingerprint: actualFullFp),
                    autoReconnect: true
                )
                OpalDeskLog.app.info(
                    "Wi-Fi TLS probe verified for \(ready.host, privacy: .public):\(port); staging seamless handoff"
                )
                onStageHandoff(ready.host, port, actualFullFp, ready.authToken, tlsEndpoint)
            } catch {
                // LAN direct TLS unreachable (AP isolation / firewall): stay on live wireless ADB cleanly.
                OpalDeskLog.app.info(
                    "Wi-Fi TLS probe unreachable for \(ready.host, privacy: .public):\(port) (\(error.localizedDescription, privacy: .public)); remaining on wireless ADB"
                )
            }
        }
    }

    /// Finalizes a verified Wi-Fi TLS upgrade and removes the obsolete ADB forward tunnel unless
    /// an active popout window is still bound to that local port.
    /// Returns `true` when an in-progress Wi-Fi TLS upgrade was finalized.
    public func finalizeUpgradeIfInProgress(
        adbManager: AdbManager,
        isPortStillInUse: (UInt16) -> Bool = { _ in false }
    ) -> Bool {
        guard isUpgradingToWifiTls else { return false }
        isUpgradingToWifiTls = false

        let oldForward = fallbackAdbForward
        fallbackAdbForward = nil
        fallbackAdbTransport = nil

        if let oldForward, !isPortStillInUse(oldForward.localPort) {
            Task { [adbManager] in
                await adbManager.removeForward(oldForward)
            }
        }
        return true
    }

    /// Reverts a failed Wi-Fi TLS handoff back to the preserved wireless ADB forward tunnel.
    public func consumeFallbackForSilentRevert() -> (forward: AdbForwardHandle?, transport: ActiveTransportKind?) {
        isUpgradingToWifiTls = false
        let forward = fallbackAdbForward
        let transport = fallbackAdbTransport
        fallbackAdbForward = nil
        fallbackAdbTransport = nil
        OpalDeskLog.app.warning("Wi-Fi TLS handoff failed; silently reverting to wireless ADB tunnel")
        return (forward, transport)
    }
}
