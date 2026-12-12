import Foundation
import Testing
@testable import OpalDeskCore

struct HostFileInvitationTests {
    @Test func webLinksAllowOnlyHTTP() {
        #expect(HostFileInvitation.validatedWebLink("https://example.com/") != nil)
        for raw in ["javascript:alert(1)", "file:///tmp/a", "intent://a", "https://u:p@example.com", "https://example.com\\evil", "https://example.com\n"] {
            #expect(HostFileInvitation.validatedWebLink(raw) == nil)
        }
    }
    @Test func validatesMetadataAndDerivesPath() throws {
        let id = "01234567-89ab-cdef-0123-456789abcdef"
        let now = Date(timeIntervalSince1970: 1000)
        func decode(_ overrides: [String: Any] = [:]) throws -> HostFileInvitation? {
            var wire: [String: Any] = ["action": "file_offer", "id": id, "name": "报告.pdf", "size": 42, "ttlMs": 600000]
            wire.merge(overrides) { _, new in new }
            return HostFileInvitation.decode(try JSONSerialization.data(withJSONObject: wire), now: now)
        }
        let decoded = try decode(["path": "/sdcard/secret"])
        let offer = try #require(decoded)
        #expect(offer.path == "/__opal_offer__/\(id)")
        #expect(offer.size == 42)
        #expect(offer.expiresAt == now.addingTimeInterval(600))
        for name in ["../secret", "a/b", "a\\b", ".hidden", "a:b", "a\0b", String(repeating: "a", count: 256)] {
            #expect(try decode(["name": name]) == nil)
        }
        #expect(try decode(["id": "../bad"]) == nil)
        #expect(try decode(["size": -1]) == nil)
        #expect(try decode(["size": 512 * 1024 * 1024 + 1]) == nil)
        #expect(try decode(["ttlMs": 600001]) == nil)
    }
}
