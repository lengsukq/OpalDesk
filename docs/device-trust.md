# Device identity and trust

## Identity and routes

The full 64-character SHA-256 fingerprint of the host TLS leaf certificate identifies a native receiver's remote device. A persistent receiver client ID and a permanent token authenticate that receiver to the host. IP addresses, ports, discovery records and ADB routes are locators, not authorization credentials. Discovery prefixes may locate candidates; the full certificate must be checked before sending a permanent token.

## Credential ownership

- Android OpalDesk and OpalCast share the same certificate-keyed storage implementation, with separate application sandboxes. Desktop, catalog, floating and background sessions retrieve credentials after TLS verification. Background route indexes hold fingerprints only. Legacy host-only credentials are discarded; certificate-bound legacy records may migrate. Conflicting legacy tokens require new consent.
- macOS and Windows trust records are keyed by full certificate fingerprint; connection address changes update routing metadata without changing identity.
- LAN and public IPv6 use a single permanent token per certificate. Explicit QR pins and enrolled DDNS certificate checks remain enforced. Public IPv6 first-use authorization still requires the host's pairing policy.
- Browser JavaScript cannot read or pin the WebSocket peer TLS certificate. Browser local storage is route history only; until an independently authenticated channel is available, pure Web sessions require fresh consent. Do not substitute a server-reported fingerprint for TLS proof.
- One-time catalog handovers are kept in process memory, bound to the verified fingerprint and consumed once within 90 seconds. No URL or persistent trust record contains them.
- The daemon stores hashes of permanent tokens keyed by receiver client ID. It must successfully persist a grant or revoke before reporting success.

## Verification

Test the same certificate at a new IP/port, a different certificate at a reused address, receiver and daemon restart, explicit QR mismatch, temporary handover, storage failure, and revocation of all routes. Validate real-device reconnect separately from unit tests and builds.
