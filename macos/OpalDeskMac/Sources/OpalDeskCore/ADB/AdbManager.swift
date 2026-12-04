import Darwin
import Foundation
import os

/// Manages `adb` discovery, USB/wireless ADB device enumeration, remote daemon bootstrap,
/// crash-safe journaled `adb forward` ownership, and per-serial in-flight coalescing.
public final class AdbManager: Sendable {
    private static let quickCommandTimeoutSeconds: Double = 6.0
    private static let removeForwardTimeoutSeconds: Double = 5.0

    public struct JournaledForward: Codable, Sendable, Equatable {
        public let serial: String
        public let localPort: UInt16
        public let ownerPid: Int32

        public init(serial: String, localPort: UInt16, ownerPid: Int32) {
            self.serial = serial
            self.localPort = localPort
            self.ownerPid = ownerPid
        }
    }

    public typealias AdbCommandExecutor = @Sendable (
        _ executable: String,
        _ arguments: [String],
        _ timeout: Double
    ) async throws -> (exitCode: Int32, stdout: String, stderr: String)

    public typealias DaemonBootstrapper = @Sendable (_ adbPath: String, _ serial: String) async throws -> Void

    private struct MutableState {
        var customAdbPath: String?
        var activeForwards: [AdbForwardHandle] = []
        var inFlightBootstraps: [String: Task<AdbForwardHandle, Error>] = [:]
    }

    private let journalURL: URL
    private let commandExecutor: AdbCommandExecutor
    private let daemonBootstrapper: DaemonBootstrapper
    private let state: OSAllocatedUnfairLock<MutableState>

    public static func defaultJournalURL() -> URL {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library/Application Support", isDirectory: true)
        return appSupport
            .appendingPathComponent("OpalDesk", isDirectory: true)
            .appendingPathComponent("adb-forwards.json")
    }

    public init(
        customAdbPath: String? = nil,
        journalURL: URL = AdbManager.defaultJournalURL(),
        commandExecutor: AdbCommandExecutor? = nil,
        daemonBootstrapper: DaemonBootstrapper? = nil
    ) {
        self.journalURL = journalURL
        self.commandExecutor = commandExecutor ?? { executable, arguments, timeout in
            let res = try await ProcessRunner.run(executable: executable, arguments: arguments, timeout: timeout)
            return (res.exitCode, res.stdout, res.stderr)
        }
        self.daemonBootstrapper = daemonBootstrapper ?? { adbPath, serial in
            try await AdbDaemonBootstrapper.ensureDaemonRunning(adbPath: adbPath, serial: serial)
        }
        self.state = OSAllocatedUnfairLock(initialState: MutableState(customAdbPath: customAdbPath))
    }

    public func setCustomAdbPath(_ path: String?) {
        let trimmed = path?.trimmingCharacters(in: .whitespacesAndNewlines)
        state.withLock {
            $0.customAdbPath = (trimmed?.isEmpty == false) ? trimmed : nil
        }
    }

    private static let externalVolumeRelativeSDKPaths: [String] = [
        "dependencies/android-sdk/platform-tools/adb",
        "Android/sdk/platform-tools/adb",
        "android-sdk/platform-tools/adb"
    ]

