import AppKit
import CryptoKit
import Foundation
import Network
import UserNotifications

/// Isolated encrypted Notification Sync receiver (TCP 49559, v1: mirror + two-way dismiss).
/// Leaves room for v2 inline quick reply (`OP_REPLY = 0x05`, `canReply` flag).
///
/// Security & privacy:
/// - Default OFF (explicit toggle in menu bar).
/// - Separate HKDF-SHA256 AES-256-GCM key ("IH-NOTIF-KEY-V1") per paired device.
/// - Zero backlog/replay when disabled.
/// - Uses UNNotificationCategoryOptions.customDismissAction so dismissing on Mac
///   sends OP_DISMISS back to the exact Android device.
/// - NEVER logs notification titles, sender names, message bodies, or keys.
@MainActor
final class NotificationSyncReceiver: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
    static let tcpPort: UInt16 = 49559

    private static let enabledKey = "notif_sync_enabled_v1"
    private static let categoryId = "IH_MIRRORED_NOTIF"
    nonisolated private static let packetVersion: UInt8 = 0x01
    nonisolated private static let gcmNonceLen = 12
    nonisolated private static let gcmTagLen = 16
    nonisolated private static let maxFrameBytes = 64 * 1024

    nonisolated private static let opHello: UInt8 = 0x01
    nonisolated private static let opPost: UInt8 = 0x02
    nonisolated private static let opDismiss: UInt8 = 0x03
    nonisolated private static let opPing: UInt8 = 0x04
    nonisolated private static let opReply: UInt8 = 0x05 // Reserved for v2 quick reply
    nonisolated private static let opPong: UInt8 = 0x06

    @Published var isEnabled: Bool {
        didSet {
            UserDefaults.standard.set(isEnabled, forKey: Self.enabledKey)
            if isEnabled {
                requestPermissionIfNeeded()
                start()
            } else {
                stop()
            }
        }
    }
    @Published var permissionGranted: Bool = false
    @Published var statusText: String = "Off"
    @Published var connectedDeviceNames: [String] = []

    var allDeviceKeysProvider: (() -> [(id: String, key: Data)])?
    var logTrace: ((String) -> Void)?

    private final class ClientSession: @unchecked Sendable {
        let id = UUID()
        let conn: NWConnection
        var rxBuffer = Data()
        var deviceId: String?
        var displayName = "Android"
        var derivedKey: SymmetricKey?
        var lastRxSeq: UInt64 = 0
        var txSeq: UInt64 = 0

        init(conn: NWConnection) {
            self.conn = conn
        }
    }

    private struct NotifRoute {
        let deviceId: String
        let remoteId: String
        let canReply: Bool // Reserved for v2 quick reply
    }

    private let netQueue = DispatchQueue(label: "com.instanthotspot.mac.notif", qos: .userInitiated)
    private var listener: NWListener?
    nonisolated(unsafe) private var sessionsByDevice: [String: ClientSession] = [:]
    nonisolated(unsafe) private var allSessions: [UUID: ClientSession] = [:]
    nonisolated(unsafe) private var cachedDeviceKeys: [(id: String, key: Data)] = []
    private var notifRoutes: [String: NotifRoute] = [:]

    override init() {
        let saved = UserDefaults.standard.bool(forKey: Self.enabledKey)
        self.isEnabled = saved
        super.init()
        configureNotificationCenter()
        refreshPermissionStatus()
        if saved {
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isEnabled else { return }
                self.start()
            }
        }
    }

    private func configureNotificationCenter() {
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        let category = UNNotificationCategory(
            identifier: Self.categoryId,
            actions: [], // v2 quick reply action will be attached here when enabled
            intentIdentifiers: [],
            options: [.customDismissAction]
        )
        center.setNotificationCategories([category])
    }

    func refreshPermissionStatus() {
        UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
            let ok = settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional
            Task { @MainActor [weak self] in
                self?.permissionGranted = ok
            }
        }
    }

    func requestPermissionIfNeeded() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { [weak self] granted, _ in
            Task { @MainActor [weak self] in
                self?.permissionGranted = granted
                self?.logTrace?("NOTIF mac permission granted=\(granted)")
            }
        }
    }

    func start() {
        stop()
        cachedDeviceKeys = allDeviceKeysProvider?() ?? KeychainStore.allDeviceKeysWithIds()
        guard let port = NWEndpoint.Port(rawValue: Self.tcpPort) else {
            statusText = "Invalid port"
            return
        }
        do {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            let tcpOptions = params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options
            tcpOptions?.noDelay = true
            let newListener = try NWListener(using: params, on: port)
            newListener.stateUpdateHandler = { [weak self] state in
                Task { @MainActor in
                    guard let self else { return }
                    switch state {
                    case .ready:
                        self.updateStatusOnMain()
                        self.logTrace?("NOTIF listener ready on TCP \(Self.tcpPort)")
                    case .failed(let err):
                        self.statusText = "Error: \(err.localizedDescription)"
                        self.logTrace?("NOTIF listener failed: \(err.localizedDescription)")
                    default:
                        break
                    }
                }
            }
            newListener.newConnectionHandler = { [weak self] conn in
                self?.acceptIncoming(conn)
            }
            listener = newListener
            newListener.start(queue: netQueue)
        } catch {
            statusText = "Start failed"
            logTrace?("NOTIF start threw: \(error.localizedDescription)")
        }
    }

    func stop() {
        listener?.cancel()
        listener = nil
        notifRoutes.removeAll()
        netQueue.async { [weak self] in
            guard let self else { return }
            for s in self.allSessions.values {
                s.conn.cancel()
            }
            self.allSessions.removeAll()
            self.sessionsByDevice.removeAll()
        }
        connectedDeviceNames = []
        if !isEnabled {
            statusText = "Off"
        }
    }

    private func updateStatusOnMain() {
        if !isEnabled {
            statusText = "Off"
        } else if !permissionGranted {
            statusText = "Needs Notification permission"
        } else if connectedDeviceNames.isEmpty {
            statusText = "Listening on port \(Self.tcpPort)"
        } else {
            statusText = "Connected: \(connectedDeviceNames.joined(separator: ", "))"
        }
    }

    nonisolated private func acceptIncoming(_ conn: NWConnection) {
        netQueue.async { [weak self] in
            guard let self else { return }
            let session = ClientSession(conn: conn)
            self.allSessions[session.id] = session
            conn.stateUpdateHandler = { [weak self] state in
                switch state {
                case .failed, .cancelled:
                    self?.netQueue.async {
                        guard let self else { return }
                        self.allSessions.removeValue(forKey: session.id)
                        if let devId = session.deviceId, self.sessionsByDevice[devId]?.id == session.id {
                            self.sessionsByDevice.removeValue(forKey: devId)
                            let names = self.sessionsByDevice.values.map { $0.displayName }.sorted()
                            Task { @MainActor in
                                self.connectedDeviceNames = names
                                self.updateStatusOnMain()
                            }
                        }
                    }
                default:
                    break
                }
            }
            conn.start(queue: self.netQueue)
            self.receiveNextChunk(session)
        }
    }

    nonisolated private func receiveNextChunk(_ session: ClientSession) {
        session.conn.receive(minimumIncompleteLength: 1, maximumLength: 32768) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                session.rxBuffer.append(data)
                self.drainFrames(session)
            }
            if isComplete || error != nil {
                session.conn.cancel()
                return
            }
            self.receiveNextChunk(session)
        }
    }

    nonisolated private func drainFrames(_ session: ClientSession) {
        while session.rxBuffer.count >= 4 {
            let s = session.rxBuffer.startIndex
            let frameLen = (Int(session.rxBuffer[s]) << 24)
                | (Int(session.rxBuffer[s + 1]) << 16)
                | (Int(session.rxBuffer[s + 2]) << 8)
                | Int(session.rxBuffer[s + 3])
            guard frameLen >= 1 + 8 + Self.gcmNonceLen + Self.gcmTagLen + 1,
                  frameLen <= Self.maxFrameBytes else {
                session.conn.cancel()
                return
            }
            guard session.rxBuffer.count >= 4 + frameLen else { return }
            let frame = session.rxBuffer.subdata(in: (s + 4)..<(s + 4 + frameLen))
            session.rxBuffer.removeFirst(4 + frameLen)
            handleEncryptedFrame(frame, session: session)
        }
    }

    nonisolated private func handleEncryptedFrame(_ frame: Data, session: ClientSession) {
        let version = frame[frame.startIndex]
        guard version == Self.packetVersion else {
            session.conn.cancel()
            return
        }
        let seqStart = frame.startIndex + 1
        let seqBe = frame.subdata(in: seqStart..<(seqStart + 8))
        let seq = seqBe.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        guard seq > session.lastRxSeq else {
            session.conn.cancel()
            return
        }
        let nonceStart = seqStart + 8
        let nonce = frame.subdata(in: nonceStart..<(nonceStart + Self.gcmNonceLen))
        let ctAndTag = frame.subdata(in: (nonceStart + Self.gcmNonceLen)..<frame.endIndex)
        let splitIdx = ctAndTag.endIndex - Self.gcmTagLen
        guard splitIdx >= ctAndTag.startIndex,
              let gcmNonce = try? AES.GCM.Nonce(data: nonce),
              let sealed = try? AES.GCM.SealedBox(
                  nonce: gcmNonce,
                  ciphertext: ctAndTag[ctAndTag.startIndex..<splitIdx],
                  tag: ctAndTag[splitIdx..<ctAndTag.endIndex]
              )
        else {
            session.conn.cancel()
            return
        }

        var aad = Data("IH-NOTIF-V1".utf8)
        aad.append(version)
        aad.append(seqBe)

        if let key = session.derivedKey {
            guard let plaintext = try? AES.GCM.open(sealed, using: key, authenticating: aad) else {
                session.conn.cancel()
                return
            }
            session.lastRxSeq = seq
            handlePlaintext(plaintext, session: session)
            return
        }

        for entry in cachedDeviceKeys {
            let candidate = HKDF<SHA256>.deriveKey(
                inputKeyMaterial: SymmetricKey(data: entry.key),
                salt: Data("IH-NOTIF-SALT-V1".utf8),
                info: Data("IH-NOTIF-KEY-V1".utf8),
                outputByteCount: 32
            )
            if let plaintext = try? AES.GCM.open(sealed, using: candidate, authenticating: aad) {
                session.deviceId = entry.id
                session.derivedKey = candidate
                session.lastRxSeq = seq
                if let old = sessionsByDevice[entry.id], old.id != session.id {
                    old.conn.cancel()
                }
                sessionsByDevice[entry.id] = session
                handlePlaintext(plaintext, session: session)
                return
            }
        }
        session.conn.cancel()
    }

    nonisolated private func handlePlaintext(_ data: Data, session: ClientSession) {
        guard !data.isEmpty, let devId = session.deviceId else { return }
        let op = data[data.startIndex]
        let jsonData = data.subdata(in: (data.startIndex + 1)..<data.endIndex)
        guard let obj = (try? JSONSerialization.jsonObject(with: jsonData)) as? [String: Any] else {
            return
        }

        switch op {
        case Self.opHello:
            let name = (obj["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            session.displayName = (name?.isEmpty == false) ? name! : "Android"
            let names = sessionsByDevice.values.map { $0.displayName }.sorted()
            Task { @MainActor in
                self.connectedDeviceNames = names
                self.updateStatusOnMain()
                self.logTrace?("NOTIF authenticated device=\(session.displayName)")
            }

        case Self.opPost:
            guard let remoteId = obj["id"] as? String, !remoteId.isEmpty else { return }
            let app = (obj["app"] as? String) ?? "Notification"
            let title = (obj["title"] as? String) ?? ""
            let text = (obj["text"] as? String) ?? ""
            let textHidden = (obj["textHidden"] as? Bool) ?? false
            let canReply = (obj["canReply"] as? Bool) ?? false
            let devName = session.displayName
            Task { @MainActor in
                guard self.isEnabled else { return }
                self.postMirroredNotification(
                    deviceId: devId,
                    deviceName: devName,
                    remoteId: remoteId,
                    app: app,
                    title: title,
                    text: text,
                    textHidden: textHidden,
                    canReply: canReply
                )
            }

        case Self.opDismiss:
            guard let remoteId = obj["id"] as? String, !remoteId.isEmpty else { return }
            Task { @MainActor in
                let macId = "\(devId):\(remoteId)"
                self.notifRoutes.removeValue(forKey: macId)
                UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [macId])
                UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: [macId])
                self.logTrace?("NOTIF RX dismiss id=\(remoteId)")
            }

        case Self.opPing:
            sendFrame(op: Self.opPong, payload: Data("{}".utf8), to: session)

        case Self.opReply:
            break // Reserved for v2 quick reply

        default:
            break
        }
    }

    private func postMirroredNotification(
        deviceId: String,
        deviceName: String,
        remoteId: String,
        app: String,
        title: String,
        text: String,
        textHidden: Bool,
        canReply: Bool
    ) {
        let macId = "\(deviceId):\(remoteId)"
        notifRoutes[macId] = NotifRoute(deviceId: deviceId, remoteId: remoteId, canReply: canReply)

        let content = UNMutableNotificationContent()
        content.categoryIdentifier = Self.categoryId
        content.threadIdentifier = "\(deviceId):\(app)"
        content.title = app
        if !title.isEmpty {
            content.subtitle = "\(deviceName) · \(title)"
        } else {
            content.subtitle = deviceName
        }
        content.body = textHidden ? "Message hidden" : text
        content.sound = .default

        let req = UNNotificationRequest(identifier: macId, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req) { [weak self] error in
            Task { @MainActor in
                if let error {
                    self?.logTrace?("NOTIF post error: \(error.localizedDescription)")
                } else {
                    self?.logTrace?("NOTIF displayed id=\(remoteId) textHidden=\(textHidden) titleLen=\(title.count) textLen=\(text.count)")
                }
            }
        }
    }

    private func sendDismissToPhone(route: NotifRoute) {
        guard isEnabled else { return }
        let json = (try? JSONSerialization.data(withJSONObject: ["id": route.remoteId, "reason": "mac"])) ?? Data()
        netQueue.async { [weak self] in
            guard let self, let session = self.sessionsByDevice[route.deviceId] else { return }
            self.sendFrame(op: Self.opDismiss, payload: json, to: session)
            Task { @MainActor in
                self.logTrace?("NOTIF TX dismiss id=\(route.remoteId)")
            }
        }
    }

    nonisolated private func sendFrame(op: UInt8, payload: Data, to session: ClientSession) {
        guard let key = session.derivedKey else { return }
        var plaintext = Data([op])
        plaintext.append(payload)

        session.txSeq &+= 1
        var seqBe = Data(count: 8)
        for i in 0..<8 {
            seqBe[i] = UInt8((session.txSeq >> ((7 - i) * 8)) & 0xFF)
        }
        var aad = Data("IH-NOTIF-V1".utf8)
        aad.append(Self.packetVersion)
        aad.append(seqBe)

        do {
            let nonce = AES.GCM.Nonce()
            let sealed = try AES.GCM.seal(plaintext, using: key, nonce: nonce, authenticating: aad)
            let bodyLen = 1 + 8 + Self.gcmNonceLen + sealed.ciphertext.count + sealed.tag.count
            var frame = Data(capacity: 4 + bodyLen)
            var lenBe = UInt32(bodyLen).bigEndian
            withUnsafeBytes(of: &lenBe) { frame.append(contentsOf: $0) }
            frame.append(Self.packetVersion)
            frame.append(seqBe)
            frame.append(contentsOf: nonce)
            frame.append(sealed.ciphertext)
            frame.append(sealed.tag)
            session.conn.send(content: frame, completion: .contentProcessed { _ in })
        } catch {
            // Best-effort control message.
        }
    }

    // MARK: - UNUserNotificationCenterDelegate

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .list, .sound])
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let id = response.notification.request.identifier
        let actionId = response.actionIdentifier
        Task { @MainActor [weak self] in
            defer { completionHandler() }
            guard let self else { return }
            if actionId == UNNotificationDismissActionIdentifier,
               let route = self.notifRoutes.removeValue(forKey: id) {
                self.sendDismissToPhone(route: route)
            } else if actionId == UNNotificationDefaultActionIdentifier {
                self.notifRoutes.removeValue(forKey: id)
            }
        }
    }
}
