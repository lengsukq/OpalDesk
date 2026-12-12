import Foundation
import CryptoKit
import os
import Darwin

// MARK: - Errors & Progress Models

public enum RemoteFileBrowserError: Error, Sendable, Equatable, LocalizedError {
    case notConnected
    case requestTimedOut(op: String, requestId: Int)
    case remoteError(op: String, message: String)
    case invalidResponse(String)
    case transferAborted(transferId: UInt32, reason: String)
    case localFileError(String)
    case cancelled

    public var errorDescription: String? {
        switch self {
        case .notConnected:
            return "未连接到 Android 设备，无法执行文件操作"
        case let .requestTimedOut(op, requestId):
            return "远端文件操作超时（\(op), #\(requestId)）"
        case let .remoteError(op, message):
            let detail = message.isEmpty ? "远端拒绝或执行失败" : message
            return "远端文件操作失败（\(op)）：\(detail)"
        case .invalidResponse(let detail):
            return "远端响应格式无效：\(detail)"
        case let .transferAborted(transferId, reason):
            return "文件拉取已中止（#\(transferId)）：\(reason)"
        case .localFileError(let detail):
            return "本地文件读写失败：\(detail)"
        case .cancelled:
            return "操作已取消"
        }
    }

}

public struct RemoteFilePullProgress: Sendable, Equatable, Identifiable {
    public var id: UInt32 { transferId }
    public let transferId: UInt32
    public let remotePath: String
    public let localURL: URL
    public let totalBytes: Int64
    public let receivedBytes: Int64

    public var fractionCompleted: Double {
        guard totalBytes > 0 else { return receivedBytes > 0 ? 1.0 : 0.0 }
        return min(max(Double(receivedBytes) / Double(totalBytes), 0.0), 1.0)
    }

    public init(
        transferId: UInt32,
        remotePath: String,
        localURL: URL,
        totalBytes: Int64,
        receivedBytes: Int64
    ) {
        self.transferId = transferId
        self.remotePath = remotePath
        self.localURL = localURL
        self.totalBytes = totalBytes
        self.receivedBytes = receivedBytes
    }
}

/// Snapshot of an existing regular file explicitly selected for replacement.
/// Never infer consent from a file that appeared while a job was queued.
public struct DownloadReplacement: Sendable, Equatable {
    private let path: URL
    private let inode: UInt64
    private let volume: UInt64
    private let size: UInt64
    private let modified: Date

    public init?(destination: URL) {
        guard let a = try? FileManager.default.attributesOfItem(atPath: destination.path),
              a[.type] as? FileAttributeType == .typeRegular,
              let inode = a[.systemFileNumber] as? NSNumber,
              let volume = a[.systemNumber] as? NSNumber,
              let size = a[.size] as? NSNumber,
              let modified = a[.modificationDate] as? Date else { return nil }
        self.path = destination.standardizedFileURL
        self.inode = inode.uint64Value
        self.volume = volume.uint64Value
        self.size = size.uint64Value
        self.modified = modified
    }

    public func matches(_ destination: URL) -> Bool {
        self == DownloadReplacement(destination: destination)
    }
}

// MARK: - RemoteFileBrowserClient

/// Async request-response client for Android remote filesystem browsing (`0x33`/`0x1B`),
/// streaming file pulls (`0x1C`) into atomic `.part` files, and wireless APK installation (`0x34`/`0x1D`).
public final class RemoteFileBrowserClient: Sendable {
    private static let logger = Logger(subsystem: "io.github.lengsukq.opaldesk.mac", category: "companion.file")
    private static let maxPullFileBytes: Int64 = 4 * 1024 * 1024 * 1024 // 4 GiB safety cap
    // Every device owns a different IO queue. Serialize only final publication,
    // never network reads or hashing, so two confirmed replacements cannot race.
    private static let publicationLock = NSLock()

    private static func publish(_ pull: PendingPull) throws {
        try publicationLock.withLock {
            if let replacement = pull.replacement, replacement.matches(pull.destinationURL) {
                _ = try FileManager.default.replaceItemAt(pull.destinationURL, withItemAt: pull.partURL)
            } else {
                // Atomic no-clobber even if another process creates the file
                // between the check and the move. The part is a sibling.
                let result = pull.partURL.withUnsafeFileSystemRepresentation { source in
                    pull.destinationURL.withUnsafeFileSystemRepresentation { target in
                        guard let source, let target else { return Int32(-1) }
                        return renamex_np(source, target, UInt32(RENAME_EXCL))
                    }
                }
                if result != 0 {
                    let code = errno
                    throw NSError(domain: NSPOSIXErrorDomain, code: Int(code))
                }
            }
        }
    }

    private struct PendingRequest {
        let op: String
        let continuation: CheckedContinuation<FileOpResponsePayload, Error>
        let timeoutTask: Task<Void, Never>
    }

