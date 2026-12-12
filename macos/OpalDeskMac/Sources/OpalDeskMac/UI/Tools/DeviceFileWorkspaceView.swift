import SwiftUI
import AppKit
import OpalDeskCore

/// Window-local navigation; every operation captures a device-specific channel.
struct DeviceFileWorkspaceView: View {
    @Bindable var model: AppModel
    let fingerprint: String
    @State private var path = "/sdcard"
    @State private var items: [RemoteFileItem] = []
    @State private var error: String?
    @State private var loading = false
    @State private var generation = UUID()

    private var channel: DeviceFileChannel? {
        if let channel = model.deviceConnections.existing(fingerprint)?.openDeviceFileChannel(fingerprint: fingerprint),
           channel.isConnected { return channel }
        if let channel = model.deviceFileChannel, channel.fingerprint == fingerprint, channel.isConnected { return channel }
        return nil
    }
    private var online: Bool {
        _ = model.backgroundDevices
        return channel != nil
    }
    private var deviceName: String {
        model.fileDeviceChoices.first { $0.id == fingerprint }?.name ?? String(fingerprint.prefix(8))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: OpalSpacing.md) {
            HStack(spacing: OpalSpacing.sm) {
                OpalIconBadge(
                    systemName: "folder.fill",
                    tint: OpalFluidPalette.brandBlue,
                    size: 36,
                    iconSize: 16,
                    cornerRadius: 11
                )
                VStack(alignment: .leading, spacing: 2) {
                    Text(deviceName).font(.headline)
                    StatusBadgeView(
                        text: OpalL10n.text(online ? "files.device.online" : "files.device.offline"),
                        color: online ? OpalFluidPalette.brandEmerald : OpalFluidPalette.brandAmber,
                        showDot: online
                    )
                }
                Spacer()
                Button { refresh() } label: { Image(systemName: "arrow.clockwise") }
                    .buttonStyle(OpalLiquidButtonStyle(variant: .secondary, size: .small, isPill: true))
                Button {
                    path = FileBrowserPresentation.parentPath(of: path) ?? "/sdcard"
                    refresh()
                } label: { Image(systemName: "arrow.up") }
                    .buttonStyle(OpalLiquidButtonStyle(variant: .secondary, size: .small, isPill: true))
                    .disabled(path == "/sdcard")
                Button {
                    guard let channel else { return }
                    let panel = NSOpenPanel()
                    panel.allowsMultipleSelection = true
                    panel.canChooseDirectories = false
                    if panel.runModal() == .OK {
                        model.uploadFilesToRemoteDirectory(panel.urls, remoteDirectory: path, scopedChannel: channel)
                    }
                } label: { Image(systemName: "square.and.arrow.up") }
                    .buttonStyle(OpalLiquidButtonStyle(variant: .prominent, size: .small, isPill: true))
                    .disabled(!online)
                Button {
                    guard let channel else { return }
                    let urls = (NSPasteboard.general.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL]) ?? []
                    model.uploadFilesToRemoteDirectory(urls, remoteDirectory: path, scopedChannel: channel)
                } label: { Image(systemName: "doc.on.clipboard") }
                    .help(OpalL10n.text("hub.device.paste_files"))
                    .buttonStyle(OpalLiquidButtonStyle(variant: .secondary, size: .small, isPill: true))
                    .disabled(!online)
            }
            .padding(OpalSpacing.md)
            .opalGlassSurface(.panel, cornerRadius: OpalRadius.card)

            HStack(spacing: OpalSpacing.sm) {
                Image(systemName: "folder.badge.gearshape")
                    .font(.caption)
                    .foregroundStyle(OpalFluidPalette.secondaryText)
                Text(path).font(.caption.monospaced()).textSelection(.enabled)
                Spacer()
                if loading { ProgressView().controlSize(.small) }
            }
            .padding(.horizontal, OpalSpacing.md)
            .padding(.vertical, 9)
            .opalGlassSurface(.card, cornerRadius: OpalRadius.tile)

            if let error {
                OpalNoticeBanner(tone: .error, message: error, isSelectable: true)
            }

