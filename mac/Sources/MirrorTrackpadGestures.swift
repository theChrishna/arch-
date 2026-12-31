import AppKit
import Foundation

/// Read-only hardware 3-finger trackpad gesture recognizer for the Screen Mirroring window.
///
/// Why this uses `MultitouchSupport.framework` (loaded dynamically):
/// - AppKit caps/drops 3-finger raw `NSTouch` events from `NSEvent.touches(matching:in:)`
///   even when System Settings disables 3-finger swipes (observed max=2 on macOS 27).
/// - Reading raw trackpad contacts ONLY while the mirror window is key and hovered lets:
///     * 3-finger swipe up          -> Home   (nav = 2)
///     * 3-finger swipe up & hold   -> Recents (nav = 3)
///     * 3-finger swipe left/right  -> Back   (nav = 1)
/// - Requires NO Accessibility permission and NEVER logs finger coordinates beyond gesture name.
private let mtTouchStride = 96
private let mtOffsetState = 20
private let mtOffsetNormX = 32
private let mtOffsetNormY = 36

@MainActor
final class MirrorTrackpadGestures {
    private typealias MTContactCallback = @convention(c) (
        UnsafeMutableRawPointer?,
        UnsafeRawPointer?,
        Int32,
        Double,
        Int32
    ) -> Int32
    private typealias MTDeviceCreateListFn = @convention(c) () -> Unmanaged<CFArray>?
    private typealias MTRegisterCallbackFn = @convention(c) (UnsafeMutableRawPointer, MTContactCallback) -> Void
    private typealias MTUnregisterCallbackFn = @convention(c) (UnsafeMutableRawPointer, MTContactCallback) -> Void
    private typealias MTDeviceStartFn = @convention(c) (UnsafeMutableRawPointer, Int32) -> Void
    private typealias MTDeviceStopFn = @convention(c) (UnsafeMutableRawPointer) -> Void

    private static let swipeThreshold: CGFloat = 0.085
    private static let backStartThreshold: CGFloat = 0.025
    private static let backCommitThreshold: CGFloat = 0.135
    private static let holdSeconds: TimeInterval = 0.34

    private static let lock = NSLock()
    nonisolated(unsafe) private static var sharedCallbackTarget: MirrorTrackpadGestures?

    private static let mtCallback: MTContactCallback = { _, touchesPtr, numFingers, _, _ in
        guard let touchesPtr, numFingers > 0 else {
            DispatchQueue.main.async {
                MirrorTrackpadGestures.dispatchFrame(activeCount: 0, avgX: 0, avgY: 0)
            }
            return 0
        }
        var activeCount = 0
        var sumX: CGFloat = 0
        var sumY: CGFloat = 0
        let n = Int(numFingers)
        for i in 0..<n {
            let base = touchesPtr.advanced(by: i * mtTouchStride)
            let state = base.load(fromByteOffset: mtOffsetState, as: Int32.self)
            // state 3 = makeTouch (down), 4 = touching (moving/resting on glass)
            if state == 3 || state == 4 {
                let nx = base.load(fromByteOffset: mtOffsetNormX, as: Float.self)
                let ny = base.load(fromByteOffset: mtOffsetNormY, as: Float.self)
                activeCount += 1
                sumX += CGFloat(nx)
                sumY += CGFloat(ny)
            }
        }
        let ax = activeCount > 0 ? (sumX / CGFloat(activeCount)) : 0
        let ay = activeCount > 0 ? (sumY / CGFloat(activeCount)) : 0
        DispatchQueue.main.async {
            MirrorTrackpadGestures.dispatchFrame(activeCount: activeCount, avgX: ax, avgY: ay)
        }
        return 0
    }

    private static func dispatchFrame(activeCount: Int, avgX: CGFloat, avgY: CGFloat) {
        lock.lock()
        let target = sharedCallbackTarget
        lock.unlock()
        target?.handleContactFrame(activeCount: activeCount, avgX: avgX, avgY: avgY)
    }

