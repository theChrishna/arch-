import AppKit
import ApplicationServices
import CoreGraphics
import CryptoKit
import Foundation
import Network

/// Encrypted UDP remote input server (trackpad + keyboard + gestures) for Instant Hotspot.
/// Reuses the BLE pairing key with a separate HKDF-derived AES-256-GCM key and
/// a 64-packet sliding anti-replay window. Uses native CGEvent (zero third-party deps).
///
/// Security rules:
/// - Default OFF (explicit user toggle).
/// - Rejects unpaired, tampered, or replayed packets silently.
/// - NEVER logs keystrokes or typed text.
enum RemoteGesture: UInt8, CaseIterable {
    case swipeUp = 0x01
    case swipeDown = 0x02
    case swipeLeft = 0x03
    case swipeRight = 0x04
    case pinchOut = 0x05
    case pinchIn = 0x06

    var displayName: String {
        switch self {
        case .swipeUp: return "3/4-finger swipe up"
        case .swipeDown: return "3/4-finger swipe down"
        case .swipeLeft: return "3/4-finger swipe left"
        case .swipeRight: return "3/4-finger swipe right"
        case .pinchOut: return "2-finger pinch out"
        case .pinchIn: return "2-finger pinch in"
        }
    }
}

enum RemoteGestureAction {
    case keyCombo(keyCode: CGKeyCode, flags: CGEventFlags)
    case scrollWheel(dy: Int32, flags: CGEventFlags)
    case launchApp(path: String)

    // Standard Option A macOS mappings (structured so a Settings UI can customize them later).
    // Pinch uses macOS Accessibility Screen Zoom hotkeys (⌥⌘= / ⌥⌘-) so it magnifies pixels
    // cleanly without changing browser font size / layout like ⌘=/⌘-.
    static let defaultMap: [RemoteGesture: RemoteGestureAction] = [
        .swipeUp: .launchApp(path: "/System/Applications/Mission Control.app"),                    // Mission Control
        .swipeDown: .keyCombo(keyCode: 125, flags: [.maskControl, .maskSecondaryFn]),            // App Exposé (⌃↓)
        .swipeLeft: .keyCombo(keyCode: 124, flags: [.maskControl, .maskSecondaryFn]),            // Space Right (⌃→)
        .swipeRight: .keyCombo(keyCode: 123, flags: [.maskControl, .maskSecondaryFn]),           // Space Left (⌃←)
        .pinchOut: .keyCombo(keyCode: 24, flags: [.maskCommand, .maskAlternate]),                // Screen Zoom In (⌥⌘=)
        .pinchIn: .keyCombo(keyCode: 27, flags: [.maskCommand, .maskAlternate]),                 // Screen Zoom Out (⌥⌘-)
    ]
}

@MainActor
final class RemoteInputServer: NSObject, ObservableObject {
    static let udpPort: UInt16 = 49555
    static let bonjourType = "_ihinput._udp."
    private static let enabledKey = "remote_input_enabled_v1"
    private static let packetVersion: UInt8 = 0x01
    private static let gcmNonceLen = 12
    private static let gcmTagLen = 16
    private static let maxTextBytes = 256

    @Published var isEnabled: Bool {
        didSet {
            UserDefaults.standard.set(isEnabled, forKey: Self.enabledKey)
            if isEnabled {
                start()
            } else {
                stop()
            }
        }
    }
    @Published var isListening: Bool = false
    @Published var accessibilityGranted: Bool = false
    @Published var statusText: String = "Off"
    @Published var localAddressHint: String = "—"

    var deviceKeyProvider: (() -> Data?)?
    var allDeviceKeysProvider: (() -> [(id: String, key: Data)])?
    var logTrace: ((String) -> Void)? {
        didSet { multiPinch.logTrace = logTrace }
    }
    var gestureMap: [RemoteGesture: RemoteGestureAction] = RemoteGestureAction.defaultMap
    let multiPinch = MultiPinchGestureHandler()

    private var listener: NWListener?
    private var netService: NetService?
    private let netQueue = DispatchQueue(label: "com.instanthotspot.mac.input", qos: .userInteractive)

