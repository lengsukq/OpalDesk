import Foundation
import CryptoKit
import os

public enum FileUploadPreparation: Sendable {
    case resume(offset: Int64)
    case completed(path: String)
}

public enum FileTransferStatus: Sendable, Equatable {
    case sending
    case awaitingAck
    case completed(remotePath: String)
    case failed(reason: String)
    case cancelled
}

public struct FileTransferProgress: Sendable, Equatable, Identifiable {
    public var id: UInt32 { transferId }
    public let transferId: UInt32
    public let fileName: String
    public let totalBytes: Int64
    public var sentBytes: Int64
    public var status: FileTransferStatus

    public var fractionCompleted: Double {
        guard totalBytes > 0 else { return status == .sending ? 0 : 1 }
        return min(max(Double(sentBytes) / Double(totalBytes), 0), 1)
    }

    public init(
        transferId: UInt32,
        fileName: String,
        totalBytes: Int64,
        sentBytes: Int64 = 0,
        status: FileTransferStatus = .sending
    ) {
        self.transferId = transferId
        self.fileName = fileName
        self.totalBytes = totalBytes
        self.sentBytes = sentBytes
        self.status = status
    }
}

public enum FileSenderError: Error, Sendable, Equatable, LocalizedError {
    case directoryNotSupported(String)
    case unreadableFile(String)
    case fileNameTooLong(String)

    public var errorDescription: String? {
        switch self {
        case .directoryNotSupported(let name):
            return "暂不支持直接发送文件夹：\(name)"
        case .unreadableFile(let name):
            return "无法读取文件：\(name)"
        case .fileNameTooLong(let name):
            return "文件名过长（超过 \(OpalCastProtocol.maxFileNameUTF8Bytes) 字节 UTF-8 上限）：\(name.prefix(64))"
        }
    }
}

/// Streams local macOS files to Android over OpalCast `0x28 FILE_TRANSFER_CHUNK` in 256 KiB slices
/// without loading full files into memory, applying async backpressure pacing and evicting finished transfers.
public final class FileSender: Sendable {
    private static let minimumChunkSize = 4096

    private struct MutableState {
        var nextTransferId: UInt32 = 1
        var activeTransfers: [UInt32: FileTransferProgress] = [:]
        var activeTasks: [UInt32: Task<Void, Never>] = [:]
    }

    private let chunkSize: Int
    private let state = OSAllocatedUnfairLock(initialState: MutableState())

    /// Exposed internally for unit tests verifying terminal transfer eviction.
    var trackedTransferCount: Int {
        state.withLock { $0.activeTransfers.count }
    }

    var trackedTaskCount: Int {
        state.withLock { $0.activeTasks.count }
    }

    public init(chunkSize: Int = OpalCastProtocol.defaultFileChunkSize) {
        self.chunkSize = max(chunkSize, Self.minimumChunkSize)
    }