    /// Mutable disk/transfer state for an active pull.
    /// File handle operations execute strictly on `pullIOQueue`; lifecycle completion runs under `state` lock.
    private final class PendingPull: @unchecked Sendable {
        let transferId: UInt32
        let requestId: Int
        let remotePath: String
        let destinationURL: URL
        let partURL: URL
        let resumable: Bool
        let resumeOffset: Int64
        let resumeTotal: Int64?
        let requiredTotal: Int64?
        let replacement: DownloadReplacement?
        let sender: @Sendable (OpalCastFrame) -> Bool
        let onProgress: (@Sendable (RemoteFilePullProgress) -> Void)?

        // Protected by parent `state` lock
        var continuation: CheckedContinuation<URL, Error>?
        var watchdogTask: Task<Void, Never>?
        var lastActivityNs: UInt64
        var isFinished: Bool = false

        // Accessed exclusively on serial `pullIOQueue`
        var expectedTotalSize: Int64 = -1
        var receivedBytes: Int64 = 0
        var fileHandle: FileHandle?
        var hasCreatedPartFile: Bool = false
        var resumeConfirmed = false

        init(
            transferId: UInt32,
            requestId: Int,
            remotePath: String,
            destinationURL: URL,
            partURL: URL,
            resumable: Bool,
            resumeOffset: Int64,
            resumeTotal: Int64?,
            requiredTotal: Int64?,
            replacement: DownloadReplacement?,
            sender: @escaping @Sendable (OpalCastFrame) -> Bool,
            onProgress: (@Sendable (RemoteFilePullProgress) -> Void)?
        ) {
            self.transferId = transferId
            self.requestId = requestId
            self.remotePath = remotePath
            self.destinationURL = destinationURL
            self.partURL = partURL
            self.resumable = resumable
            self.resumeOffset = resumeOffset
            self.resumeTotal = resumeTotal
            self.requiredTotal = requiredTotal
            self.replacement = replacement
            self.sender = sender
            self.receivedBytes = resumeOffset
            self.hasCreatedPartFile = resumeOffset > 0
            self.onProgress = onProgress
            self.lastActivityNs = DispatchTime.now().uptimeNanoseconds
        }
    }

    private struct MutableState {
        var sendFrame: (@Sendable (OpalCastFrame) -> Bool)?
        var nextRequestId: Int = 1
        var nextTransferId: UInt32 = 1
        var nextInstallId: Int = 1
        var pendingRequests: [Int: PendingRequest] = [:]
        var pullRequestToTransfer: [Int: UInt32] = [:]
        var activePulls: [UInt32: PendingPull] = [:]
        var activeApkInstalls: [Int: AsyncThrowingStream<ApkInstallStatusPayload, Error>.Continuation] = [:]
    }

    private let defaultTimeoutSeconds: Double
    // Scoped clients may be replaced on the same physical transport. Allocate
    // globally increasing wire IDs so delayed responses cannot satisfy a new client.
    private static let scopedIDs = OSAllocatedUnfairLock(initialState: UInt32(1_000_000))
    private let uniqueRequestIDs: Bool
    private func nextScopedID() -> UInt32 {
        Self.scopedIDs.withLock { next in
            let result = next
            next = next >= UInt32(Int32.max) ? 1_000_000 : next + 1
            return result
        }
    }
    private let storageScanTimeoutSeconds: Double
    private let pullIOQueue = DispatchQueue(label: "io.github.lengsukq.opaldesk.mac.file-pull-io", qos: .utility)
    private let state = OSAllocatedUnfairLock(initialState: MutableState())

    /// Exposed internally for deterministic leak/eviction verification in unit tests.
    var pendingRequestCount: Int {
        state.withLock { $0.pendingRequests.count }
    }

    var activePullCount: Int {
        state.withLock { $0.activePulls.count }
    }

    var activeApkInstallCount: Int {
        state.withLock { $0.activeApkInstalls.count }
    }

    public init(
        defaultTimeoutSeconds: Double = 30.0,
        storageScanTimeoutSeconds: Double = 120.0,
        uniqueRequestIDs: Bool = false,
        sendFrame: (@Sendable (OpalCastFrame) -> Bool)? = nil
    ) {
        self.uniqueRequestIDs = uniqueRequestIDs
        self.defaultTimeoutSeconds = max(0.05, defaultTimeoutSeconds)
        self.storageScanTimeoutSeconds = max(self.defaultTimeoutSeconds, storageScanTimeoutSeconds)
        self.state.withLock { $0.sendFrame = sendFrame }
    }

    deinit {
        handleSessionDisconnected(reason: "客户端已释放")
    }

    public func setFrameSender(_ sender: (@Sendable (OpalCastFrame) -> Bool)?) {
        state.withLock { $0.sendFrame = sender }
    }