    /// Locates `adb` in priority order: custom override -> app bundle -> ANDROID_HOME/SDK_ROOT ->
    /// Homebrew Android commandlinetools -> Homebrew bin -> ~/Library/Android/sdk -> PATH ->
    /// external volumes (`/Volumes/*/dependencies/android-sdk/platform-tools/adb`, etc.).
    public func locateAdb() -> String? {
        let customPath = state.withLock { $0.customAdbPath }
        let fm = FileManager.default
        let env = ProcessInfo.processInfo.environment

        var candidates: [String] = []
        if let customPath {
            candidates.append((customPath as NSString).expandingTildeInPath)
        }
        if let resourceURL = Bundle.main.resourceURL {
            candidates.append(resourceURL.appendingPathComponent("adb").path)
            candidates.append(resourceURL.appendingPathComponent("platform-tools/adb").path)
        }
        if let execDir = Bundle.main.executableURL?.deletingLastPathComponent() {
            candidates.append(execDir.appendingPathComponent("adb").path)
        }
        if let androidHome = env["ANDROID_HOME"], !androidHome.isEmpty {
            candidates.append("\(androidHome)/platform-tools/adb")
        }
        if let androidSdkRoot = env["ANDROID_SDK_ROOT"], !androidSdkRoot.isEmpty {
            candidates.append("\(androidSdkRoot)/platform-tools/adb")
        }
        candidates.append("/opt/homebrew/share/android-commandlinetools/platform-tools/adb")
        candidates.append("/opt/homebrew/bin/adb")
        candidates.append("/usr/local/bin/adb")
        candidates.append("\(NSHomeDirectory())/Library/Android/sdk/platform-tools/adb")

        if let pathEnv = env["PATH"] {
            for dir in pathEnv.split(separator: ":") {
                candidates.append("\(dir)/adb")
            }
        }

        if let localMatch = candidates.first(where: { fm.isExecutableFile(atPath: $0) }) {
            return localMatch
        }

        return Self.externalVolumeAdbCandidates(fileManager: fm)
            .first { fm.isExecutableFile(atPath: $0) }
    }

    /// Scans mounted external volumes for Android SDK `platform-tools/adb` binaries.
    public static func externalVolumeAdbCandidates(
        volumesRoot: String = "/Volumes",
        fileManager: FileManager = .default
    ) -> [String] {
        let entries: [String]
        do {
            entries = try fileManager.contentsOfDirectory(atPath: volumesRoot).sorted()
        } catch {
            OpalDeskLog.adb.debug(
                "Unable to scan \(volumesRoot, privacy: .public) for Android SDK adb: \(error.localizedDescription, privacy: .public)"
            )
            return []
        }

        var paths: [String] = []
        for volume in entries where !volume.hasPrefix(".") {
            let volumePath = (volumesRoot as NSString).appendingPathComponent(volume)
            for relativePath in externalVolumeRelativeSDKPaths {
                paths.append((volumePath as NSString).appendingPathComponent(relativePath))
            }
        }
        return paths
    }

    /// Scans USB and wireless-ADB Android devices via `adb devices -l`.
    public func listDevices() async throws -> [AdbDevice] {
        guard let adbPath = locateAdb() else {
            throw AdbError.adbNotFound
        }
        let result = try await ProcessRunner.run(
            executable: adbPath,
            arguments: ["devices", "-l"],
            timeout: Self.quickCommandTimeoutSeconds
        )
        guard result.exitCode == 0 else {
            throw AdbError.commandFailed(command: "adb devices -l", exitCode: result.exitCode, stderr: result.stderr)
        }
        return Self.parseDevicesOutput(result.stdout)
    }

    private static let knownAdbStateTokens: Set<String> = [
        "device", "unauthorized", "offline", "authorizing",
        "recovery", "sideload", "bootloader", "connecting"
    ]

    /// Pure parser for `adb devices -l` output (unit-testable without hardware).
    public static func parseDevicesOutput(_ output: String) -> [AdbDevice] {
        var devices: [AdbDevice] = []
        for rawLine in output.split(whereSeparator: \.isNewline) {
            let line = rawLine.trimmingCharacters(in: .whitespaces)
            if line.isEmpty || line.hasPrefix("List of devices") || line.hasPrefix("*") {
                continue
            }
            let slices = line.split(omittingEmptySubsequences: true, whereSeparator: \.isWhitespace)
            guard slices.count >= 2 else { continue }

            let (serial, deviceState, attrSlices) = splitDeviceLine(line: line, slices: slices)
            guard !serial.isEmpty else { continue }

            var product = ""
            var model = ""
            var deviceCode = ""
            var transportId = ""

            for tokenSlice in attrSlices {
                let token = String(tokenSlice)
                guard let eq = token.firstIndex(of: ":") else { continue }
                let key = String(token[..<eq])
                let value = String(token[token.index(after: eq)...])
                switch key {
                case "product": product = value
                case "model": model = value
                case "device": deviceCode = value
                case "transport_id": transportId = value
                default: break
                }
            }

            devices.append(AdbDevice(
                serial: serial,
                state: deviceState,
                product: product,
                model: model,
                deviceCode: deviceCode,
                transportId: transportId
            ))
        }
        return devices
    }

