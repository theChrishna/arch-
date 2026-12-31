import AppKit
import CoreVideo
import QuartzCore
import SwiftUI

private enum MirrorSizePreset: String, CaseIterable {
    case small = "Small"
    case exact = "Exact"
    case large = "Large"
}

private enum MirrorTopControl {
    case brightness
    case volume
}

/// Borderless NSWindow subclass that can still become key/main for keyboard input and shortcuts.
private final class MirrorBorderlessWindow: NSWindow {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { true }
}

/// Observable UI state (avoids @State macro unavailable in Command Line Tools Swift).
@MainActor
private final class MirrorWindowState: ObservableObject {
    @Published var isPinnedOnTop = false
    @Published var controlsVisible = true
    @Published var windowTitle = "Mirroring"
    @Published var screenCornerRadius: CGFloat = 22
    @Published var activePreset: MirrorSizePreset? = .exact
    @Published var expandedControl: MirrorTopControl? = nil
    @Published var mirrorBrightness: Double = 1.0
    @Published var backEdgeFromLeft: Bool = true
    @Published var backEdgeProgress: CGFloat = 0
    @Published var backEdgeArmed: Bool = false

    var revealDelayProvider: (() -> TimeInterval)?
    var onControlsVisibilityChanged: ((Bool) -> Void)?

    private var hideWork: DispatchWorkItem?
    private var showWork: DispatchWorkItem?
    private var edgeHovered = false
    private var topBarHovered = false
    private var bottomBarHovered = false
    private var menuOpen = false
    private var menuObservers: [NSObjectProtocol] = []

    init() {
        let nc = NotificationCenter.default
        menuObservers.append(nc.addObserver(forName: NSMenu.didBeginTrackingNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in
                self?.menuOpen = true
                self?.hideWork?.cancel()
                self?.hideWork = nil
            }
        })
        menuObservers.append(nc.addObserver(forName: NSMenu.didEndTrackingNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in
                self?.menuOpen = false
                self?.maybeScheduleHide()
            }
        })
    }

    deinit {
        for obs in menuObservers {
            NotificationCenter.default.removeObserver(obs)
        }
    }

    private var anyHoverActive: Bool {
        edgeHovered || topBarHovered || bottomBarHovered || menuOpen
    }

    private func setVisible(_ visible: Bool) {
        guard controlsVisible != visible else { return }
        controlsVisible = visible
        if !visible { expandedControl = nil }
        onControlsVisibilityChanged?(visible)
    }

    func scheduleInitialAutoHide() {
        hideWork?.cancel()
        showWork?.cancel()
        setVisible(true)
        let work = DispatchWorkItem { [weak self] in
            guard let self, !self.anyHoverActive else { return }
            self.hideWork = nil
            self.setVisible(false)
        }
        hideWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5, execute: work)
    }

    func setEdgeHover(_ hovering: Bool) {
        guard hovering != edgeHovered else { return }
        edgeHovered = hovering
        if hovering {
            hideWork?.cancel()
            hideWork = nil
            if controlsVisible { return }
            showWork?.cancel()
            let delay = max(0, revealDelayProvider?() ?? 0.25)
            if delay <= 0 {
                showWork = nil
                setVisible(true)
            } else {
                let work = DispatchWorkItem { [weak self] in
                    guard let self, self.edgeHovered else { return }
                    self.showWork = nil
                    self.setVisible(true)
                }
                showWork = work
                DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
            }
        } else {
            showWork?.cancel()
            showWork = nil
            maybeScheduleHide()
        }
    }

    func setTopBarHover(_ hovering: Bool) {
        topBarHovered = hovering
        if hovering {
            hideWork?.cancel()
            hideWork = nil
            showWork?.cancel()
            showWork = nil
            if !controlsVisible { setVisible(true) }
        } else {
            maybeScheduleHide()
        }
    }

    func setBottomBarHover(_ hovering: Bool) {
        bottomBarHovered = hovering
        if hovering {
            hideWork?.cancel()
            hideWork = nil
            showWork?.cancel()
            showWork = nil
            if !controlsVisible { setVisible(true) }
        } else {
            maybeScheduleHide()
        }
    }

    private func maybeScheduleHide() {
        guard !anyHoverActive else { return }
        hideWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, !self.anyHoverActive else { return }
            self.hideWork = nil
            self.setVisible(false)
        }
        hideWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.45, execute: work)
    }
}

/// Interactive native mirroring window with:
/// - Borderless rounded screen (zero black bars, locked aspect ratio)
/// - Top & bottom bars that extract OUTSIDE the screen together after a configurable hover delay
/// - Free resizing with magnetic snapping to Small / Exact / Large presets + top-right preset dropdown
@MainActor
final class ScreenMirrorWindowController: NSObject, NSWindowDelegate {
    fileprivate static let topBarHeight: CGFloat = 34
    fileprivate static let bottomBarHeight: CGFloat = 34
    fileprivate static let totalChromeHeight: CGFloat = topBarHeight + bottomBarHeight
    private static let snapThresholdPt: CGFloat = 22

    private var window: MirrorBorderlessWindow?
    private weak var interactiveView: MirrorInteractiveNSView?
    private unowned let receiver: ScreenMirrorReceiver
    private let uiState = MirrorWindowState()
    private let trackpadGestures = MirrorTrackpadGestures()
    private var keyMonitor: Any?
    private var lastFramePixelSize: CGSize = .zero
    private var lastAspectRatio: CGFloat = 0
    var onWindowClosed: (() -> Void)?