    // MARK: - Remote File Operations (0x33 -> 0x1B)

    public func prepareUpload(path: String, transferID: UInt32, token: String, size: Int64,
                              hash: String) async throws -> FileUploadPreparation {
            let response = try await performFileOp(timeout: max(defaultTimeoutSeconds, 120)) { requestID in
                FileOpRequestPayload(requestId: requestID, op: .uploadPrepare, path: path,
                    newPath: "\(token):\(size):\(hash)", transferId: Int(transferID))
            }
            if response.op == "upload_complete", response.totalSize == size, !response.path.isEmpty {
                return .completed(path: response.path)
            }
            let offset = response.totalSize
            guard response.op == "upload_prepare", offset >= 0, offset <= size else {
                throw RemoteFileBrowserError.invalidResponse("Invalid upload preparation")
            }
            return .resume(offset: offset)
    }

    public func listDirectory(path: String = "/sdcard") async throws -> [RemoteFileEntryPayload] {
        let response = try await performFileOp(timeout: defaultTimeoutSeconds) { reqId in
            FileOpRequestPayload.list(requestId: reqId, path: path)
        }
        return response.entries
    }

    public func stat(path: String) async throws -> FileOpResponsePayload {
        try await performFileOp(timeout: defaultTimeoutSeconds) { reqId in
            FileOpRequestPayload.stat(requestId: reqId, path: path)
        }
    }

    public func delete(path: String) async throws {
        _ = try await performFileOp(timeout: defaultTimeoutSeconds) { reqId in
            FileOpRequestPayload.delete(requestId: reqId, path: path)
        }
    }

    public func rename(from oldPath: String, to newPath: String) async throws {
        _ = try await performFileOp(timeout: defaultTimeoutSeconds) { reqId in
            FileOpRequestPayload.rename(requestId: reqId, path: oldPath, newPath: newPath)
        }
    }

    public func makeDirectory(path: String) async throws {
        _ = try await performFileOp(timeout: defaultTimeoutSeconds) { reqId in
            FileOpRequestPayload.mkdir(requestId: reqId, path: path)
        }
    }

    public func scanStorage(path: String = "/sdcard", maxDepth: Int? = nil) async throws -> RemoteStorageSummaryPayload {
        let response = try await performFileOp(timeout: storageScanTimeoutSeconds) { reqId in
            FileOpRequestPayload.storageScan(requestId: reqId, path: path, maxDepth: maxDepth)
        }
        guard let storage = response.storage else {
            throw RemoteFileBrowserError.invalidResponse("storage_scan 响应缺少 storage 字段")
        }
        return storage
    }

    public func fetchThumbnail(path: String) async throws -> Data {
        let response = try await performFileOp(timeout: defaultTimeoutSeconds) { reqId in
            FileOpRequestPayload.thumbnail(requestId: reqId, path: path)
        }
        guard let data = response.thumbnailData else {
            throw RemoteFileBrowserError.invalidResponse("thumbnail 响应缺少有效图片数据")
        }
        return data
    }

    // MARK: - Streaming File Pull (0x33 pull -> 0x1B ack + 0x1C chunks)