            ScrollView {
                LazyVStack(spacing: 8) {
                    ForEach(items) { item in
                        Button {
                            if item.isDirectory {
                                path = item.path
                                refresh()
                            } else if let channel {
                                model.downloadRemoteItems([item], scopedChannel: channel)
                            }
                        } label: {
                            HStack(spacing: OpalSpacing.md) {
                                OpalIconBadge(
                                    systemName: item.isDirectory ? "folder.fill" : "doc.fill",
                                    tint: item.isDirectory ? OpalFluidPalette.brandBlue : OpalFluidPalette.brandIndigo,
                                    size: 32,
                                    iconSize: 14,
                                    cornerRadius: 10
                                )
                                Text(item.name)
                                    .font(.subheadline.weight(.medium))
                                    .lineLimit(1)
                                Spacer()
                                if !item.isDirectory {
                                    Text(FileBrowserPresentation.formatByteCount(item.sizeBytes))
                                        .font(.caption)
                                        .foregroundStyle(OpalFluidPalette.secondaryText)
                                    Image(systemName: "arrow.down.circle.fill")
                                        .foregroundStyle(OpalFluidPalette.brandBlue)
                                } else {
                                    Image(systemName: "chevron.right")
                                        .font(.caption)
                                        .foregroundStyle(OpalFluidPalette.tertiaryText)
                                }
                            }
                            .padding(.horizontal, OpalSpacing.md)
                            .padding(.vertical, 10)
                            .opalGlassSurface(.card, cornerRadius: OpalRadius.tile)
                            .opalInteractiveHover(cornerRadius: OpalRadius.tile, lift: false)
                        }
                        .buttonStyle(.plain)
                        .disabled(!online)
                    }
                }
                .padding(OpalSpacing.sm)
            }
            .opalGlassSurface(.panel, cornerRadius: OpalRadius.panel)

            let scopedTransfers = model.fileBrowserTransfers.filter { $0.deviceFingerprint == fingerprint }
            if !scopedTransfers.isEmpty {
                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
                        ForEach(scopedTransfers) { item in
                            HStack(spacing: OpalSpacing.sm) {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.fileName).font(.subheadline.weight(.medium)).lineLimit(1)
                                    Text(item.statusSummary).font(.caption).foregroundStyle(.secondary)
                                    ProgressView(value: item.fractionCompleted)
                                }
                                if item.canRetry {
                                    Button {
                                        if let channel { model.retryFileBrowserTransfer(id: item.id, scopedChannel: channel) }
                                    } label: { Image(systemName: "arrow.clockwise") }
                                        .buttonStyle(OpalLiquidButtonStyle(variant: .secondary, size: .small, isPill: true))
                                        .disabled(!online)
                                }
                                if !item.state.isTerminal {
                                    Button { model.cancelFileBrowserTransfer(id: item.id) } label: { Image(systemName: "xmark.circle") }
                                        .buttonStyle(OpalLiquidButtonStyle(variant: .secondary, size: .small, isPill: true))
                                }
                            }
                            .padding(OpalSpacing.md)
                            .opalGlassSurface(.card, cornerRadius: OpalRadius.tile)
                        }
                    }
                }
                .frame(maxHeight: 160)
                .padding(OpalSpacing.sm)
                .opalGlassSurface(.panel, cornerRadius: OpalRadius.card)
            }
        }
        .padding(18)
        .background(OpalAmbientBackdrop())
        .dropDestination(for: URL.self) { urls, _ in
            guard let channel, channel.isConnected else { return false }
            let files = FileBrowserPresentation.filterUploadableLocalFiles(urls.filter(\.isFileURL))
            guard !files.isEmpty else { return false }
            model.uploadFilesToRemoteDirectory(files, remoteDirectory: path, scopedChannel: channel)
            return true
        }
        .onAppear { refresh() }
        .onChange(of: online) { _, _ in refresh() }
    }

    private func refresh() {
        let request = UUID()
        generation = request
        guard let channel else {
            items = []
            loading = false
            error = OpalL10n.text("app.files.disconnected")
            return
        }
        loading = true
        error = nil
        let requestedPath = path
        Task { @MainActor in
            do {
                let entries = try await channel.client.listDirectory(path: requestedPath)
                guard generation == request else { return }
                guard channel.isConnected else {
                    loading = false
                    return
                }
                items = entries.map { entry in
                    RemoteFileItem(name: entry.name, path: entry.path, isDirectory: entry.isDir,
                                   sizeBytes: entry.size, modifiedAtMs: entry.modifiedMs, mimeType: entry.mime)
                }
                loading = false
            } catch {
                guard generation == request else { return }
                self.error = error.localizedDescription
                loading = false
            }
        }
    }
}
