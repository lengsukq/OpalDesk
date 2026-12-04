import Darwin
import Foundation
import os

// MARK: - Command Execution Abstraction & State Models

/// Result of executing a mount/unmount system utility (`mount_webdav`, `umount`, `diskutil`).
public struct MountCommandResult: Sendable, Equatable {
    public let exitCode: Int32
    public let stdout: String
    public let stderr: String

    public init(exitCode: Int32, stdout: String = "", stderr: String = "") {
        self.exitCode = exitCode
        self.stdout = stdout
        self.stderr = stderr
    }
}

/// Injectable asynchronous command runner for testing `FinderMountManager` without invoking live OS mounts.
public typealias MountCommandExecutor = @Sendable (
    _ executable: String,
    _ arguments: [String],
    _ timeout: Double
) async throws -> MountCommandResult

/// Lifecycle state of the Finder WebDAV mount for a connected Android device.
public enum FinderMountState: Sendable, Equatable {
    case unmounted
    case mounting
    case mounted(mountPoint: URL, serverURL: URL)
    case failed(String)

    public var isMounted: Bool {
        if case .mounted = self { return true }
        return false
    }

    public var mountPoint: URL? {
        if case let .mounted(url, _) = self { return url }
        return nil
    }
}

public enum FinderMountError: Error, Sendable, Equatable, LocalizedError {
    case mountFailed(String)
    case invalidMountPoint(String)

    public var errorDescription: String? {
        switch self {
        case .mountFailed(let detail):
            return "挂载到访达失败：\(detail)"
        case .invalidMountPoint(let detail):
            return "挂载目录无效：\(detail)"
        }
    }
}

// MARK: - FinderMountManager

/// Manages mounting an Android device's filesystem into macOS Finder via a loopback `LocalWebDavServer`
/// and `/sbin/mount_webdav` at `~/Library/Application Support/OpalDesk/Mounts/<SanitizedDeviceName>`.
public final class FinderMountManager: Sendable {
    private static let logger = Logger(subsystem: "io.github.lengsukq.opaldesk.mac", category: "webdav.mount")
    private static let mountTimeoutSeconds: Double = 15.0
    private static let unmountTimeoutSeconds: Double = 10.0
    private static let maxSanitizedNameLength = 64
    private static let journalFileName = ".active-mounts.json"

    private struct MountJournalEntry: Codable, Sendable, Equatable {
        let mountPath: String
        let ownerPid: Int32
        let createdAtMs: Int64
    }

    private struct MutableState {
        var mountState: FinderMountState = .unmounted
        var isTransitioning: Bool = false
        var activeServer: LocalWebDavServer?
        var activeMountPoint: URL?
        var pendingServer: LocalWebDavServer?
        var pendingMountPoint: URL?
        var onStateChanged: (@Sendable (FinderMountState) -> Void)?
    }

    public let mountsRootURL: URL
    private let commandExecutor: MountCommandExecutor
    private let state = OSAllocatedUnfairLock(initialState: MutableState())

    private var journalURL: URL {
        mountsRootURL.appendingPathComponent(Self.journalFileName)
    }

    public static func defaultMountsRootURL() -> URL {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library/Application Support", isDirectory: true)
        return appSupport
            .appendingPathComponent("OpalDesk", isDirectory: true)
            .appendingPathComponent("Mounts", isDirectory: true)
    }

    /// Sanitizes an arbitrary Android device name into a safe single macOS path component,
    /// stripping control characters, path separators (`/`, `\`, `:`), and leading dots.
    public static func sanitizeDeviceName(_ raw: String) -> String {
        let filteredScalars = raw.unicodeScalars.compactMap { scalar -> UnicodeScalar? in
            if CharacterSet.controlCharacters.contains(scalar) || scalar.value == 0 {
                return nil
            }
            if scalar == "/" || scalar == "\\" || scalar == ":" {
                return "_"
            }
            return scalar
        }
        var cleaned = String(String.UnicodeScalarView(filteredScalars))
            .trimmingCharacters(in: .whitespacesAndNewlines)
        while cleaned.hasPrefix(".") {
            cleaned.removeFirst()
        }
        cleaned = cleaned
            .replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)