    init(receiver: ScreenMirrorReceiver) {
        self.receiver = receiver
        super.init()
        uiState.revealDelayProvider = { [weak receiver] in
            receiver?.barRevealDelay ?? 0.25
        }
        uiState.onControlsVisibilityChanged = { [weak self] visible in
            guard let self else { return }
            let targetRadius: CGFloat = visible ? 0 : self.uiState.screenCornerRadius
            self.interactiveView?.setCornerRadius(targetRadius, animated: true)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.24) { [weak self] in
                self?.window?.invalidateShadow()
            }
        }
    }

    func show() {
        if let existing = window {
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            installKeyMonitor()
            startTrackpadGestures()
            uiState.scheduleInitialAutoHide()
            return
        }

        let lw = max(1, CGFloat(receiver.logicalWidth))
        let lh = max(1, CGFloat(receiver.logicalHeight))
        lastFramePixelSize = CGSize(width: lw, height: lh)
        lastAspectRatio = lw / lh
        let isLandscape = lw > lh
        uiState.screenCornerRadius = isLandscape ? 16 : 22
        uiState.windowTitle = receiver.connectedDeviceName.map { "Mirroring — \($0)" } ?? "Mirroring"

        let canvas = MirrorCanvasView(
            receiver: receiver,
            uiState: uiState,
            onViewReady: { [weak self] view in
                guard let self else { return }
                self.interactiveView = view
                let cr: CGFloat = self.uiState.controlsVisible ? 0 : self.uiState.screenCornerRadius
                view.setCornerRadius(cr, animated: false)
                view.onEdgeHover = { [weak self] hovering in
                    self?.uiState.setEdgeHover(hovering)
                }
            },
            onTogglePin: { [weak self] pinned in
                self?.setPinnedOnTop(pinned)
            },
            onSelectPreset: { [weak self] preset in
                self?.applyPreset(preset)
            },
            onClose: { [weak self] in
                self?.window?.close()
            },
            onMinimize: { [weak self] in
                self?.window?.miniaturize(nil)
            },
            onZoom: { [weak self] in
                self?.cyclePreset()
            }
        )
        let hosting = NSHostingView(rootView: canvas)
        let screen = NSScreen.main ?? NSScreen.screens.first
        let scale = screen?.backingScaleFactor ?? 2.0
        let visible = screen?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
        let presets = computePresets(pixelSize: lastFramePixelSize, visible: visible, backingScale: scale)
        let startSize = presets[.exact] ?? NSSize(width: 370, height: 800)
        uiState.activePreset = .exact

        let win = MirrorBorderlessWindow(
            contentRect: NSRect(x: 0, y: 0, width: startSize.width, height: startSize.height + Self.totalChromeHeight),
            styleMask: [.borderless, .resizable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        win.isOpaque = false
        win.backgroundColor = .clear
        win.hasShadow = true
        win.title = uiState.windowTitle
        win.contentView = hosting
        win.isReleasedWhenClosed = false
        win.hidesOnDeactivate = false
        win.isMovableByWindowBackground = false
        win.delegate = self
        win.center()
        win.makeKeyAndOrderFront(nil)
        if let v = interactiveView {
            win.makeFirstResponder(v)
        }
        win.invalidateShadow()
        NSApp.activate(ignoringOtherApps: true)
        self.window = win
        installKeyMonitor()
        startTrackpadGestures()
        uiState.scheduleInitialAutoHide()
    }

    private func startTrackpadGestures() {
        trackpadGestures.isAllowedNow = { [weak self] in
            guard let self, let win = self.window, win.isVisible, win.isKeyWindow else { return false }
            return win.frame.contains(NSEvent.mouseLocation)
        }
        trackpadGestures.onGestureBegan = { [weak self] in
            self?.interactiveView?.setThreeFingerActive(true)
        }
        trackpadGestures.onGestureEnded = { [weak self] in
            self?.interactiveView?.setThreeFingerActive(false)
        }
        trackpadGestures.onNav = { [weak self] nav in
            self?.receiver.sendNav(nav)
        }
        trackpadGestures.onTrace = { [weak self] msg in
            self?.receiver.logTrace?(msg)
        }
        trackpadGestures.onBackPreview = { [weak self] fromLeft, progress, armed in
            guard let self else { return }
            self.uiState.backEdgeFromLeft = fromLeft
            self.uiState.backEdgeProgress = progress
            self.uiState.backEdgeArmed = armed
        }
        trackpadGestures.start()
    }

    func setPinnedOnTop(_ pinned: Bool) {
        uiState.isPinnedOnTop = pinned
        guard let win = window else { return }
        if pinned {
            win.level = .floating
            win.hidesOnDeactivate = false
            win.collectionBehavior.insert(.canJoinAllSpaces)
            win.collectionBehavior.insert(.fullScreenAuxiliary)
        } else {
            win.level = .normal
            win.collectionBehavior.remove(.canJoinAllSpaces)
            win.collectionBehavior.remove(.fullScreenAuxiliary)
        }
    }

    func updateFrame(_ pixelBuffer: CVPixelBuffer) {
        let name = receiver.connectedDeviceName ?? "Android"
        let wantTitle = "Mirroring — \(name)"
        if uiState.windowTitle != wantTitle {
            uiState.windowTitle = wantTitle
            window?.title = wantTitle
        }
        guard let win = window, win.isVisible else { return }

        let fw = CGFloat(CVPixelBufferGetWidth(pixelBuffer))
        let fh = CGFloat(CVPixelBufferGetHeight(pixelBuffer))
        if fw > 0, fh > 0 {
            let newAspect = fw / fh
            let aspectChanged = abs(newAspect - lastAspectRatio) > 0.008
            let resChanged = abs(fw - lastFramePixelSize.width) > 4 || abs(fh - lastFramePixelSize.height) > 4
            if aspectChanged || resChanged {
                lastFramePixelSize = CGSize(width: fw, height: fh)
                lastAspectRatio = newAspect
                if aspectChanged {
                    let cr: CGFloat = (fw > fh) ? 16 : 22
                    uiState.screenCornerRadius = cr
                    interactiveView?.setCornerRadius(uiState.controlsVisible ? 0 : cr, animated: false)
                    applyPreset(uiState.activePreset ?? .exact)
                }
            }
        }

        interactiveView?.pixelBuffer = pixelBuffer
    }

    private func computePresets(pixelSize: CGSize, visible: NSRect, backingScale: CGFloat) -> [MirrorSizePreset: NSSize] {
        let aspect = max(0.2, pixelSize.width / max(1, pixelSize.height))
        let maxW = max(240, visible.width - 24)
        let maxH = max(240, visible.height - Self.totalChromeHeight - 16)
        let maxFitH = min(maxH, maxW / aspect)
        let minH: CGFloat = (aspect > 1.0) ? 200 : 340

        let scale = max(1.0, backingScale)
        let pixelExactH = pixelSize.height / scale
        let exactH = max(min(minH * 1.15, maxFitH * 0.85), min(pixelExactH, maxFitH * 0.84))
        let smallH = max(minH, min(exactH * 0.72, maxFitH * 0.62))
        let largeH = maxFitH

        func makeSize(_ h: CGFloat) -> NSSize {
            let ch = round(min(maxFitH, max(minH, h)))
            let cw = round(ch * aspect)
            return NSSize(width: cw, height: ch)
        }
        return [
            .small: makeSize(smallH),
            .exact: makeSize(exactH),
            .large: makeSize(largeH),
        ]
    }

    private func applyPreset(_ preset: MirrorSizePreset) {
        guard let win = window, lastFramePixelSize.height > 0 else { return }
        let screen = win.screen ?? NSScreen.main ?? NSScreen.screens.first
        let visible = screen?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
        let scale = screen?.backingScaleFactor ?? 2.0
        let presets = computePresets(pixelSize: lastFramePixelSize, visible: visible, backingScale: scale)
        guard let target = presets[preset] else { return }
        uiState.activePreset = preset
        resizeKeepingCenter(win: win, toScreenSize: target, clampedTo: visible)
    }

    private func cyclePreset() {
        let next: MirrorSizePreset
        switch uiState.activePreset {
        case .small: next = .exact
        case .exact: next = .large
        case .large: next = .exact
        case nil: next = .exact
        }
        applyPreset(next)
    }

    func windowWillResize(_ sender: NSWindow, to frameSize: NSSize) -> NSSize {
        guard lastAspectRatio > 0 else { return frameSize }
        let screen = sender.screen ?? NSScreen.main ?? NSScreen.screens.first
        let visible = screen?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
        let scale = screen?.backingScaleFactor ?? 2.0
        let maxW = max(240, visible.width - 16)
        let maxH = max(240, visible.height - Self.totalChromeHeight - 16)
        let maxFitH = min(maxH, maxW / lastAspectRatio)
        let minH: CGFloat = (lastAspectRatio > 1.0) ? 200 : 340

        let dw = abs(frameSize.width - sender.frame.width)
        let dh = abs(frameSize.height - sender.frame.height)
        var screenH: CGFloat
        if dw > dh {
            screenH = frameSize.width / lastAspectRatio
        } else {
            screenH = frameSize.height - Self.totalChromeHeight
        }
        screenH = max(minH, min(maxFitH, screenH))

        let presets = computePresets(pixelSize: lastFramePixelSize, visible: visible, backingScale: scale)
        var snapped: MirrorSizePreset?
        for p in MirrorSizePreset.allCases {
            if let sz = presets[p], abs(screenH - sz.height) <= Self.snapThresholdPt {
                screenH = sz.height
                snapped = p
                break
            }
        }
        if uiState.activePreset != snapped {
            uiState.activePreset = snapped
        }
        let screenW = round(screenH * lastAspectRatio)
        return NSSize(width: screenW, height: round(screenH + Self.totalChromeHeight))
    }

    func windowDidResize(_ notification: Notification) {
        window?.invalidateShadow()
    }

    private func resizeKeepingCenter(win: NSWindow, toScreenSize screenSize: NSSize, clampedTo visible: NSRect) {
        let winSize = NSSize(width: screenSize.width, height: screenSize.height + Self.totalChromeHeight)
        let old = win.frame
        var x = old.midX - winSize.width / 2
        var y = old.midY - winSize.height / 2
        x = max(visible.minX + 8, min(visible.maxX - winSize.width - 8, x))
        y = max(visible.minY + 8, min(visible.maxY - winSize.height - 8, y))
        win.setFrame(NSRect(x: round(x), y: round(y), width: winSize.width, height: winSize.height), display: true, animate: false)
        win.invalidateShadow()
    }

    func windowWillClose(_ notification: Notification) {
        trackpadGestures.stop()
        if let m = keyMonitor {
            NSEvent.removeMonitor(m)
            keyMonitor = nil
        }
        interactiveView?.pixelBuffer = nil
        onWindowClosed?()
    }

    private func installKeyMonitor() {
        if let m = keyMonitor { NSEvent.removeMonitor(m) }
        keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard let self, let win = self.window, win.isKeyWindow else { return event }
            if self.handleKeyDown(event) {
                return nil
            }
            return event
        }
    }

    private func handleKeyDown(_ event: NSEvent) -> Bool {
        if event.modifierFlags.contains(.command) {
            if event.keyCode == 13 { window?.close(); return true } // Cmd+W
            if event.keyCode == 46 { window?.miniaturize(nil); return true } // Cmd+M
            return false
        }

        switch event.keyCode {
        case 51: receiver.sendAndroidKey(keyCode: 67); return true // Backspace -> KEYCODE_DEL
        case 36, 76: receiver.sendAndroidKey(keyCode: 66); return true // Return -> KEYCODE_ENTER
        case 48: receiver.sendAndroidKey(keyCode: 61); return true // Tab -> KEYCODE_TAB
        case 53: receiver.sendNav(1); return true // Escape -> BACK
        case 123: receiver.sendAndroidKey(keyCode: 21); return true // Left -> DPAD_LEFT
        case 124: receiver.sendAndroidKey(keyCode: 22); return true // Right -> DPAD_RIGHT
        case 125: receiver.sendAndroidKey(keyCode: 20); return true // Down -> DPAD_DOWN
        case 126: receiver.sendAndroidKey(keyCode: 19); return true // Up -> DPAD_UP
        default: break
        }
        if let chars = event.characters, !chars.isEmpty {
            let filtered = chars.filter { ch in
                guard let scalar = ch.unicodeScalars.first else { return false }
                return scalar.value >= 0x20 && scalar.value != 0x7F
            }
            if !filtered.isEmpty {
                receiver.sendText(filtered)
                return true
            }
        }
        return false
    }
}