    private var dlHandle: UnsafeMutableRawPointer?
    private var fnRegister: MTRegisterCallbackFn?
    private var fnUnregister: MTUnregisterCallbackFn?
    private var fnStart: MTDeviceStartFn?
    private var fnStop: MTDeviceStopFn?
    private var devices: [UnsafeMutableRawPointer] = []
    private var isRunning = false

    private var tracking = false
    private var fired = false
    private var movedUp = false
    private var horizontalLocked = false
    private var backFromLeft = true
    private var backArmed = false
    private var startCentroid: CGPoint = .zero
    private var holdWork: DispatchWorkItem?
    private var peakCountSeen = 0

    var isThreeFingerActive: Bool { tracking }
    var isAllowedNow: (() -> Bool)?
    var onNav: ((UInt8) -> Void)?
    var onTrace: ((String) -> Void)?
    var onGestureBegan: (() -> Void)?
    var onGestureEnded: (() -> Void)?
    /// Reports live predictive-back state: (fromLeft, progress 0...1, armed). Pass progress=0 to hide.
    var onBackPreview: ((Bool, CGFloat, Bool) -> Void)?

    func start() {
        guard !isRunning else { return }
        guard let handle = dlopen("/System/Library/PrivateFrameworks/MultitouchSupport.framework/MultitouchSupport", RTLD_LAZY) else {
            onTrace?("WARN: MIRROR 3f MultitouchSupport unavailable")
            return
        }
        guard let symCreate = dlsym(handle, "MTDeviceCreateList"),
              let symReg = dlsym(handle, "MTRegisterContactFrameCallback"),
              let symUnreg = dlsym(handle, "MTUnregisterContactFrameCallback"),
              let symStart = dlsym(handle, "MTDeviceStart"),
              let symStop = dlsym(handle, "MTDeviceStop") else {
            dlclose(handle)
            onTrace?("WARN: MIRROR 3f missing MultitouchSupport symbols")
            return
        }

        let createList = unsafeBitCast(symCreate, to: MTDeviceCreateListFn.self)
        let reg = unsafeBitCast(symReg, to: MTRegisterCallbackFn.self)
        let unreg = unsafeBitCast(symUnreg, to: MTUnregisterCallbackFn.self)
        let mtStart = unsafeBitCast(symStart, to: MTDeviceStartFn.self)
        let mtStop = unsafeBitCast(symStop, to: MTDeviceStopFn.self)

        guard let cfArray = createList()?.takeRetainedValue() else {
            dlclose(handle)
            onTrace?("WARN: MIRROR 3f no trackpad device")
            return
        }

        dlHandle = handle
        fnRegister = reg
        fnUnregister = unreg
        fnStart = mtStart
        fnStop = mtStop
        devices.removeAll()

        Self.lock.lock()
        Self.sharedCallbackTarget = self
        Self.lock.unlock()

        let count = CFArrayGetCount(cfArray)
        for i in 0..<count {
            guard let ptr = CFArrayGetValueAtIndex(cfArray, i) else { continue }
            let dev = UnsafeMutableRawPointer(mutating: ptr)
            devices.append(dev)
            reg(dev, Self.mtCallback)
            mtStart(dev, 0)
        }
        isRunning = !devices.isEmpty
        if isRunning {
            onTrace?("MIRROR 3f hardware tracker ready devices=\(devices.count) stride=\(mtTouchStride)")
        }
    }

    func stop() {
        cancelTracking()
        guard isRunning else { return }
        Self.lock.lock()
        if Self.sharedCallbackTarget === self {
            Self.sharedCallbackTarget = nil
        }
        Self.lock.unlock()
        for dev in devices {
            fnUnregister?(dev, Self.mtCallback)
            fnStop?(dev)
        }
        devices.removeAll()
        isRunning = false
    }

    private func cancelTracking() {
        holdWork?.cancel()
        holdWork = nil
        let wasTracking = tracking
        let hadBack = horizontalLocked
        tracking = false
        fired = false
        movedUp = false
        horizontalLocked = false
        backArmed = false
        peakCountSeen = 0
        if hadBack { onBackPreview?(backFromLeft, 0, false) }
        if wasTracking { onGestureEnded?() }
    }