        if cleaned.count > maxSanitizedNameLength {
            cleaned = String(cleaned.prefix(maxSanitizedNameLength)).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if cleaned.isEmpty || cleaned == "." || cleaned == ".." {
            return "AndroidDevice"
        }
        return cleaned
    }

    public init(
        mountsRootURL: URL = FinderMountManager.defaultMountsRootURL(),
        commandExecutor: MountCommandExecutor? = nil,
        onStateChanged: (@Sendable (FinderMountState) -> Void)? = nil
    ) {
        self.mountsRootURL = mountsRootURL
        self.commandExecutor = commandExecutor ?? { executable, arguments, timeout in
            let result = try await ProcessRunner.run(executable: executable, arguments: arguments, timeout: timeout)
            return MountCommandResult(exitCode: result.exitCode, stdout: result.stdout, stderr: result.stderr)
        }
        self.state.withLock { $0.onStateChanged = onStateChanged }
        cleanupStaleMountDirectories()
    }

    deinit {
        let (server, mountPoint): (LocalWebDavServer?, URL?) = state.withLock { s in
            let currentServer = s.activeServer ?? s.pendingServer
            let currentPoint = s.activeMountPoint ?? s.pendingMountPoint
            s.activeServer = nil
            s.activeMountPoint = nil
            s.pendingServer = nil
            s.pendingMountPoint = nil
            return (currentServer, currentPoint)
        }
        if let mountPoint {
            Self.detachForceUnmountProcess(mountPath: mountPoint.path)
            removeJournalEntry(mountPath: mountPoint.standardizedFileURL.path)
        }
        server?.stop()
    }

    public var currentState: FinderMountState {
        state.withLock { $0.mountState }
    }

    /// Returns the active or in-progress mount point so termination cleanup handles `.mounting` too.
    public func activeOrPendingMountPoint() -> URL? {
        state.withLock { $0.activeMountPoint ?? $0.pendingMountPoint }
    }

    /// Synchronously stops any running/pending loopback server and spawns a detached force-unmount
    /// during app termination without blocking `@MainActor`.
    public func detachUnmountForTermination() {
        let (server, mountPoint, callback): (
            LocalWebDavServer?,
            URL?,
            (@Sendable (FinderMountState) -> Void)?
        ) = state.withLock { s in
            let srv = s.activeServer ?? s.pendingServer
            let pt = s.activeMountPoint ?? s.pendingMountPoint
            s.activeServer = nil
            s.activeMountPoint = nil
            s.pendingServer = nil
            s.pendingMountPoint = nil
            s.isTransitioning = false
            s.mountState = .unmounted
            return (srv, pt, s.onStateChanged)
        }

        if let mountPoint {
            Self.detachForceUnmountProcess(mountPath: mountPoint.path)
            removeJournalEntry(mountPath: mountPoint.standardizedFileURL.path)
        }
        server?.stop()
        callback?(.unmounted)
    }

    public func setOnStateChanged(_ handler: (@Sendable (FinderMountState) -> Void)?) {
        state.withLock { $0.onStateChanged = handler }
    }