    private static func splitDeviceLine(
        line: String,
        slices: [Substring]
    ) -> (serial: String, state: AdbDeviceState, attributes: ArraySlice<Substring>) {
        // Wireless ADB mDNS serials can include spaces (e.g. "adb-xxxx (3)._adb-tls-connect._tcp"),
        // so locate the ADB state column rather than splitting blindly at the first whitespace.
        for idx in 1..<slices.count {
            let token = String(slices[idx])
            if knownAdbStateTokens.contains(token),
               slices.dropFirst(idx + 1).allSatisfy({ $0.contains(":") })
            {
                let serial = String(line[line.startIndex..<slices[idx].startIndex])
                    .trimmingCharacters(in: .whitespaces)
                return (serial, AdbDeviceState(rawValue: token) ?? .unknown, slices.dropFirst(idx + 1))
            }
            if token == "no", idx + 1 < slices.count, slices[idx + 1] == "permissions" {
                let serial = String(line[line.startIndex..<slices[idx].startIndex])
                    .trimmingCharacters(in: .whitespaces)
                return (serial, .unknown, slices.dropFirst(idx + 2))
            }
        }
        return (String(slices[0]), AdbDeviceState(rawValue: String(slices[1])) ?? .unknown, slices.dropFirst(2))
    }

    /// Returns a snapshot of all currently owned ADB port forwards tracked by this `AdbManager`.
    public func snapshotActiveForwards() -> [AdbForwardHandle] {
        state.withLock { $0.activeForwards }
    }

    /// Returns an existing active forward for `serial`, if one is already established.
    public func activeForward(forSerial serial: String) -> AdbForwardHandle? {
        state.withLock { s in
            s.activeForwards.first { $0.serial == serial }
        }
    }

    /// Removes any dangling `adb forward` tunnels journaled by previously crashed or force-quit
    /// OpalDesk instances while leaving live instances' tunnels untouched.
    public func recoverOrphanedForwardsOnStartup() async {
        let currentPid = ProcessInfo.processInfo.processIdentifier
        let entries = loadJournalEntries()
        guard !entries.isEmpty else { return }

        var orphaned: [JournaledForward] = []
        var surviving: [JournaledForward] = []
        for entry in entries {
            if entry.ownerPid == currentPid {
                let stillActive = state.withLock { s in
                    s.activeForwards.contains { $0.serial == entry.serial && $0.localPort == entry.localPort }
                }
                if stillActive { surviving.append(entry) }
            } else if Self.isProcessAlive(entry.ownerPid) {
                surviving.append(entry)
            } else {
                orphaned.append(entry)
            }
        }

        if let adbPath = locateAdb() {
            for stale in orphaned {
                OpalDeskLog.adb.info(
                    "Removing orphaned adb forward tcp:\(stale.localPort) on \(stale.serial, privacy: .public) from dead PID \(stale.ownerPid)"
                )
                do {
                    _ = try await commandExecutor(
                        adbPath,
                        ["-s", stale.serial, "forward", "--remove", "tcp:\(stale.localPort)"],
                        Self.removeForwardTimeoutSeconds
                    )
                } catch {
                    OpalDeskLog.adb.debug(
                        "Ignoring error removing orphaned adb forward tcp:\(stale.localPort): \(error.localizedDescription, privacy: .public)"
                    )
                }
            }
        }

        if surviving != entries {
            saveJournalEntries(surviving)
        }
    }