    /// Starts streaming a local file URL through `sendFrame` (which may suspend for backpressure),
    /// emitting progress snapshots via `onProgress`.
    /// Pass `remoteFileNameOverride` to target a browsed remote path (e.g. `"/sdcard/Documents/a.pdf"`)
    /// or Android's APK staging directory (`"@apk_stage/app.apk"`).
    @discardableResult
    public func sendFile(
        at url: URL,
        remoteFileNameOverride: String? = nil,
        bulkGate: BulkTransferGate? = nil,
        deviceFingerprint: String = "",
        prepare: (@Sendable (UInt32, Int64, String) async throws -> FileUploadPreparation)? = nil,
        sendFrame: @escaping @Sendable (OpalCastFrame) async throws -> Void,
        onProgress: @escaping @Sendable (FileTransferProgress) -> Void
    ) throws -> UInt32 {
        let resourceValues = try url.resourceValues(forKeys: [.isDirectoryKey, .fileSizeKey])
        if resourceValues.isDirectory == true {
            throw FileSenderError.directoryNotSupported(url.lastPathComponent)
        }
        guard FileManager.default.isReadableFile(atPath: url.path) else {
            throw FileSenderError.unreadableFile(url.lastPathComponent)
        }

        let displayName = url.lastPathComponent
        let trimmedOverride = remoteFileNameOverride?.trimmingCharacters(in: .whitespacesAndNewlines)
        let wireFileName = (trimmedOverride?.isEmpty == false) ? trimmedOverride! : displayName
        guard wireFileName.utf8.count <= OpalCastProtocol.maxFileNameUTF8Bytes else {
            throw FileSenderError.fileNameTooLong(wireFileName)
        }
        let totalSize = Int64(resourceValues.fileSize ?? 0)

        let transferId: UInt32 = state.withLock { s in
            let id = s.nextTransferId
            s.nextTransferId &+= 1
            if s.nextTransferId == 0 { s.nextTransferId = 1 }
            s.activeTransfers[id] = FileTransferProgress(
                transferId: id,
                fileName: displayName,
                totalBytes: totalSize,
                sentBytes: 0,
                status: .sending
            )
            return id
        }

        let chunkSize = self.chunkSize
        let task = Task.detached(priority: .utility) { [weak self] in
            guard let self else { return }
            var lease: UUID?
            if let bulkGate {
                do { lease = try await bulkGate.acquire(device: deviceFingerprint) }
                catch { return }
            }
            defer {
                if let bulkGate, let lease {
                    Task { await bulkGate.release(device: deviceFingerprint, token: lease) }
                }
            }
            guard !Task.isCancelled else { return }
            if bulkGate != nil, let progress = self.state.withLock({ $0.activeTransfers[transferId] }) {
                onProgress(progress)
            }
            await self.streamFile(
                transferId: transferId,
                url: url,
                fileName: wireFileName,
                totalSize: totalSize,
                chunkSize: chunkSize,
                prepare: prepare,
                sendFrame: sendFrame,
                onProgress: onProgress
            )
            // Keep the per-device bulk permit until the remote fsync/hash/publish
            // acknowledgement. Merely enqueueing END does not finish the upload.
            if bulkGate != nil {
                let deadline = ContinuousClock.now + .seconds(180)
                while !Task.isCancelled && self.state.withLock({ $0.activeTransfers[transferId]?.status == .awaitingAck }) {
                    if ContinuousClock.now >= deadline {
                        await self.markFailed(transferId: transferId, reason: "Upload completion confirmation timed out",
                                              sendFrame: sendFrame, onProgress: onProgress)
                        break
                    }
                    try? await Task.sleep(for: .milliseconds(100))
                }
            }
        }

        let shouldCancelImmediately: Bool = state.withLock { s in
            guard s.activeTransfers[transferId]?.status == .sending else {
                return true
            }
            s.activeTasks[transferId] = task
            return false
        }
        if shouldCancelImmediately {
            task.cancel()
        }
        return transferId
    }

    /// Cancels an active transfer, evicts it from tracking, and notifies Android with `ABORT`.
    public func cancel(
        transferId: UInt32,
        sendFrame: @escaping @Sendable (OpalCastFrame) -> Void,
        onProgress: @escaping @Sendable (FileTransferProgress) -> Void
    ) {
        let (task, updated): (Task<Void, Never>?, FileTransferProgress?) = state.withLock { s in
            let t = s.activeTasks.removeValue(forKey: transferId)
            guard var progress = s.activeTransfers.removeValue(forKey: transferId) else {
                return (t, nil)
            }
            progress.status = .cancelled
            return (t, progress)
        }
        task?.cancel()
        sendAbortSync(transferId: transferId, sendFrame: sendFrame)
        if let updated {
            onProgress(updated)
        }
    }

    /// Cancels all active transfers (e.g., on disconnect or app termination), clearing tracked state
    /// and cancelling every background file-streaming task.
    public func cancelAll(
        sendFrame: (@Sendable (OpalCastFrame) -> Void)? = nil,
        onProgress: (@Sendable (FileTransferProgress) -> Void)? = nil
    ) {
        let drained: (tasks: [Task<Void, Never>], cancelled: [FileTransferProgress]) = state.withLock { s in
            let tasks = Array(s.activeTasks.values)
            let cancelled = s.activeTransfers.values.map { progress -> FileTransferProgress in
                var copy = progress
                copy.status = .cancelled
                return copy
            }
            s.activeTasks.removeAll()
            s.activeTransfers.removeAll()
            return (tasks, cancelled)
        }
        for task in drained.tasks {
            task.cancel()
        }
        for progress in drained.cancelled {
            if let sendFrame {
                sendAbortSync(transferId: progress.transferId, sendFrame: sendFrame)
            }
            onProgress?(progress)
        }
    }

