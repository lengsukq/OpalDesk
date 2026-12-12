**[简体中文](./README.md)** | English

# <img src="site/assets/icon.svg" alt="OpalDesk Icon" width="42" height="42" align="top" /> OpalDesk

> [3D product stage](https://lengsukq.github.io/OpalDesk/) · [Device gallery and layout demo](https://lengsukq.github.io/OpalDesk/overview.html) · [Web receiver and LAN activation](https://lengsukq.github.io/OpalDesk/cast/) · [GitHub Releases](https://github.com/lengsukq/OpalDesk/releases/latest) · [Changelog](CHANGELOG.md)

OpalDesk is a desktop workstation for Android phones, tablets, and external displays. It manages windows using standard fullscreen app tasks on dedicated VirtualDisplays, then draws window chrome, the Dock, workspace, and task views in the OpalDesk client. The project prioritizes Shizuku/Sui, Wireless Debugging, or ADB to start its shell daemon. Root is not required for normal use, and the compositor does not depend on an OEM Freeform window mode.

## Turn an Android device into a desktop workstation

- **One phone, multiple ways to work:** run a multi-window desktop locally, attach a USB-C display, or control it from Android, Mac, Windows or a browser.
- **More than screen casting:** connect to devices, access files and synchronize clipboard and notifications through OpalCast. Supported background connections can remain active after casting stops.
- **Independent app windows:** separate virtual displays enable window layouts, task groups, per-app display settings and resource management.

[Latest stable release](https://github.com/lengsukq/OpalDesk/releases/latest) · [Preview releases](https://github.com/Su163/OpalDesk/releases). Use matching host and receiver versions and reactivate the engine after updating.

## Two work modes, one window engine

| Desktop | Stage Manager (preview) |
| --- | --- |
| Free windows, desktop icons, widgets and Dock | Dedicated task groups, focused workspace and auto-hide Dock |
| Move, resize and arrange windows | Drag-to-snap, assisted split view and group layout memory |
| Personal desktop and shortcuts | Side-stage switching and app-center launch |

Switch modes through Control Center, Settings or the Dock. Stage Manager has independent state and layout policies while sharing the underlying window engine. Device validation is ongoing; group layout memory does not imply restoration across restarts.

## Platforms and components

| Component | Runtime | Purpose |
| --- | --- | --- |
| **OpalDesk Android core host (controlled device)** | Android 11–17 (API 30–37) | Local workstation, external displays, window and input management, casting sender |
| **OpalCast Android controller** | Android 5.0+ (API 21+) | Standalone Android receiver; does not require the OpalDesk daemon |
| OpalCast macOS controller | macOS 14+ | Native desktop receiver with USB ADB and LAN connections |
| OpalCast Windows controller | Windows 10/11 x64 | Tauri v2 desktop receiver using WebView2 |
| OpalCast Web controller | Modern browser with the required WebCodecs support | No desktop installation; connects to OpalDesk over the local network |
| Linux / tablet browser | Modern browser with the required WebCodecs support | Uses the Web receiver; codec availability depends on browser and device |

The host and standalone OpalCast receiver have different Android minimum versions. Dedicated HarmonyOS compatibility is not planned. External displays, wireless display, high refresh rates, codecs, and cross-display input depend on the device, ROM, connection, and target app.

## Device captures

These captures are from the Xiaomi Pad 8 Pro (Android 17) and Xiaomi 14 Pro (Android 16) identified on the [device gallery](https://lengsukq.github.io/OpalDesk/overview.html#gallery). They show the local workstation, cross-device casting, and trackpad UI on those configurations; they do not establish compatibility or performance on every device.

<table>
  <tr>
    <td align="center"><img src="site/assets/screenshots/dex-workstation-light.jpg" alt="OpalDesk workstation captured on a tablet" /><br />Local workstation</td>
    <td align="center"><img src="site/assets/screenshots/cast-desktop-phone-to-tablet.jpg" alt="OpalDesk phone-to-tablet desktop cast capture" /><br />Phone-to-tablet cast</td>
    <td align="center"><img src="site/assets/screenshots/phone-trackpad.jpg" alt="OpalDesk phone trackpad capture" /><br />Phone trackpad</td>
  </tr>
</table>

## What it does

- **Multi-window workstation**: Runs apps on separate virtual displays and composes window chrome, the Dock, menu bar, task switcher, and workspace in the client. Supports moving, resizing, snapping, maximizing, window layouts, and saved task layouts.
- **Adaptive app display**: One automatic layout policy replaces manual phone, tablet, and desktop display presets. Window dimensions and interface scaling are managed separately, with logical display headroom on large workspaces. Responsive apps can use single- or multi-pane layouts according to the available space.
- **Per-app interface scaling**: Open app display settings from the window title bar or menu, adjust text and controls using a percentage, and apply on slider release. Preferences are remembered and can be reset to defaults. Window size, position, and display preferences are stored separately.
- **Window resource management**: Background windows can keep a TaskSnapshot and reacquire a virtual display when used; restore time varies by device and app.
- **Touch and input**: Routes touch, keyboard, mouse, scroll, and stylus input. Includes IME display policies, shortcuts, and custom key/mouse bindings. Some ROMs restrict cross-display events, and fallback availability depends on device permissions.
- **External displays**: A USB-C dock or monitor with DisplayPort Alt Mode can host a separate workstation. Available resolution, rotation, and refresh-rate modes are determined by the device and monitor. Wired-display compatibility mode is off by default.
- **Cross-device sessions**: Share a desktop or one app between Android devices. OpalCast controllers are available for Android, macOS, Windows, and the Web. Audio, clipboard, files, notifications, media, camera, and microphone features vary by client and enabled permissions.
- **Personalization and settings**: Theme center, accent colors, icon styles, saved themes, separate local and external UI scaling, searchable settings and optional three-finger gestures.
- **Desktop tools**: Unified app search, Dock and desktop shortcuts, saved workspace layouts, desktop widgets, Notification Center, Control Center, and light/dark themes.
- **Rootless-first activation**: Activate with on-device Wireless Debugging, Shizuku/Sui, or computer ADB. When started through Root, the daemon attempts to drop to the Android shell identity before registering services; optional root enhancement is separate.

### Advanced features

- **Official plugins**: Moonlight and public IPv6 remote access use independently versioned, signed plugins with declarative settings. Install and update plugins independently; ordinary LAN casting does not require them.
- **Multi-device workspace**: One OpalCast can maintain multiple background device connections with one selected casting target at a time. Files, notifications, and clipboard operations are scoped to verified devices; connection methods and capabilities vary by platform.
- **Desktop experience**: Adjustable motion speed, close shrink and glass transparency; region screenshots, display information and a Dock tally widget.
- **Transfers and updates**: Safer resume and no-clobber download handling; manual update checks in Android, macOS and Windows controllers (no installer updates in Web). Windows installers are available; feature coverage and hardware acceptance vary by client and device.

- **Native input and video:** preserves native Android touch, key, wheel and stylus semantics. H.264/HEVC remain defaults; optional AV1 hardware streaming is a preview and requires compatible endpoints.
- **Independent screen-off:** use the casting screen-off action, with simulated blackout fallback when hardware screen-off is unavailable. This is not the system lock action.
- **AI automation preview:** an authorized local MCP endpoint provides state inspection, window control, screenshots and debugging via ADB forwarding; see the [MCP guide](docs/automation-mcp-plan.md).

### Desktop and interconnect enhancements

- **Window management and desktop:** pinned per-app render resolution and DPI, window/instance layout memory, per-window performance HUD, stable Dock order, Pogo-Pin touchpad recognition and improved task group/helper recovery.
- **Interconnect:** independent device workspaces, background USB connections, casting target switching, device-scoped operations and unified resumable file tasks. Windows adds bundled ADB and a portable ZIP.
- **Connection reliability:** Moonlight discovery and latency improvements, negotiation error handling, and certificate-based native receiver trust that survives address changes. Pure Web sessions still require fresh consent.
- **Activation and feedback:** UID-aware runtime storage checks, improved IME composition and restart handling, casting scenario selection, and linked Android receiver diagnostics.

Some features may appear in preview releases first. Availability depends on the release, platform and hardware. See the [changelog](CHANGELOG.md).

## Get started

**Control phone A from phone B:** install `OpalDesk_v<version>.apk` on A and `OpalCast_v<version>.apk` on B. For computers, use `OpalCast_v<version>-macos.zip` or `OpalCast_v<version>-windows-x64-setup.exe` / `.msi`, or open [OpalCast Web](https://lengsukq.github.io/OpalDesk/cast/). Older desktop packages used the OpalDesk name; both Android package names remain unchanged.

1. Install the Android host APK from [GitHub Releases](https://github.com/lengsukq/OpalDesk/releases/latest).
2. Open OpalDesk and use the activation guide to start the engine. Prefer Shizuku/Sui if already configured; on-device Wireless Debugging and computer ADB are also supported. The daemon usually needs activation again after a device reboot.
3. Open the desktop workstation from the OpalDesk console, launch apps, and manage windows from the Dock, window menus, or keyboard shortcuts.
   - Freely resize, snap, maximize, or fullscreen a window. Use the percentage control in its title bar to adjust interface size.
   - If an app does not update its layout after resizing, use Reload app in the window menu or close and reopen it. Dynamic single- or multi-pane transitions depend on the app.
4. For another receiver, put both devices on the same local network, select the receiver from the interconnect screen, and approve pairing. A desktop browser can open the [Web receiver](https://lengsukq.github.io/OpalDesk/cast/) directly.
5. Before using a USB-C display, confirm that the phone or tablet supports wired video output. A port or dock without DisplayPort Alt Mode cannot provide a separate video signal.

See the [User Guide](docs/USER_GUIDE.md) for detailed setup and troubleshooting.

## Permissions and compatibility

The core workstation does not require Accessibility Service and does not use overlay titlebars to assemble windows. Android may request notification, local network, Bluetooth, notification access, microphone, camera, or other permissions when the related feature is enabled. Standalone app windows in the Android receiver require overlay permission on that receiver. Call control, notification sync, and media uplink also have their own optional permissions.

VirtualDisplays, task launch, external displays, refresh rates, and input injection vary across Android devices. Protected content, apps that refuse secondary displays, background restrictions, or ROM limits on platform APIs can result in black screens, failed launches, or incomplete input. Compatibility options are off by default; enable them only to address a specific device issue. Task launch on some OEM ROMs and Windows companion fullscreen behavior still require further validation.

Responsive layouts depend on Android configuration and the app's implementation. Higher interface scaling can reduce available logical space; some apps need to reload to switch layouts. The window engine provides managed-task compatibility handling for unexpected system decorations and status-bar insets without forcibly cropping app content. Results vary by system and app.

The website's multi-window simulator and 3D stage are interactive product illustrations. They do not create real Android VirtualDisplays and do not measure a device's frame rate, wake time, or compatibility. Screenshots in the gallery are from the devices identified on the page.

## Architecture

- **bridge**: Pure Java Android shell daemon. Manages window sessions, the VirtualDisplay pool, display driver, task reconciliation, input routing, remote sessions, and Binder/socket communication.
- **helper**: Android host APK with the console, Compose workspace, window surface host, activation, desktop, external display, interconnect, and settings UI.
- **receiver**: Separate OpalCast Android receiver APK for API 21 and later.
- **macos / windows**: Native Swift 6 macOS app and Tauri v2 Windows app.
- **site**: GitHub Pages showcase, Web Cast receiver, and LAN activation page.
- **plugins / shared/plugins**: Independent official plugin implementations, shared signed format and SDK contracts, built separately from the production host.
- **docs**: User Guide, Android window engine implementation notes, and internationalization specification.

The daemon and host APK communicate over Binder IPC with signature verification. App surfaces enter the Compose workspace through TextureView/SurfaceTexture. Window movement primarily updates client-side geometry; a committed size change resizes the associated display. When display slots are constrained, background windows can be hibernated to snapshots. See the [Android window engine implementation notes](docs/ANDROID_WINDOW_ENGINE_DESIGN.md).

## Local development

Requirements: Android SDK (API 37 / Build Tools 37.0.0) and JDK 21. Desktop clients need their platform toolchains. Configure signing and device access as prompted by the project scripts.

    # Debug APK; the bridge daemon JAR is synchronized during the build
    ./gradlew :helper:assembleDebug

    # Install on a connected device and start the daemon
    ./scripts/dev-deploy.sh --logs

    # Build the OpalCast Android receiver
    ./scripts/build-receiver.sh

    # Native macOS client
    cd macos/OpalDeskMac
    swift build

Build the Windows client on Windows 10/11 x64:

    cd windows
    npm run build

Android JVM unit tests: `./gradlew :bridge:test :helper:testDebugUnitTest`. Release signing instructions are in [scripts/init-signing.sh](scripts/init-signing.sh), [scripts/init-receiver-signing.sh](scripts/init-receiver-signing.sh), and the [changelog](CHANGELOG.md).

## Project documentation

- [User Guide](docs/USER_GUIDE.md)
- [Android window engine implementation notes](docs/ANDROID_WINDOW_ENGINE_DESIGN.md)
- [Cross-client i18n specification](docs/I18N_SPEC.md)
- [Official plugin packaging and publication (Chinese)](plugins/README.md)
- [Official plugin registration and SDK guide (Chinese)](plugins/REGISTRATION.md)
- [OpalCast in-app updates (Chinese)](docs/OPALCAST_IN_APP_UPDATE.md)
- [OpalCast cross-platform UI and acceptance (Chinese)](docs/OPALCAST_UI_OPTIMIZATION_PLAN.md)
- [Interconnect architecture](docs/INTERCONNECT_ARCHITECTURE.md)
- [Device identity and trust](docs/device-trust.md)
- [Native input routing](docs/native-peripheral-routing.md)
- [AV1 streaming preview](docs/av1-beta.md)
- [AI MCP automation preview](docs/automation-mcp-plan.md)
- [Changelog](CHANGELOG.md)
- [Windows client development notes](windows/README.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md)

## License

OpalDesk is licensed under the MIT License. Early external-display experiments were inspired by [ExtBridge](https://github.com/duppjuzo/ExtBridge); the current project has its own package, version line, clients, and implementation. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for third-party components.
