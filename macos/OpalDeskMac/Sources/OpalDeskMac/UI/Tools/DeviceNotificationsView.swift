import SwiftUI
import AppKit
import OpalDeskCore

struct DeviceNotificationsView: View {
    @Bindable var model: AppModel
    @State private var failure = false
    @State private var activeShares = Set<String>()

    var body: some View {
        let _ = model.backgroundNotificationRevision
        let devices = model.backgroundDevices
        VStack(alignment: .leading, spacing: OpalSpacing.md) {
            HStack(spacing: OpalSpacing.md) {
                OpalIconBadge(
                    systemName: "bell.badge.fill",
                    tint: OpalFluidPalette.brandBlue,
                    size: 38,
                    iconSize: 17,
                    cornerRadius: 12
                )
                VStack(alignment: .leading, spacing: 2) {
                    Text(OpalL10n.text("hub.device.notifications")).font(.title2.bold())
                    Text(OpalL10n.text("hub.device.notification_hint")).font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
            }
            .padding(OpalSpacing.md)
            .opalGlassSurface(.panel, cornerRadius: OpalRadius.card)

            ForEach(devices) { device in
                if let manager = model.deviceConnections.existing(device.id), let snapshot = manager.scopedNotifications() {
                    let status = manager.latestDeviceState
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(device.name).font(.subheadline.weight(.semibold))
                            if status.chargingState != nil {
                                let battery = (0...100).contains(status.batteryPct) ? "\(status.batteryPct)%" : "—"
                                let charging = status.chargingState == 1 ? " · " + OpalL10n.text("hub.device.status_charging") : ""
                                Text(battery + charging + " · " + (status.networkType ?? "—")).font(.caption).foregroundStyle(.secondary)
                                if let free = status.storageFreeBytes, let total = status.storageTotalBytes, free >= 0, total >= free {
                                    Text(ByteCountFormatter.string(fromByteCount: free, countStyle: .file) + " / " + ByteCountFormatter.string(fromByteCount: total, countStyle: .file)).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                            if let media = manager.scopedMediaState(fingerprint: snapshot.fingerprint, generation: snapshot.generation), media.active {
                                Text(media.title.isEmpty ? media.appLabel : media.title).font(.caption).lineLimit(1)
                                HStack {
                                    ForEach([MediaActionOp.previous, media.playing ? .pause : .play, .next], id: \.self) { op in
                                        Button {
                                            if !manager.sendScopedMedia(.init(op: op), fingerprint: snapshot.fingerprint, generation: snapshot.generation) { failure = true }
                                        } label: { Image(systemName: op == .previous ? "backward.fill" : op == .next ? "forward.fill" : op == .pause ? "pause.fill" : "play.fill") }
                                    }
                                }
                            }
                        }
                        Spacer()
                        Button {
                            _ = manager.sendScopedNotification(.init(op: .deviceStatus), fingerprint: snapshot.fingerprint, generation: snapshot.generation)
                            _ = manager.sendScopedNotification(.sync(), fingerprint: snapshot.fingerprint, generation: snapshot.generation)
                        } label: { Image(systemName: "arrow.clockwise") }
                    }
                    .padding(OpalSpacing.md)
                    .opalGlassSurface(.card, cornerRadius: OpalRadius.tile)
                    ForEach(manager.hostFileInvitations(generation: snapshot.generation, fingerprint: snapshot.fingerprint)) { invitation in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(invitation.url?.absoluteString ?? invitation.name).font(.subheadline.weight(.semibold)).lineLimit(2)
                                Text(device.name + (invitation.url == nil ? " · " + ByteCountFormatter.string(fromByteCount: invitation.size, countStyle: .file) : ""))
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button(OpalL10n.text(invitation.url == nil ? "hub.device.share_receive" : "hub.device.share_open_link")) {
                                if let url = invitation.url {
                                    guard manager.hostFileInvitations(generation: snapshot.generation, fingerprint: snapshot.fingerprint).contains(invitation),
                                          NSWorkspace.shared.open(url) else { failure = true; return }
                                    _ = manager.finishHostFileInvitation(invitation.id, accepted: true, fingerprint: snapshot.fingerprint, generation: snapshot.generation)
                                } else { receive(invitation, manager: manager, snapshot: snapshot) }
                            }.disabled(activeShares.contains(invitation.id) || model.fileBrowserTransfers.contains { $0.remotePath == invitation.path && !$0.state.isTerminal })
                            Button(OpalL10n.text("hub.device.share_decline")) {
                                _ = manager.finishHostFileInvitation(invitation.id, accepted: false, fingerprint: snapshot.fingerprint, generation: snapshot.generation)
                            }.disabled(activeShares.contains(invitation.id) || model.fileBrowserTransfers.contains { $0.remotePath == invitation.path && !$0.state.isTerminal })
                        }
                        .padding(OpalSpacing.md)
                        .opalGlassSurface(.card, cornerRadius: OpalRadius.tile)
                    }
                }
            }
            if model.preferences.clipboardSyncEnabled {
                ForEach(devices) { device in
                    if let manager = model.deviceConnections.existing(device.id),
                       let snapshot = manager.scopedNotifications() {
                        HStack(spacing: OpalSpacing.sm) {
                            Text(device.name).font(.subheadline.weight(.semibold)).lineLimit(1)
                            Spacer()
                            Button(OpalL10n.text(model.backgroundClipboardFingerprint == snapshot.fingerprint ? "hub.device.clipboard_auto_off" : "hub.device.clipboard_auto_on")) {
                                model.toggleBackgroundClipboard(snapshot.fingerprint, generation: snapshot.generation)
                            }.disabled(model.isAuthenticated || model.isCastTransitionInProgress || !model.popoutManager.controllers.isEmpty)
                            Button {
                                if !manager.refreshScopedClipboard(fingerprint: snapshot.fingerprint, generation: snapshot.generation) { failure = true }
                            } label: { Image(systemName: "arrow.clockwise") }
                            .help(OpalL10n.text("hub.device.clipboard_refresh"))
                            Button(OpalL10n.text("hub.device.clipboard_receive")) {
                                guard let value = manager.scopedClipboardText(fingerprint: snapshot.fingerprint,
                                    generation: snapshot.generation) else { failure = true; return }
                                model.clipboardSync.writeLocalTextSuppressingSync(value)
                            }
                            .buttonStyle(OpalLiquidButtonStyle(variant: .secondary, size: .small, isPill: true))
                            Menu(OpalL10n.text("hub.device.clipboard_image")) {
                                Button(OpalL10n.text("hub.device.clipboard_receive_image")) {
                                    guard let data = manager.scopedClipboardImage(fingerprint: snapshot.fingerprint,
                                        generation: snapshot.generation),
                                        model.clipboardSync.writeLocalPNGSuppressingSync(data) else { failure = true; return }
                                }
                                Button(OpalL10n.text("hub.device.clipboard_send_image")) {
                                    let board = NSPasteboard.general
                                    guard let raw = board.data(forType: .png) ?? board.data(forType: .tiff) else {
                                        failure = true; return
                                    }
                                    let tiff = board.data(forType: .png) == nil
                                    Task { @MainActor in
                                        let png = await Task.detached(priority: .utility) {
                                            ClipboardSyncManager.normalizePNGData(raw, isTIFF: tiff)
                                        }.value
                                        guard model.preferences.clipboardSyncEnabled, let png,
                                              manager.sendScopedClipboardImage(png, fingerprint: snapshot.fingerprint,
                                                generation: snapshot.generation) else { failure = true; return }
                                    }
                                }
                            }
                            .menuStyle(.borderlessButton)
                            Button(OpalL10n.text("hub.device.clipboard_send")) {
                                guard let value = NSPasteboard.general.string(forType: .string),
                                      manager.sendScopedClipboardText(value, fingerprint: snapshot.fingerprint,
                                          generation: snapshot.generation) else { failure = true; return }
                            }
                            .buttonStyle(OpalLiquidButtonStyle(variant: .prominent, size: .small, isPill: true))
                            Button(OpalL10n.text("hub.device.share_open_on_host")) {
                                guard let raw = NSPasteboard.general.string(forType: .string), let url = HostFileInvitation.validatedWebLink(raw) else { failure = true; return }
                                let panel = NSAlert(); panel.messageText = device.name; panel.informativeText = url.absoluteString
                                panel.addButton(withTitle: OpalL10n.text("hub.device.share_open_link")); panel.addButton(withTitle: "Cancel")
                                if panel.runModal() == .alertFirstButtonReturn && !manager.openScopedWebLink(raw, fingerprint: snapshot.fingerprint, generation: snapshot.generation) { failure = true }
                            }
                        }
                        .padding(.horizontal, OpalSpacing.md)
                        .padding(.vertical, 10)
                        .opalGlassSurface(.card, cornerRadius: OpalRadius.tile)
                        .id("\(device.id):\(snapshot.generation):clipboard")
                    }
                }
            }
            if !model.preferences.notificationsSyncEnabled {
                OpalEmptyStateRow(
                    icon: "bell.slash",
                    title: OpalL10n.text("hub.device.notification_disabled"),
                    subtitle: OpalL10n.text("hub.device.notification_hint")
                )
                .opalGlassSurface(.panel, cornerRadius: OpalRadius.panel)
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: OpalSpacing.md) {
                        ForEach(devices) { device in
                            VStack(alignment: .leading, spacing: OpalSpacing.sm) {
                                HStack {
                                    Text(device.name).font(.headline)
                                    Spacer()
                                    StatusBadgeView(
                                        text: OpalL10n.text(device.state.isConnected ? "files.device.online" : "files.device.offline"),
                                        color: device.state.isConnected ? OpalFluidPalette.brandEmerald : OpalFluidPalette.brandAmber,
                                        showDot: device.state.isConnected
                                    )
                                }
                                if let manager = model.deviceConnections.existing(device.id),
                                   let snapshot = manager.scopedNotifications() {
                                    if snapshot.items.isEmpty {
                                        Text(OpalL10n.text("hub.device.notification_empty"))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    ForEach(snapshot.items) { item in
                                        ScopedNotificationRow(item: item) { action in
                                            if !manager.sendScopedNotification(action, fingerprint: snapshot.fingerprint,
                                                                               generation: snapshot.generation) {
                                                failure = true
                                            }
                                        }
                                        .padding(OpalSpacing.md)
                                        .opalGlassSurface(.card, cornerRadius: OpalRadius.tile)
                                        .id("\(device.id):\(snapshot.generation):\(item.key)")
                                    }
                                } else {
                                    Text(OpalL10n.text("files.device.offline"))
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .padding(OpalSpacing.md)
                            .opalGlassSurface(.panel, cornerRadius: OpalRadius.panel)
                        }
                    }
                }
            }
        }
        .padding(18)
        .background(OpalAmbientBackdrop())
        .alert(OpalL10n.text("hub.device.clipboard_unavailable"), isPresented: $failure) {
            Button("OK", role: .cancel) {}
        }
    }

    @MainActor private func receive(_ offer: HostFileInvitation, manager: CompanionConnectionManager,
                                    snapshot: CompanionConnectionManager.ScopedNotificationSnapshot) {
        guard activeShares.insert(offer.id).inserted else { return }
        let panel = NSSavePanel()
        panel.nameFieldStringValue = offer.name
        panel.canCreateDirectories = true
        panel.begin { result in
            Task { @MainActor in
                defer { activeShares.remove(offer.id) }
                guard result == .OK, let url = panel.url else { return }
                model.receiveHostInvitation(offer, manager: manager, snapshot: snapshot, destination: url)
            }
        }
    }

}

private struct ScopedNotificationRow: View {
    let item: RemoteNotificationItem
    let send: (NotificationActionPayload) -> Void
    @State private var reply = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(item.displayAppLabel).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                Spacer()
                if item.clearable {
                    Button { send(.dismiss(key: item.key)) } label: { Image(systemName: "xmark.circle") }
                        .buttonStyle(.borderless)
                }
            }
            if !item.title.isEmpty { Text(item.title).font(.headline) }
            if !item.text.isEmpty { Text(item.text).textSelection(.enabled) }
            if !item.otpCode.isEmpty {
                Button(OpalL10n.text("common.copy") + " " + item.otpCode) {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(item.otpCode, forType: .string)
                }
            }
            ForEach(item.displayActions.prefix(3)) { action in
                Button(action.label) { send(.invokeAction(key: item.key, actionIndex: action.index)) }
            }
            if item.canReply {
                HStack {
                    TextField(item.replyLabel.isEmpty ? OpalL10n.text("common.send") : item.replyLabel, text: $reply)
                    Button(OpalL10n.text("common.send")) {
                        let value = reply.trimmingCharacters(in: .whitespacesAndNewlines)
                        if !value.isEmpty { send(.reply(key: item.key, text: value)); reply = "" }
                    }
                    .disabled(reply.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
        .padding(.vertical, 4)
    }
}
