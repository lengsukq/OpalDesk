import AVFoundation
import AppKit
import OpalDeskCore
import QuartzCore

/// Core AppKit view hosting `AVSampleBufferDisplayLayer`, pointer/scroll mapping,
/// top-edge hover detection, 120Hz mouse move coalescing, and Finder file drag-and-drop.
/// Trackpad gestures and keyboard/IME live in cohesive sibling extensions.
@MainActor
public final class DisplayCanvasNSView: NSView {
    private enum Metrics {
        static let topHoverZoneHeight: CGFloat = 18
        static let fullscreenTopHoverZoneHeight: CGFloat = 26
        static let toolbarClearZoneY: CGFloat = 92
        static let fullscreenToolbarClearZoneY: CGFloat = 116
        static let mouseMoveMinIntervalNs: UInt64 = 8_000_000 // ~120Hz coalescing
        static let preciseScrollDivisor: CGFloat = 18.0
        static let fallbackBackingScale: CGFloat = 2.0
    }

    private let videoLayer: AVSampleBufferDisplayLayer
    private var trackingAreaRef: NSTrackingArea?
    private static let transparentCursor: NSCursor = {
        let img = NSImage(size: NSSize(width: 1, height: 1))
        img.lockFocus()
        NSColor.clear.setFill()
        NSRect(x: 0, y: 0, width: 1, height: 1).fill()
        img.unlockFocus()
        return NSCursor(image: img, hotSpot: .zero)
    }()

    public var config: DisplayCanvasConfig {
        didSet {
            if oldValue.isCanvasInteractive && !config.isCanvasInteractive {
                releaseAllActiveInputs()
            }
            if oldValue.enableEdgeNavigationGestures != config.enableEdgeNavigationGestures {
                let cancelled = edgeGestureSynthesizer.setEnabled(config.enableEdgeNavigationGestures)
                for payload in cancelled {
                    callbacks.onTouch(payload)
                }
                if !cancelled.isEmpty {
                    lastReportedEdgeZone = nil
                    callbacks.onEdgeGestureChange?(nil)
                }
            }
        }
    }
    public var callbacks: DisplayCanvasCallbacks

    // Pointer state
    private var pressedButtons = OpalCastMouseButtons()
    private var lastDisplayPoint = CGPoint(
        x: Double(OpalCastProtocol.defaultWidth) * 0.5,
        y: Double(OpalCastProtocol.defaultHeight) * 0.5
    )
    private var lastReportedTopHover: Bool = false
    private var lastMouseMoveSentNs: UInt64 = 0

    // Pinch, rotate, edge-navigation & three-finger gesture state (accessed by DisplayCanvasNSView+Gestures)
    var twoFingerTransform = TwoFingerTransformSynthesizer()
    var edgeGestureSynthesizer = TrackpadEdgeGestureSynthesizer()
    var lastReportedEdgeZone: TrackpadEdgeZone?
    var suppressMomentumScrollUntilIdle: Bool = false
    var threeFingerStartCentroid: CGPoint?
    var threeFingerDidTrigger: Bool = false
    var lastThreeFingerTriggerNs: UInt64 = 0

    // Keyboard & IME state (accessed by DisplayCanvasNSView+KeyboardIME)
    var markedString: String = ""
    var markedSelectedRange = NSRange(location: 0, length: 0)
    var imeHandledCurrentKeyDown: Bool = false
    var didReceiveDoCommandInCurrentKeyDown: Bool = false
    var didReceivePlainAsciiInsertInCurrentKeyDown: Bool = false
    var isInKeyDownEvent: Bool = false
    var didCommitTextInCurrentKeyDown: Bool = false
    var lastModifierFlags: NSEvent.ModifierFlags = []
    var pressedAndroidKeysByMacKeyCode: [UInt16: Int32] = [:]
    var lastClickLocalPoint: CGPoint?
    nonisolated(unsafe) private var windowObservers: [NSObjectProtocol] = []