    /// Processes an incoming `0x13 FILE_TRANSFER_ACK` from Android and evicts the completed entry.
    public func handleAck(
        _ ack: FileTransferAckPayload,
        onProgress: @escaping @Sendable (FileTransferProgress) -> Void
    ) {
        let updated: FileTransferProgress? = state.withLock { s in
            s.activeTasks.removeValue(forKey: ack.transferId)
            guard var progress = s.activeTransfers.removeValue(forKey: ack.transferId) else {
                return nil
            }
            switch ack.status {
            case .ok:
                progress.sentBytes = progress.totalBytes
                progress.status = .completed(remotePath: ack.pathOrError)
            case .error:
                progress.status = .failed(reason: ack.pathOrError)
            }
            return progress
        }
        if let updated {
            onProgress(updated)
        }
    }

    // MARK: - Private Streaming Loop

    private func streamFile(
        transferId: UInt32,
        url: URL,
        fileName: String,
        totalSize: Int64,
        chunkSize: Int,
        prepare: (@Sendable (UInt32, Int64, String) async throws -> FileUploadPreparation)?,
        sendFrame: @escaping @Sendable (OpalCastFrame) async throws -> Void,
        onProgress: @escaping @Sendable (FileTransferProgress) -> Void
    ) async {
        var offset: Int64 = 0
        var needsStart = true
        do {
            if let prepare {
                let hash = try Self.hashFile(url, expectedSize: totalSize)
                try Task.checkCancellation()
                let result = try await prepare(transferId, totalSize, hash)
                switch result {
                case .resume(let confirmed):
                    guard confirmed >= 0, confirmed <= totalSize else {
                        throw RemoteFileBrowserError.invalidResponse("Invalid upload offset")
                    }
                    offset = confirmed
                    needsStart = false
                case .completed(let path):
                    let snapshot = state.withLock { s -> FileTransferProgress? in
                        s.activeTasks.removeValue(forKey: transferId)
                        guard var progress = s.activeTransfers.removeValue(forKey: transferId) else { return nil }
                        progress.sentBytes = totalSize
                        progress.status = .completed(remotePath: path)
                        return progress
                    }
                    if let snapshot { onProgress(snapshot) }
                    return
                }
            }
            try Task.checkCancellation()
            if needsStart {
                try await sendFrame(OpalCastFrame.fileTransferChunk(FileTransferChunkPayload(
                    transferId: transferId, chunkFlags: .start, fileName: fileName, totalSize: totalSize)))
            }
        } catch {
            await markFailed(transferId: transferId, reason: error.localizedDescription, sendFrame: sendFrame, onProgress: onProgress)
            return
        }

        let handle: FileHandle
        do {
            handle = try FileHandle(forReadingFrom: url)
        } catch {
            OpalDeskLog.file.error("Failed to open file \(fileName, privacy: .public): \(error.localizedDescription, privacy: .public)")
            await markFailed(transferId: transferId, reason: error.localizedDescription, sendFrame: sendFrame, onProgress: onProgress)
            return
        }
        defer {
            do {
                try handle.close()
            } catch {
                OpalDeskLog.file.warning("Failed to close file handle for \(fileName, privacy: .public): \(error.localizedDescription, privacy: .public)")
            }
        }

        var sentBytes = offset
        do {
            try handle.seek(toOffset: UInt64(offset))
            while !Task.isCancelled {
                guard let chunk = try handle.read(upToCount: chunkSize), !chunk.isEmpty else {
                    break
                }
                guard sentBytes + Int64(chunk.count) <= totalSize else {
                    throw RemoteFileBrowserError.localFileError("Source file changed during upload")
                }
                let dataFrame = try OpalCastFrame.fileTransferChunk(FileTransferChunkPayload(
                    transferId: transferId,
                    chunkFlags: .data,
                    data: chunk
                ))
                try await sendFrame(dataFrame)
                sentBytes += Int64(chunk.count)
                let currentSentBytes = sentBytes

                let snapshot: FileTransferProgress? = state.withLock { s in
                    guard var p = s.activeTransfers[transferId] else { return nil }
                    p.sentBytes = currentSentBytes
                    s.activeTransfers[transferId] = p
                    return p
                }
                if let snapshot {
                    onProgress(snapshot)
                }

                // Yield between chunks so real-time input/ping frames are never starved.
                await Task.yield()
            }
        } catch {
            OpalDeskLog.file.error("File read/encode failed during transfer \(transferId): \(error.localizedDescription, privacy: .public)")
            await markFailed(transferId: transferId, reason: error.localizedDescription, sendFrame: sendFrame, onProgress: onProgress)
            return
        }

        if Task.isCancelled {
            return
        }

        do {
            guard sentBytes == totalSize else { throw RemoteFileBrowserError.localFileError("Source file size changed") }
            let endFrame = try OpalCastFrame.fileTransferChunk(
                FileTransferChunkPayload(transferId: transferId, chunkFlags: .end)
            )
            try await sendFrame(endFrame)
        } catch {
            OpalDeskLog.file.error("Failed to encode END chunk for transfer \(transferId): \(error.localizedDescription, privacy: .public)")
            await markFailed(transferId: transferId, reason: error.localizedDescription, sendFrame: sendFrame, onProgress: onProgress)
            return
        }

        let awaiting: FileTransferProgress? = state.withLock { s in
            guard var p = s.activeTransfers[transferId] else { return nil }
            p.sentBytes = totalSize
            p.status = .awaitingAck
            s.activeTransfers[transferId] = p
            return p
        }
        if let awaiting {
            onProgress(awaiting)
        }
    }