    /// Recovers from prior crashes or force-quits by force-unmounting any zombie OpalDesk WebDAV
    /// volumes under `mountsRootURL` (including `isVolume == true` entries owned by dead PIDs or
    /// pointing at dead `127.0.0.1` loopback webdav mounts) and sweeping orphaned `$TMPDIR/opaldesk-webdav-*` caches.
    public func recoverOrphanedMounts() async {
        let currentPid = ProcessInfo.processInfo.processIdentifier
        let activePaths: Set<String> = state.withLock { s in
            var paths = Set<String>()
            if let active = s.activeMountPoint?.standardizedFileURL.path { paths.insert(active) }
            if let pending = s.pendingMountPoint?.standardizedFileURL.path { paths.insert(pending) }
            return paths
        }

        let journalEntries = loadJournalEntries()
        var stalePaths = Set<String>()
        var liveOtherPidPaths = Set<String>()

        var survivingEntries: [MountJournalEntry] = []
        for entry in journalEntries {
            let standardized = URL(fileURLWithPath: entry.mountPath).standardizedFileURL.path
            if entry.ownerPid == currentPid {
                if activePaths.contains(standardized) {
                    survivingEntries.append(entry)
                }
                continue
            }
            if Self.isProcessAlive(entry.ownerPid) {
                liveOtherPidPaths.insert(standardized)
                survivingEntries.append(entry)
            } else {
                stalePaths.insert(standardized)
            }
        }

        // Also scan mountsRootURL for any unjournaled zombie webdavfs mounts from 127.0.0.1.
        let fm = FileManager.default
        if fm.fileExists(atPath: mountsRootURL.path),
           let entries = try? fm.contentsOfDirectory(
               at: mountsRootURL,
               includingPropertiesForKeys: [.isDirectoryKey, .isVolumeKey],
               options: []
           )
        {
            for entry in entries where entry.lastPathComponent != Self.journalFileName {
                let path = entry.standardizedFileURL.path
                guard !activePaths.contains(path), !liveOtherPidPaths.contains(path) else { continue }
                if Self.isLoopbackWebDavMount(atPath: path) {
                    stalePaths.insert(path)
                }
            }
        }

        for path in stalePaths.sorted() {
            Self.logger.warning("Recovering orphaned Finder WebDAV mount at \(path, privacy: .public)")
            await forceUnmountPath(path)
            removeMountDirectoryIfEmpty(URL(fileURLWithPath: path))
        }

        if survivingEntries != journalEntries {
            saveJournalEntries(survivingEntries)
        }
        cleanupStaleMountDirectories()
        LocalWebDavServer.sweepOrphanedTempCaches()
    }

    /// Starts a loopback `LocalWebDavServer` for `backend` and mounts it into Finder under `mountsRootURL`.
    @discardableResult
    public func mount(
        deviceName: String,
        backend: any RemoteFileSystemBackend,
        rootPath: String = "/sdcard"
    ) async throws -> URL {
        let shouldUnmountPriorFirst: Bool = try state.withLock { s in
            if s.isTransitioning || s.mountState == .mounting {
                throw FinderMountError.mountFailed("挂载操作正在进行中")
            }
            s.isTransitioning = true
            return s.activeServer != nil || s.activeMountPoint != nil
        }

        if shouldUnmountPriorFirst {
            await unmountInternal(clearTransitionFlag: false)
        }

        let sanitized = Self.sanitizeDeviceName(deviceName)
        let mountPoint = mountsRootURL.appendingPathComponent(sanitized, isDirectory: true)
        let server = LocalWebDavServer(backend: backend, rootPath: rootPath)

        state.withLock { s in
            s.pendingServer = server
            s.pendingMountPoint = mountPoint
        }
        updateState(.mounting)

        let serverURL: URL
        do {
            try FileManager.default.createDirectory(at: mountPoint, withIntermediateDirectories: true)
            recordJournalEntry(mountPath: mountPoint.standardizedFileURL.path)
            serverURL = try await server.start()
        } catch {
            clearPendingAndTransition()
            server.stop()
            removeJournalEntry(mountPath: mountPoint.standardizedFileURL.path)
            removeMountDirectoryIfEmpty(mountPoint)
            let reason = error.localizedDescription
            updateState(.failed(reason))
            throw FinderMountError.mountFailed(reason)
        }

        do {
            let result = try await commandExecutor(
                "/sbin/mount_webdav",
                ["-S", "-v", sanitized, serverURL.absoluteString, mountPoint.path],
                Self.mountTimeoutSeconds
            )
            guard result.exitCode == 0 else {
                let detail = result.stderr.trimmingCharacters(in: .whitespacesAndNewlines)
                let msg = detail.isEmpty ? "mount_webdav 退出码 \(result.exitCode)" : detail
                clearPendingAndTransition()
                server.stop()
                removeJournalEntry(mountPath: mountPoint.standardizedFileURL.path)
                removeMountDirectoryIfEmpty(mountPoint)
                updateState(.failed(msg))
                throw FinderMountError.mountFailed(msg)
            }
        } catch let mountErr as FinderMountError {
            throw mountErr
        } catch {
            clearPendingAndTransition()
            if error is CancellationError {
                await forceUnmountPath(mountPoint.path)
            }
            server.stop()
            removeJournalEntry(mountPath: mountPoint.standardizedFileURL.path)
            removeMountDirectoryIfEmpty(mountPoint)
            let msg = error.localizedDescription
            updateState(.failed(msg))
            throw FinderMountError.mountFailed(msg)
        }

        let callback: (@Sendable (FinderMountState) -> Void)? = state.withLock { s in
            s.pendingServer = nil
            s.pendingMountPoint = nil
            s.activeServer = server
            s.activeMountPoint = mountPoint
            s.isTransitioning = false
            s.mountState = .mounted(mountPoint: mountPoint, serverURL: serverURL)
            return s.onStateChanged
        }
        Self.logger.info("Mounted Finder WebDAV volume '\(sanitized, privacy: .public)' at \(mountPoint.path, privacy: .public)")
        callback?(.mounted(mountPoint: mountPoint, serverURL: serverURL))
        return mountPoint
    }