/// Native drag handle view placed behind the top bar buttons so dragging moves the borderless window.
private final class WindowDragHandleNSView: NSView {
    override func mouseDown(with event: NSEvent) {
        window?.performDrag(with: event)
    }
}

private struct WindowDragHandleRepresentable: NSViewRepresentable {
    func makeNSView(context: Context) -> WindowDragHandleNSView {
        WindowDragHandleNSView()
    }
    func updateNSView(_ nsView: WindowDragHandleNSView, context: Context) {}
}

/// Zero-copy hardware-composited CALayer view displaying the IOSurface CVPixelBuffer directly
/// (razor sharp on Retina displays at 60 fps, borderless edge-to-edge with animated rounded corners).
private final class MirrorInteractiveNSView: NSView {
    private let videoLayer = CALayer()
    private let dimLayer = CALayer()
    private let statusLayer = CATextLayer()
    private var videoRect: CGRect = .zero
    private var frameSize: CGSize = .zero
    private var hoverTrackingArea: NSTrackingArea?

    var pixelBuffer: CVPixelBuffer? {
        didSet { updateFrameContent() }
    }
    var statusMessage: String = "Waiting for device..." {
        didSet {
            if pixelBuffer == nil {
                statusLayer.string = statusMessage
                statusLayer.isHidden = false
            }
        }
    }
    var onTouch: ((UInt8, Float, Float) -> Void)?
    var onScroll: ((Float, Float, Float, Float) -> Void)?
    var onNav: ((UInt8) -> Void)?
    var onPinch: ((UInt8, Float, Float, Float) -> Void)?
    var onEdgeHover: ((Bool) -> Void)?
    var onTrace: ((String) -> Void)?

    private static let homeBarHoldSeconds: TimeInterval = 0.40
    private static let homeBarDragThreshold: CGFloat = 10.0
    private static let twoFingerSwipeScale: CGFloat = 0.88
    private static let twoFingerStartSlop: Float = 0.014
    private static let wheelScrollScale: Float = 0.35
    private static let preciseWheelFallbackScale: Float = 0.012
    private static let borderRevealZone: CGFloat = 20

    private var isTrackingHomeBar = false
    private var homeBarActionFired = false
    private var homeBarDownPoint: CGPoint = .zero
    private var homeBarDownNorm: (Float, Float) = (0.5, 1.0)
    private var homeBarHoldWork: DispatchWorkItem?
    private var pendingHomeClickWork: DispatchWorkItem?
    private var lastDragSentAt: CFAbsoluteTime = 0
    private var mouseTouchActive = false

    private var twoFingerArmed = false
    private var twoFingerActive = false
    private var twoFingerAnchor: (Float, Float) = (0.5, 0.5)
    private var twoFingerCur: (Float, Float) = (0.5, 0.5)
    private var twoFingerDirSign: CGFloat = 1.0
    private var twoFingerSmoothDx: Float = 0
    private var twoFingerSmoothDy: Float = 0
    private var twoFingerLastSignX: Float = 0
    private var twoFingerLastSignY: Float = 0
    private var twoFingerPeakAbsX: Float = 0
    private var twoFingerPeakAbsY: Float = 0
    private var twoFingerOppStreakY = 0
    private var twoFingerOppStreakX = 0
    private var pendingTwoFingerDx: Float = 0
    private var pendingTwoFingerDy: Float = 0
    private var lastTwoFingerMoveAt: CFAbsoluteTime = 0