    public init(
        displayLayer: AVSampleBufferDisplayLayer,
        config: DisplayCanvasConfig,
        callbacks: DisplayCanvasCallbacks
    ) {
        self.videoLayer = displayLayer
        self.config = config
        self.callbacks = callbacks
        self.edgeGestureSynthesizer = TrackpadEdgeGestureSynthesizer(
            config: TrackpadEdgeGestureConfig(isEnabled: config.enableEdgeNavigationGestures)
        )
        super.init(frame: .zero)
        wantsLayer = true
        layer?.backgroundColor = CanvasTheme.canvasNSColor.cgColor
        allowedTouchTypes = [.indirect]
        wantsRestingTouches = false
        videoLayer.frame = bounds
        videoLayer.autoresizingMask = [.layerWidthSizable, .layerHeightSizable]
        if videoLayer.superlayer !== layer {
            videoLayer.removeFromSuperlayer()
            layer?.addSublayer(videoLayer)
        }
        registerForDraggedTypes([.fileURL])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        for observer in windowObservers {
            NotificationCenter.default.removeObserver(observer)
        }
    }

    public override var isFlipped: Bool { true }
    public override var acceptsFirstResponder: Bool {
        config.isCanvasInteractive && !hasAttachedSheet
    }

    private var hasAttachedSheet: Bool {
        guard let window else { return false }
        return window.attachedSheet != nil || !window.sheets.isEmpty
    }

    var canHandleCanvasKeyboardInput: Bool {
        guard let window else { return false }
        return config.isCanvasInteractive && window.isKeyWindow && !hasAttachedSheet
    }

    public override func becomeFirstResponder() -> Bool {
        guard config.isCanvasInteractive, !hasAttachedSheet else {
            return false
        }
        let accepted = super.becomeFirstResponder()
        if accepted {
            lastModifierFlags = NSEvent.modifierFlags
            if window?.isKeyWindow == true {
                inputContext?.activate()
            }
        }
        return accepted
    }

    public override func resignFirstResponder() -> Bool {
        releaseAllActiveInputs()
        deactivateInputContextIfNeeded()
        return super.resignFirstResponder()
    }

    /// Synthesizes clean release events for every held Android key/modifier, mouse button,
    /// and in-flight multi-touch/edge gesture so focus loss, sheet presentation, or disconnect
    /// never leaves stuck inputs on Android.
    public func releaseAllActiveInputs() {
        if !pressedAndroidKeysByMacKeyCode.isEmpty {
            let held = pressedAndroidKeysByMacKeyCode
            pressedAndroidKeysByMacKeyCode.removeAll()
            let nonModifiers = held.filter { !KeyCodeMapper.isModifierKeyCode($0.key) }
            let modifiers = held.filter { KeyCodeMapper.isModifierKeyCode($0.key) }
            for (_, androidKeyCode) in nonModifiers {
                callbacks.onKey(InputKeyPayload(action: .up, androidKeyCode: androidKeyCode, metaState: 0, repeatCount: 0))
            }
            for (_, androidKeyCode) in modifiers {
                callbacks.onKey(InputKeyPayload(action: .up, androidKeyCode: androidKeyCode, metaState: 0, repeatCount: 0))
            }
        }

        if !pressedButtons.isEmpty {
            let remainingMask = pressedButtons.rawValue
            for bit in 0...OpalCastMouseButtons.maxExtendedButtonNumber {
                let buttonMask = UInt32(1) << UInt32(bit)
                guard (remainingMask & buttonMask) != 0 else { continue }
                let button = OpalCastMouseButtons(rawValue: buttonMask)
                pressedButtons.remove(button)
                callbacks.onMouse(InputMousePayload(
                    action: .buttonUp,
                    x: Float(lastDisplayPoint.x),
                    y: Float(lastDisplayPoint.y),
                    buttons: pressedButtons,
                    actionButton: buttonMask
                ))
            }
            pressedButtons = []
        }

        if twoFingerTransform.isActive {
            let cancelled = twoFingerTransform.cancel(videoWidth: config.videoWidth, videoHeight: config.videoHeight)
            for payload in cancelled {
                callbacks.onTouch(payload)
            }
        }

        let edgeCancelled = edgeGestureSynthesizer.cancel()
        for payload in edgeCancelled {
            callbacks.onTouch(payload)
        }
        if lastReportedEdgeZone != nil {
            lastReportedEdgeZone = nil
            callbacks.onEdgeGestureChange?(nil)
        }
        threeFingerStartCentroid = nil
        threeFingerDidTrigger = false
        suppressMomentumScrollUntilIdle = false
    }

