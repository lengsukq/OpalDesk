# OpalDesk / OpalCast interconnect contract

## Ownership and boundaries

- Keep media transport, native pointer/key/touch injection and direct IME commit separate from the companion control plane.
- Transport dispatch waits for business-session setup to finish. The uplink dispatcher checks the authenticated role: catalog sessions can list apps, companion sessions can use file/control/clipboard operations but cannot inject keys, pointers, touch, window actions or IME commits. Desktop and standalone casting retain their existing input paths. Direct IME commits use an independent worker; only fallback clipboard paste shares the clipboard transaction lock.
- One daemon ClipboardSyncService owns the clipboard snapshot, sequence and echo suppression. One eligible session is the automatic clipboard owner; changing owners primes the baseline rather than replaying private clipboard history. Manual reads and writes remain explicit operations. Temporary IME paste restores the preceding clipboard only if the temporary value is still present.
- Device/file workspaces use the authenticated host certificate fingerprint and the actual connection generation. The host uses the authenticated client identity for permanent peers; temporary peers are scoped to daemon epoch plus session ID.
- A share invitation is a read-only, session-bound source under /__opal_offer__/. It is not a filesystem path or a reconnectable permission.

## File transport

Normal and invited downloads enter RemoteFileManager.pullSource, with identical size checks, source validation, SHA-256 prefix verification and chunk framing. The invitation registry only owns the staged source and expiry.

File operations are JSON payloads of FILE_OP_REQUEST (0x33). Download and resume use pull and pull_resume. Credit, cancellation and final completion are one-way control messages:

```json
{"requestId":0,"op":"pull_credit","path":"","transferId":7,"newPath":"262144"}
{"requestId":0,"op":"pull_cancel","path":"","transferId":7,"newPath":""}
{"requestId":0,"op":"pull_complete","path":"","transferId":7,"newPath":"0"}
```

Credit is incremental acknowledged byte count, issued after receiver sink writes. The host verifies both session and transfer ID. The window is 4 MiB and the credit wait timeout is 30 seconds. Download chunks are at most 256 KiB. Ordinary and invited downloads use the same protocol; update both endpoints together. The old invitation-specific credit operations are removed.

The host keeps the transfer permit after END until the original session sends pull_complete or the 60-second completion deadline, cancellation or disconnect is reached. Android acknowledges its fsynced private checkpoint (the subsequent SAF export is a local operation); macOS and Windows acknowledge native publication; Web acknowledges finalized local storage or browser download handoff, not the user's eventual browser save.

Upload uses the existing upload_prepare, upload_complete and FILE_TRANSFER acknowledgement path. A resume descriptor includes token, total bytes and full SHA-256. Ordinary download resume validates the existing prefix hash before appending. Upload and download share a host budget of two active transfers globally and one per authenticated peer. The file I/O worker has four threads and a bounded queue of 32. Files are capped at 4 GiB; retained resumable upload reservations are capped at 8 GiB / eight records and expire after 30 minutes. Invitation staging has its own tighter source limit.

All ordinary receiver upload entry points must prepare a resumable job; direct START is permitted only for dedicated APK staging. Pending preparation can be cancelled before its worker runs. Idle active uploads are reclaimed after 120 seconds (checked every 15 seconds), retaining a valid resumable checkpoint when possible. macOS keeps its per-device bulk permit until the remote ACK or timeout. File I/O shuts down with the host; queued admitted tasks execute their cleanup paths.

## Receiver lifecycle

- Android: RemoteTransferOverview owns process-level running jobs, leases, cancellation, persisted records and history. RemoteFilesActivity observes jobs and handles document-picker / transient URI staging only. This is not a foreground service; process death interrupts active tasks, with ordinary file checkpoints available for explicit retry.
- macOS: invitations enter the existing file browser download task center, use its download store and cancellation. An expired invitation cannot be restored as a normal file.
- Windows / Web: invitations enter the existing file operation and TransferTaskStore, including existing native or browser checkpoint stores. In-memory browser fallback is limited to 64 MiB.
- A completed transfer is recorded only after the local sink reports success. An invitation may be retried only while its original capability is live. Disconnect invalidates the invitation even when the fingerprint remains the same.

## Regression checklist

Run bridge JVM tests, Android receiver JVM tests, both Android debug builds, macOS Swift tests, Web tests and Windows native build. On real devices verify USB and LAN, two distinct authenticated peers, cancellation under a full credit window, reconnect, clipboard owner handover during PNG staging, invitation expiry, large files and disk-full behavior. Compare casting FPS, dropped frames, input latency and memory with the idle-transfer baseline.

Android content:// clipboard images are not automatically opened by the shell daemon. Explicit share/document-picker grants remain the supported source path; do not bypass URI permissions. Native Windows integration and real-device performance require a functioning Windows toolchain and online devices.
