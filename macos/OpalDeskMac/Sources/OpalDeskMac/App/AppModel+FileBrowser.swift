import AppKit
import CryptoKit
import Foundation
import OpalDeskCore
import os

// MARK: - Bidirectional Remote File Browser, Storage Analyzer, Finder WebDAV Mount & Quick Look Cache

/// Capability exists only on the authenticated companion generation that issued it.
struct InvitationDownloadContext {
    let offer: HostFileInvitation
    let manager: CompanionConnectionManager
    let snapshot: CompanionConnectionManager.ScopedNotificationSnapshot
    var isLive: Bool {
        manager.hostFileInvitations(generation: snapshot.generation, fingerprint: snapshot.fingerprint)
            .contains { $0.id == offer.id }
    }
    func finish(accepted: Bool) {
        _ = manager.finishHostFileInvitation(offer.id, accepted: accepted,
            fingerprint: snapshot.fingerprint, generation: snapshot.generation)
    }
    func channel() -> DeviceFileChannel? {
        manager.openDeviceFileChannel(fingerprint: snapshot.fingerprint,
            invitation: offer, generation: snapshot.generation)
    }
}

extension AppModel {
    private enum FileBrowserTuning {
        static let maxThumbnailCacheEntries: Int = 240
        static let maxQuickLookCacheBytes: Int64 = 256 * 1024 * 1024
        static let maxQuickLookCacheEntries: Int = 64
    }

    public func openFileBrowserWindow() {
        onRequestOpenFileBrowserWindow?()
        NSApp.activate(ignoringOtherApps: true)
    }

    public func ensureFileBrowserInitialLoad() {
        ensureFileDeviceSelection()
        guard isFileDeviceConnected else { return }
        if fileBrowserItems.isEmpty && !isLoadingFileBrowser {
            navigateFileBrowser(to: fileBrowserCurrentPath)
        }
    }

    public func makeFileBrowserActions() -> RemoteFileBrowserActions {
        let channel = deviceFileChannel
        return RemoteFileBrowserActions(
            onNavigateToPath: { [weak self] path in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.navigateFileBrowser(to: path)
            },
            onRefreshDirectory: { [weak self] path in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.refreshFileBrowser(path: path)
            },
            onCreateFolder: { [weak self] parentPath, name in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.createRemoteFolder(parentPath: parentPath, name: name)
            },
            onUploadFiles: { [weak self] localURLs, remoteDirectory in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.uploadFilesToRemoteDirectory(localURLs, remoteDirectory: remoteDirectory)
            },
            onDownloadItems: { [weak self] items in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.downloadRemoteItems(items)
            },
            onRenameItem: { [weak self] item, newName in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.renameRemoteItem(item, newName: newName)
            },
            onDeleteItems: { [weak self] items in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.deleteRemoteItems(items)
            },
            onInstallApk: { [weak self] item in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.presentApkInstaller(forRemoteItem: item)
            },
            onRequestThumbnail: { [weak self] item in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.requestRemoteThumbnail(for: item)
            },
            onScanStorage: { [weak self] in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.scanRemoteStorage()
            },
            onCancelTransfer: { [weak self] transferItemId in
                self?.cancelFileBrowserTransfer(id: transferItemId)
            },
            onRetryTransfer: { [weak self] transferItemId in
                self?.retryFileBrowserTransfer(id: transferItemId)
            },
            onDismissTransfer: { [weak self] transferItemId in
                self?.dismissFileBrowserTransfer(id: transferItemId)
            },
            onClearCompletedTransfers: { [weak self] in
                self?.clearCompletedFileBrowserTransfers()
            },
            onToggleFinderMount: { [weak self] in
                self?.toggleFinderMount()
            },
            onOpenFinderMount: { [weak self] in
                self?.openMountedFinderVolume()
            },
            onUnmountFinder: { [weak self] in
                guard let self else { return }
                Task { await self.unmountFinderIfNeeded(showToastOnSuccess: true) }
            },
            onQuickLookItem: { [weak self] item in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.previewRemoteItemWithQuickLook(item)
            },
            onOpenItem: { [weak self] item in
                guard self?.deviceFileChannel === channel, channel?.isConnected == true else { return }
                self?.openRemoteItemDirectly(item)
            },
            onOpenAppPopout: { [weak self] app in
                guard self?.deviceFileChannel === channel, let channel, channel.isConnected else { return }
                self?.openAppPopoutForRemotePackage(
                    packageName: app.pkg,
                    appLabel: app.displayLabel,
                    preferredDeviceKey: channel.fingerprint,
                    preferredDeviceName: channel.deviceName
                )
            },
            onPullFileForDrag: { [fileBrowserClient] remotePath, destinationURL in
                try await fileBrowserClient.pullFile(remotePath: remotePath, toLocalURL: destinationURL)
            }
        )
    }

    // MARK: - Native Finder WebDAV Volume Mount