    private var isPinching = false
    private var pinchCenter: (Float, Float) = (0.5, 0.5)
    private var pinchScale: Float = 1.0
    private var lastPinchSentAt: CFAbsoluteTime = 0
    private var lastPinchEndedAt: CFAbsoluteTime = 0

    private static let threeFingerSwipeThreshold: CGFloat = 0.09
    private static let threeFingerHoldSeconds: TimeInterval = 0.36
    private var threeTracking = false
    private var lastThreeFingerEndedAt: CFAbsoluteTime = 0
    private var threeFired = false
    private var threeMovedUp = false
    private var threeStartCentroid: CGPoint = .zero
    private var threeHoldWork: DispatchWorkItem?

    override var isOpaque: Bool { false }
    override var acceptsFirstResponder: Bool { true }

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        allowedTouchTypes = [.indirect]
        wantsRestingTouches = true
        wantsLayer = true
        layer?.backgroundColor = NSColor(white: 0.08, alpha: 1.0).cgColor
        layer?.cornerRadius = 0
        layer?.masksToBounds = true
        layer?.cornerCurve = .continuous

        videoLayer.contentsGravity = .resizeAspectFill
        videoLayer.magnificationFilter = .trilinear
        videoLayer.minificationFilter = .trilinear
        videoLayer.backgroundColor = NSColor.clear.cgColor
        videoLayer.cornerRadius = 0
        videoLayer.masksToBounds = true
        videoLayer.cornerCurve = .continuous
        layer?.addSublayer(videoLayer)

        dimLayer.backgroundColor = NSColor.black.cgColor
        dimLayer.opacity = 0
        dimLayer.cornerRadius = 0
        dimLayer.masksToBounds = true
        dimLayer.cornerCurve = .continuous
        layer?.addSublayer(dimLayer)

        statusLayer.fontSize = 13
        statusLayer.foregroundColor = NSColor.secondaryLabelColor.cgColor
        statusLayer.alignmentMode = .center
        statusLayer.string = statusMessage
        layer?.addSublayer(statusLayer)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setCornerRadius(_ radius: CGFloat, animated: Bool) {
        CATransaction.begin()
        if animated {
            CATransaction.setAnimationDuration(0.20)
            CATransaction.setAnimationTimingFunction(CAMediaTimingFunction(name: .easeInEaseOut))
        } else {
            CATransaction.setDisableActions(true)
        }
        layer?.cornerRadius = radius
        videoLayer.cornerRadius = radius
        dimLayer.cornerRadius = radius
        CATransaction.commit()
    }

    func setEffectiveBrightness(_ brightness: Double, animated: Bool = true) {
        let b = max(0.0, min(1.0, brightness))
        // Perceptual gamma curve: full crisp at 1.0, softly darkened at 0.3, readable floor at 0.0.
        let dimAlpha = Float((1.0 - pow(b, 0.7)) * 0.78)
        CATransaction.begin()
        if animated {
            CATransaction.setAnimationDuration(0.18)
            CATransaction.setAnimationTimingFunction(CAMediaTimingFunction(name: .easeOut))
        } else {
            CATransaction.setDisableActions(true)
        }
        dimLayer.opacity = dimAlpha
        CATransaction.commit()
    }

    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let existing = hoverTrackingArea {
            removeTrackingArea(existing)
        }
        let area = NSTrackingArea(
            rect: bounds,
            options: [.mouseEnteredAndExited, .mouseMoved, .activeAlways, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        hoverTrackingArea = area
    }

    override func mouseEntered(with event: NSEvent) {
        evaluateEdgeHover(for: event)
    }

    override func mouseMoved(with event: NSEvent) {
        evaluateEdgeHover(for: event)
    }

    override func mouseExited(with event: NSEvent) {
        onEdgeHover?(false)
    }

    private func evaluateEdgeHover(for event: NSEvent) {
        let p = convert(event.locationInWindow, from: nil)
        guard bounds.contains(p) else {
            onEdgeHover?(false)
            return
        }
        let nearTop = p.y >= bounds.height - Self.borderRevealZone
        let nearBottom = p.y <= Self.borderRevealZone
        onEdgeHover?(nearTop || nearBottom)
    }

    override func viewDidChangeBackingProperties() {
        super.viewDidChangeBackingProperties()
        let scale = window?.backingScaleFactor ?? 2.0
        videoLayer.contentsScale = scale
        statusLayer.contentsScale = scale
    }

    override func layout() {
        super.layout()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        videoLayer.frame = bounds
        dimLayer.frame = bounds
        statusLayer.frame = CGRect(x: 0, y: (bounds.height - 22) / 2, width: bounds.width, height: 22)
        CATransaction.commit()
        recomputeVideoRect()
    }

    private func updateFrameContent() {
        guard let pb = pixelBuffer else {
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            videoLayer.contents = nil
            statusLayer.string = statusMessage
            statusLayer.isHidden = false
            CATransaction.commit()
            frameSize = .zero
            videoRect = .zero
            return
        }

        let newSize = CGSize(width: CVPixelBufferGetWidth(pb), height: CVPixelBufferGetHeight(pb))
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if let ioSurface = CVPixelBufferGetIOSurface(pb)?.takeUnretainedValue() {
            videoLayer.contents = ioSurface
        } else {
            videoLayer.contents = pb
        }
        statusLayer.isHidden = true
        CATransaction.commit()

        if newSize != frameSize {
            frameSize = newSize
            recomputeVideoRect()
        }
    }

    private func recomputeVideoRect() {
        let iw = frameSize.width
        let ih = frameSize.height
        let bw = bounds.width
        let bh = bounds.height
        guard iw > 0, ih > 0, bw > 0, bh > 0 else {
            videoRect = bounds
            return
        }
        let scale = max(bw / iw, bh / ih)
        let dw = iw * scale
        let dh = ih * scale
        videoRect = CGRect(x: (bw - dw) / 2, y: (bh - dh) / 2, width: dw, height: dh)
    }

    private func normalizedPoint(for event: NSEvent) -> (Float, Float)? {
        guard videoRect.width > 0, videoRect.height > 0 else { return nil }
        let p = convert(event.locationInWindow, from: nil)
        guard bounds.contains(p) else { return nil }
        let nx = Float((p.x - videoRect.minX) / videoRect.width)
        let ny = Float(1.0 - (p.y - videoRect.minY) / videoRect.height)
        return (max(0, min(1, nx)), max(0, min(1, ny)))
    }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window == nil {
            cancelHomeBarTimers()
        }
    }

    private func cancelHomeBarTimers() {
        homeBarHoldWork?.cancel()
        homeBarHoldWork = nil
        pendingHomeClickWork?.cancel()
        pendingHomeClickWork = nil
        isTrackingHomeBar = false
        homeBarActionFired = false
        finishTwoFingerSwipe(flushPending: false)
        finishPinch()
        cancelThreeFingerGesture()
    }