    private func finishThreeFinger() {
        holdWork?.cancel()
        holdWork = nil
        if horizontalLocked {
            let shouldBack = backArmed
            let side = backFromLeft
            horizontalLocked = false
            backArmed = false
            onBackPreview?(side, 0, false)
            if shouldBack {
                onTrace?("MIRROR 3f horiz release -> BACK")
                onNav?(1)
            } else {
                onTrace?("MIRROR 3f horiz release below limit -> cancelled")
            }
        } else if !fired && movedUp {
            onTrace?("MIRROR 3f up -> HOME")
            onNav?(2)
        }
        tracking = false
        fired = false
        movedUp = false
        onGestureEnded?()
    }

    private func handleContactFrame(activeCount: Int, avgX: CGFloat, avgY: CGFloat) {
        if activeCount > peakCountSeen { peakCountSeen = activeCount }

        if activeCount == 0 {
            if tracking { finishThreeFinger() }
            peakCountSeen = 0
            return
        }

        // Ignore 4+ finger gestures (Mission Control / Spaces).
        if activeCount >= 4 {
            if tracking {
                cancelTracking()
                peakCountSeen = 4
            }
            return
        }

        if activeCount == 3 && peakCountSeen == 3 {
            if !tracking {
                guard isAllowedNow?() == true else { return }
                tracking = true
                fired = false
                movedUp = false
                horizontalLocked = false
                backArmed = false
                startCentroid = CGPoint(x: avgX, y: avgY)
                onGestureBegan?()
                onTrace?("MIRROR 3f began")
                return
            }

            guard !fired else { return }
            let dx = avgX - startCentroid.x
            let dy = avgY - startCentroid.y

            if horizontalLocked {
                // Keep arrow side locked to initial swipe direction; dragging back toward start shrinks & un-arms it.
                let signedDist = backFromLeft ? dx : -dx
                let clampedDist = max(0, signedDist)
                let progress = min(1.0, max(0.0, (clampedDist - Self.backStartThreshold) / (Self.backCommitThreshold - Self.backStartThreshold)))
                let nowArmed = clampedDist >= Self.backCommitThreshold
                if nowArmed != backArmed {
                    backArmed = nowArmed
                    NSHapticFeedbackManager.defaultPerformer.perform(.alignment, performanceTime: .now)
                }
                onBackPreview?(backFromLeft, progress, nowArmed)
                return
            }

            // Lock into predictive Back arrow preview once horizontal intent is clear (and not already swiping up).
            if !movedUp && abs(dx) >= Self.backStartThreshold && abs(dx) > abs(dy) * 1.15 {
                holdWork?.cancel()
                holdWork = nil
                horizontalLocked = true
                backFromLeft = (dx > 0)
                let clampedDist = abs(dx)
                let progress = min(1.0, max(0.0, (clampedDist - Self.backStartThreshold) / (Self.backCommitThreshold - Self.backStartThreshold)))
                let nowArmed = clampedDist >= Self.backCommitThreshold
                backArmed = nowArmed
                if nowArmed {
                    NSHapticFeedbackManager.defaultPerformer.perform(.alignment, performanceTime: .now)
                }
                onBackPreview?(backFromLeft, progress, nowArmed)
                return
            }

            if dy >= Self.swipeThreshold && dy > abs(dx) * 1.15 && !movedUp {
                movedUp = true
                let work = DispatchWorkItem { [weak self] in
                    guard let self, self.tracking, !self.fired, !self.horizontalLocked, self.movedUp else { return }
                    self.fired = true
                    self.holdWork = nil
                    self.onTrace?("MIRROR 3f up+hold -> RECENTS")
                    self.onNav?(3)
                }
                holdWork = work
                DispatchQueue.main.asyncAfter(deadline: .now() + Self.holdSeconds, execute: work)
            }
            return
        }

        if tracking && activeCount < 3 {
            finishThreeFinger()
        }
    }
}