    private static func hashFile(_ url: URL, expectedSize: Int64) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hash = SHA256()
        var count: Int64 = 0
        while let data = try handle.read(upToCount: 256 * 1024), !data.isEmpty {
            try Task.checkCancellation()
            count += Int64(data.count)
            guard count <= expectedSize else { throw RemoteFileBrowserError.localFileError("Source file changed") }
            hash.update(data: data)
        }
        guard count == expectedSize else { throw RemoteFileBrowserError.localFileError("Source file changed") }
        return hash.finalize().map { String(format: "%02x", $0) }.joined()
    }

    private func markFailed(
        transferId: UInt32,
        reason: String,
        sendFrame: @escaping @Sendable (OpalCastFrame) async throws -> Void,
        onProgress: @escaping @Sendable (FileTransferProgress) -> Void
    ) async {
        do {
            let abortFrame = try OpalCastFrame.fileTransferChunk(
                FileTransferChunkPayload(transferId: transferId, chunkFlags: .abort)
            )
            try await sendFrame(abortFrame)
        } catch {
            OpalDeskLog.file.error("Failed to encode ABORT chunk for transfer \(transferId): \(error.localizedDescription, privacy: .public)")
        }
        let updated: FileTransferProgress? = state.withLock { s in
            s.activeTasks.removeValue(forKey: transferId)
            guard var p = s.activeTransfers.removeValue(forKey: transferId) else { return nil }
            p.status = .failed(reason: reason)
            return p
        }
        if let updated {
            onProgress(updated)
        }
    }

    private func sendAbortSync(
        transferId: UInt32,
        sendFrame: @escaping @Sendable (OpalCastFrame) -> Void
    ) {
        do {
            let abortFrame = try OpalCastFrame.fileTransferChunk(
                FileTransferChunkPayload(transferId: transferId, chunkFlags: .abort)
            )
            sendFrame(abortFrame)
        } catch {
            OpalDeskLog.file.error("Failed to encode ABORT chunk for transfer \(transferId): \(error.localizedDescription, privacy: .public)")
        }
    }
}