    public func deactivateInputContextIfNeeded() {
        if hasMarkedText() {
            inputContext?.discardMarkedText()
            unmarkText()
        }
        inputContext?.deactivate()
    }

    public func relinquishFirstResponderForModal() {
        releaseAllActiveInputs()
        deactivateInputContextIfNeeded()
        if let window, window.firstResponder === self {
            window.makeFirstResponder(nil)
        }
    }

    private func handleWindowResignedKey() {
        releaseAllActiveInputs()
        deactivateInputContextIfNeeded()
    }

    public func claimFirstResponderIfNeeded() {
        guard let window else { return }
        let canClaim = ImeKeyRoutingPolicy.shouldClaimCanvasFirstResponder(
            isCanvasInteractive: config.isCanvasInteractive,
            isWindowKey: window.isKeyWindow,
            hasAttachedSheet: hasAttachedSheet,
            isFirstResponderTextInput: window.firstResponder is NSText
        )
        guard canClaim else {
            if !config.isCanvasInteractive || hasAttachedSheet {
                relinquishFirstResponderForModal()
            }
            return
        }
        if window.firstResponder !== self {
            window.makeFirstResponder(self)
        }
        inputContext?.activate()
    }

    private func removeWindowObservers() {
        for observer in windowObservers {
            NotificationCenter.default.removeObserver(observer)
        }
        windowObservers.removeAll()
    }

    public override func viewWillMove(toWindow newWindow: NSWindow?) {
        if newWindow == nil {
            releaseAllActiveInputs()
            deactivateInputContextIfNeeded()
        }
        super.viewWillMove(toWindow: newWindow)
        removeWindowObservers()
    }