    private func cancelThreeFingerGesture() {
        threeHoldWork?.cancel()
        threeHoldWork = nil
        threeTracking = false
        threeFired = false
        threeMovedUp = false
    }

    private func touchCentroid(_ touches: Set<NSTouch>) -> CGPoint {
        var sx: CGFloat = 0
        var sy: CGFloat = 0
        for t in touches {
            sx += t.normalizedPosition.x
            sy += t.normalizedPosition.y
        }
        let n = CGFloat(max(1, touches.count))
        return CGPoint(x: sx / n, y: sy / n)
    }

    func setThreeFingerActive(_ active: Bool) {
        if active {
            // Cancel any pending armed 2-finger gesture without clicking!
            finishTwoFingerSwipe(flushPending: false)
            finishPinch()
            if mouseTouchActive {
                mouseTouchActive = false
                // Move off-slop is unsafe; just clear local state so no trailing UP fires.
            }
            homeBarHoldWork?.cancel()
            homeBarHoldWork = nil
            isTrackingHomeBar = false
        } else if threeTracking {
            lastThreeFingerEndedAt = CFAbsoluteTimeGetCurrent()
        }
        threeTracking = active
    }

    func handleWindowGestureEvent(_ event: NSEvent) {}

    override func touchesBegan(with event: NSEvent) {}
    override func touchesMoved(with event: NSEvent) {}
    override func touchesEnded(with event: NSEvent) {}
    override func touchesCancelled(with event: NSEvent) {
        cancelThreeFingerGesture()
    }

    private func finishPinch() {
        guard isPinching else { return }
        onPinch?(2, pinchCenter.0, pinchCenter.1, pinchScale)
        isPinching = false
        pinchScale = 1.0
        lastPinchEndedAt = CFAbsoluteTimeGetCurrent()
    }

    private func resetTwoFingerStats() {
        twoFingerSmoothDx = 0
        twoFingerSmoothDy = 0
        twoFingerLastSignX = 0
        twoFingerLastSignY = 0
        twoFingerPeakAbsX = 0
        twoFingerPeakAbsY = 0
        twoFingerOppStreakX = 0
        twoFingerOppStreakY = 0
        pendingTwoFingerDx = 0
        pendingTwoFingerDy = 0
        lastTwoFingerMoveAt = 0
    }

    private func finishTwoFingerSwipe(flushPending: Bool) {
        if flushPending && twoFingerActive {
            let mag = hypot(pendingTwoFingerDx, pendingTwoFingerDy)
            let dot = pendingTwoFingerDx * twoFingerSmoothDx + pendingTwoFingerDy * twoFingerSmoothDy
            // Drop any lift-off rebound opposite to the scroll direction.
            if mag > 0.0005 && dot >= 0 {
                applyTwoFingerDelta(allowReanchor: false)
            }
        }
        if twoFingerActive {
            onTouch?(2, twoFingerCur.0, twoFingerCur.1)
        }
        twoFingerArmed = false
        twoFingerActive = false
        resetTwoFingerStats()
    }

    private func applyTwoFingerDelta(allowReanchor: Bool = true) {
        if !twoFingerActive {
            // Wait past touch-slop so staggered 3-finger landing never emits a bogus tap/click!
            if hypot(pendingTwoFingerDx, pendingTwoFingerDy) < Self.twoFingerStartSlop { return }
            twoFingerActive = true
            onTouch?(0, twoFingerAnchor.0, twoFingerAnchor.1)
        }
        guard pendingTwoFingerDx != 0 || pendingTwoFingerDy != 0 else { return }
        var dx = pendingTwoFingerDx
        var dy = pendingTwoFingerDy
        pendingTwoFingerDx = 0
        pendingTwoFingerDy = 0

        // Filter single-frame opposite-direction rebound spikes on hard flicks.
        let absDx = abs(dx)
        let absDy = abs(dy)
        if absDy > 0.001 {
            let sy: Float = dy > 0 ? 1 : -1
            if twoFingerLastSignY != 0 && sy != twoFingerLastSignY {
                twoFingerOppStreakY += 1
                if twoFingerOppStreakY < 2 && absDy < max(0.035, twoFingerPeakAbsY * 0.65) {
                    dy = 0
                } else {
                    twoFingerLastSignY = sy
                    twoFingerPeakAbsY = absDy
                    twoFingerOppStreakY = 0
                }
            } else {
                twoFingerLastSignY = sy
                twoFingerOppStreakY = 0
                if absDy > twoFingerPeakAbsY { twoFingerPeakAbsY = absDy }
            }
        }
        if absDx > 0.001 {
            let sx: Float = dx > 0 ? 1 : -1
            if twoFingerLastSignX != 0 && sx != twoFingerLastSignX {
                twoFingerOppStreakX += 1
                if twoFingerOppStreakX < 2 && absDx < max(0.035, twoFingerPeakAbsX * 0.65) {
                    dx = 0
                } else {
                    twoFingerLastSignX = sx
                    twoFingerPeakAbsX = absDx
                    twoFingerOppStreakX = 0
                }
            } else {
                twoFingerLastSignX = sx
                twoFingerOppStreakX = 0
                if absDx > twoFingerPeakAbsX { twoFingerPeakAbsX = absDx }
            }
        }

        if dx == 0 && dy == 0 { return }

        // Keep dominant-axis movement smooth on hard vertical/horizontal flicks.
        if abs(twoFingerSmoothDy) > 0.006 && abs(dx) < abs(dy) * 0.35 {
            dx *= 0.25
        } else if abs(twoFingerSmoothDx) > 0.006 && abs(dy) < abs(dx) * 0.35 {
            dy *= 0.25
        }

        twoFingerSmoothDx = twoFingerSmoothDx * 0.45 + dx * 0.55
        twoFingerSmoothDy = twoFingerSmoothDy * 0.45 + dy * 0.55

        var nx = twoFingerCur.0 + dx
        var ny = twoFingerCur.1 + dy

        let traveled = hypot(twoFingerCur.0 - twoFingerAnchor.0, twoFingerCur.1 - twoFingerAnchor.1)
        let pushingPastEdge = (nx < 0.04 && dx < 0) || (nx > 0.96 && dx > 0) || (ny < 0.04 && dy < 0) || (ny > 0.96 && dy > 0)
        if allowReanchor && traveled > 0.24 && pushingPastEdge {
            // Re-anchor cleanly near screen center along the scrolling axis so fast continuous scrolls never bounce.
            onTouch?(2, twoFingerCur.0, twoFingerCur.1)
            let resetX: Float = (nx < 0.04 || nx > 0.96) ? 0.50 : twoFingerCur.0
            let resetY: Float = (ny < 0.04 || ny > 0.96) ? 0.50 : twoFingerCur.1
            twoFingerAnchor = (resetX, resetY)
            twoFingerCur = (resetX, resetY)
            onTouch?(0, resetX, resetY)
            nx = resetX + dx
            ny = resetY + dy
        }

        twoFingerCur = (max(0.02, min(0.98, nx)), max(0.02, min(0.98, ny)))
        lastTwoFingerMoveAt = CFAbsoluteTimeGetCurrent()
        onTouch?(1, twoFingerCur.0, twoFingerCur.1)
    }