    /// Gracefully unmounts the active (or pending) Finder WebDAV volume (falling back to `diskutil unmount force`),
    /// stops the loopback server, updates the journal, and removes stale empty mount directories.
    public func unmount() async {
        await unmountInternal(clearTransitionFlag: true)
    }

    private func unmountInternal(clearTransitionFlag: Bool) async {
        let (server, mountPoint): (LocalWebDavServer?, URL?) = state.withLock { s in
            let currentServer = s.activeServer ?? s.pendingServer
            let currentPoint = s.activeMountPoint ?? s.pendingMountPoint
            s.activeServer = nil
            s.activeMountPoint = nil
            s.pendingServer = nil
            s.pendingMountPoint = nil
            if clearTransitionFlag {
                s.isTransitioning = false
            }
            return (currentServer, currentPoint)
        }

        if let mountPoint {
            var unmounted = false
            do {
                let res = try await commandExecutor("/sbin/umount", [mountPoint.path], Self.unmountTimeoutSeconds)
                unmounted = (res.exitCode == 0)
            } catch {
                Self.logger.warning("umount failed for \(mountPoint.path, privacy: .public): \(error.localizedDescription, privacy: .public)")
            }

            if !unmounted {
                await forceUnmountPath(mountPoint.path)
            }
            removeJournalEntry(mountPath: mountPoint.standardizedFileURL.path)
        }

        server?.stop()

        if let mountPoint {
            removeMountDirectoryIfEmpty(mountPoint)
        }
        cleanupStaleMountDirectories()
        updateState(.unmounted)
    }

    /// Removes stale empty subdirectories under `mountsRootURL` that are not active mounted volumes.
    public func cleanupStaleMountDirectories() {
        let fm = FileManager.default
        guard fm.fileExists(atPath: mountsRootURL.path),
              let entries = try? fm.contentsOfDirectory(
                  at: mountsRootURL,
                  includingPropertiesForKeys: [.isDirectoryKey, .isVolumeKey],
                  options: []
              )
        else { return }

        let protectedPaths: Set<String> = state.withLock { s in
            var set = Set<String>()
            if let active = s.activeMountPoint?.standardizedFileURL.path { set.insert(active) }
            if let pending = s.pendingMountPoint?.standardizedFileURL.path { set.insert(pending) }
            return set
        }
        for entry in entries where entry.lastPathComponent != Self.journalFileName {
            if protectedPaths.contains(entry.standardizedFileURL.path) {
                continue
            }
            removeMountDirectoryIfEmpty(entry)
        }
    }

    // MARK: - Private Helpers

    private func clearPendingAndTransition() {
        state.withLock { s in
            s.pendingServer = nil
            s.pendingMountPoint = nil
            s.isTransitioning = false
        }
    }

    private func forceUnmountPath(_ path: String) async {
        do {
            let forced = try await commandExecutor(
                "/usr/sbin/diskutil",
                ["unmount", "force", path],
                Self.unmountTimeoutSeconds
            )
            if forced.exitCode != 0 {
                Self.logger.warning("diskutil unmount force returned \(forced.exitCode) for \(path, privacy: .public): \(forced.stderr, privacy: .public)")
            }
        } catch {
            Self.logger.warning("diskutil unmount force failed for \(path, privacy: .public): \(error.localizedDescription, privacy: .public)")
        }
    }