    public override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        guard let window else { return }
        window.acceptsMouseMovedEvents = true
        let center = NotificationCenter.default
        windowObservers = [
            center.addObserver(forName: NSWindow.didBecomeKeyNotification, object: window, queue: .main) { [weak self] _ in
                Task { @MainActor [weak self] in self?.claimFirstResponderIfNeeded() }
            },
            center.addObserver(forName: NSWindow.didResignKeyNotification, object: window, queue: .main) { [weak self] _ in
                Task { @MainActor [weak self] in self?.handleWindowResignedKey() }
            },
            center.addObserver(forName: NSWindow.willBeginSheetNotification, object: window, queue: .main) { [weak self] _ in
                Task { @MainActor [weak self] in self?.relinquishFirstResponderForModal() }
            },
            center.addObserver(forName: NSWindow.didEndSheetNotification, object: window, queue: .main) { [weak self] _ in
                Task { @MainActor [weak self] in self?.claimFirstResponderIfNeeded() }
            },
        ]
        claimFirstResponderIfNeeded()
        DispatchQueue.main.async { [weak self] in
            self?.claimFirstResponderIfNeeded()
        }
        reportCurrentSize()
    }

    public override func viewDidChangeBackingProperties() {
        super.viewDidChangeBackingProperties()
        if let scale = window?.backingScaleFactor {
            videoLayer.contentsScale = scale
        }
        reportCurrentSize()
    }

    public override func layout() {
        super.layout()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        videoLayer.frame = bounds
        CATransaction.commit()
        reportCurrentSize()
    }

    public override func resetCursorRects() {
        super.resetCursorRects()
        if config.hideLocalCursor {
            addCursorRect(bounds, cursor: Self.transparentCursor)
        }
    }

    public override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let existing = trackingAreaRef {
            removeTrackingArea(existing)
        }
        let area = NSTrackingArea(
            rect: bounds,
            options: [.activeAlways, .mouseMoved, .mouseEnteredAndExited, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        trackingAreaRef = area
    }

    private func reportCurrentSize() {
        guard bounds.width > 0, bounds.height > 0 else { return }
        let scale = window?.backingScaleFactor ?? Metrics.fallbackBackingScale
        callbacks.onResize(bounds.size, scale)
    }

    private var isHostWindowFullScreen: Bool {
        window?.styleMask.contains(.fullScreen) == true
    }

    // MARK: - Pointer Mapping, Mouse & Scroll Events

    func mapEventPoint(_ event: NSEvent) -> CGPoint {
        let localPoint = convert(event.locationInWindow, from: nil)
        if let mapped = CoordinateMapper.mapViewPointToDisplay(
            viewPoint: localPoint,
            viewSize: bounds.size,
            videoWidth: config.videoWidth,
            videoHeight: config.videoHeight,
            isViewFlipped: true,
            clampToBounds: true
        ) {
            lastDisplayPoint = mapped
        }
        return lastDisplayPoint
    }

    private func updateTopHoverZone(with event: NSEvent) {
        let localPoint = convert(event.locationInWindow, from: nil)
        let isDraggingAnyButton = !pressedButtons.isEmpty || NSEvent.pressedMouseButtons != 0
        let topZoneHeight = isHostWindowFullScreen ? Metrics.fullscreenTopHoverZoneHeight : Metrics.topHoverZoneHeight
        let clearZoneY = isHostWindowFullScreen ? Metrics.fullscreenToolbarClearZoneY : Metrics.toolbarClearZoneY
        let nearTop = !isDraggingAnyButton && localPoint.y >= 0 && localPoint.y <= topZoneHeight
        if nearTop != lastReportedTopHover {
            lastReportedTopHover = nearTop
            callbacks.onTopEdgeHover(nearTop)
        }
        if !isDraggingAnyButton && localPoint.y > clearZoneY {
            callbacks.onCursorClearedTopZone?()
        }
    }

    public override func mouseMoved(with event: NSEvent) {
        guard !hasAttachedSheet else { return }
        updateTopHoverZone(with: event)
        forwardPointerMove(with: event)
    }

    public override func mouseDragged(with event: NSEvent) { forwardPointerMove(with: event) }
    public override func rightMouseDragged(with event: NSEvent) { forwardPointerMove(with: event) }
    public override func otherMouseDragged(with event: NSEvent) { forwardPointerMove(with: event) }

    private func forwardPointerMove(with event: NSEvent) {
        guard !hasAttachedSheet else { return }
        let pt = mapEventPoint(event)
        let nowNs = DispatchTime.now().uptimeNanoseconds
        if nowNs >= lastMouseMoveSentNs && (nowNs - lastMouseMoveSentNs) < Metrics.mouseMoveMinIntervalNs {
            return
        }
        lastMouseMoveSentNs = nowNs
        callbacks.onMouse(InputMousePayload(
            action: .moveAbs,
            x: Float(pt.x),
            y: Float(pt.y),
            buttons: pressedButtons
        ))
    }

    public override func mouseExited(with event: NSEvent) {
        lastReportedTopHover = false
        callbacks.onTopEdgeHover(false)
        callbacks.onMouse(InputMousePayload(
            action: .hoverExit,
            x: Float(lastDisplayPoint.x),
            y: Float(lastDisplayPoint.y),
            buttons: pressedButtons
        ))
    }

    private func discardMarkedTextIfNeeded() {
        if hasMarkedText() {
            inputContext?.discardMarkedText()
            unmarkText()
        }
    }

    public override func mouseDown(with event: NSEvent) {
        lastClickLocalPoint = convert(event.locationInWindow, from: nil)
        claimFirstResponderIfNeeded()
        if hasMarkedText() {
            let handled = inputContext?.handleEvent(event) ?? false
            if handled {
                return
            }
            discardMarkedTextIfNeeded()
        }
        callbacks.onCanvasInteract?()
        handleButton(event: event, button: .primary, isDown: true)
    }

    public override func mouseUp(with event: NSEvent) {
        handleButton(event: event, button: .primary, isDown: false)
    }

    public override func rightMouseDown(with event: NSEvent) {
        lastClickLocalPoint = convert(event.locationInWindow, from: nil)
        claimFirstResponderIfNeeded()
        discardMarkedTextIfNeeded()
        callbacks.onCanvasInteract?()
        handleButton(event: event, button: .secondary, isDown: true)
    }

    public override func rightMouseUp(with event: NSEvent) {
        handleButton(event: event, button: .secondary, isDown: false)
    }

    public override func otherMouseDown(with event: NSEvent) {
        lastClickLocalPoint = convert(event.locationInWindow, from: nil)
        claimFirstResponderIfNeeded()
        discardMarkedTextIfNeeded()
        handleButton(event: event, button: mapOtherMouseButton(event.buttonNumber), isDown: true)
    }

    public override func otherMouseUp(with event: NSEvent) {
        handleButton(event: event, button: mapOtherMouseButton(event.buttonNumber), isDown: false)
    }

    public override func scrollWheel(with event: NSEvent) {
        if shouldSuppressScrollWheel(event) {
            return
        }
        callbacks.onCanvasInteract?()
        let pt = mapEventPoint(event)
        let divisor: CGFloat = event.hasPreciseScrollingDeltas ? Metrics.preciseScrollDivisor : 1.0
        let hScroll = Float(event.scrollingDeltaX / divisor)
        let vScroll = Float(event.scrollingDeltaY / divisor)
        guard hScroll != 0 || vScroll != 0 else { return }
        callbacks.onMouse(InputMousePayload(
            action: .scroll,
            x: Float(pt.x),
            y: Float(pt.y),
            buttons: pressedButtons,
            hScroll: hScroll,
            vScroll: vScroll
        ))
    }

    private func mapOtherMouseButton(_ buttonNumber: Int) -> OpalCastMouseButtons {
        OpalCastMouseButtons.fromOtherMouseButtonNumber(buttonNumber)
    }

    private func handleButton(event: NSEvent, button: OpalCastMouseButtons, isDown: Bool) {
        if !isDown && !pressedButtons.contains(button) {
            return
        }
        let pt = mapEventPoint(event)
        if isDown {
            pressedButtons.insert(button)
        } else {
            pressedButtons.remove(button)
        }
        callbacks.onMouse(InputMousePayload(
            action: isDown ? .buttonDown : .buttonUp,
            x: Float(pt.x),
            y: Float(pt.y),
            buttons: pressedButtons,
            actionButton: button.rawValue
        ))
    }

    // MARK: - Finder File Drag & Drop

    public override func draggingEntered(_ sender: any NSDraggingInfo) -> NSDragOperation {
        guard !extractFileURLs(from: sender).isEmpty else { return [] }
        callbacks.onDragHoverChange(true)
        return .copy
    }

    public override func draggingExited(_ sender: (any NSDraggingInfo)?) {
        callbacks.onDragHoverChange(false)
    }

    public override func draggingEnded(_ sender: any NSDraggingInfo) {
        callbacks.onDragHoverChange(false)
    }

    public override func performDragOperation(_ sender: any NSDraggingInfo) -> Bool {
        callbacks.onDragHoverChange(false)
        let urls = extractFileURLs(from: sender)
        guard !urls.isEmpty else { return false }
        callbacks.onFilesDropped(urls)
        return true
    }

    private func extractFileURLs(from sender: any NSDraggingInfo) -> [URL] {
        let options: [NSPasteboard.ReadingOptionKey: Any] = [.urlReadingFileURLsOnly: true]
        guard let objects = sender.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: options) as? [URL] else {
            return []
        }
        return objects.filter(\.isFileURL)
    }
}