    private func isOnHomeBar(nx: Float, ny: Float) -> Bool {
        guard videoRect.width > 0, videoRect.height > 0 else { return false }
        let isPortrait = videoRect.height >= videoRect.width
        let minY: Float = isPortrait ? 0.965 : 0.955
        let halfWidth: Float = isPortrait ? 0.22 : 0.20
        return ny >= minY && abs(nx - 0.5) <= halfWidth
    }

    override func mouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        let now = CFAbsoluteTimeGetCurrent()
        if threeTracking || (now - lastThreeFingerEndedAt < 0.18) { return }
        finishTwoFingerSwipe(flushPending: false)
        finishPinch()
        guard let (nx, ny) = normalizedPoint(for: event) else { return }

        if isOnHomeBar(nx: nx, ny: ny) {
            homeBarHoldWork?.cancel()
            homeBarHoldWork = nil

            if pendingHomeClickWork != nil || event.clickCount == 2 {
                pendingHomeClickWork?.cancel()
                pendingHomeClickWork = nil
                isTrackingHomeBar = true
                homeBarActionFired = true
                onNav?(3) // Recents (double click)
                return
            }

            isTrackingHomeBar = true
            homeBarActionFired = false
            homeBarDownPoint = convert(event.locationInWindow, from: nil)
            homeBarDownNorm = (nx, ny)

            let work = DispatchWorkItem { [weak self] in
                guard let self, self.isTrackingHomeBar, !self.homeBarActionFired else { return }
                self.homeBarActionFired = true
                self.homeBarHoldWork = nil
                self.onNav?(3) // Recents (click and hold)
            }
            homeBarHoldWork = work
            DispatchQueue.main.asyncAfter(deadline: .now() + Self.homeBarHoldSeconds, execute: work)
            return
        }

        if let pending = pendingHomeClickWork {
            pending.cancel()
            pendingHomeClickWork = nil
            onNav?(2)
        }
        mouseTouchActive = true
        onTouch?(0, nx, ny)
    }

    override func mouseDragged(with event: NSEvent) {
        if threeTracking { return }
        if isTrackingHomeBar {
            if homeBarActionFired { return }
            let p = convert(event.locationInWindow, from: nil)
            let dist = hypot(p.x - homeBarDownPoint.x, p.y - homeBarDownPoint.y)
            if dist < Self.homeBarDragThreshold { return }
            homeBarHoldWork?.cancel()
            homeBarHoldWork = nil
            isTrackingHomeBar = false
            mouseTouchActive = true
            onTouch?(0, homeBarDownNorm.0, homeBarDownNorm.1)
            if let (nx, ny) = normalizedPoint(for: event) {
                lastDragSentAt = CFAbsoluteTimeGetCurrent()
                onTouch?(1, nx, ny)
            }
            return
        }

        guard mouseTouchActive else { return }
        let now = CFAbsoluteTimeGetCurrent()
        if now - lastDragSentAt < 0.008 { return }
        lastDragSentAt = now
        guard let (nx, ny) = normalizedPoint(for: event) else { return }
        onTouch?(1, nx, ny)
    }

    override func mouseUp(with event: NSEvent) {
        if isTrackingHomeBar {
            homeBarHoldWork?.cancel()
            homeBarHoldWork = nil
            isTrackingHomeBar = false
            if homeBarActionFired {
                homeBarActionFired = false
                return
            }
            let doubleClickWait = min(max(NSEvent.doubleClickInterval, 0.22), 0.32)
            let work = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.pendingHomeClickWork = nil
                self.onNav?(2) // Home (single click)
            }
            pendingHomeClickWork = work
            DispatchQueue.main.asyncAfter(deadline: .now() + doubleClickWait, execute: work)
            return
        }

        guard mouseTouchActive else { return }
        mouseTouchActive = false
        guard videoRect.width > 0, videoRect.height > 0 else { return }
        let p = convert(event.locationInWindow, from: nil)
        let nx = max(0, min(1, Float((p.x - videoRect.minX) / videoRect.width)))
        let ny = max(0, min(1, Float(1.0 - (p.y - videoRect.minY) / videoRect.height)))
        onTouch?(2, nx, ny)
    }

    override func scrollWheel(with event: NSEvent) {
        let now = CFAbsoluteTimeGetCurrent()
        if !event.momentumPhase.isEmpty || isPinching || threeTracking || (now - lastPinchEndedAt < 0.12) || (now - lastThreeFingerEndedAt < 0.18) { return }

        if event.hasPreciseScrollingDeltas && !event.phase.isEmpty {
            let phase = event.phase
            if phase.contains(.mayBegin) { return }
            if phase.contains(.began) {
                finishTwoFingerSwipe(flushPending: false)
                guard let (nx, ny) = normalizedPoint(for: event) else { return }
                twoFingerArmed = true
                twoFingerActive = false
                twoFingerAnchor = (nx, ny)
                twoFingerCur = (nx, ny)
                twoFingerDirSign = event.isDirectionInvertedFromDevice ? 1.0 : -1.0
                resetTwoFingerStats()
            } else if phase.contains(.ended) || phase.contains(.cancelled) {
                finishTwoFingerSwipe(flushPending: phase.contains(.ended))
                return
            }

            if !twoFingerArmed {
                guard let (nx, ny) = normalizedPoint(for: event) else { return }
                twoFingerArmed = true
                twoFingerActive = false
                twoFingerAnchor = (nx, ny)
                twoFingerCur = (nx, ny)
                twoFingerDirSign = event.isDirectionInvertedFromDevice ? 1.0 : -1.0
                resetTwoFingerStats()
            }

            guard videoRect.width > 0, videoRect.height > 0 else { return }
            if event.scrollingDeltaX == 0 && event.scrollingDeltaY == 0 { return }
            pendingTwoFingerDx += Float(twoFingerDirSign * event.scrollingDeltaX * Self.twoFingerSwipeScale / videoRect.width)
            pendingTwoFingerDy += Float(twoFingerDirSign * event.scrollingDeltaY * Self.twoFingerSwipeScale / videoRect.height)

            if !twoFingerActive || now - lastTwoFingerMoveAt >= 0.007 {
                applyTwoFingerDelta()
            }
            return
        }

        guard let (nx, ny) = normalizedPoint(for: event) else { return }
        let dirSign: Float = event.isDirectionInvertedFromDevice ? 1.0 : -1.0
        let scale = event.hasPreciseScrollingDeltas ? Self.preciseWheelFallbackScale : Self.wheelScrollScale
        let v = Float(event.scrollingDeltaY) * scale * dirSign
        let h = -Float(event.scrollingDeltaX) * scale * dirSign
        onScroll?(nx, ny, h, v)
    }

    override func magnify(with event: NSEvent) {
        if threeTracking { return }
        let phase = event.phase
        if phase.contains(.began) {
            finishTwoFingerSwipe(flushPending: false)
            finishPinch()
            guard let (nx, ny) = normalizedPoint(for: event) else { return }
            isPinching = true
            pinchCenter = (nx, ny)
            pinchScale = 1.0
            lastPinchSentAt = 0
            onPinch?(0, nx, ny, 1.0)
        } else if phase.contains(.ended) || phase.contains(.cancelled) {
            if isPinching {
                let factor = max(0.5, 1.0 + Float(event.magnification))
                pinchScale = max(0.15, min(4.0, pinchScale * factor))
                finishPinch()
            }
            return
        }

        guard isPinching else { return }
        let factor = max(0.5, 1.0 + Float(event.magnification))
        pinchScale = max(0.15, min(4.0, pinchScale * factor))
        let now = CFAbsoluteTimeGetCurrent()
        if now - lastPinchSentAt >= 0.012 {
            lastPinchSentAt = now
            onPinch?(1, pinchCenter.0, pinchCenter.1, pinchScale)
        }
    }
}

