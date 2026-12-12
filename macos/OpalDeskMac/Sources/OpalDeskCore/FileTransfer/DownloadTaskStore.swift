import Foundation

/// Persist only explicitly initiated downloads; no auto-execution on startup.
/// Checkpoint names are derived from immutable task IDs rather than peer paths.
public struct DownloadTaskStore: Sendable {
    public let storageURL: URL

    public init(storageURL: URL = TrustStore.defaultStorageURL().deletingLastPathComponent().appendingPathComponent("download-tasks.json")) {
        self.storageURL = storageURL
    }

    private struct Record: Codable {
        let id: String
        let name: String
        let remotePath: String
        let destination: URL
        let fingerprint: String
        let deviceName: String?
        let total: Int64
        let direction: RemoteFileTransferDirection?
        let resumeToken: String?
    }

    public static func checkpoint(destination: URL, id: String) -> URL {
        destination.deletingLastPathComponent().appendingPathComponent(".opalcast-\(id).part")
    }

    private static func validID(_ id: String) -> Bool {
        (id.hasPrefix("down-") && UUID(uuidString: String(id.dropFirst(5))) != nil) ||
        (id.hasPrefix("upload-") && UUID(uuidString: String(id.dropFirst(7))) != nil)
    }

    public func save(_ items: [RemoteFileTransferItem]) throws {
        let records: [Record] = items.compactMap { item in
            guard item.state != .completed, Self.validID(item.id),
                  let url = item.localURL, url.isFileURL,
                  let fp = item.deviceFingerprint, DeviceFinderMountRegistry.validID(fp) != nil else { return nil }
            if item.direction == .upload && item.resumeToken == nil { return nil }
            return Record(id: item.id, name: item.fileName, remotePath: item.remotePath,
                          destination: url, fingerprint: fp, deviceName: item.deviceName, total: item.totalBytes,
                          direction: item.direction, resumeToken: item.resumeToken)
        }
        try FileManager.default.createDirectory(at: storageURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONEncoder().encode(records).write(to: storageURL, options: .atomic)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: storageURL.path)
    }

    public func load() throws -> [RemoteFileTransferItem] {
        guard FileManager.default.fileExists(atPath: storageURL.path) else { return [] }
        let records = try JSONDecoder().decode([Record].self, from: Data(contentsOf: storageURL))
        var seen: Set<String> = []
        return records.compactMap { rec in
            guard Self.validID(rec.id), seen.insert(rec.id).inserted, rec.destination.isFileURL,
                  DeviceFinderMountRegistry.validID(rec.fingerprint) != nil else { return nil }
            let direction = rec.direction ?? .download
            if direction == .upload {
                guard rec.id.hasPrefix("upload-"), let token = rec.resumeToken,
                      token.count == 64, token.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
                      FileManager.default.isReadableFile(atPath: rec.destination.path) else { return nil }
                var item = RemoteFileTransferItem(id: rec.id, direction: .upload, fileName: rec.name,
                    localURL: rec.destination, remotePath: rec.remotePath, totalBytes: rec.total,
                    state: .failed("Upload interrupted; reconnect the original device to retry"))
                item.deviceFingerprint = rec.fingerprint
                item.deviceName = rec.deviceName
                item.resumeToken = token
                return item
            }
            guard rec.id.hasPrefix("down-"), !FileManager.default.fileExists(atPath: rec.destination.path) else { return nil }
            let part = Self.checkpoint(destination: rec.destination, id: rec.id)
            if rec.remotePath.hasPrefix("/__opal_offer__/") {
                // The original connection capability is deliberately not persisted.
                try? FileManager.default.removeItem(at: part)
                var item = RemoteFileTransferItem(id: rec.id, direction: .download, fileName: rec.name,
                    localURL: rec.destination, remotePath: rec.remotePath, totalBytes: rec.total,
                    state: .failed("File invitation expired; request a new share"))
                item.deviceFingerprint = rec.fingerprint; item.deviceName = rec.deviceName
                return item
            }
            let values = try? part.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
            let bytes = values?.isRegularFile == true && values?.isSymbolicLink != true
                ? Int64(values?.fileSize ?? 0) : 0
            var item = RemoteFileTransferItem(id: rec.id, direction: .download, fileName: rec.name,
                localURL: rec.destination, remotePath: rec.remotePath, totalBytes: rec.total,
                transferredBytes: bytes, state: .failed("Download interrupted; reconnect the original device to retry"))
            item.deviceFingerprint = rec.fingerprint
            item.deviceName = rec.deviceName
            return item
        }
    }
}
