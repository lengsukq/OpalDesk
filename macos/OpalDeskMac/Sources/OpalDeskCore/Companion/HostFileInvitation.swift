import Foundation

public struct HostFileInvitation: Sendable, Equatable, Identifiable {
    public let id: String
    public let name: String
    public let size: Int64
    public let expiresAt: Date
    public let url: URL?
    public var accepted: Bool = false
    public func acceptingTransfer(now: Date = Date()) -> HostFileInvitation {
        guard !accepted, url == nil else { return self }
        return HostFileInvitation(id: id, name: name, size: size, expiresAt: now.addingTimeInterval(30 * 60), url: nil, accepted: true)
    }
    public var path: String { "/__opal_offer__/\(id)" }

    public static func decode(_ data: Data, now: Date = Date()) -> HostFileInvitation? {
        struct Wire: Decodable { let action: String; let id: String; let name: String; let size: Int64; let ttlMs: Int64; let url: String? }
        guard data.count <= 4096, let wire = try? JSONDecoder().decode(Wire.self, from: data),
              ["file_offer", "link_offer"].contains(wire.action), UUID(uuidString: wire.id)?.uuidString.lowercased() == wire.id,
              !wire.name.isEmpty, !wire.name.hasPrefix("."), wire.name.utf8.count <= 255,
              wire.name.trimmingCharacters(in: .whitespacesAndNewlines) == wire.name,
              wire.name.rangeOfCharacter(from: CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "\\/:*?\"<>|"))) == nil,
              (0...512 * 1024 * 1024).contains(wire.size), (1...600_000).contains(wire.ttlMs) else { return nil }
        let url = wire.action == "link_offer" ? wire.url.flatMap(validatedWebLink) : nil
        if wire.action == "link_offer" && (url == nil || wire.size != 0) { return nil }
        return HostFileInvitation(id: wire.id, name: wire.name, size: wire.size, expiresAt: now.addingTimeInterval(Double(wire.ttlMs) / 1000), url: url)
    }

    public static func validatedWebLink(_ raw: String) -> URL? {
        guard raw.utf8.count <= 2048, !raw.contains("\\"),
              raw.rangeOfCharacter(from: .controlCharacters.union(.whitespacesAndNewlines)) == nil,
              let parts = URLComponents(string: raw), let scheme = parts.scheme?.lowercased(),
              ["http", "https"].contains(scheme), let host = parts.host, !host.isEmpty,
              parts.user == nil, parts.password == nil, (parts.port ?? 0) <= 65535,
              let url = parts.url, url.absoluteString.utf8.count <= 2048 else { return nil }
        return url
    }
}