    /// Ensures the Android OpalDesk daemon is alive on `serial` and returns an active forward handle,
    /// reusing any existing forward for `serial` and coalescing concurrent calls for the same serial
    /// so simultaneous popout/picker requests never leak duplicate forwards.
    public func bootstrapDaemon(
        serial: String,
        preferredLocalPort: UInt16? = nil,
        reuseExisting: Bool = false
    ) async throws -> AdbForwardHandle {
        try await ensureForward(serial: serial, preferredLocalPort: preferredLocalPort, reuseExisting: reuseExisting)
    }

    /// Single-source entry point for acquiring an ADB forward for `serial` with per-serial in-flight coalescing.
    public func ensureForward(
        serial: String,
        preferredLocalPort: UInt16? = nil,
        reuseExisting: Bool = true
    ) async throws -> AdbForwardHandle {
        guard let adbPath = locateAdb() else {
            throw AdbError.adbNotFound
        }

        let coalesceKey = preferredLocalPort.map { "\(serial)#\($0)" } ?? serial
        let existingOrTask: (existing: AdbForwardHandle?, task: Task<AdbForwardHandle, Error>?) = state.withLock { s in
            if reuseExisting,
               let existing = s.activeForwards.first(where: { fwd in
                   fwd.serial == serial && (preferredLocalPort == nil || fwd.localPort == preferredLocalPort)
               })
            {
                return (existing, nil)
            }
            if let inFlight = s.inFlightBootstraps[coalesceKey] {
                return (nil, inFlight)
            }
            let createdTask = Task<AdbForwardHandle, Error> { [self] in
                try await self.daemonBootstrapper(adbPath, serial)
                return try await self.createForward(adbPath: adbPath, serial: serial, preferredLocalPort: preferredLocalPort)
            }
            s.inFlightBootstraps[coalesceKey] = createdTask
            return (nil, createdTask)
        }

        if let existing = existingOrTask.existing {
            return existing
        }
        guard let task = existingOrTask.task else {
            throw AdbError.adbNotFound
        }
        defer {
            state.withLock { s in
                if s.inFlightBootstraps[coalesceKey] == task {
                    s.inFlightBootstraps.removeValue(forKey: coalesceKey)
                }
            }
        }
        return try await task.value
    }

    /// Removes a previously created ADB port forward and clears it from the crash-recovery journal.
    public func removeForward(_ handle: AdbForwardHandle) async {
        state.withLock {
            $0.activeForwards.removeAll { $0 == handle }
        }
        removeFromJournal(handle)

        guard let adbPath = locateAdb() else { return }
        do {
            let res = try await commandExecutor(
                adbPath,
                ["-s", handle.serial, "forward", "--remove", "tcp:\(handle.localPort)"],
                Self.removeForwardTimeoutSeconds
            )
            if res.exitCode != 0 {
                let stderr = res.stderr.trimmingCharacters(in: .whitespacesAndNewlines)
                OpalDeskLog.adb.warning(
                    "adb forward --remove tcp:\(handle.localPort) failed on \(handle.serial, privacy: .public) (exit \(res.exitCode)): \(stderr, privacy: .public)"
                )
            }
        } catch {
            OpalDeskLog.adb.warning(
                "Failed to remove adb forward tcp:\(handle.localPort) on \(handle.serial, privacy: .public): \(error.localizedDescription, privacy: .public)"
            )
        }
    }

    /// Launches non-blocking detached `adb forward --remove` processes for all owned forwards during
    /// app termination so `@MainActor` never blocks while every tunnel is still cleaned up cleanly.
    public func detachRemoveAllForwardsForTermination() {
        let forwards: [AdbForwardHandle] = state.withLock { s in
            let all = s.activeForwards
            s.activeForwards.removeAll()
            for task in s.inFlightBootstraps.values { task.cancel() }
            s.inFlightBootstraps.removeAll()
            return all
        }

        let currentPid = ProcessInfo.processInfo.processIdentifier
        let remaining = loadJournalEntries().filter { $0.ownerPid != currentPid }
        saveJournalEntries(remaining)

        guard !forwards.isEmpty, let adbPath = locateAdb() else { return }
        var unique: [AdbForwardHandle] = []
        for fwd in forwards where !unique.contains(fwd) {
            unique.append(fwd)
        }

        let executableURL = URL(fileURLWithPath: adbPath)
        for forward in unique {
            let process = Process()
            process.executableURL = executableURL
            process.arguments = ["-s", forward.serial, "forward", "--remove", "tcp:\(forward.localPort)"]
            process.standardOutput = FileHandle.nullDevice
            process.standardError = FileHandle.nullDevice
            do {
                try process.run()
            } catch {
                OpalDeskLog.adb.warning(
                    "Failed to detach adb forward cleanup for tcp:\(forward.localPort): \(error.localizedDescription, privacy: .public)"
                )
            }
        }
    }

