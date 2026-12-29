import AppKit
import CoreFoundation
import CoreGraphics
import Darwin
import Foundation

/// Isolated handler for 3/4-finger spread and pinch gestures (OP_MULTI_GESTURE = 0x09).
///
/// Queries the REAL live macOS 27 window state on every gesture (never relies only on a
/// remembered boolean), so closing/opening Apps or dismissing Show Desktop by mouse,
/// keyboard, Escape, or clicking a window is always respected:
///
///   State             | Spread (0x01)           | Pinch (0x02)
///   ------------------|-------------------------|------------------------
///   Normal view       | Show Desktop            | Open Apps
///   Apps open         | Close Apps only         | Do nothing
///   Desktop showing   | Do nothing              | Restore windows only
///
/// Real state signals verified on macOS 27.3 (26C62):
/// - Apps open: on-screen `com.apple.campo` (owner "Siri" / Spotlight / Apps) window at
///   layer 23 with alpha > 0.05 (macOS fades it to alpha 0.0 while closing).
/// - Desktop showing: on-screen `WindowManager` window at layer 18 with alpha > 0.05
///   (name "ShowDesktopOverlay" when readable).
@MainActor
final class MultiPinchGestureHandler: ObservableObject {
    static let opCode: UInt8 = 0x09
    static let actionSpread: UInt8 = 0x01
    static let actionPinch: UInt8 = 0x02

    enum ScreenState: String {
        case normal
        case appsOpen
        case desktopShowing
    }

    private static let enabledKey = "multi_pinch_gestures_enabled_v1"
    private static let appsAppPath = "/System/Applications/Apps.app"
    private static let campoBundleId = "com.apple.campo"
    private static let appsBundleId = "com.apple.apps.launcher"
    private static let spotlightBundleId = "com.apple.Spotlight"
    private static let animationGuardSeconds: TimeInterval = 0.28

    @Published var isEnabled: Bool {
        didSet {
            UserDefaults.standard.set(isEnabled, forKey: Self.enabledKey)
            logTrace?("INPUT multi-pinch enabled=\(isEnabled)")
        }
    }

    var logTrace: ((String) -> Void)?
    var fallbackShowDesktopKey: (() -> Void)?

    private var lastActionAt: Date = .distantPast

    private typealias CoreDockSendNotificationFn = @convention(c) (CFString, CFTypeRef?) -> Int32
    private static let coreDockSendNotification: CoreDockSendNotificationFn? = {
        guard let handle = dlopen("/System/Library/Frameworks/ApplicationServices.framework/ApplicationServices", RTLD_LAZY),
              let sym = dlsym(handle, "CoreDockSendNotification")
        else { return nil }
        return unsafeBitCast(sym, to: CoreDockSendNotificationFn.self)
    }()

    init() {
        self.isEnabled = UserDefaults.standard.bool(forKey: Self.enabledKey)
    }

    /// Kept for binary/source compatibility with RemoteInputServer without editing shared files.
    /// Live state is always queried from macOS directly on every gesture.
    func noteUserAction(reason: String) {
        // No-op: real macOS state is queried on each gesture.
    }

    /// Queries real on-screen window state from macOS Window Server (no Screen Recording needed).
    static func detectScreenState() -> ScreenState {
        guard let list = CGWindowListCopyWindowInfo([.optionOnScreenOnly], kCGNullWindowID) as? [[String: Any]] else {
            return .normal
        }

        var appsOpen = false
        var desktopShowing = false

        for w in list {
            let layer = w[kCGWindowLayer as String] as? Int ?? -999
            let alpha = w[kCGWindowAlpha as String] as? Double ?? 0.0
            guard alpha > 0.05 else { continue }

            let owner = w[kCGWindowOwnerName as String] as? String ?? ""
            let name = w[kCGWindowName as String] as? String ?? ""

            // macOS 27 Show Desktop places a full-display WindowManager overlay at layer 18.
            if owner == "WindowManager" && layer == 18 {
                if name.isEmpty || name == "ShowDesktopOverlay" {
                    desktopShowing = true
                }
            }

            // macOS 27 Apps/Spotlight panel is owned by com.apple.campo (owner "Siri") at layer 23.
            if layer == 23 {
                if owner == "Siri" || owner == "Spotlight" || owner == "Apps" {
                    if let pid = w[kCGWindowOwnerPID as String] as? Int32,
                       let bid = NSRunningApplication(processIdentifier: pid)?.bundleIdentifier {
                        if bid == campoBundleId || bid == appsBundleId || bid == spotlightBundleId {
                            appsOpen = true
                        }
                    } else {
                        appsOpen = true
                    }
                }
            }
        }

        // If Apps is open (even above Show Desktop), handle Apps first so spread closes only Apps.
        if appsOpen { return .appsOpen }
        if desktopShowing { return .desktopShowing }
        return .normal
    }

    func handle(actionByte: UInt8) {
        guard isEnabled else {
            logTrace?("INPUT multi-pinch ignored: feature disabled")
            return
        }

        let now = Date()
        if now.timeIntervalSince(lastActionAt) < Self.animationGuardSeconds {
            logTrace?("INPUT multi-pinch ignored: animation guard")
            return
        }

        let state = Self.detectScreenState()

        switch (state, actionByte) {
        // Normal view
        case (.normal, Self.actionSpread):
            let usedCoreDock = sendCoreDock("com.apple.showdesktop.awake", fallback: fallbackShowDesktopKey)
            lastActionAt = now
            logTrace?("INPUT multi-pinch: state=normal spread -> show desktop (coreDock=\(usedCoreDock))")

        case (.normal, Self.actionPinch):
            let usedCoreDock = openApps()
            lastActionAt = now
            logTrace?("INPUT multi-pinch: state=normal pinch -> open Apps (coreDock=\(usedCoreDock))")

        // Apps open
        case (.appsOpen, Self.actionSpread):
            let usedCoreDock = sendCoreDock("com.apple.launchpad.toggle", fallback: nil)
            lastActionAt = now
            logTrace?("INPUT multi-pinch: state=appsOpen spread -> close Apps (coreDock=\(usedCoreDock))")

        case (.appsOpen, Self.actionPinch):
            logTrace?("INPUT multi-pinch: state=appsOpen pinch -> no-op")

        // Desktop showing
        case (.desktopShowing, Self.actionSpread):
            logTrace?("INPUT multi-pinch: state=desktopShowing spread -> no-op")

        case (.desktopShowing, Self.actionPinch):
            let usedCoreDock = sendCoreDock("com.apple.showdesktop.awake", fallback: fallbackShowDesktopKey)
            lastActionAt = now
            logTrace?("INPUT multi-pinch: state=desktopShowing pinch -> restore windows (coreDock=\(usedCoreDock))")

        default:
            logTrace?("INPUT multi-pinch ignored: state=\(state.rawValue) action=\(actionByte)")
        }
    }

    private func sendCoreDock(_ notification: String, fallback: (() -> Void)?) -> Bool {
        if let fn = Self.coreDockSendNotification {
            let status = fn(notification as CFString, nil)
            if status == 0 {
                return true
            }
            logTrace?("INPUT multi-pinch: CoreDock(\(notification)) status=\(status)")
        }
        fallback?()
        return false
    }

    private func openApps() -> Bool {
        if sendCoreDock("com.apple.launchpad.toggle", fallback: nil) {
            return true
        }
        let ok = NSWorkspace.shared.open(URL(fileURLWithPath: Self.appsAppPath))
        logTrace?("INPUT multi-pinch: Apps.app fallback ok=\(ok)")
        return false
    }
}