    private static func detachForceUnmountProcess(mountPath: String) {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/sbin/diskutil")
        process.arguments = ["unmount", "force", mountPath]
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        do {
            try process.run()
        } catch {
            logger.warning("Failed to detach Finder unmount for \(mountPath, privacy: .public): \(error.localizedDescription, privacy: .public)")
        }
    }

    private func recordJournalEntry(mountPath: String) {
        let pid = ProcessInfo.processInfo.processIdentifier
        var entries = loadJournalEntries().filter { $0.mountPath != mountPath }
        entries.append(MountJournalEntry(
            mountPath: mountPath,
            ownerPid: pid,
            createdAtMs: Int64(Date().timeIntervalSince1970 * 1000)
        ))
        saveJournalEntries(entries)
    }

    private func removeJournalEntry(mountPath: String) {
        let existing = loadJournalEntries()
        let filtered = existing.filter { $0.mountPath != mountPath }
        if filtered.count != existing.count {
            saveJournalEntries(filtered)
        }
    }

    private func loadJournalEntries() -> [MountJournalEntry] {
        guard let data = try? Data(contentsOf: journalURL),
              let entries = try? JSONDecoder().decode([MountJournalEntry].self, from: data)
        else {
            return []
        }
        return entries
    }

    private func saveJournalEntries(_ entries: [MountJournalEntry]) {
        let fm = FileManager.default
        if entries.isEmpty {
            try? fm.removeItem(at: journalURL)
            return
        }
        try? fm.createDirectory(at: mountsRootURL, withIntermediateDirectories: true)
        if let data = try? JSONEncoder().encode(entries) {
            try? data.write(to: journalURL, options: .atomic)
        }
    }

    private static func isProcessAlive(_ pid: Int32) -> Bool {
        guard pid > 0 else { return false }
        if Darwin.kill(pid, 0) == 0 { return true }
        return errno != ESRCH
    }

    private static func isLoopbackWebDavMount(atPath path: String) -> Bool {
        var fs = statfs()
        let rc: Int32 = statfs(path, &fs)
        guard rc == 0 else { return false }
        let fsType = withUnsafePointer(to: &fs.f_fstypename) { ptr in
            ptr.withMemoryRebound(to: CChar.self, capacity: Int(MFSTYPENAMELEN)) { String(cString: $0) }
        }
        let mntFrom = withUnsafePointer(to: &fs.f_mntfromname) { ptr in
            ptr.withMemoryRebound(to: CChar.self, capacity: Int(MAXPATHLEN)) { String(cString: $0) }
        }
        let mntOn = withUnsafePointer(to: &fs.f_mntonname) { ptr in
            ptr.withMemoryRebound(to: CChar.self, capacity: Int(MAXPATHLEN)) { String(cString: $0) }
        }
        let standardizedTarget = URL(fileURLWithPath: path).standardizedFileURL.path
        let standardizedMntOn = URL(fileURLWithPath: mntOn).standardizedFileURL.path
        return fsType.lowercased() == "webdav"
            && mntFrom.contains("127.0.0.1")
            && standardizedMntOn == standardizedTarget
    }

    private func updateState(_ next: FinderMountState) {
        let callback: (@Sendable (FinderMountState) -> Void)? = state.withLock { s in
            s.mountState = next
            return s.onStateChanged
        }
        callback?(next)
    }

    private func removeMountDirectoryIfEmpty(_ url: URL) {
        let fm = FileManager.default
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: url.path, isDirectory: &isDir), isDir.boolValue else { return }

        // Never delete a directory that is currently an active volume mount point.
        if let values = try? url.resourceValues(forKeys: [.isVolumeKey]), values.isVolume == true {
            return
        }
        guard let children = try? fm.contentsOfDirectory(atPath: url.path), children.isEmpty else {
            return
        }
        try? fm.removeItem(at: url)
    }
}