private struct MirrorInteractiveRepresentable: NSViewRepresentable {
    let statusMessage: String
    let effectiveBrightness: Double
    let receiver: ScreenMirrorReceiver
    let onViewReady: (MirrorInteractiveNSView) -> Void

    func makeNSView(context: Context) -> MirrorInteractiveNSView {
        let v = MirrorInteractiveNSView()
        v.statusMessage = statusMessage
        v.setEffectiveBrightness(effectiveBrightness, animated: false)
        v.onTouch = { action, nx, ny in
            receiver.sendTouch(action: action, nx: nx, ny: ny)
        }
        v.onScroll = { nx, ny, h, vv in
            receiver.sendScroll(nx: nx, ny: ny, hScroll: h, vScroll: vv)
        }
        v.onNav = { nav in
            receiver.sendNav(nav)
        }
        v.onPinch = { action, nx, ny, scale in
            receiver.sendPinch(action: action, nx: nx, ny: ny, scale: scale)
        }
        v.onTrace = { msg in
            receiver.logTrace?(msg)
        }
        onViewReady(v)
        return v
    }

    func updateNSView(_ nsView: MirrorInteractiveNSView, context: Context) {
        nsView.statusMessage = statusMessage
        nsView.setEffectiveBrightness(effectiveBrightness, animated: true)
    }
}

private struct TrafficDot: View {
    let color: Color
    let help: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Circle()
                .fill(color)
                .frame(width: 11, height: 11)
                .overlay(Circle().stroke(Color.black.opacity(0.2), lineWidth: 0.5))
        }
        .buttonStyle(.plain)
        .help(help)
    }
}

private struct MirrorCanvasView: View {
    @ObservedObject var receiver: ScreenMirrorReceiver
    @ObservedObject var uiState: MirrorWindowState
    let onViewReady: (MirrorInteractiveNSView) -> Void
    let onTogglePin: (Bool) -> Void
    let onSelectPreset: (MirrorSizePreset) -> Void
    let onClose: () -> Void
    let onMinimize: () -> Void
    let onZoom: () -> Void