    /// Downloads a remote file from Android into a sibling `.part` file and atomically renames it to `destinationURL`.
    @discardableResult
    public func pullFile(
        remotePath: String,
        toLocalURL destinationURL: URL,
        checkpointURL: URL? = nil,
        expectedResumeSize: Int64? = nil,
        requiredTotal: Int64? = nil,
        replacement: DownloadReplacement? = nil,
        onProgress: (@Sendable (RemoteFilePullProgress) -> Void)? = nil
    ) async throws -> URL {
        guard destinationURL.isFileURL else {
            throw RemoteFileBrowserError.localFileError("目标路径必须是本地文件 URL")
        }
        var isDir: ObjCBool = false
        let destinationExisted = FileManager.default.fileExists(atPath: destinationURL.path, isDirectory: &isDir)
        if destinationExisted && isDir.boolValue {
            throw RemoteFileBrowserError.localFileError("目标路径是目录而非文件：\(destinationURL.lastPathComponent)")
        }

        let (requestId, transferId, sender): (Int, UInt32, (@Sendable (OpalCastFrame) -> Bool)?) = state.withLock { s in
            let reqId = uniqueRequestIDs ? Int(nextScopedID()) : s.nextRequestId
            s.nextRequestId += 1
            let tid = uniqueRequestIDs ? nextScopedID() : s.nextTransferId
            s.nextTransferId &+= 1
            if s.nextTransferId == 0 { s.nextTransferId = 1 }
            return (reqId, tid, s.sendFrame)
        }

        guard let sender else {
            throw RemoteFileBrowserError.notConnected
        }

        let partName = ".\(destinationURL.lastPathComponent).\(UUID().uuidString).part"
        let partURL = checkpointURL ?? destinationURL.deletingLastPathComponent().appendingPathComponent(partName)
        guard partURL.isFileURL, partURL.standardizedFileURL != destinationURL.standardizedFileURL,
              partURL.deletingLastPathComponent().standardizedFileURL == destinationURL.deletingLastPathComponent().standardizedFileURL else {
            throw RemoteFileBrowserError.localFileError("Invalid checkpoint path")
        }
        var offset: Int64 = 0
        var prefix = ""
        if checkpointURL != nil, FileManager.default.fileExists(atPath: partURL.path) {
            let values = try partURL.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
            guard values.isRegularFile == true, values.isSymbolicLink != true,
                  let size = values.fileSize, size >= 0 else {
                throw RemoteFileBrowserError.localFileError("Invalid download checkpoint")
            }
            if size > 0 {
                guard let total = expectedResumeSize, Int64(size) <= total,
                      total <= Self.maxPullFileBytes else {
                    throw RemoteFileBrowserError.localFileError("Invalid download checkpoint")
                }
                offset = Int64(size)
                let handle = try FileHandle(forReadingFrom: partURL)
                defer { try? handle.close() }
                var digest = SHA256()
                var remaining = offset
                while remaining > 0 {
                    try Task.checkCancellation()
                    let data = try handle.read(upToCount: Int(min(remaining, 256 * 1024))) ?? Data()
                    guard !data.isEmpty else { throw RemoteFileBrowserError.localFileError("Checkpoint changed") }
                    digest.update(data: data)
                    remaining -= Int64(data.count)
                }
                prefix = digest.finalize().map { String(format: "%02x", $0) }.joined()
            }
        }
        let pull = PendingPull(
            transferId: transferId,
            requestId: requestId,
            remotePath: remotePath,
            destinationURL: destinationURL,
            partURL: partURL,
            resumable: checkpointURL != nil,
            resumeOffset: offset,
            resumeTotal: offset > 0 ? expectedResumeSize : nil,
            requiredTotal: requiredTotal,
            replacement: requiredTotal != nil || (expectedResumeSize == nil && offset == 0) ? replacement : nil,
            sender: sender,
            onProgress: onProgress
        )

        let requestFrame: OpalCastFrame
        do {
            let request = offset > 0
                ? FileOpRequestPayload(requestId: requestId, op: .pullResume, path: remotePath,
                    newPath: "\(offset):\(expectedResumeSize ?? 0):\(prefix)", transferId: Int(transferId))
                : .pull(requestId: requestId, path: remotePath, transferId: Int(transferId))
            requestFrame = try OpalCastFrame.fileOpRequest(request)
        } catch {
            throw RemoteFileBrowserError.invalidResponse(error.localizedDescription)
        }

        let inactivityTimeoutNs = UInt64(defaultTimeoutSeconds * 1_000_000_000)

        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<URL, Error>) in
                let watchdog = Task.detached(priority: .utility) { [weak self] in
                    let pollIntervalNs = min(max(inactivityTimeoutNs / 4, 25_000_000), 1_000_000_000)
                    while !Task.isCancelled {
                        do {
                            try await Task.sleep(nanoseconds: pollIntervalNs)
                        } catch {
                            return
                        }
                        guard let self, !Task.isCancelled else { return }
                        let timedOut: Bool = self.state.withLock { s in
                            guard let active = s.activePulls[transferId], !active.isFinished else { return false }
                            let nowNs = DispatchTime.now().uptimeNanoseconds
                            return nowNs >= active.lastActivityNs && (nowNs - active.lastActivityNs) >= inactivityTimeoutNs
                        }
                        if timedOut {
                            self.failPull(
                                transferId: transferId,
                                error: .requestTimedOut(op: FileOpKind.pull.rawValue, requestId: requestId)
                            )
                            return
                        }
                    }
                }

                let registered: Bool = state.withLock { s in
                    if Task.isCancelled {
                        return false
                    }
                    pull.continuation = continuation
                    pull.watchdogTask = watchdog
                    s.activePulls[transferId] = pull
                    s.pullRequestToTransfer[requestId] = transferId
                    return true
                }

                guard registered else {
                    watchdog.cancel()
                    continuation.resume(throwing: RemoteFileBrowserError.cancelled)
                    return
                }

