# OpalDesk Linux Client (`opaldesk-linux`)

Native Linux Wayland client for OpalDesk: mirrors the OpalDesk phone desktop
into a native `xdg_toplevel` window with keyboard, mouse,
touch, IME, clipboard sync and file drag-in/out — streamed over TLS (TOFU) with
an optional UDP/FEC media upgrade.

This workspace is the Rust side of the OpalDesk Linux client; see
`docs/LINUX_AGENT_TASK_SPLIT.md` for the crate map and
`docs/LINUX_WAYLAND_CLIENT_DESIGN.md` for the design.

## Build dependencies

Debian/Ubuntu (FFmpeg 6.1+ and FFmpeg 8 both work):

```bash
sudo apt install -y libavcodec-dev libavutil-dev libswscale-dev libva-dev \
    libasound2-dev libclang-dev clang pkg-config
```

If bindgen then fails on `#include_next <limits.h>` (a gcc/clang header-chain
mismatch on some distro combinations), source
[`scripts/bindgen-env.sh`](scripts/bindgen-env.sh) — it discovers the local
gcc include directory and exports `BINDGEN_EXTRA_CLANG_ARGS` for the shell.
Do **not** hardcode your machine's path in `.cargo/config.toml`: that file
applies to every checkout.

Additional runtime requirements (already present on any Wayland desktop):
`libxkbcommon` (keyboard layouts, loaded at build time) and a compositor with
`xdg-shell` (plus `linux-dmabuf-v1` / `fractional-scale-v1` / `xdg-decoration`
when available). Clipboard sync uses `wlr-data-control` (or
`ext-data-control`), provided by wlroots-based compositors, KDE, Hyprland, GNOME
(mutter ≥ 47), etc.

Build and test:

```bash
cd linux/OpalDeskLinux
cargo build --release          # binary: target/release/opaldesk-linux
cargo test --workspace         # unit tests + mock-daemon E2E (ffmpeg needed)
```

On CI the FFmpeg dev packages are provided by the BtbN FFmpeg 8 shared build
(`FFMPEG_DIR`), see `.github/workflows/linux-ci.yml`.

## Usage

```text
opaldesk-linux connect <HOST> [--port 19878] [--no-udp] [--latency-log] [--pin <PIN>]
                          [--usb] [--adb-port 19878]   (HOST optional with --usb)
opaldesk-linux list-apps <HOST> [--port 19878] [--timeout-secs 15]
opaldesk-linux latency-report <HOST> [--port 19878] [--duration-secs 60]
```

Examples:

```bash
# Full desktop mirror in a window (UDP media upgrade enabled by default)
opaldesk-linux connect 192.168.1.23 --latency-log

# TCP-only streaming
opaldesk-linux connect 192.168.1.23 --no-udp

# USB wired mode (lower latency than Wi-Fi; see "USB wired mode" below)
opaldesk-linux connect --usb --adb-port 19878

# Fullscreen (toggle any time with F11)
opaldesk-linux connect 192.168.1.23 --fullscreen

# Print the launcher catalog and exit
opaldesk-linux list-apps 192.168.1.23

# 60-second latency percentile report (rtt / net-age / decode / commit / fps)
opaldesk-linux latency-report 192.168.1.23 --duration-secs 60
```

First connection: the client performs **trust-on-first-use** — accept the
"Trust this device?" prompt on the phone screen. If the device instead asks for
a PIN, re-run with `--pin <PIN>`. The (possibly rotated) auth token is stored
per host, so later runs skip pairing.

Keyboard/mouse: pointer, wheel, touch and hardware keys are forwarded
(layout-agnostic text commits; `Ctrl/Alt/Super` chords take the hardware key
path). Chinese/fcitx5 input works through `zwp_text_input_v3` commits — toggle
the on-device IME (`SessionEvent::ImeRequest` switches the compositor
text-input on/off). Before the first decoded frame the window shows a solid
background; once frames flow, the last presented frame stays on screen even
when the phone is static (no flicker, no test-pattern alternation).

Ctrl+C closes every session gracefully before exiting.

## USB wired mode

Wi-Fi adds airtime latency and occasional tearing; the USB path is a direct
wired link and the recommended mode for precision work.

Prerequisites: USB debugging **authorized** on the phone, a data USB cable,
and `adb` on the host (`sudo apt install adb`).

```bash
opaldesk-linux connect --usb            # default forward port 19878
opaldesk-linux connect --usb --adb-port 30000   # custom local port
```

What happens: the client runs `adb forward tcp:<adb-port>
localabstract:opaldesk_stream` (if `adb` is missing from `PATH` it prints the
command to run manually), then connects to `127.0.0.1:<adb-port>` in **plain
mode** — the daemon's USB `LocalServerSocket` speaks bare OPD1 without TLS,
so the TOFU trust store is not involved. The UDP media upgrade is disabled on
this path (adb forwards TCP only); frames ride the forwarded TCP channel.
Auth tokens for USB connects are keyed by the explicit `<HOST>` argument when
one is given, otherwise by the adb device serial (`usb:<serial>`).

