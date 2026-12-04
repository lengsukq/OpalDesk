import OpalDeskCore
import Foundation

/// Active transport backing the main OpalCast session.
public enum ActiveTransportKind: Sendable, Equatable {
    case wiredUSB(serial: String, localPort: UInt16)
    case wirelessADB(serial: String, localPort: UInt16)
    case wirelessWiFi(displayTarget: String, host: String?, port: UInt16?)

    public var shortBadge: String {
        switch self {
        case .wiredUSB: return OpalL10n.text("transport.usb")
        case .wirelessADB: return OpalL10n.text("transport.wireless_adb")
        case .wirelessWiFi: return OpalL10n.text("transport.wifi_direct")
        }
    }

    public var systemImage: String {
        switch self {
        case .wiredUSB: return "cable.connector"
        case .wirelessADB, .wirelessWiFi: return "wifi"
        }
    }

    public var transportHint: OpalCastTransportHint {
        switch self {
        case .wiredUSB: return .usb
        case .wirelessADB: return .wifiAdb
        case .wirelessWiFi: return .wifiTls
        }
    }
}

/// Metadata describing the currently connected Android host.
public struct ActiveConnectionInfo: Sendable, Equatable {
    public var deviceName: String
    public var model: String
    public var transport: ActiveTransportKind
    public var fingerprint: String
    public var connectedAt: Date
}

/// Context driving the TOFU certificate fingerprint verification and host-consent pairing request sheet.
public struct PairingPromptContext: Identifiable, Sendable, Equatable {
    public enum Source: Sendable, Equatable {
        case bonjour(DiscoveredBonjourDevice)
        case manualHostPort(host: String, port: UInt16)
    }

    public let id = UUID()
    public let source: Source
    public let displayName: String
    public let model: String
    public let expectedFingerprint: String
    public var errorMessage: String?
    public var isSubmitting: Bool = false

    public var shortFingerprint: String {
        FingerprintUtil.formatShort(expectedFingerprint)
    }
}

/// Snapshot of the active authenticated connection shared by standalone popout app windows.
public struct PopoutConnectionContext: Sendable, Equatable {
    public let endpoint: OpalCastEndpoint
    public let transportHint: OpalCastTransportHint
    public let clientId: String
    public let authToken: String
    public let preferredCodec: OpalCastVideoCodec
    public let targetFPS: Int
    public let bitrateKbps: Int
    public let mapCommandToCtrl: Bool
    public let hideLocalCursor: Bool
    public let audioEnabled: Bool
    public let enableEdgeNavigationGestures: Bool

    public init(
        endpoint: OpalCastEndpoint,
        transportHint: OpalCastTransportHint,
        clientId: String,
        authToken: String,
        preferredCodec: OpalCastVideoCodec,
        targetFPS: Int,
        bitrateKbps: Int,
        mapCommandToCtrl: Bool,
        hideLocalCursor: Bool = false,
        audioEnabled: Bool = true,
        enableEdgeNavigationGestures: Bool = true
    ) {
        self.endpoint = endpoint
        self.transportHint = transportHint
        self.clientId = clientId
        self.authToken = authToken
        self.preferredCodec = preferredCodec
        self.targetFPS = targetFPS
        self.bitrateKbps = bitrateKbps
        self.mapCommandToCtrl = mapCommandToCtrl
        self.hideLocalCursor = hideLocalCursor
        self.audioEnabled = audioEnabled
        self.enableEdgeNavigationGestures = enableEdgeNavigationGestures
    }
}

/// Presentation context for `ApkInstallerSheet` supporting both local macOS packages (upload + install)
/// and packages already residing on Android storage (direct install via `0x34`).
public struct ApkInstallerContext: Identifiable, Sendable, Equatable {
    public enum PresentationTarget: Sendable, Equatable {
        case main
        case fileBrowser
    }

    public let id = UUID()
    public let packageURL: URL
    public let preloadedInfo: AndroidPackageInfo?
    public let remoteFilePath: String?
    public let targetWindow: PresentationTarget

    public init(
        packageURL: URL,
        preloadedInfo: AndroidPackageInfo? = nil,
        remoteFilePath: String? = nil,
        targetWindow: PresentationTarget = .main
    ) {
        self.packageURL = packageURL
        self.preloadedInfo = preloadedInfo
        self.remoteFilePath = remoteFilePath
        self.targetWindow = targetWindow
    }
}