                if !sender(requestFrame) {
                    failPull(transferId: transferId, error: .notConnected)
                }
            }
        } onCancel: { [weak self] in
            self?.failPull(transferId: transferId, error: .cancelled)
        }
    }

    // MARK: - Wireless APK Installation Status Stream (0x34 -> 0x1D)

    /// Sends `0x34 APK_INSTALL_REQUEST` and streams real-time `0x1D APK_INSTALL_STATUS` updates until
    /// reaching a terminal stage (`succeeded` / `failed`) or transport disconnection.
    public func requestApkInstall(
        filePath: String,
        format: OpalCastApkFormat,
        replaceExisting: Bool = true,
        allowDowngrade: Bool = false
    ) -> AsyncThrowingStream<ApkInstallStatusPayload, Error> {
        AsyncThrowingStream { continuation in
            let (installId, sender): (Int, (@Sendable (OpalCastFrame) -> Bool)?) = state.withLock { s in
                let id = uniqueRequestIDs ? Int(nextScopedID()) : s.nextInstallId
                s.nextInstallId += 1
                s.activeApkInstalls[id] = continuation
                return (id, s.sendFrame)
            }

            continuation.onTermination = { [weak self] _ in
                self?.state.withLock { _ = $0.activeApkInstalls.removeValue(forKey: installId) }
            }

            guard let sender else {
                let removed = state.withLock { $0.activeApkInstalls.removeValue(forKey: installId) }
                removed?.finish(throwing: RemoteFileBrowserError.notConnected)
                return
            }

            let payload = ApkInstallRequestPayload(
                installId: installId,
                filePath: filePath,
                format: format,
                replaceExisting: replaceExisting,
                allowDowngrade: allowDowngrade
            )

            let frame: OpalCastFrame
            do {
                frame = try OpalCastFrame.apkInstallRequest(payload)
            } catch {
                let removed = state.withLock { $0.activeApkInstalls.removeValue(forKey: installId) }
                removed?.finish(throwing: RemoteFileBrowserError.invalidResponse(error.localizedDescription))
                return
            }

            if !sender(frame) {
                let removed = state.withLock { $0.activeApkInstalls.removeValue(forKey: installId) }
                removed?.finish(throwing: RemoteFileBrowserError.notConnected)
            }
        }
    }

    // MARK: - Inbound Downlink Frame Handlers

    /// Processes an inbound `0x1B FILE_OP_RESPONSE` frame from Android.
    public func handleFileOpResponse(_ response: FileOpResponsePayload) {
        // Check if this response belongs to an in-flight pull handshake.
        let pullTransferId: UInt32? = state.withLock { s in
            guard let tid = s.pullRequestToTransfer.removeValue(forKey: response.requestId) else {
                return nil
            }
            if response.ok, let pull = s.activePulls[tid] {
                pull.lastActivityNs = DispatchTime.now().uptimeNanoseconds
            }
            return tid
        }

        if let pullTransferId {
            if !response.ok {
                failPull(
                    transferId: pullTransferId,
                    error: .remoteError(op: response.op.isEmpty ? FileOpKind.pull.rawValue : response.op, message: response.error)
                )
            } else if response.totalSize >= 0 {
                let pull = state.withLock { $0.activePulls[pullTransferId] }
                if let pull {
                    let announcedSize = response.totalSize
                    pullIOQueue.async {
                        if let required = pull.requiredTotal, required != announcedSize {
                            self.failPull(transferId: pull.transferId, error: .invalidResponse("File invitation size changed"))
                            return
                        }
                        if pull.resumeOffset > 0 {
                            guard response.op == FileOpKind.pullResume.rawValue,
                                  announcedSize == pull.resumeTotal else {
                                self.failPull(transferId: pull.transferId, error: .invalidResponse("Resume not confirmed"))
                                return
                            }
                            pull.resumeConfirmed = true
                        }
                        if pull.expectedTotalSize < 0 {
                            pull.expectedTotalSize = announcedSize
                        }
                    }
                }
            }
            return
        }

        // Standard request-response continuation resolution.
        let pending = state.withLock { $0.pendingRequests.removeValue(forKey: response.requestId) }
        guard let pending else { return }
        pending.timeoutTask.cancel()
        if response.ok {
            pending.continuation.resume(returning: response)
        } else {
            pending.continuation.resume(throwing: RemoteFileBrowserError.remoteError(
                op: response.op.isEmpty ? pending.op : response.op,
                message: response.error
            ))
        }
    }

    /// Processes an inbound `0x1C FILE_PULL_CHUNK` frame from Android on the serial file I/O queue.
    public func handleFilePullChunk(_ chunk: FilePullChunkPayload) {
        let pull: PendingPull? = state.withLock { s in
            guard let active = s.activePulls[chunk.transferId], !active.isFinished else {
                return nil
            }
            active.lastActivityNs = DispatchTime.now().uptimeNanoseconds
            return active
        }
        guard let pull else { return }

        pullIOQueue.async { [weak self] in
            guard let self else { return }
            self.processPullChunkOnIOQueue(chunk, pull: pull)
        }
    }

    /// Processes an inbound `0x1D APK_INSTALL_STATUS` frame from Android.
    public func handleApkInstallStatus(_ status: ApkInstallStatusPayload) {
        let continuation: AsyncThrowingStream<ApkInstallStatusPayload, Error>.Continuation? = state.withLock { s in
            if status.isTerminal {
                return s.activeApkInstalls.removeValue(forKey: status.installId)
            }
            return s.activeApkInstalls[status.installId]
        }
        guard let continuation else { return }
        continuation.yield(status)
        if status.isTerminal {
            continuation.finish()
        }
    }

    /// Fails all in-flight RPCs, aborts active pulls (cleaning `.part` files), and terminates APK install streams.
    /// Pass `synchronousFileCleanup: true` during app termination so `.part` handles are closed and unlinked before exit.
    public func handleSessionDisconnected(
        reason: String = "连接已断开",
        synchronousFileCleanup: Bool = false
    ) {
        let (requests, pulls, installs): (
            [PendingRequest],
            [PendingPull],
            [AsyncThrowingStream<ApkInstallStatusPayload, Error>.Continuation]
        ) = state.withLock { s in
            let reqs = Array(s.pendingRequests.values)
            s.pendingRequests.removeAll()
            s.pullRequestToTransfer.removeAll()

            let activePullList = Array(s.activePulls.values)
            s.activePulls.removeAll()
            for pull in activePullList {
                pull.isFinished = true
            }

            let installList = Array(s.activeApkInstalls.values)
            s.activeApkInstalls.removeAll()
            return (reqs, activePullList, installList)
        }

        for req in requests {
            req.timeoutTask.cancel()
            req.continuation.resume(throwing: RemoteFileBrowserError.notConnected)
        }

        for pull in pulls {
            pull.watchdogTask?.cancel()
            let cont = pull.continuation
            pull.continuation = nil
            if synchronousFileCleanup {
                pullIOQueue.sync {
                    Self.cleanupPullFileOnIOQueue(pull, preserve: pull.resumable)
                }
                cont?.resume(throwing: RemoteFileBrowserError.notConnected)
            } else {
                pullIOQueue.async {
                    Self.cleanupPullFileOnIOQueue(pull, preserve: pull.resumable)
                    cont?.resume(throwing: RemoteFileBrowserError.notConnected)
                }
            }
        }

        for install in installs {
            install.finish(throwing: RemoteFileBrowserError.notConnected)
        }
    }

    // MARK: - Private Request & Pull Internals

    private func performFileOp(
        timeout: Double,
        buildPayload: (Int) -> FileOpRequestPayload
    ) async throws -> FileOpResponsePayload {
        let (requestId, sender): (Int, (@Sendable (OpalCastFrame) -> Bool)?) = state.withLock { s in
            let id = uniqueRequestIDs ? Int(nextScopedID()) : s.nextRequestId
            s.nextRequestId += 1
            return (id, s.sendFrame)
        }

        guard let sender else {
            throw RemoteFileBrowserError.notConnected
        }

        let payload = buildPayload(requestId)
        let opName = payload.op.rawValue
        let frame: OpalCastFrame
        do {
            frame = try OpalCastFrame.fileOpRequest(payload)
        } catch {
            throw RemoteFileBrowserError.invalidResponse(error.localizedDescription)
        }

        let timeoutNs = UInt64(max(timeout, 0.05) * 1_000_000_000)

        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<FileOpResponsePayload, Error>) in
                let timeoutTask = Task.detached(priority: .utility) { [weak self] in
                    do {
                        try await Task.sleep(nanoseconds: timeoutNs)
                    } catch {
                        return
                    }
                    guard !Task.isCancelled, let self else { return }
                    let expired = self.state.withLock { $0.pendingRequests.removeValue(forKey: requestId) }
                    expired?.continuation.resume(throwing: RemoteFileBrowserError.requestTimedOut(
                        op: opName,
                        requestId: requestId
                    ))
                }

                let inserted: Bool = state.withLock { s in
                    if Task.isCancelled { return false }
                    s.pendingRequests[requestId] = PendingRequest(
                        op: opName,
                        continuation: continuation,
                        timeoutTask: timeoutTask
                    )
                    return true
                }

                guard inserted else {
                    timeoutTask.cancel()
                    continuation.resume(throwing: RemoteFileBrowserError.cancelled)
                    return
                }

                if !sender(frame) {
                    if let removed = state.withLock({ $0.pendingRequests.removeValue(forKey: requestId) }) {
                        removed.timeoutTask.cancel()
                        removed.continuation.resume(throwing: RemoteFileBrowserError.notConnected)
                    }
                }
            }
        } onCancel: { [weak self] in
            guard let self else { return }
            if let cancelled = self.state.withLock({ $0.pendingRequests.removeValue(forKey: requestId) }) {
                cancelled.timeoutTask.cancel()
                cancelled.continuation.resume(throwing: RemoteFileBrowserError.cancelled)
            }
        }
    }

    private func processPullChunkOnIOQueue(_ chunk: FilePullChunkPayload, pull: PendingPull) {
        let stillActive: Bool = state.withLock { s in
            guard let current = s.activePulls[pull.transferId], current === pull, !current.isFinished else {
                return false
            }
            return true
        }
        guard stillActive else { return }

        if let required = pull.requiredTotal, !chunk.chunkFlags.contains(.abort), chunk.totalSize != required {
            Self.cleanupPullFileOnIOQueue(pull)
            completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.invalidResponse("File invitation size changed")))
            return
        }

        if pull.resumeOffset > 0 && (!pull.resumeConfirmed || chunk.totalSize != pull.resumeTotal) && !chunk.chunkFlags.contains(.abort) {
            Self.cleanupPullFileOnIOQueue(pull)
            completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.invalidResponse("Resume confirmation missing or size changed")))
            return
        }

        if chunk.chunkFlags.contains(.abort) {
            let reason = chunk.abortErrorMessage ?? "远端中止文件传输"
            Self.cleanupPullFileOnIOQueue(pull)
            completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.transferAborted(
                transferId: pull.transferId,
                reason: reason
            )))
            return
        }

        if chunk.chunkFlags.contains(.start) {
            if chunk.totalSize >= 0 {
                pull.expectedTotalSize = chunk.totalSize
            }
            if pull.expectedTotalSize > Self.maxPullFileBytes {
                Self.cleanupPullFileOnIOQueue(pull)
                completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.invalidResponse(
                    "文件大小超过安全上限（\(pull.expectedTotalSize) 字节）"
                )))
                return
            }
            do {
                try ensurePartFileOpenOnIOQueue(pull)
            } catch {
                Self.cleanupPullFileOnIOQueue(pull)
                completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.localFileError(
                    error.localizedDescription
                )))
                return
            }
        }

        if chunk.chunkFlags.contains(.data) || (!chunk.data.isEmpty && !chunk.chunkFlags.contains(.abort)) {
            if !chunk.data.isEmpty {
                let projected = pull.receivedBytes + Int64(chunk.data.count)
                if projected > Self.maxPullFileBytes
                    || (pull.expectedTotalSize >= 0 && projected > pull.expectedTotalSize)
                {
                    Self.cleanupPullFileOnIOQueue(pull)
                    completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.invalidResponse(
                        "接收字节数（\(projected)）超过声明的文件大小（\(pull.expectedTotalSize)）"
                    )))
                    return
                }
                do {
                    try ensurePartFileOpenOnIOQueue(pull)
                    try pull.fileHandle?.write(contentsOf: chunk.data)
                    pull.receivedBytes = projected
                    if !chunk.chunkFlags.contains(.end) {
                        _ = sendPullControl(pull, op: .pullCredit, bytes: chunk.data.count)
                    }
                } catch {
                    Self.cleanupPullFileOnIOQueue(pull)
                    completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.localFileError(
                        error.localizedDescription
                    )))
                    return
                }

                let reportedTotal = pull.expectedTotalSize >= 0 ? pull.expectedTotalSize : pull.receivedBytes
                pull.onProgress?(RemoteFilePullProgress(
                    transferId: pull.transferId,
                    remotePath: pull.remotePath,
                    localURL: pull.destinationURL,
                    totalBytes: reportedTotal,
                    receivedBytes: pull.receivedBytes
                ))
            }
        }

        if chunk.chunkFlags.contains(.end) {
            do {
                try ensurePartFileOpenOnIOQueue(pull)
                if let handle = pull.fileHandle {
                    do {
                        try handle.synchronize()
                    } catch {
                        Self.logger.warning("fsync warning on \(pull.partURL.lastPathComponent, privacy: .public): \(error.localizedDescription, privacy: .public)")
                    }
                    try handle.close()
                    pull.fileHandle = nil
                }

                if pull.expectedTotalSize >= 0 && pull.receivedBytes != pull.expectedTotalSize {
                    Self.cleanupPullFileOnIOQueue(pull)
                    completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.invalidResponse(
                        "文件大小不匹配：预期 \(pull.expectedTotalSize) 字节，实际接收 \(pull.receivedBytes) 字节"
                    )))
                    return
                }

                // Claim completion before publishing the destination, so a
                // racing timeout/disconnect cannot report failure after rename.
                guard let finished = takeFinishedPull(transferId: pull.transferId) else { return }
                let cont = finished.continuation
                finished.continuation = nil
                do {
                    try Self.publish(pull)
                    _ = sendPullControl(pull, op: .pullComplete)
                    let finalSize = max(pull.expectedTotalSize, pull.receivedBytes)
                    pull.onProgress?(RemoteFilePullProgress(
                        transferId: pull.transferId, remotePath: pull.remotePath,
                        localURL: pull.destinationURL, totalBytes: finalSize, receivedBytes: finalSize))
                    cont?.resume(returning: pull.destinationURL)
                } catch {
                    Self.cleanupPullFileOnIOQueue(pull)
                    _ = sendPullControl(pull, op: .pullCancel)
                    cont?.resume(throwing: RemoteFileBrowserError.localFileError(error.localizedDescription))
                }
            } catch {
                Self.cleanupPullFileOnIOQueue(pull)
                completePull(transferId: pull.transferId, result: .failure(RemoteFileBrowserError.localFileError(
                    error.localizedDescription
                )))
            }
        }
    }

    private func ensurePartFileOpenOnIOQueue(_ pull: PendingPull) throws {
        if pull.fileHandle != nil { return }
        let fm = FileManager.default
        let parentDir = pull.partURL.deletingLastPathComponent()
        try fm.createDirectory(at: parentDir, withIntermediateDirectories: true)
        if pull.resumeOffset > 0 {
            let values = try pull.partURL.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
            guard values.isRegularFile == true, values.isSymbolicLink != true,
                  Int64(values.fileSize ?? -1) == pull.resumeOffset else {
                throw RemoteFileBrowserError.localFileError("Checkpoint changed")
            }
            let handle = try FileHandle(forWritingTo: pull.partURL)
            try handle.seek(toOffset: UInt64(pull.resumeOffset))
            pull.fileHandle = handle
            return
        }
        if fm.fileExists(atPath: pull.partURL.path) {
            try fm.removeItem(at: pull.partURL)
        }
        guard fm.createFile(atPath: pull.partURL.path, contents: nil) else {
            throw RemoteFileBrowserError.localFileError("无法创建临时文件：\(pull.partURL.lastPathComponent)")
        }
        pull.hasCreatedPartFile = true
        pull.fileHandle = try FileHandle(forWritingTo: pull.partURL)
    }

    private func sendPullControl(_ pull: PendingPull, op: FileOpKind, bytes: Int = 0) -> Bool {
        guard let frame = try? OpalCastFrame.fileOpRequest(.init(requestId: 0, op: op, path: "", newPath: String(bytes), transferId: Int(pull.transferId))) else { return false }
        return pull.sender(frame)
    }

    private func failPull(transferId: UInt32, error: RemoteFileBrowserError) {
        let removed: PendingPull? = state.withLock { s in
            guard let pull = s.activePulls.removeValue(forKey: transferId), !pull.isFinished else {
                return nil
            }
            pull.isFinished = true
            s.pullRequestToTransfer.removeValue(forKey: pull.requestId)
            return pull
        }
        guard let removed else { return }
        _ = sendPullControl(removed, op: .pullCancel)
        removed.watchdogTask?.cancel()
        let cont = removed.continuation
        removed.continuation = nil
        pullIOQueue.async {
            let preserve: Bool
            switch error {
            case .notConnected, .requestTimedOut: preserve = removed.resumable
            default: preserve = false
            }
            Self.cleanupPullFileOnIOQueue(removed, preserve: preserve)
            cont?.resume(throwing: error)
        }
    }

    private func completePull(transferId: UInt32, result: Result<URL, Error>) {
        guard let removed = takeFinishedPull(transferId: transferId) else { return }
        if case .failure = result { _ = sendPullControl(removed, op: .pullCancel) }
        let cont = removed.continuation
        removed.continuation = nil
        cont?.resume(with: result)
    }

    private func takeFinishedPull(transferId: UInt32) -> PendingPull? {
        let removed: PendingPull? = state.withLock { s in
            guard let pull = s.activePulls.removeValue(forKey: transferId), !pull.isFinished else {
                return nil
            }
            pull.isFinished = true
            s.pullRequestToTransfer.removeValue(forKey: pull.requestId)
            return pull
        }
        removed?.watchdogTask?.cancel()
        return removed
    }

    private static func cleanupPullFileOnIOQueue(_ pull: PendingPull, preserve: Bool = false) {
        if let handle = pull.fileHandle {
            do {
                try handle.close()
            } catch {
                logger.warning("Failed to close pull temp handle: \(error.localizedDescription, privacy: .public)")
            }
            pull.fileHandle = nil
        }
        if (!preserve || pull.receivedBytes == 0), pull.hasCreatedPartFile, FileManager.default.fileExists(atPath: pull.partURL.path) {
            do {
                try FileManager.default.removeItem(at: pull.partURL)
            } catch {
                logger.warning("Failed to remove pull temp file \(pull.partURL.lastPathComponent, privacy: .public): \(error.localizedDescription, privacy: .public)")
            }
        }
    }
}