    public func toggleFinderMount() {
        ensureFileDeviceSelection()
        guard let id = fileDeviceFingerprint, !finderUnmountingDevices.contains(id) else { return }
        if finderMountState.isMounted {
            Task { await unmountFinderDevice(id, showToastOnSuccess: true) }
            return
        }
        guard finderMountState != .mounting else { return }
        guard let channel = deviceFileChannel, channel.isConnected,
              channel.fingerprint == id, let manager = deviceFinderMounts.manager(for: id),
              finderMountTasks[id] == nil else {
            let msg = OpalL10n.text("app.files.mount_disconnected")
            fileBrowserError = msg
            showToast(msg)
            return
        }

        let targetDeviceName = channel.deviceName
        let browserClient = channel.client
        let backend = CompanionRemoteFileSystemBackend(browserClient: browserClient) { [weak self] localURL, toRemoteDirectory, remoteFileName in
            guard let self else { throw RemoteFileSystemError.ioError(OpalL10n.text("app.files.session_closed")) }
            guard let remotePath = FileBrowserPresentation.joining(base: toRemoteDirectory, name: remoteFileName) else {
                throw RemoteFileSystemError.invalidPath("\(toRemoteDirectory)/\(remoteFileName)")
            }
            _ = try await self.uploadFileAwaitingAck(
                url: localURL,
                remoteFileNameOverride: remotePath,
                channel: channel,
                trackAsApkUpload: false,
                onProgress: { _ in }
            )
        }

        finderMountChannels[id] = channel
        finderMountState = .mounting
        manager.setOnStateChanged { [weak self] _ in
            Task { @MainActor [weak self] in
                guard self?.fileDeviceFingerprint == id else { return }
                self?.refreshSelectedFinderMountState()
            }
        }
        finderMountTasks[id] = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                self.finderMountTasks.removeValue(forKey: id)
                if !manager.currentState.isMounted, self.finderMountChannels[id] === channel {
                    self.finderMountChannels.removeValue(forKey: id)
                }
                self.refreshSelectedFinderMountState()
            }
            do {
                await self.finderRecoveryTask?.value
                try Task.checkCancellation()
                guard channel.isConnected else { throw RemoteFileBrowserError.notConnected }
                let mountPoint = try await manager.mount(
                    deviceName: targetDeviceName,
                    backend: backend,
                    rootPath: "/sdcard"
                )
                guard !Task.isCancelled, channel.isConnected else {
                    await manager.unmount()
                    return
                }
                guard self.fileDeviceFingerprint == id else { return }
                NSWorkspace.shared.selectFile(nil, inFileViewerRootedAtPath: mountPoint.path)
                self.showToast(
                    OpalL10n.format("app.files.mounted_fmt", targetDeviceName),
                    durationSeconds: 5.0,
                    actionTitle: OpalL10n.text("common.open_finder"),
                    revealURL: mountPoint
                )
            } catch is CancellationError {
                // The device-scoped unmount operation owns cleanup.
            } catch {
                OpalDeskLog.file.error("Finder WebDAV mount failed: \(error.localizedDescription, privacy: .public)")
                if self.fileDeviceFingerprint == id {
                    self.fileBrowserError = error.localizedDescription
                    self.showToast(error.localizedDescription)
                }
            }
        }
    }

    public func openMountedFinderVolume() {
        guard let id = fileDeviceFingerprint,
              let mountPoint = deviceFinderMounts.existing(id)?.currentState.mountPoint else { return }
        NSWorkspace.shared.selectFile(nil, inFileViewerRootedAtPath: mountPoint.path)
    }

    public func unmountFinderIfNeeded(showToastOnSuccess: Bool = false) async {
        guard let id = fileDeviceFingerprint else { return }
        await unmountFinderDevice(id, showToastOnSuccess: showToastOnSuccess)
    }

    func refreshSelectedFinderMountState() {
        guard let id = fileDeviceFingerprint else {
            finderMountState = .unmounted
            return
        }
        if finderUnmountingDevices.contains(id) || finderMountTasks[id] != nil {
            finderMountState = .mounting
        } else {
            finderMountState = deviceFinderMounts.existing(id)?.currentState ?? .unmounted
        }
    }

    func retireDisconnectedFinderMounts() {
        for (id, channel) in finderMountChannels where !channel.isConnected {
            guard !finderUnmountingDevices.contains(id) else { continue }
            Task { @MainActor [weak self] in
                guard let self, self.finderMountChannels[id] === channel, !channel.isConnected else { return }
                await self.unmountFinderDevice(id, showToastOnSuccess: false)
            }
        }
    }

    private func unmountFinderDevice(_ id: String, showToastOnSuccess: Bool) async {
        guard let manager = deviceFinderMounts.existing(id),
              finderUnmountingDevices.insert(id).inserted else { return }
        refreshSelectedFinderMountState()
        let task = finderMountTasks[id]
        task?.cancel()
        await task?.value
        await manager.unmount()
        finderMountChannels.removeValue(forKey: id)
        finderUnmountingDevices.remove(id)
        refreshSelectedFinderMountState()
        if showToastOnSuccess && fileDeviceFingerprint == id {
            showToast(OpalL10n.text("app.files.unmounted"))
        }
    }

    /// Non-blocking unmount invoked during `cleanupOnTerminate()` so `@MainActor` never stalls on exit,
    /// covering both `.mounted` and in-flight `.mounting` states.
    func detachFinderUnmountIfNeeded() {
        finderMountState = .unmounted
        for task in finderMountTasks.values { task.cancel() }
        deviceFinderMounts.detachAll()
    }

    // MARK: - Quick Look Bounded Temp Cache & Preview

    /// Downloads a remote non-directory file into a bounded temporary cache (`OpalDeskQuickLook`) keyed by
    /// `device + path + sizeBytes + modifiedAtMs` so repeated Spacebar Quick Look previews open instantaneously.
    public func downloadForQuickLook(_ item: RemoteFileItem) async throws -> URL {
        guard let channel = deviceFileChannel else { throw RemoteFileBrowserError.notConnected }
        return try await downloadForQuickLook(item, channel: channel)
    }

    private func downloadForQuickLook(_ item: RemoteFileItem, channel: DeviceFileChannel) async throws -> URL {
        guard !item.isDirectory else {
            throw RemoteFileBrowserError.localFileError(OpalL10n.text("app.files.quicklook_folder"))
        }
        try Task.checkCancellation()
        guard channel.isConnected, !channel.fingerprint.isEmpty else {
            throw RemoteFileBrowserError.notConnected
        }

        let cacheRoot = Self.quickLookCacheRootURL()
        let keyHash = Self.quickLookCacheKey(for: item, device: channel.fingerprint)
        let entryDir = cacheRoot.appendingPathComponent(keyHash, isDirectory: true)
        let safeName = RemoteFilePromiseDelegate.sanitizedFileName(item.name)
        let destinationURL = entryDir.appendingPathComponent(safeName)

        let fm = FileManager.default
        if fm.fileExists(atPath: destinationURL.path) {
            let existingSize = Int64((try? destinationURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? -1)
            if item.sizeBytes <= 0 || existingSize == item.sizeBytes {
                try? fm.setAttributes([.modificationDate: Date()], ofItemAtPath: entryDir.path)
                return destinationURL
            }
        }

        try fm.createDirectory(at: entryDir, withIntermediateDirectories: true)
        let savedURL = try await channel.client.pullFile(
            remotePath: item.path,
            toLocalURL: destinationURL
        )
        try? fm.setAttributes([.modificationDate: Date()], ofItemAtPath: entryDir.path)
        Task.detached(priority: .utility) {
            AppModel.pruneQuickLookCacheIfNeeded(cacheRoot: cacheRoot, keepingDirName: keyHash)
        }
        return savedURL
    }

    public func previewRemoteItemWithQuickLook(_ item: RemoteFileItem) {
        guard !item.isDirectory, let channel = deviceFileChannel, channel.isConnected else { return }
        quickLookDownloadTask?.cancel()
        let requestID = UUID()
        quickLookRequestID = requestID
        quickLookLoadingPath = item.path

        quickLookDownloadTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.quickLookRequestID == requestID {
                    self.quickLookRequestID = nil
                    self.quickLookLoadingPath = nil
                }
            }
            do {
                try Task.checkCancellation()
                guard self.deviceFileChannel === channel else { return }
                let localURL = try await self.downloadForQuickLook(item, channel: channel)
                guard !Task.isCancelled, self.quickLookRequestID == requestID,
                      self.deviceFileChannel === channel else { return }
                self.quickLookCoordinator.togglePreview(url: localURL)
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled, self.quickLookRequestID == requestID else { return }
                OpalDeskLog.file.warning("Quick Look download failed for \(item.path, privacy: .public): \(error.localizedDescription, privacy: .public)")
                self.showToast(OpalL10n.format("app.files.quicklook_failed_fmt", error.localizedDescription))
            }
        }
    }

    /// Streams a remote file into the bounded LRU temp cache (instant hit on repeat opens) and launches
    /// it directly with macOS's default application without cluttering the user's Downloads folder.
    public func openRemoteItemDirectly(_ item: RemoteFileItem) {
        guard !item.isDirectory, let channel = deviceFileChannel, channel.isConnected else { return }
        quickLookDownloadTask?.cancel()
        let requestID = UUID()
        quickLookRequestID = requestID
        quickLookLoadingPath = item.path

        quickLookDownloadTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.quickLookRequestID == requestID {
                    self.quickLookRequestID = nil
                    self.quickLookLoadingPath = nil
                }
            }
            do {
                try Task.checkCancellation()
                guard self.deviceFileChannel === channel else { return }
                let localURL = try await self.downloadForQuickLook(item, channel: channel)
                guard !Task.isCancelled, self.quickLookRequestID == requestID,
                      self.deviceFileChannel === channel else { return }
                let opened = NSWorkspace.shared.open(localURL)
                if !opened {
                    self.quickLookCoordinator.togglePreview(url: localURL)
                }
                self.showToast(OpalL10n.format("app.files.direct_opened_fmt", item.name), revealURL: localURL)
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled, self.quickLookRequestID == requestID else { return }
                OpalDeskLog.file.warning("Direct open failed for \(item.path, privacy: .public): \(error.localizedDescription, privacy: .public)")
                self.showToast(OpalL10n.format("app.files.direct_open_failed_fmt", error.localizedDescription))
            }
        }
    }

    static func purgeQuickLookCache() {
        let root = quickLookCacheRootURL()
        if FileManager.default.fileExists(atPath: root.path) {
            try? FileManager.default.removeItem(at: root)
        }
    }

    private nonisolated static func quickLookCacheRootURL() -> URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent("OpalDeskQuickLook", isDirectory: true)
    }

    private static func quickLookCacheKey(for item: RemoteFileItem, device: String) -> String {
        let raw = "\(device)|\(item.path)|\(item.sizeBytes)|\(item.modifiedAtMs)"
        let digest = SHA256.hash(data: Data(raw.utf8))
        return digest.prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    private nonisolated static func pruneQuickLookCacheIfNeeded(cacheRoot: URL, keepingDirName: String) {
        let fm = FileManager.default
        guard let entries = try? fm.contentsOfDirectory(
            at: cacheRoot,
            includingPropertiesForKeys: [.isDirectoryKey, .contentModificationDateKey],
            options: []
        ) else { return }

        struct EntryStat {
            let url: URL
            let modifiedAt: Date
            let bytes: Int64
        }

        var stats: [EntryStat] = []
        var totalBytes: Int64 = 0
        for entry in entries {
            let modDate = (try? entry.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
            var dirBytes: Int64 = 0
            if let children = try? fm.contentsOfDirectory(at: entry, includingPropertiesForKeys: [.fileSizeKey], options: []) {
                for child in children {
                    dirBytes += Int64((try? child.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
                }
            }
            totalBytes += dirBytes
            stats.append(EntryStat(url: entry, modifiedAt: modDate, bytes: dirBytes))
        }

        guard stats.count > FileBrowserTuning.maxQuickLookCacheEntries
            || totalBytes > FileBrowserTuning.maxQuickLookCacheBytes
        else {
            return
        }

        let sortedOldestFirst = stats.sorted { $0.modifiedAt < $1.modifiedAt }
        var remainingCount = stats.count
        var remainingBytes = totalBytes
        for stat in sortedOldestFirst {
            if stat.url.lastPathComponent == keepingDirName { continue }
            if remainingCount <= FileBrowserTuning.maxQuickLookCacheEntries
                && remainingBytes <= FileBrowserTuning.maxQuickLookCacheBytes
            {
                break
            }
            try? fm.removeItem(at: stat.url)
            remainingCount -= 1
            remainingBytes -= stat.bytes
        }
    }

    // MARK: - Directory Navigation, CRUD & File Transfers

    public func navigateFileBrowser(to path: String) {
        let normalized = FileBrowserPresentation.normalizePath(path)
        fileBrowserCurrentPath = normalized
        refreshFileBrowser(path: normalized)
    }

    public func refreshFileBrowser(path: String) {
        let normalized = FileBrowserPresentation.normalizePath(path)
        guard let channel = deviceFileChannel, channel.isConnected else {
            fileBrowserError = OpalL10n.text("app.files.disconnected")
            isLoadingFileBrowser = false
            return
        }

        fileBrowserDirectoryTask?.cancel()
        isLoadingFileBrowser = true
        fileBrowserError = nil

        fileBrowserDirectoryTask = Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                let entries = try await channel.client.listDirectory(path: normalized)
                guard !Task.isCancelled, self.deviceFileChannel === channel else { return }
                let mapped = entries.map { entry in
                    RemoteFileItem(
                        name: entry.name,
                        path: entry.path,
                        isDirectory: entry.isDir,
                        sizeBytes: entry.size,
                        modifiedAtMs: entry.modifiedMs,
                        mimeType: entry.mime,
                        thumbnailData: self.fileBrowserThumbnailCache[entry.path]
                    )
                }
                self.fileBrowserItems = mapped
                self.isLoadingFileBrowser = false
                self.fileBrowserError = nil
            } catch is CancellationError {
                if self.deviceFileChannel === channel { self.isLoadingFileBrowser = false }
            } catch {
                guard self.deviceFileChannel === channel else { return }
                OpalDeskLog.file.warning("listDirectory(\(normalized, privacy: .public)) failed: \(error.localizedDescription, privacy: .public)")
                self.isLoadingFileBrowser = false
                self.fileBrowserError = error.localizedDescription
            }
        }
    }

    public func createRemoteFolder(parentPath: String, name: String) {
        guard let channel = deviceFileChannel, channel.isConnected else { return }
        guard let targetPath = FileBrowserPresentation.joining(base: parentPath, name: name) else {
            fileBrowserError = OpalL10n.format("app.files.invalid_folder_fmt", name)
            return
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                try await channel.client.makeDirectory(path: targetPath)
                guard self.deviceFileChannel === channel else { return }
                self.refreshFileBrowser(path: parentPath)
                self.showToast(OpalL10n.format("app.files.created_folder_fmt", name))
            } catch {
                self.fileBrowserError = error.localizedDescription
            }
        }
    }

    public func renameRemoteItem(_ item: RemoteFileItem, newName: String) {
        guard let channel = deviceFileChannel, channel.isConnected else { return }
        guard let parent = FileBrowserPresentation.parentPath(of: item.path),
              let newPath = FileBrowserPresentation.joining(base: parent, name: newName)
        else {
            fileBrowserError = OpalL10n.format("app.files.invalid_rename_fmt", newName)
            return
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                try await channel.client.rename(from: item.path, to: newPath)
                guard self.deviceFileChannel === channel else { return }
                self.refreshFileBrowser(path: self.fileBrowserCurrentPath)
                self.showToast(OpalL10n.format("app.files.renamed_fmt", newName))
            } catch {
                self.fileBrowserError = error.localizedDescription
            }
        }
    }

    public func deleteRemoteItems(_ items: [RemoteFileItem]) {
        guard !items.isEmpty, let channel = deviceFileChannel, channel.isConnected else { return }
        Task { @MainActor [weak self] in
            guard let self else { return }
            var deletedCount = 0
            var lastError: String?
            for item in items {
                do {
                    guard self.deviceFileChannel === channel else { return }
                    try await channel.client.delete(path: item.path)
                    guard self.deviceFileChannel === channel else { return }
                    deletedCount += 1
                    self.fileBrowserThumbnailCache.removeValue(forKey: item.path)
                } catch {
                    lastError = error.localizedDescription
                }
            }
            self.refreshFileBrowser(path: self.fileBrowserCurrentPath)
            if self.fileBrowserStorageReport != nil && deletedCount > 0 {
                self.scanRemoteStorage()
            }
            if let lastError {
                self.fileBrowserError = lastError
            } else if deletedCount > 0 {
                self.showToast(OpalL10n.format("app.files.deleted_count_fmt", deletedCount))
            }
        }
    }

    public func uploadFilesToRemoteDirectory(_ localURLs: [URL], remoteDirectory: String, retryItem: RemoteFileTransferItem? = nil, scopedChannel: DeviceFileChannel? = nil) {
        guard let channel = scopedChannel ?? deviceFileChannel, channel.isConnected else {
            fileBrowserError = OpalL10n.text("app.files.disconnected")
            return
        }
        let validFiles = FileBrowserPresentation.filterUploadableLocalFiles(localURLs)
        guard !validFiles.isEmpty else { return }

        let targetDir = FileBrowserPresentation.normalizePath(remoteDirectory)
        for url in validFiles {
            guard let remotePath = FileBrowserPresentation.joining(base: targetDir, name: url.lastPathComponent) else {
                continue
            }
            let fileSize = Int64((try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
            let token = retryItem?.resumeToken ?? (UUID().uuidString + UUID().uuidString).replacingOccurrences(of: "-", with: "").lowercased()
            let transferItemId = retryItem?.id ?? "upload-\(UUID().uuidString)"
            do {
                let transferId = try fileSender.sendFile(
                    at: url,
                    remoteFileNameOverride: remotePath,
                    bulkGate: bulkTransferGate,
                    deviceFingerprint: channel.fingerprint,
                    prepare: { id, size, hash in
                        guard channel.isConnected else { throw RemoteFileBrowserError.notConnected }
                        return try await channel.client.prepareUpload(path: remotePath, transferID: id,
                            token: token, size: size, hash: hash)
                    },
                    sendFrame: { frame in
                        guard await channel.sendPaced(frame) else { throw RemoteFileBrowserError.notConnected }
                    },
                    onProgress: { [weak self] progress in
                        Task { @MainActor [weak self] in self?.handleFileSenderProgress(progress) }
                    }
                )
                deviceUploadChannels[transferId] = channel
                if Self.isEphemeralFinderServiceFile(url) { ephemeralTempFilesByTransferId[transferId] = url }
                fileBrowserUploadTransferMap[transferId] = (transferItemId, targetDir)
                var item = RemoteFileTransferItem(
                    id: transferItemId,
                    direction: .upload,
                    fileName: url.lastPathComponent,
                    localURL: url,
                    remotePath: remotePath,
                    totalBytes: fileSize,
                    transferredBytes: 0,
                    state: .queued
                )
                item.deviceFingerprint = channel.fingerprint
                item.deviceName = channel.deviceName
                item.resumeToken = token
                upsertFileBrowserTransfer(item)
            } catch {
                OpalDeskLog.file.error("File browser upload failed for \(url.lastPathComponent, privacy: .public): \(error.localizedDescription, privacy: .public)")
                fileBrowserError = error.localizedDescription
            }
        }
    }

    public func downloadRemoteItems(_ items: [RemoteFileItem], scopedChannel: DeviceFileChannel? = nil) {
        let files = items.filter { !$0.isDirectory }
        guard !files.isEmpty, let channel = scopedChannel ?? deviceFileChannel, channel.isConnected else { return }

        let downloadsDir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Downloads", isDirectory: true)

        var targets: [(item: RemoteFileItem, localURL: URL, replacement: DownloadReplacement?)] = []
        var reserved = Set(fileBrowserTransfers.compactMap { item in
            fileBrowserDownloadTasks[item.id] != nil ? item.localURL.map(Self.destinationKey) : nil
        })
        if files.count == 1, let single = files.first {
            let panel = NSSavePanel()
            panel.title = OpalL10n.text("app.files.save_single_title")
            panel.nameFieldStringValue = single.name
            panel.directoryURL = downloadsDir
            panel.canCreateDirectories = true
            guard panel.runModal() == .OK, let destination = panel.url else { return }
            guard !reserved.contains(Self.destinationKey(destination)) else {
                showToast(OpalL10n.text("files.transfer.destination_busy"))
                return
            }
            targets.append((single, destination, DownloadReplacement(destination: destination)))
        } else {
            let panel = NSOpenPanel()
            panel.title = OpalL10n.format("app.files.save_multi_title_fmt", files.count)
            panel.prompt = OpalL10n.text("app.files.save_prompt")
            panel.canChooseFiles = false
            panel.canChooseDirectories = true
            panel.canCreateDirectories = true
            panel.allowsMultipleSelection = false
            panel.directoryURL = downloadsDir
            guard panel.runModal() == .OK, let folder = panel.url else { return }
            for file in files {
                let url = uniqueLocalURL(in: folder, fileName: file.name, reserved: reserved)
                reserved.insert(Self.destinationKey(url))
                targets.append((file, url, nil))
            }
        }

        for pair in targets {
            guard (scopedChannel != nil || deviceFileChannel === channel), channel.isConnected else { return }
            startSingleDownload(remoteItem: pair.item, destinationURL: pair.localURL, channel: channel, replacement: pair.replacement)
        }
    }

    func receiveHostInvitation(_ offer: HostFileInvitation, manager: CompanionConnectionManager,
                               snapshot: CompanionConnectionManager.ScopedNotificationSnapshot, destination: URL) {
        let context = InvitationDownloadContext(offer: offer, manager: manager, snapshot: snapshot)
        guard context.isLive, let channel = context.channel(), channel.isConnected else {
            showToast(RemoteFileBrowserError.notConnected.localizedDescription); return
        }
        let item = RemoteFileItem(name: offer.name, path: offer.path, isDirectory: false, sizeBytes: offer.size, modifiedAtMs: 0)
        // A retry uses the same task and checkpoint, never a second independent download.
        let existing = fileBrowserTransfers.first { $0.remotePath == offer.path && $0.deviceFingerprint == snapshot.fingerprint }
        if let existing, fileBrowserDownloadTasks[existing.id] != nil { return }
        if let existing, existing.localURL != destination { dismissFileBrowserTransfer(id: existing.id, rejectInvitation: false) }
        startSingleDownload(remoteItem: item, destinationURL: destination, channel: channel,
            retryID: existing?.localURL == destination ? existing?.id : nil,
            replacement: DownloadReplacement(destination: destination), invitation: context)
    }

    private func startSingleDownload(remoteItem: RemoteFileItem, destinationURL: URL, channel: DeviceFileChannel, retryID: String? = nil, replacement: DownloadReplacement? = nil, invitation: InvitationDownloadContext? = nil) {
        let transferId = retryID ?? "down-\(UUID().uuidString)"
        guard fileBrowserDownloadTasks[transferId] == nil else { return }
        guard !fileBrowserTransfers.contains(where: {
            fileBrowserDownloadTasks[$0.id] != nil &&
                $0.localURL.map(Self.destinationKey) == Self.destinationKey(destinationURL)
        }) else {
            showToast(OpalL10n.text("files.transfer.destination_busy"))
            return
        }
        let checkpoint = Self.downloadCheckpoint(destination: destinationURL, transferID: transferId)
        let existing = fileBrowserTransfers.first { $0.id == transferId }
        var initial = RemoteFileTransferItem(
            id: transferId,
            direction: .download,
            fileName: remoteItem.name,
            localURL: destinationURL,
            remotePath: remoteItem.path,
            totalBytes: max(remoteItem.sizeBytes, 0),
            transferredBytes: existing?.transferredBytes ?? 0,
            state: .queued
        )
        initial.deviceFingerprint = channel.fingerprint
        initial.deviceName = channel.deviceName
        initial.invitationAvailable = invitation != nil
        if let invitation { fileBrowserDownloadInvitations[transferId] = invitation }
        upsertFileBrowserTransfer(initial)

        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                self.fileBrowserDownloadTasks.removeValue(forKey: transferId)
                self.fileBrowserDownloadChannels.removeValue(forKey: transferId)
            }
            do {
                let gate = self.bulkTransferGate
                let lease = try await gate.acquire(device: channel.fingerprint)
                defer { Task { await gate.release(device: channel.fingerprint, token: lease) } }
                try Task.checkCancellation()
                guard channel.isConnected, invitation?.isLive != false else { throw RemoteFileBrowserError.notConnected }
                self.updateFileBrowserTransfer(id: transferId) { $0.state = .inProgress }
                let savedURL = try await channel.client.pullFile(
                    remotePath: remoteItem.path,
                    toLocalURL: destinationURL,
                    checkpointURL: checkpoint,
                    expectedResumeSize: existing?.totalBytes ?? invitation?.offer.size,
                    requiredTotal: invitation?.offer.size,
                    replacement: replacement,
                    onProgress: { [weak self] progress in
                        Task { @MainActor [weak self] in
                            self?.updateFileBrowserTransfer(id: transferId) { entry in
                                guard entry.state == .inProgress else { return }
                                if progress.totalBytes > 0 {
                                    entry.totalBytes = progress.totalBytes
                                }
                                entry.transferredBytes = progress.receivedBytes
                                entry.state = .inProgress
                            }
                        }
                    }
                )
                self.updateFileBrowserTransfer(id: transferId) { entry in
                    entry.transferredBytes = max(entry.totalBytes, entry.transferredBytes)
                    entry.state = .completed
                    entry.invitationAvailable = false
                }
                invitation?.finish(accepted: true)
                self.fileBrowserDownloadInvitations.removeValue(forKey: transferId)
                self.showToast(
                    OpalL10n.format("app.files.downloaded_fmt", remoteItem.name),
                    durationSeconds: 5.0,
                    actionTitle: OpalL10n.text("common.reveal_in_finder"),
                    revealURL: savedURL
                )
            } catch is CancellationError {
                invitation?.finish(accepted: false)
                self.fileBrowserDownloadInvitations.removeValue(forKey: transferId)
                self.updateFileBrowserTransfer(id: transferId) { $0.state = .cancelled }
            } catch RemoteFileBrowserError.cancelled {
                invitation?.finish(accepted: false)
                self.fileBrowserDownloadInvitations.removeValue(forKey: transferId)
                self.updateFileBrowserTransfer(id: transferId) { $0.state = .cancelled }
            } catch {
                let live = invitation?.isLive == true && channel.isConnected
                if invitation != nil && !live {
                    self.fileBrowserDownloadInvitations.removeValue(forKey: transferId)
                    try? FileManager.default.removeItem(at: checkpoint)
                }
                self.updateFileBrowserTransfer(id: transferId) {
                    let size = (try? checkpoint.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
                    $0.transferredBytes = Int64(size)
                    $0.state = .failed(error.localizedDescription)
                    if invitation != nil { $0.invitationAvailable = live }
                }
            }
        }
        fileBrowserDownloadTasks[transferId] = task
        fileBrowserDownloadChannels[transferId] = channel
    }

    private static func downloadCheckpoint(destination: URL, transferID: String) -> URL {
        DownloadTaskStore.checkpoint(destination: destination, id: transferID)
    }

    public func retryFileBrowserTransfer(id: String, scopedChannel: DeviceFileChannel? = nil) {
        if let item = fileBrowserTransfers.first(where: { $0.id == id }), item.isInvitation {
            guard fileBrowserDownloadTasks[id] == nil, item.canRetry,
                  let context = fileBrowserDownloadInvitations[id], context.isLive,
                  let channel = context.channel(), channel.isConnected, let url = item.localURL,
                  !FileManager.default.fileExists(atPath: url.path) else {
                showToast(OpalL10n.text("files.transfer.retry_same_device")); return
            }
            let remote = RemoteFileItem(name: item.fileName, path: item.remotePath, isDirectory: false, sizeBytes: item.totalBytes, modifiedAtMs: 0)
            startSingleDownload(remoteItem: remote, destinationURL: url, channel: channel, retryID: id, invitation: context)
            return
        }
        guard fileBrowserDownloadTasks[id] == nil,
              let item = fileBrowserTransfers.first(where: { $0.id == id }),
              item.canRetry, let url = item.localURL,
              let channel = scopedChannel ?? deviceFileChannel, channel.isConnected,
              item.deviceFingerprint == channel.fingerprint else {
            showToast(OpalL10n.text("files.transfer.retry_same_device"))
            return
        }
        switch item.direction {
        case .upload:
            guard FileManager.default.fileExists(atPath: url.path) else { return }
            guard !fileBrowserUploadTransferMap.values.contains(where: { $0.transferItemId == id }) else { return }
            uploadFilesToRemoteDirectory([url], remoteDirectory: (item.remotePath as NSString).deletingLastPathComponent, retryItem: item, scopedChannel: channel)
        case .download:
            // A checkpoint is tied to this task, destination and device. Keep
            // the destination stable; never replace a file created after failure.
            guard !FileManager.default.fileExists(atPath: url.path) else {
                showToast(OpalL10n.text("files.transfer.destination_busy"))
                return
            }
            let destination = url
            let remote = RemoteFileItem(name: item.fileName, path: item.remotePath, isDirectory: false, sizeBytes: item.totalBytes, modifiedAtMs: 0)
            startSingleDownload(remoteItem: remote, destinationURL: destination, channel: channel, retryID: id)
        }
    }

    public func requestRemoteThumbnail(for item: RemoteFileItem) {
        guard let channel = deviceFileChannel, channel.isConnected, !item.isDirectory else { return }
        guard fileBrowserThumbnailCache[item.path] == nil else { return }
        guard inFlightThumbnailPaths.insert(item.path).inserted else { return }

        let targetPath = item.path
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.inFlightThumbnailPaths.remove(targetPath) }
            do {
                let data = try await channel.client.fetchThumbnail(path: targetPath)
                guard self.deviceFileChannel === channel else { return }
                if self.fileBrowserThumbnailCache.count >= FileBrowserTuning.maxThumbnailCacheEntries {
                    self.fileBrowserThumbnailCache.removeAll(keepingCapacity: true)
                }
                self.fileBrowserThumbnailCache[targetPath] = data
                if let idx = self.fileBrowserItems.firstIndex(where: { $0.path == targetPath }) {
                    self.fileBrowserItems[idx].thumbnailData = data
                }
            } catch {
                OpalDeskLog.file.debug("Thumbnail unavailable for \(targetPath, privacy: .public): \(error.localizedDescription, privacy: .public)")
            }
        }
    }

    public func scanRemoteStorage() {
        guard let channel = deviceFileChannel, channel.isConnected else {
            fileBrowserStorageError = OpalL10n.text("app.files.disconnected")
            isScanningRemoteStorage = false
            return
        }
        fileBrowserStorageTask?.cancel()
        isScanningRemoteStorage = true
        fileBrowserStorageError = nil

        fileBrowserStorageTask = Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                let summary = try await channel.client.scanStorage(path: "/sdcard")
                guard !Task.isCancelled, self.deviceFileChannel === channel else { return }
                let categories = summary.categories.map { cat in
                    RemoteStorageCategory(
                        name: Self.localizedStorageCategoryName(cat.name),
                        bytes: cat.bytes,
                        fileCount: cat.fileCount,
                        colorHint: RemoteStorageColorHint.defaultHint(for: cat.name)
                    )
                }
                let largeFiles = summary.largeFiles.map { file in
                    RemoteFileItem(
                        name: file.name,
                        path: file.path,
                        isDirectory: false,
                        sizeBytes: file.size,
                        modifiedAtMs: file.modifiedMs
                    )
                }
                self.fileBrowserStorageReport = RemoteStorageReport(
                    totalBytes: summary.totalBytes,
                    freeBytes: summary.freeBytes,
                    usedBytes: summary.usedBytes,
                    categories: categories,
                    largeFiles: largeFiles,
                    folders: summary.folders,
                    apps: summary.apps
                )
                self.isScanningRemoteStorage = false
                self.fileBrowserStorageError = nil
            } catch is CancellationError {
                self.isScanningRemoteStorage = false
            } catch {
                OpalDeskLog.file.warning("scanStorage failed: \(error.localizedDescription, privacy: .public)")
                self.isScanningRemoteStorage = false
                self.fileBrowserStorageError = error.localizedDescription
            }
        }
    }

    public func cancelFileBrowserTransfer(id: String) {
        if let downloadTask = fileBrowserDownloadTasks[id] {
            downloadTask.cancel()
            updateFileBrowserTransfer(id: id) { $0.state = .cancelled; if $0.isInvitation { $0.invitationAvailable = false } }
            return
        }
        if let tid = fileBrowserUploadTransferMap.first(where: { $0.value.transferItemId == id })?.key {
            cancelFileTransfer(tid)
        } else if id.hasPrefix("up-"), let tid = UInt32(id.dropFirst(3)) {
            cancelFileTransfer(tid)
        }
    }

    public func dismissFileBrowserTransfer(id: String, rejectInvitation: Bool = true) {
        guard fileBrowserDownloadTasks[id] == nil,
              !fileBrowserUploadTransferMap.values.contains(where: { $0.transferItemId == id }) else { return }
        let invitation = fileBrowserDownloadInvitations.removeValue(forKey: id)
        if rejectInvitation { invitation?.finish(accepted: false) }
        if let item = fileBrowserTransfers.first(where: { $0.id == id }),
           item.direction == .download, let url = item.localURL {
            try? FileManager.default.removeItem(at: Self.downloadCheckpoint(destination: url, transferID: id))
        }
        fileBrowserTransfers.removeAll { $0.id == id }
        persistDownloadTasks()
    }

    public func clearCompletedFileBrowserTransfers() {
        for item in fileBrowserTransfers.filter({ $0.state.isTerminal }) {
            dismissFileBrowserTransfer(id: item.id)
        }
    }

    // MARK: - Internal & Private File Browser Transfer Helpers

    func upsertFileBrowserTransfer(_ item: RemoteFileTransferItem) {
        if let idx = fileBrowserTransfers.firstIndex(where: { $0.id == item.id }) {
            fileBrowserTransfers[idx] = item
        } else {
            fileBrowserTransfers.insert(item, at: 0)
        }
        persistDownloadTasks()
    }

    func updateFileBrowserTransfer(id: String, mutate: (inout RemoteFileTransferItem) -> Void) {
        guard let idx = fileBrowserTransfers.firstIndex(where: { $0.id == id }) else { return }
        let old = fileBrowserTransfers[idx]
        mutate(&fileBrowserTransfers[idx])
        let new = fileBrowserTransfers[idx]
        if old.state != new.state || old.totalBytes != new.totalBytes {
            persistDownloadTasks()
        }
    }

    func persistDownloadTasks() {
        do { try downloadTaskStore.save(fileBrowserTransfers) }
        catch { OpalDeskLog.file.error("Unable to persist download tasks: \(error.localizedDescription, privacy: .public)") }
    }

    func updateFileBrowserUploadProgress(itemId: String, progress: FileTransferProgress) {
        updateFileBrowserTransfer(id: itemId) { item in
            item.totalBytes = max(progress.totalBytes, item.totalBytes)
            item.transferredBytes = progress.sentBytes
            switch progress.status {
            case .sending, .awaitingAck:
                item.state = .inProgress
            case .completed:
                item.transferredBytes = item.totalBytes
                item.state = .completed
            case .failed(let reason):
                item.state = .failed(reason)
            case .cancelled:
                item.state = .cancelled
            }
        }
    }

    private static func destinationKey(_ url: URL) -> String {
        url.deletingLastPathComponent().resolvingSymlinksInPath().standardizedFileURL
            .appendingPathComponent(url.lastPathComponent).path.lowercased()
    }

    private func uniqueLocalURL(in folder: URL, fileName: String, reserved: Set<String> = []) -> URL {
        func available(_ url: URL) -> Bool {
            !reserved.contains(Self.destinationKey(url)) && !FileManager.default.fileExists(atPath: url.path)
        }
        let initial = folder.appendingPathComponent(fileName)
        if available(initial) { return initial }
        let stem = (fileName as NSString).deletingPathExtension
        let ext = (fileName as NSString).pathExtension
        for idx in 1...999 {
            let candidateName = ext.isEmpty ? "\(stem) (\(idx))" : "\(stem) (\(idx)).\(ext)"
            let candidate = folder.appendingPathComponent(candidateName)
            if available(candidate) {
                return candidate
            }
        }
        return folder.appendingPathComponent("\(UUID().uuidString)-\(fileName)")
    }

    private static func localizedStorageCategoryName(_ raw: String) -> String {
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "images", "image", "photos": return OpalL10n.text("files.cat.images")
        case "videos", "video": return OpalL10n.text("files.cat.videos")
        case "audio", "music": return OpalL10n.text("files.cat.audio")
        case "documents", "docs", "document": return OpalL10n.text("files.cat.documents")
        case "apks", "apk", "packages", "apps": return OpalL10n.text("files.cat.apks")
        case "archives", "archive", "zip": return OpalL10n.text("files.cat.archives")
        case "others", "other": return OpalL10n.text("files.cat.others")
        default: return raw
        }
    }
}