    // Anti-replay sliding window per paired device (64 packets behind maxSeq).
    private var replayByDevice: [String: (maxSeq: UInt64, seenMask: UInt64)] = [:]
    private var leftButtonDown: Bool = false
    private var replySeq: UInt64 = 0
    private var lastNoFieldWarnSent: Date = .distantPast
    private var noFieldWarnActive: Bool = false
    private var moveResidualX: CGFloat = 0
    private var moveResidualY: CGFloat = 0

    override init() {
        let saved = UserDefaults.standard.bool(forKey: Self.enabledKey)
        self.isEnabled = saved
        super.init()
        multiPinch.fallbackShowDesktopKey = { [weak self] in
            self?.postKeyCombo(keyCode: 103, flags: [])
        }
        refreshAccessibility()
        refreshLocalAddress()
        if saved {
            // Delay start slightly so providers are wired by InstantHotspotApp.init().
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isEnabled else { return }
                self.start()
            }
            // One gentle retry in case Keychain wasn't ready during the first tick after launch.
            DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) { [weak self] in
                guard let self, self.isEnabled, !self.isListening else { return }
                self.start()
            }
        }
    }

    private var lastLoggedTrusted: Bool?

    func refreshAccessibility() {
        let axTrusted = AXIsProcessTrusted()
        let postTrusted = CGPreflightPostEventAccess()
        let trusted = axTrusted && postTrusted
        accessibilityGranted = trusted
        if logTrace != nil && lastLoggedTrusted != trusted {
            lastLoggedTrusted = trusted
            logTrace?("INPUT accessibility: ax=\(axTrusted) postEvent=\(postTrusted)")
        }
        if isListening && !statusText.hasPrefix("Phone connected") {
            statusText = trusted
                ? "Listening on \(localAddressHint)"
                : "Needs Accessibility permission"
        }
    }

    func requestAccessibility() {
        let key = kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String
        let options = [key: true] as CFDictionary
        _ = AXIsProcessTrustedWithOptions(options)
        _ = CGRequestPostEventAccess()
        refreshAccessibility()
        if !accessibilityGranted, let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility") {
            NSWorkspace.shared.open(url)
        }
    }

    func revealAppInFinder() {
        NSWorkspace.shared.activateFileViewerSelecting([Bundle.main.bundleURL])
    }

    func refreshLocalAddress() {
        let ips = Self.localIPv4Addresses()
        if let first = ips.first {
            localAddressHint = "\(first):\(Self.udpPort)"
        } else {
            localAddressHint = "No LAN IP (port \(Self.udpPort))"
        }
    }

    func start() {
        stop()
        refreshAccessibility()
        refreshLocalAddress()
        let keys = availableDeviceKeys()
        guard !keys.isEmpty else {
            statusText = "Pair a device first"
            logTrace?("INPUT start skipped: no paired device keys available")
            return
        }
        guard let port = NWEndpoint.Port(rawValue: Self.udpPort) else {
            statusText = "Invalid port"
            return
        }

        do {
            let params = NWParameters.udp
            params.allowLocalEndpointReuse = true
            let newListener = try NWListener(using: params, on: port)
            newListener.stateUpdateHandler = { [weak self] state in
                Task { @MainActor in
                    guard let self else { return }
                    switch state {
                    case .ready:
                        self.isListening = true
                        self.statusText = self.accessibilityGranted
                            ? "Listening on \(self.localAddressHint)"
                            : "Needs Accessibility permission"
                        self.startBonjour()
                        self.logTrace?("INPUT UDP listener ready on port \(Self.udpPort)")
                    case .failed(let err):
                        self.isListening = false
                        self.statusText = "Error: \(err.localizedDescription)"
                        self.logTrace?("INPUT UDP listener failed: \(err.localizedDescription)")
                    case .cancelled:
                        self.isListening = false
                    default:
                        break
                    }
                }
            }
            newListener.newConnectionHandler = { [weak self] conn in
                self?.handleIncomingConnection(conn)
            }
            self.listener = newListener
            newListener.start(queue: netQueue)
        } catch {
            statusText = "Start failed: \(error.localizedDescription)"
            logTrace?("INPUT UDP start threw: \(error.localizedDescription)")
        }
    }

    func stop() {
        stopBonjour()
        listener?.cancel()
        listener = nil
        isListening = false
        leftButtonDown = false
        replayByDevice.removeAll()
        if !isEnabled {
            statusText = "Off"
        }
    }

    private func startBonjour() {
        stopBonjour()
        let service = NetService(domain: "local.", type: Self.bonjourType, name: Host.current().localizedName ?? "Mac", port: Int32(Self.udpPort))
        service.publish()
        self.netService = service
    }

    private func stopBonjour() {
        netService?.stop()
        netService = nil
    }

    nonisolated private func handleIncomingConnection(_ conn: NWConnection) {
        conn.start(queue: netQueue)
        receiveNext(on: conn)
    }

    nonisolated private func receiveNext(on conn: NWConnection) {
        conn.receiveMessage { [weak self] content, _, _, error in
            guard let self else { return }
            if let data = content, !data.isEmpty {
                Task { @MainActor in
                    self.processPacket(data, replyConn: conn)
                }
            }
            if error == nil {
                self.receiveNext(on: conn)
            }
        }
    }

    private func availableDeviceKeys() -> [(id: String, key: Data)] {
        if let all = allDeviceKeysProvider?(), !all.isEmpty {
            return all
        }
        if let single = deviceKeyProvider?() {
            return [("single", single)]
        }
        return []
    }

    private func processPacket(_ packet: Data, replyConn: NWConnection) {
        guard isEnabled else { return }
        let keys = availableDeviceKeys()
        guard !keys.isEmpty else { return }
        let headerLen = 1 + 8 + Self.gcmNonceLen
        guard packet.count >= headerLen + Self.gcmTagLen + 1 else { return }

        let version = packet[packet.startIndex]
        guard version == Self.packetVersion else { return }

        let seqStart = packet.startIndex + 1
        let seqBe = packet.subdata(in: seqStart..<(seqStart + 8))
        let seq = seqBe.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        guard seq > 0 else { return }

        let nonceStart = seqStart + 8
        let nonce = packet.subdata(in: nonceStart..<(nonceStart + Self.gcmNonceLen))
        let ctAndTag = packet.subdata(in: (nonceStart + Self.gcmNonceLen)..<packet.endIndex)
        let splitIdx = ctAndTag.endIndex - Self.gcmTagLen
        guard splitIdx >= ctAndTag.startIndex else { return }

        guard let gcmNonce = try? AES.GCM.Nonce(data: nonce),
              let sealed = try? AES.GCM.SealedBox(
                  nonce: gcmNonce,
                  ciphertext: ctAndTag[ctAndTag.startIndex..<splitIdx],
                  tag: ctAndTag[splitIdx..<ctAndTag.endIndex]
              )
        else { return }

        var aad = Data("IH-INPUT-V1".utf8)
        aad.append(version)
        aad.append(seqBe)

        for entry in keys {
            guard checkReplayCandidate(seq, for: entry.id) else { continue }
            let inputKey = HKDF<SHA256>.deriveKey(
                inputKeyMaterial: SymmetricKey(data: entry.key),
                salt: Data("IH-INPUT-SALT-V1".utf8),
                info: Data("IH-INPUT-KEY-V1".utf8),
                outputByteCount: 32
            )
            if var plaintext = try? AES.GCM.open(sealed, using: inputKey, authenticating: aad) {
                defer {
                    if !plaintext.isEmpty {
                        plaintext.resetBytes(in: plaintext.startIndex..<plaintext.endIndex)
                    }
                }
                commitReplaySeq(seq, for: entry.id)
                injectEvent(plaintext, replyConn: replyConn, inputKey: inputKey)
                return
            }
        }
    }

    private func checkReplayCandidate(_ seq: UInt64, for deviceId: String) -> Bool {
        let state = replayByDevice[deviceId] ?? (0, 0)
        if seq > state.maxSeq { return true }
        let delta = state.maxSeq - seq
        if delta >= 64 { return false }
        return ((state.seenMask >> delta) & 1) == 0
    }

    private func commitReplaySeq(_ seq: UInt64, for deviceId: String) {
        var state = replayByDevice[deviceId] ?? (0, 0)
        if seq > state.maxSeq {
            let shift = seq - state.maxSeq
            state.seenMask = shift >= 64 ? 1 : ((state.seenMask << shift) | 1)
            state.maxSeq = seq
        } else {
            let delta = state.maxSeq - seq
            if delta < 64 {
                state.seenMask |= (UInt64(1) << delta)
            }
        }
        replayByDevice[deviceId] = state
    }

    private func injectEvent(_ data: Data, replyConn: NWConnection, inputKey: SymmetricKey) {
        guard !data.isEmpty else { return }
        if !accessibilityGranted {
            refreshAccessibility()
            if !accessibilityGranted {
                statusText = "Needs Accessibility permission"
                return
            }
            statusText = "Listening on \(localAddressHint)"
        }

        let op = data[data.startIndex]
        switch op {
        case 0x01: // MOVE [dxFloat32Le(4), dyFloat32Le(4)]
            guard data.count == 9 else { return }
            let dx = CGFloat(Self.readFloat32Le(data, offset: 1))
            let dy = CGFloat(Self.readFloat32Le(data, offset: 5))
            moveCursor(dx: dx, dy: dy)

        case 0x02: // CLICK [button(1): 0=left,1=right | action(1): 0=tap,1=down,2=up]
            guard data.count == 3 else { return }
            let button = data[data.startIndex + 1]
            let action = data[data.startIndex + 2]
            clickMouse(button: button, action: action)

        case 0x03: // SCROLL [dxFloat32Le(4), dyFloat32Le(4)]
            guard data.count == 9 else { return }
            let dx = Int32(Self.readFloat32Le(data, offset: 1).rounded())
            let dy = Int32(Self.readFloat32Le(data, offset: 5).rounded())
            let src = CGEventSource(stateID: .privateState)
            if let evt = CGEvent(
                scrollWheelEvent2Source: src,
                units: .pixel,
                wheelCount: 2,
                wheel1: dy,
                wheel2: dx,
                wheel3: 0
            ) {
                evt.flags = []
                evt.post(tap: .cghidEventTap)
            }

        case 0x04: // KEY [keyCodeUInt16Le(2) | flagsUInt8(1)]
            guard data.count == 4 else { return }
            let keyCode = CGKeyCode(Self.readUInt16Le(data, offset: 1))
            let mod = data[data.startIndex + 3]
            var flags: CGEventFlags = []
            if (mod & 0x01) != 0 { flags.insert(.maskCommand) }
            if (mod & 0x02) != 0 { flags.insert(.maskShift) }
            if (mod & 0x04) != 0 { flags.insert(.maskAlternate) }
            if (mod & 0x08) != 0 { flags.insert(.maskControl) }
            postKeyCombo(keyCode: keyCode, flags: flags)

        case 0x05: // TEXT [lenUInt16Le(2) | utf8Bytes] — never logged!
            guard data.count >= 3 else { return }
            let len = Int(Self.readUInt16Le(data, offset: 1))
            guard len > 0, len <= Self.maxTextBytes, data.count == 3 + len else { return }
            let textData = data.subdata(in: (data.startIndex + 3)..<data.endIndex)
            guard let text = String(data: textData, encoding: .utf8) else { return }
            if !isLikelyTextInputFocused() {
                let now = Date()
                if !noFieldWarnActive || now.timeIntervalSince(lastNoFieldWarnSent) > 1.5 {
                    lastNoFieldWarnSent = now
                    noFieldWarnActive = true
                    sendWarningPacket(code: 0x01, on: replyConn, using: inputKey)
                    logTrace?("INPUT warning: no text field focused")
                }
            } else if noFieldWarnActive {
                noFieldWarnActive = false
                sendWarningPacket(code: 0x00, on: replyConn, using: inputKey)
            }
            typeUnicodeText(text)

        case 0x06: // PING
            statusText = "Phone connected (\(localAddressHint))"

        case 0x07: // GESTURE [gestureId(1)]
            guard data.count == 2,
                  let gesture = RemoteGesture(rawValue: data[data.startIndex + 1]) else { return }
            performGesture(gesture)

        case MultiPinchGestureHandler.opCode: // MULTI_GESTURE [action(1): 1=spread, 2=pinch]
            guard data.count == 2 else { return }
            multiPinch.handle(actionByte: data[data.startIndex + 1])

        default:
            break
        }
    }

    private func sendWarningPacket(code: UInt8, on conn: NWConnection, using inputKey: SymmetricKey) {
        replySeq &+= 1
        var seqBe = Data(count: 8)
        for i in 0..<8 {
            seqBe[i] = UInt8((replySeq >> ((7 - i) * 8)) & 0xFF)
        }
        // Separate reply AAD domain so packets can never be reflected between directions.
        var aad = Data("IH-INPUT-R-V1".utf8)
        aad.append(Self.packetVersion)
        aad.append(seqBe)
        let payload = Data([0x08, code])
        do {
            let nonce = AES.GCM.Nonce()
            let sealed = try AES.GCM.seal(payload, using: inputKey, nonce: nonce, authenticating: aad)
            var packet = Data([Self.packetVersion])
            packet.append(seqBe)
            packet.append(contentsOf: nonce)
            packet.append(sealed.ciphertext)
            packet.append(sealed.tag)
            conn.send(content: packet, completion: .idempotent)
        } catch {
            // Best-effort status feedback.
        }
    }

    /// Best-effort check whether the frontmost Mac app has a text input focused.
    /// Avoids false positives on Electron/browser groups that don't expose AXEditable.
    private func isLikelyTextInputFocused() -> Bool {
        guard let app = NSWorkspace.shared.frontmostApplication else {
            logTrace?("INPUT focus: no frontmost app -> false")
            return false
        }
        let axApp = AXUIElementCreateApplication(app.processIdentifier)
        var focusedRef: CFTypeRef?
        let err = AXUIElementCopyAttributeValue(axApp, kAXFocusedUIElementAttribute as CFString, &focusedRef)
        if err == .cannotComplete {
            logTrace?("INPUT focus: err=cannotComplete -> true")
            return true
        }
        guard err == .success, let ref = focusedRef else {
            logTrace?("INPUT focus: err=\(err.rawValue) -> false")
            return false
        }
        let el = ref as! AXUIElement
        var settable: DarwinBoolean = false
        let setErr = AXUIElementIsAttributeSettable(el, kAXValueAttribute as CFString, &settable)
        var roleRef: CFTypeRef?
        AXUIElementCopyAttributeValue(el, kAXRoleAttribute as CFString, &roleRef)
        let role = (roleRef as? String) ?? "unknown"
        var rangeSettable: DarwinBoolean = false
        let rangeSetErr = AXUIElementIsAttributeSettable(el, kAXSelectedTextRangeAttribute as CFString, &rangeSettable)
        let isRangeSettable = (rangeSetErr == .success && rangeSettable.boolValue)

        if setErr == .success && settable.boolValue {
            logTrace?("INPUT focus: role=\(role) settable=true rangeSet=\(isRangeSettable) -> true")
            return true
        }
        let definitelyEditable: Set<String> = [
            "AXTextField", "AXTextArea", "AXComboBox", "AXSearchField", "AXText"
        ]
        if definitelyEditable.contains(role) {
            logTrace?("INPUT focus: role=\(role) editableRole -> true")
            return true
        }
        let definitelyNotEditable: Set<String> = [
            "AXWindow", "AXScrollArea", "AXImage", "AXButton", "AXCheckBox",
            "AXRadioButton", "AXLink", "AXList", "AXTable", "AXOutline",
            "AXRow", "AXCell", "AXToolbar", "AXMenuBar", "AXMenu", "AXMenuItem",
            "AXStaticText", "AXSplitGroup", "AXTabGroup", "AXWebArea"
        ]
        if definitelyNotEditable.contains(role) {
            logTrace?("INPUT focus: role=\(role) settable=\(settable.boolValue) rangeSet=\(isRangeSettable) -> false")
            return false
        }
        // For AXGroup (e.g. Electron/Chrome containers), require a settable text value or
        // explicitly AXEditable=true — bare AXGroup with readable-only range is NOT editable.
        var editableAttr: CFTypeRef?
        if AXUIElementCopyAttributeValue(el, "AXEditable" as CFString, &editableAttr) == .success,
           let isEd = editableAttr as? Bool, isEd {
            logTrace?("INPUT focus: role=\(role) AXEditable=true -> true")
            return true
        }
        let ok = isRangeSettable
        logTrace?("INPUT focus: role=\(role) settable=\(settable.boolValue) rangeSet=\(isRangeSettable) -> \(ok)")
        return ok
    }

    private func performGesture(_ gesture: RemoteGesture) {
        logTrace?("INPUT gesture: \(gesture)")
        multiPinch.noteUserAction(reason: "swipe gesture")
        guard let action = gestureMap[gesture] else { return }
        switch action {
        case .keyCombo(let keyCode, let flags):
            postKeyCombo(keyCode: keyCode, flags: flags)
        case .scrollWheel(let dy, let flags):
            let src = CGEventSource(stateID: .privateState)
            if let evt = CGEvent(
                scrollWheelEvent2Source: src,
                units: .pixel,
                wheelCount: 1,
                wheel1: dy,
                wheel2: 0,
                wheel3: 0
            ) {
                evt.flags = flags
                evt.post(tap: .cghidEventTap)
            }
        case .launchApp(let path):
            NSWorkspace.shared.open(URL(fileURLWithPath: path))
        }
    }

    /// Posts a key combo on an isolated private event source and releases all modifiers
    /// cleanly so Control/Command can never leak into later mouse clicks.
    private func postKeyCombo(keyCode: CGKeyCode, flags: CGEventFlags) {
        let src = CGEventSource(stateID: .privateState)
        var modKeys: [(CGKeyCode, CGEventFlags)] = []
        if flags.contains(.maskControl) { modKeys.append((59, .maskControl)) }
        if flags.contains(.maskCommand) { modKeys.append((55, .maskCommand)) }
        if flags.contains(.maskAlternate) { modKeys.append((58, .maskAlternate)) }
        if flags.contains(.maskShift) { modKeys.append((56, .maskShift)) }

        var activeFlags: CGEventFlags = []
        if flags.contains(.maskSecondaryFn) { activeFlags.insert(.maskSecondaryFn) }
        for (mk, mf) in modKeys {
            activeFlags.insert(mf)
            if let ev = CGEvent(keyboardEventSource: src, virtualKey: mk, keyDown: true) {
                ev.flags = activeFlags
                ev.post(tap: .cghidEventTap)
            }
        }

        if let down = CGEvent(keyboardEventSource: src, virtualKey: keyCode, keyDown: true),
           let up = CGEvent(keyboardEventSource: src, virtualKey: keyCode, keyDown: false) {
            down.flags = flags
            up.flags = flags
            down.post(tap: .cghidEventTap)
            up.post(tap: .cghidEventTap)
        }

        for (mk, mf) in modKeys.reversed() {
            activeFlags.remove(mf)
            let releaseFlags: CGEventFlags = (mk == modKeys.first?.0) ? [] : activeFlags
            if let ev = CGEvent(keyboardEventSource: src, virtualKey: mk, keyDown: false) {
                ev.flags = releaseFlags
                ev.post(tap: .cghidEventTap)
            }
        }
    }

    private func moveCursor(dx: CGFloat, dy: CGFloat) {
        let current = CGEvent(source: nil)?.location ?? .zero
        // Keep exact floating-point cursor position for silky motion, and accumulate
        // subpixel residuals only for the integer delta fields Screen Zoom also reads.
        let totalX = dx + moveResidualX
        let totalY = dy + moveResidualY
        let intDeltaX = totalX.rounded()
        let intDeltaY = totalY.rounded()
        moveResidualX = totalX - intDeltaX
        moveResidualY = totalY - intDeltaY

        var next = CGPoint(x: current.x + dx, y: current.y + dy)
        let bounds = Self.combinedDisplayBounds()
        if !bounds.isEmpty {
            next.x = min(max(next.x, bounds.minX), bounds.maxX - 1)
            next.y = min(max(next.y, bounds.minY), bounds.maxY - 1)
        }
        let type: CGEventType = leftButtonDown ? .leftMouseDragged : .mouseMoved
        let src = CGEventSource(stateID: .privateState)
        if let evt = CGEvent(mouseEventSource: src, mouseType: type, mouseCursorPosition: next, mouseButton: .left) {
            evt.flags = []
            // Supply both integer & floating-point relative deltas so normal and zoomed-in
            // panning both move smoothly without stepping or snapping.
            evt.setIntegerValueField(.mouseEventDeltaX, value: Int64(intDeltaX))
            evt.setIntegerValueField(.mouseEventDeltaY, value: Int64(intDeltaY))
            evt.setDoubleValueField(.mouseEventDeltaX, value: Double(dx))
            evt.setDoubleValueField(.mouseEventDeltaY, value: Double(dy))
            evt.post(tap: .cghidEventTap)
        }
    }

    private func clickMouse(button: UInt8, action: UInt8) {
        logTrace?("INPUT click: btn=\(button) action=\(action)")
        if action == 0 || action == 1 {
            multiPinch.noteUserAction(reason: "remote click")
        }
        let pos = CGEvent(source: nil)?.location ?? .zero
        let cgButton: CGMouseButton = (button == 1) ? .right : .left
        let downType: CGEventType = (button == 1) ? .rightMouseDown : .leftMouseDown
        let upType: CGEventType = (button == 1) ? .rightMouseUp : .leftMouseUp
        let src = CGEventSource(stateID: .privateState)

        func post(_ type: CGEventType) {
            if let evt = CGEvent(mouseEventSource: src, mouseType: type, mouseCursorPosition: pos, mouseButton: cgButton) {
                evt.flags = []
                evt.post(tap: .cghidEventTap)
            }
        }
        switch action {
        case 0: // tap
            post(downType)
            post(upType)
        case 1: // down
            if button == 0 { leftButtonDown = true }
            post(downType)
        case 2: // up
            if button == 0 { leftButtonDown = false }
            post(upType)
        default:
            break
        }
    }

    private func typeUnicodeText(_ text: String) {
        // Send in small UTF-16 chunks so CGEvent always handles multi-character strings and emoji cleanly.
        let src = CGEventSource(stateID: .privateState)
        let utf16 = Array(text.utf16)
        let chunkSize = 20
        var idx = 0
        while idx < utf16.count {
            let end = min(idx + chunkSize, utf16.count)
            var slice = Array(utf16[idx..<end])
            if let down = CGEvent(keyboardEventSource: src, virtualKey: 0, keyDown: true),
               let up = CGEvent(keyboardEventSource: src, virtualKey: 0, keyDown: false) {
                down.flags = []
                up.flags = []
                down.keyboardSetUnicodeString(stringLength: slice.count, unicodeString: &slice)
                up.keyboardSetUnicodeString(stringLength: slice.count, unicodeString: &slice)
                down.post(tap: .cghidEventTap)
                up.post(tap: .cghidEventTap)
            }
            idx = end
        }
    }

    private static func readFloat32Le(_ data: Data, offset: Int) -> Float {
        let s = data.startIndex + offset
        let bits = UInt32(data[s])
            | (UInt32(data[s + 1]) << 8)
            | (UInt32(data[s + 2]) << 16)
            | (UInt32(data[s + 3]) << 24)
        return Float(bitPattern: bits)
    }

    private static func readUInt16Le(_ data: Data, offset: Int) -> UInt16 {
        let s = data.startIndex + offset
        return UInt16(data[s]) | (UInt16(data[s + 1]) << 8)
    }

    private static func combinedDisplayBounds() -> CGRect {
        var count: UInt32 = 0
        CGGetActiveDisplayList(0, nil, &count)
        guard count > 0 else { return .null }
        var ids = [CGDirectDisplayID](repeating: 0, count: Int(count))
        CGGetActiveDisplayList(count, &ids, &count)
        var union = CGRect.null
        for id in ids {
            union = union.union(CGDisplayBounds(id))
        }
        return union
    }

    static func localIPv4Addresses() -> [String] {
        var results: [String] = []
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return results }
        defer { freeifaddrs(ifaddr) }
        var ptr: UnsafeMutablePointer<ifaddrs>? = first
        while let current = ptr {
            defer { ptr = current.pointee.ifa_next }
            guard let addr = current.pointee.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) else { continue }
            let name = String(cString: current.pointee.ifa_name)
            guard name.hasPrefix("en") || name.hasPrefix("utun") else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                let ip = String(cString: host)
                if !ip.hasPrefix("127.") && !ip.hasPrefix("169.254.") {
                    if name.hasPrefix("en") {
                        results.insert(ip, at: 0)
                    } else {
                        results.append(ip)
                    }
                }
            }
        }
        return results
    }
}