    var body: some View {
        let topH = ScreenMirrorWindowController.topBarHeight
        let botH = ScreenMirrorWindowController.bottomBarHeight
        let r = uiState.screenCornerRadius

        let topShape = UnevenRoundedRectangle(
            topLeadingRadius: r, bottomLeadingRadius: 0, bottomTrailingRadius: 0, topTrailingRadius: r,
            style: .continuous
        )
        let bottomShape = UnevenRoundedRectangle(
            topLeadingRadius: 0, bottomLeadingRadius: r, bottomTrailingRadius: r, topTrailingRadius: 0,
            style: .continuous
        )

        VStack(spacing: 0) {
            // Top bar drawer slot — extracts OUTSIDE above the phone screen.
            ZStack {
                ZStack {
                    WindowDragHandleRepresentable()
                    HStack(spacing: 6) {
                        TrafficDot(color: Color(red: 1.0, green: 0.37, blue: 0.34), help: "Close", action: onClose)
                        TrafficDot(color: Color(red: 1.0, green: 0.74, blue: 0.18), help: "Minimize", action: onMinimize)
                        TrafficDot(color: Color(red: 0.16, green: 0.78, blue: 0.25), help: "Cycle size", action: onZoom)
                        Spacer(minLength: 4)

                        // Expandable Brightness control
                        HStack(spacing: 4) {
                            Button(action: {
                                uiState.expandedControl = (uiState.expandedControl == .brightness) ? nil : .brightness
                            }) {
                                Image(systemName: uiState.mirrorBrightness < 0.35 ? "sun.min.fill" : "sun.max.fill")
                                    .font(.system(size: 10.5, weight: .medium))
                                    .foregroundColor(uiState.expandedControl == .brightness ? .accentColor : .white.opacity(0.86))
                                    .frame(width: 20, height: 20)
                            }
                            .buttonStyle(.plain)
                            .help("Mirror brightness")

                            if uiState.expandedControl == .brightness {
                                Slider(value: $uiState.mirrorBrightness, in: 0.0...1.0)
                                    .controlSize(.mini)
                                    .frame(width: 62)
                                    .padding(.trailing, 4)
                            }
                        }
                        .padding(.horizontal, 2)
                        .background(Color.white.opacity(uiState.expandedControl == .brightness ? 0.16 : 0.08))
                        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))

                        // Expandable Sound control (Mac mirror audio output volume)
                        HStack(spacing: 4) {
                            Button(action: {
                                uiState.expandedControl = (uiState.expandedControl == .volume) ? nil : .volume
                            }) {
                                Image(systemName: receiver.audioVolume <= 0.01 ? "speaker.slash.fill" : (receiver.audioVolume < 0.5 ? "speaker.wave.1.fill" : "speaker.wave.2.fill"))
                                    .font(.system(size: 10.5, weight: .medium))
                                    .foregroundColor(uiState.expandedControl == .volume ? .accentColor : .white.opacity(0.86))
                                    .frame(width: 20, height: 20)
                            }
                            .buttonStyle(.plain)
                            .help("Mirror volume")

                            if uiState.expandedControl == .volume {
                                Slider(value: $receiver.audioVolume, in: 0.0...1.0)
                                    .controlSize(.mini)
                                    .frame(width: 62)
                                    .padding(.trailing, 4)
                            }
                        }
                        .padding(.horizontal, 2)
                        .background(Color.white.opacity(uiState.expandedControl == .volume ? 0.16 : 0.08))
                        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))

                        Menu {
                            ForEach(MirrorSizePreset.allCases, id: \.self) { preset in
                                Button(action: { onSelectPreset(preset) }) {
                                    if uiState.activePreset == preset {
                                        Label(preset.rawValue, systemImage: "checkmark")
                                    } else {
                                        Text(preset.rawValue)
                                    }
                                }
                            }
                            Divider()
                            Menu("Reveal delay") {
                                ForEach(ScreenMirrorReceiver.barRevealDelayOptions, id: \.self) { sec in
                                    Button(action: { receiver.barRevealDelay = sec }) {
                                        let label = sec == 0 ? "Instant" : String(format: "%.2gs", sec)
                                        if abs(receiver.barRevealDelay - sec) < 0.001 {
                                            Label(label, systemImage: "checkmark")
                                        } else {
                                            Text(label)
                                        }
                                    }
                                }
                            }
                        } label: {
                            HStack(spacing: 3) {
                                Text(uiState.activePreset?.rawValue ?? "Size")
                                    .font(.system(size: 10.5, weight: .medium))
                                Image(systemName: "chevron.down")
                                    .font(.system(size: 8.5, weight: .semibold))
                            }
                            .foregroundColor(.white.opacity(0.88))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 3)
                            .background(Color.white.opacity(0.12))
                            .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                        }
                        .menuStyle(.borderlessButton)
                        .fixedSize()
                        .help("Window size preset")
                    }
                    .padding(.leading, 10)
                    .padding(.trailing, 8)
                    .animation(.easeInOut(duration: 0.16), value: uiState.expandedControl)

                    if uiState.expandedControl == nil {
                        Text(shortTitle)
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.white.opacity(0.86))
                            .lineLimit(1)
                            .truncationMode(.tail)
                            .padding(.leading, 62)
                            .padding(.trailing, 128)
                            .allowsHitTesting(false)
                    }
                }
                .frame(height: topH)
                .frame(maxWidth: .infinity)
                .background(Color(white: 0.11, opacity: 0.96))
                .overlay(alignment: .bottom) {
                    Rectangle().fill(Color.white.opacity(0.08)).frame(height: 0.5)
                }
                .clipShape(topShape)
                .offset(y: uiState.controlsVisible ? 0 : topH)
                .opacity(uiState.controlsVisible ? 1 : 0)
                .allowsHitTesting(uiState.controlsVisible)
                .onHover { hovering in
                    uiState.setTopBarHover(hovering)
                }
            }
            .frame(height: topH)
            .clipped()

            // Actual phone/tablet screen — NEVER covered by top or bottom bars.
            ZStack {
                MirrorInteractiveRepresentable(
                    statusMessage: receiver.statusText,
                    effectiveBrightness: uiState.mirrorBrightness,
                    receiver: receiver,
                    onViewReady: onViewReady
                )

                // Predictive Back edge arrow pill (Android-style) for 3-finger horizontal swipe.
                if uiState.backEdgeProgress > 0.01 {
                    let p = uiState.backEdgeProgress
                    let armed = uiState.backEdgeArmed
                    let fromLeft = uiState.backEdgeFromLeft
                    let pillWidth: CGFloat = armed ? 46 : (26 + p * 18)
                    let pillHeight: CGFloat = armed ? 48 : (40 + p * 8)
                    let slideOffset: CGFloat = fromLeft ? (8 + p * 14) : -(8 + p * 14)

                    HStack {
                        if !fromLeft { Spacer(minLength: 0) }
                        ZStack {
                            Capsule()
                                .fill(armed ? Color.white.opacity(0.95) : Color.black.opacity(0.58))
                                .overlay(
                                    Capsule()
                                        .stroke(Color.white.opacity(armed ? 0.0 : 0.25), lineWidth: 1)
                                )
                                .shadow(color: .black.opacity(0.35), radius: 8, x: 0, y: 2)
                            Image(systemName: fromLeft ? "chevron.left" : "chevron.right")
                                .font(.system(size: armed ? 17 : 15, weight: .bold))
                                .foregroundColor(armed ? .black : .white.opacity(0.85))
                        }
                        .frame(width: pillWidth, height: pillHeight)
                        .scaleEffect(armed ? 1.06 : (0.85 + 0.15 * p))
                        .offset(x: slideOffset)
                        .opacity(Double(min(1.0, 0.35 + p * 0.65)))
                        if fromLeft { Spacer(minLength: 0) }
                    }
                    .allowsHitTesting(false)
                    .animation(.interactiveSpring(response: 0.16, dampingFraction: 0.8), value: armed)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipped()

            // Bottom bar drawer slot — extracts OUTSIDE below the phone screen.
            ZStack {
                HStack(spacing: 5) {
                    navButton(symbol: "chevron.left", help: "Back") { receiver.sendNav(1) }
                    navButton(symbol: "house", help: "Home") { receiver.sendNav(2) }
                    navButton(symbol: "square.on.square", help: "Recents") { receiver.sendNav(3) }
                    navButton(symbol: "power", help: "Wake") {
                        receiver.phoneScreenOff = false
                        receiver.sendNav(4)
                    }
                    Button(action: {
                        receiver.setScreenOffPreference(!receiver.preferPhoneScreenOff)
                    }) {
                        Image(systemName: receiver.preferPhoneScreenOff ? "moon.fill" : "moon")
                            .font(.system(size: 11.5, weight: .medium))
                            .foregroundColor(receiver.preferPhoneScreenOff ? .accentColor : .white.opacity(0.92))
                            .frame(width: 24, height: 22)
                            .background(Color.white.opacity(receiver.preferPhoneScreenOff ? 0.22 : 0.12))
                            .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .help(receiver.preferPhoneScreenOff ? "Auto screen OFF enabled (click to turn ON)" : "Turn device screen OFF while mirroring")

                    Spacer(minLength: 4)

                    Text(compactStats)
                        .font(.system(size: 9.5, weight: .medium).monospacedDigit())
                        .foregroundColor(.white.opacity(0.70))
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)

                    Button(action: {
                        onTogglePin(!uiState.isPinnedOnTop)
                    }) {
                        Image(systemName: uiState.isPinnedOnTop ? "pip.fill" : "pip")
                            .font(.system(size: 12.5, weight: .medium))
                            .foregroundColor(uiState.isPinnedOnTop ? .accentColor : .white.opacity(0.85))
                            .frame(width: 24, height: 22)
                    }
                    .buttonStyle(.plain)
                    .help(uiState.isPinnedOnTop ? "Unpin window" : "Pin on top (PiP)")
                }
                .padding(.horizontal, 10)
                .frame(height: botH)
                .frame(maxWidth: .infinity)
                .background(Color(white: 0.11, opacity: 0.96))
                .overlay(alignment: .top) {
                    Rectangle().fill(Color.white.opacity(0.08)).frame(height: 0.5)
                }
                .clipShape(bottomShape)
                .offset(y: uiState.controlsVisible ? 0 : -botH)
                .opacity(uiState.controlsVisible ? 1 : 0)
                .allowsHitTesting(uiState.controlsVisible)
                .onHover { hovering in
                    uiState.setBottomBarHover(hovering)
                }
            }
            .frame(height: botH)
            .clipped()
        }
        .background(Color.clear)
        .animation(.easeInOut(duration: 0.20), value: uiState.controlsVisible)
    }

    private var shortTitle: String {
        uiState.windowTitle.replacingOccurrences(of: "Mirroring — ", with: "")
    }

    private var compactStats: String {
        let fps = receiver.fpsText.replacingOccurrences(of: " fps", with: "")
        if receiver.videoSizeText == "—" || fps == "—" {
            return receiver.videoSizeText
        }
        let res = receiver.videoSizeText.components(separatedBy: " @").first ?? receiver.videoSizeText
        return "\(res) · \(fps)fps"
    }

    private func navButton(symbol: String, help: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: 11.5, weight: .medium))
                .foregroundColor(.white.opacity(0.92))
                .frame(width: 24, height: 22)
                .background(Color.white.opacity(0.12))
                .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        }
        .buttonStyle(.plain)
        .help(help)
    }
}
