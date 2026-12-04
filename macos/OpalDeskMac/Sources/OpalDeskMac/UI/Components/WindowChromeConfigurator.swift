import AppKit
import SwiftUI

/// Configures the hosting macOS `NSWindow` chrome cleanly between immersive full-bleed dark canvas
/// (`DisplayWindowView`) and native Liquid Glass unified-titlebar macOS windows (`DeviceHubView`,
/// `RemoteFileBrowserWindowView`).
struct WindowChromeConfigurator: NSViewRepresentable {
    let isImmersiveCanvas: Bool
    var onWindowChanged: ((NSWindow?) -> Void)? = nil
    var onFullscreenChanged: ((Bool) -> Void)? = nil
    var onFullscreenTransitionChanged: ((Bool) -> Void)? = nil

    func makeNSView(context: Context) -> ChromeConfiguratorNSView {
        let view = ChromeConfiguratorNSView()
        view.isImmersiveCanvas = isImmersiveCanvas
        view.onWindowChanged = onWindowChanged
        view.onFullscreenChanged = onFullscreenChanged
        view.onFullscreenTransitionChanged = onFullscreenTransitionChanged
        return view
    }

    func updateNSView(_ nsView: ChromeConfiguratorNSView, context: Context) {
        nsView.isImmersiveCanvas = isImmersiveCanvas
        nsView.onWindowChanged = onWindowChanged
        nsView.onFullscreenChanged = onFullscreenChanged
        nsView.onFullscreenTransitionChanged = onFullscreenTransitionChanged
        nsView.applyIfNeeded()
    }

    @MainActor
    final class ChromeConfiguratorNSView: NSView {
        var isImmersiveCanvas: Bool = false
        var onWindowChanged: ((NSWindow?) -> Void)?
        var onFullscreenChanged: ((Bool) -> Void)?
        var onFullscreenTransitionChanged: ((Bool) -> Void)?
        private var lastAppliedMode: Bool?
        nonisolated(unsafe) private var fullscreenObservers: [NSObjectProtocol] = []

        deinit {
            for observer in fullscreenObservers {
                NotificationCenter.default.removeObserver(observer)
            }
        }

        private func removeFullscreenObservers() {
            for observer in fullscreenObservers {
                NotificationCenter.default.removeObserver(observer)
            }
            fullscreenObservers.removeAll()
        }

        override func viewWillMove(toWindow newWindow: NSWindow?) {
            super.viewWillMove(toWindow: newWindow)
            removeFullscreenObservers()
        }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            lastAppliedMode = nil
            guard let window else { return }
            onWindowChanged?(window)
            onFullscreenTransitionChanged?(false)
            onFullscreenChanged?(window.styleMask.contains(.fullScreen))
            let center = NotificationCenter.default
            fullscreenObservers = [
                center.addObserver(forName: NSWindow.willEnterFullScreenNotification, object: window, queue: .main) { [weak self] _ in
                    Task { @MainActor [weak self] in self?.onFullscreenTransitionChanged?(true) }
                },
                center.addObserver(forName: NSWindow.willExitFullScreenNotification, object: window, queue: .main) { [weak self] _ in
                    Task { @MainActor [weak self] in self?.onFullscreenTransitionChanged?(true) }
                },
                center.addObserver(forName: NSWindow.didEnterFullScreenNotification, object: window, queue: .main) { [weak self] _ in
                    Task { @MainActor [weak self] in
                        self?.onFullscreenTransitionChanged?(false)
                        self?.onFullscreenChanged?(true)
                    }
                },
                center.addObserver(forName: NSWindow.didExitFullScreenNotification, object: window, queue: .main) { [weak self] _ in
                    Task { @MainActor [weak self] in
                        self?.onFullscreenTransitionChanged?(false)
                        self?.onFullscreenChanged?(false)
                    }
                },
            ]
            applyIfNeeded()
        }

        func applyIfNeeded() {
            guard let window else { return }
            if lastAppliedMode == isImmersiveCanvas {
                return
            }
            lastAppliedMode = isImmersiveCanvas

            // LightIsle-inspired seamless fluid canvas: hide macOS title bar chrome so the continuous
            // backdrop flows uninterrupted behind the traffic lights.
            window.titlebarAppearsTransparent = true
            window.titleVisibility = isImmersiveCanvas ? .visible : .hidden
            window.toolbarStyle = .unified
            if isImmersiveCanvas {
                window.collectionBehavior.insert(.fullScreenPrimary)
                window.styleMask.insert(.fullSizeContentView)
            } else {
                window.styleMask.insert(.fullSizeContentView)
            }
            window.backgroundColor = isImmersiveCanvas ? CanvasTheme.canvasNSColor : .clear
            window.appearance = isImmersiveCanvas ? NSAppearance(named: .darkAqua) : nil
            window.isMovableByWindowBackground = !isImmersiveCanvas
        }
    }
}