    // MARK: - Private Forward & Journal Helpers

    private func createForward(
        adbPath: String,
        serial: String,
        preferredLocalPort: UInt16?
    ) async throws -> AdbForwardHandle {
        let localSpec = preferredLocalPort.map { "tcp:\($0)" } ?? "tcp:0"
        let remoteSpec = "localabstract:\(OpalCastProtocol.abstractSocketName)"
        let res = try await commandExecutor(
            adbPath,
            ["-s", serial, "forward", localSpec, remoteSpec],
            Self.quickCommandTimeoutSeconds
        )
        guard res.exitCode == 0 else {
            throw AdbError.commandFailed(
                command: "adb forward \(localSpec) \(remoteSpec)",
                exitCode: res.exitCode,
                stderr: res.stderr
            )
        }

        let resolvedPort: UInt16
        if let preferredLocalPort {
            resolvedPort = preferredLocalPort
        } else {
            let trimmed = res.stdout.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let parsed = UInt16(trimmed), parsed > 0 else {
                throw AdbError.forwardPortParseFailed(output: trimmed)
            }
            resolvedPort = parsed
        }

        let handle = AdbForwardHandle(serial: serial, localPort: resolvedPort)
        state.withLock { s in
            if !s.activeForwards.contains(handle) {
                s.activeForwards.append(handle)
            }
        }
        recordInJournal(handle)
        return handle
    }

    /// Registers a handle into ownership & journal (exposed internally for unit tests).
    func registerOwnedForwardForTesting(_ handle: AdbForwardHandle) {
        state.withLock { s in
            if !s.activeForwards.contains(handle) {
                s.activeForwards.append(handle)
            }
        }
        recordInJournal(handle)
    }

    private func recordInJournal(_ handle: AdbForwardHandle) {
        let pid = ProcessInfo.processInfo.processIdentifier
        var entries = loadJournalEntries().filter {
            !($0.serial == handle.serial && $0.localPort == handle.localPort && $0.ownerPid == pid)
        }
        entries.append(JournaledForward(serial: handle.serial, localPort: handle.localPort, ownerPid: pid))
        saveJournalEntries(entries)
    }

    private func removeFromJournal(_ handle: AdbForwardHandle) {
        let pid = ProcessInfo.processInfo.processIdentifier
        let existing = loadJournalEntries()
        let filtered = existing.filter {
            !($0.serial == handle.serial && $0.localPort == handle.localPort && $0.ownerPid == pid)
        }
        if filtered.count != existing.count {
            saveJournalEntries(filtered)
        }
    }

    private func loadJournalEntries() -> [JournaledForward] {
        guard let data = try? Data(contentsOf: journalURL),
              let entries = try? JSONDecoder().decode([JournaledForward].self, from: data)
        else {
            return []
        }
        return entries
    }

    private func saveJournalEntries(_ entries: [JournaledForward]) {
        let fm = FileManager.default
        if entries.isEmpty {
            try? fm.removeItem(at: journalURL)
            return
        }
        try? fm.createDirectory(at: journalURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        if let data = try? JSONEncoder().encode(entries) {
            try? data.write(to: journalURL, options: .atomic)
        }
    }

    private static func isProcessAlive(_ pid: Int32) -> Bool {
        guard pid > 0 else { return false }
        if Darwin.kill(pid, 0) == 0 { return true }
        return errno != ESRCH
    }
}