First USB pairing still needs the trust/prompt on the phone? No — the USB
daemon path does not perform certificate auth; the phone must simply have
casting enabled. (If your device build asks for pairing over USB, approve the
on-screen prompt once.)

## Fullscreen

`connect --fullscreen` starts fullscreen; **F11** toggles at any time (the
key is consumed locally and never forwarded to the device). Entering
fullscreen reconfigures the window, the client sends a fresh RESIZE_CONFIG
with the new logical size, and the phone re-renders its canvas to match —
check `video: H264 <WxH>` lines in the log to confirm the device followed.

## Files & directories

| Path | Purpose |
|---|---|
| `~/.local/share/opaldesk/trust/` | TOFU trust store — **one file per host** containing the SHA-256 certificate fingerprint |
| `~/.local/share/opaldesk/linux-client.json` | Persisted `client_id` (stable identity, generated once) + per-host auth tokens |
| `~/Downloads/OpalDesk/` | Landing directory for files pulled from the device |

**"Forget this device"**: delete the host file from the trust store
(`rm ~/.local/share/opaldesk/trust/<host-ip>.fp` — the file name is the host you
connected to with a `.fp` suffix) **and** remove the matching entry from `auth_tokens` in
`linux-client.json`. The next connection re-runs first-use pairing.

To reset the client identity entirely, delete `linux-client.json`.

## Logging

Everything goes to stderr with the `OPALDESK_LINUX_<TAG>:` prefix (`APP`,
`SESSION`, `TRANSPORT`, `SHELL`, `INPUT`, `CLIPBOARD`, `FILE`, `LATENCY`),
matching the Android daemon's `OPALDESK_*` style. Journal cross-checking:

```bash
journalctl --user -t opaldesk-linux
# or while running:
opaldesk-linux connect 192.168.1.23 --latency-log 2>&1 | grep OPALDESK_LINUX_
```

Useful greps: `OPALDESK_LINUX_SESSION` (state machine + pairing prompts),
`OPALDESK_LINUX_TRANSPORT` (TOFU first-use/record, UDP punch OK / TCP fallback),
`OPALDESK_LINUX_LATENCY` (per-report lines with `--latency-log`).

## Wave 5 real-device acceptance (operator runbook)

1. Phone: OpalDesk → 投屏 → 开启 Wi-Fi 直连 (:19878); Linux machine on the same
   network segment. The phone UI (or `adb shell ip route`) shows the phone IP.
2. `cargo run --release -- connect <phone-ip> --latency-log`,
   accept the trust prompt on the phone (or pass `--pin` when asked).
3. M1 glass-to-glass: photograph phone + Linux screen simultaneously.
   Target < 100 ms; verify zero tearing and 30-minute stability
   (`journalctl` + the `LATENCY` lines: watch `rtt_ms`, `net_age_ms`, `fps`).
4. M2 loss resilience: throttle/scramble the AP at ~5% packet loss; audio
   offset < 60 ms (audible test tone on the phone). Watch
   `OPALDESK_LINUX_TRANSPORT ... udp media path ACTIVE / inactive (TCP fallback)`.
5. M4 extras: clipboard both directions (copy text on the phone → paste on
   Linux and vice versa), fcitx5 Chinese direct typing into an Android text
   field, drag a file from the Linux file manager onto the window (upload),
   and pull a file from the phone (lands in `~/Downloads/OpalDesk/` and is
   offered on the clipboard as a `file://` URI for pasting into a file
   manager).
6. Defects: capture the `OPALDESK_LINUX_*` stderr lines with timestamps plus
   the matching phone-side logcat and hand them to the wave owner.

## Architecture (one `connect` run)

```text
main thread            Wayland shell pump (frame-callback driven) + shutdown
session worker threads 1 per session (opalcast-session: connect/HELLO/AUTH/PING)
decode + audio threads 1 + 1 per session (VAAPI probe → software, cpal sink)
session-events thread  merged SessionEvent stream → UI/bridges (resize resend,
                       token persistence, clipboard, files, IME, latency)
input thread           wl_seat queue → opal-input mappers → ControlCommands
clipboard threads      remote-push writer + local-change watcher (wl-clipboard-rs)
transfer thread        FileSender chunk pump (drag-in uploads: END-only ack
                       contract + 32 MiB byte-budget backpressure, queued
                       uploads run one at a time)
ctrl-c thread          tokio signal → close_all + graceful exit
```

Known Wave 5 watch items are listed in the Wave 4 delivery report (input
correlation across multiple windows, scroll-sign calibration, and drag-out via
a clipboard URI offer instead of interactive `start_drag`). The
transport-layer `tls_decrypt` multi-record chunk fix formerly listed here has
landed (`tcp_chunk_larger_than_deframer_read_delivers_all_frames` in
`opalcast-transport/tests/tls_roundtrip.rs`) and TCP streaming is reliable.
