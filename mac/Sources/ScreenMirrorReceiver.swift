import AppKit
import CoreGraphics
import CoreMedia
import CoreVideo
import CryptoKit
import Foundation
import Network
import VideoToolbox

/// Isolated encrypted Screen Mirroring receiver (TCP 49560, v1: video + touch/drag/scroll/keyboard + Back/Home/Recents).
///
/// Security:
/// - Default OFF (explicit toggle in menu bar).
/// - Separate HKDF-SHA256 AES-256-GCM key ("IH-MIRROR-KEY-V1") per paired device.
/// - NEVER logs screen pixels, frame contents, typed text, or keys.
@MainActor
final class ScreenMirrorReceiver: ObservableObject {
    static let tcpPort: UInt16 = 49560
    static let udpVideoPort: UInt16 = 49561
    static let bonjourType = "_ihmirror._tcp."

    private static let enabledKey = "screen_mirror_enabled_v1"
    private static let barRevealDelayKey = "screen_mirror_bar_delay_v1"
    private static let autoScreenOffKey = "screen_mirror_auto_screen_off_v1"
    static let barRevealDelayOptions: [Double] = [0.0, 0.15, 0.25, 0.40, 0.60, 1.0]
    nonisolated private static let packetVersion: UInt8 = 0x01
    nonisolated private static let gcmNonceLen = 12
    nonisolated private static let gcmTagLen = 16
    nonisolated private static let maxFrameBytes = 4 * 1024 * 1024

    nonisolated private static let opHello: UInt8 = 0x01
    nonisolated private static let opConfig: UInt8 = 0x02
    nonisolated private static let opH264: UInt8 = 0x03
    nonisolated private static let opStop: UInt8 = 0x04
    nonisolated private static let opPing: UInt8 = 0x05
    nonisolated private static let opAudio: UInt8 = 0x06

    nonisolated private static let opTouch: UInt8 = 0x10
    nonisolated private static let opScroll: UInt8 = 0x11
    nonisolated private static let opKey: UInt8 = 0x12
    nonisolated private static let opText: UInt8 = 0x13
    nonisolated private static let opNav: UInt8 = 0x14
    nonisolated private static let opReqKeyframe: UInt8 = 0x16
    nonisolated private static let opPinch: UInt8 = 0x17
    nonisolated private static let opScreenPower: UInt8 = 0x18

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
    @Published var barRevealDelay: Double {
        didSet {
            UserDefaults.standard.set(barRevealDelay, forKey: Self.barRevealDelayKey)
        }
    }
    @Published var audioVolume: Double = 1.0 {
        didSet {
            audioPlayer.setVolume(Float(audioVolume))
        }
    }
    @Published var preferPhoneScreenOff: Bool {
        didSet {
            UserDefaults.standard.set(preferPhoneScreenOff, forKey: Self.autoScreenOffKey)
        }
    }
    @Published var phoneScreenOff: Bool = false
    @Published var statusText: String = "Off"
    @Published var connectedDeviceName: String?
    @Published var logicalWidth: Int = 1080
    @Published var logicalHeight: Int = 2340
    @Published var videoSizeText: String = "—"
    @Published var fpsText: String = "—"

    var allDeviceKeysProvider: (() -> [(id: String, key: Data)])?
    var logTrace: ((String) -> Void)?
    var onDecodedFrame: ((CVPixelBuffer) -> Void)?
    var onDeviceConnected: (() -> Void)?

    private final class ClientSession: @unchecked Sendable {
        let id = UUID()
        let conn: NWConnection
        var rxBuffer = Data()
        var rxReadOffset = 0
        var deviceId: String?
        var displayName = "Android"
        var derivedKey: SymmetricKey?
        var lastRxSeq: UInt64 = 0
        var txSeq: UInt64 = 0
        var udpMaxSeq: UInt64 = 0
        var udpSeenMask: UInt64 = 0

        init(conn: NWConnection) {
            self.conn = conn
        }
    }

    private struct UdpFrameAssembly {
        let totalFrags: Int
        let isKey: Bool
        let ptsUs: Int64
        var chunks: [Int: Data] = [:]
    }

    private let netQueue = DispatchQueue(label: "com.instanthotspot.mac.mirror", qos: .userInteractive)
    private let audioPlayer = ScreenMirrorAudioPlayer()
    private var listener: NWListener?
    private var udpListener: NWListener?
    private var netService: NetService?
    nonisolated(unsafe) private var activeSession: ClientSession?
    nonisolated(unsafe) private var cachedDeviceKeys: [(id: String, key: Data)] = []
    nonisolated(unsafe) private var udpAssemblies: [UInt32: UdpFrameAssembly] = [:]
    nonisolated(unsafe) private var lastCompletedFrameId: UInt32 = 0
    nonisolated(unsafe) private var lastKeyframeReqTime: CFAbsoluteTime = 0
    nonisolated(unsafe) private var waitingForKeyframe = true
    nonisolated(unsafe) private var udpGapCount = 0
    nonisolated(unsafe) private var udpReplayDrops = 0
    nonisolated(unsafe) private var udpDecryptFails = 0
    nonisolated(unsafe) private var udpAudioRxCount = 0
    nonisolated(unsafe) private var lastAudioStatLog: CFAbsoluteTime = 0

    nonisolated(unsafe) private var isHevcStream = false
    nonisolated(unsafe) private var vpsData: Data?
    nonisolated(unsafe) private var spsData: Data?
    nonisolated(unsafe) private var ppsData: Data?
    nonisolated(unsafe) private var formatDesc: CMVideoFormatDescription?
    nonisolated(unsafe) private var decompressionSession: VTDecompressionSession?
    private var decodedCount = 0
    private var fpsWindowStart = CFAbsoluteTimeGetCurrent()
    private var fpsLogWindowStart = CFAbsoluteTimeGetCurrent()
    private var fpsLogCount = 0

    init() {
        let saved = UserDefaults.standard.bool(forKey: Self.enabledKey)
        let savedDelay = UserDefaults.standard.object(forKey: Self.barRevealDelayKey) as? Double
        self.barRevealDelay = savedDelay ?? 0.25
        self.preferPhoneScreenOff = UserDefaults.standard.bool(forKey: Self.autoScreenOffKey)
        self.isEnabled = saved
        self.audioPlayer.logTrace = { [weak self] msg in
            Task { @MainActor in
                self?.logTrace?(msg)
            }
        }
        if saved {
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isEnabled else { return }
                self.start()
            }
        }
    }

    /// Sets up `adb reverse tcp:49560 tcp:49560` so optional USB-C wired mirroring works
    /// with zero Wi-Fi jitter (keeps Wi-Fi as default unless the user opts in).
    func enableUsbTunnel() {
        let candidates = [
            "/opt/homebrew/bin/adb",
            "/usr/local/bin/adb",
            NSString(string: "~/Library/Android/sdk/platform-tools/adb").expandingTildeInPath,
        ]
        guard let adbPath = candidates.first(where: { FileManager.default.isExecutableFile(atPath: $0) }) else {
            statusText = "USB‑C: adb not found"
            logTrace?("MIRROR USB adb not found")
            return
        }
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: adbPath)
            proc.arguments = ["reverse", "tcp:\(Self.tcpPort)", "tcp:\(Self.tcpPort)"]
            let errPipe = Pipe()
            proc.standardError = errPipe
            proc.standardOutput = Pipe()
            do {
                try proc.run()
                proc.waitUntilExit()
                let ok = (proc.terminationStatus == 0)
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    if ok {
                        self.statusText = "USB‑C ready (127.0.0.1:\(Self.tcpPort))"
                        self.logTrace?("MIRROR USB adb reverse ok")
                    } else {
                        self.statusText = "USB‑C: plug in & allow debugging"
                        self.logTrace?("MIRROR USB adb reverse rc=\(proc.terminationStatus)")
                    }
                }
            } catch {
                Task { @MainActor [weak self] in
                    self?.statusText = "USB‑C failed"
                }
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
            let tcpOpts = params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options
            tcpOpts?.noDelay = true
            let l = try NWListener(using: params, on: port)
            l.stateUpdateHandler = { [weak self] state in
                Task { @MainActor in
                    guard let self else { return }
                    switch state {
                    case .ready:
                        self.startBonjour()
                        let ipHint = RemoteInputServer.localIPv4Addresses().first.map { "\($0):\(Self.tcpPort)" } ?? "port \(Self.tcpPort)"
                        self.statusText = "Waiting on \(ipHint)"
                        self.logTrace?("MIRROR listener ready on \(ipHint)")
                    case .failed(let err):
                        self.statusText = "Error: \(err.localizedDescription)"
                        self.logTrace?("MIRROR listener failed: \(err.localizedDescription)")
                    default:
                        break
                    }
                }
            }
            l.newConnectionHandler = { [weak self] conn in
                self?.acceptIncoming(conn)
            }
            listener = l
            l.start(queue: netQueue)
            startUdpVideoListener()
        } catch {
            statusText = "Start failed"
            logTrace?("MIRROR start threw: \(error.localizedDescription)")
        }
    }

    func stop() {
        stopBonjour()
        audioPlayer.stop()
        listener?.cancel()
        listener = nil
        udpListener?.cancel()
        udpListener = nil
        netQueue.async { [weak self] in
            guard let self else { return }
            self.activeSession?.conn.cancel()
            self.activeSession = nil
            self.udpAssemblies.removeAll()
            self.lastCompletedFrameId = 0
            self.waitingForKeyframe = true
            self.udpGapCount = 0
            self.teardownDecoder()
        }
        connectedDeviceName = nil
        videoSizeText = "—"
        fpsText = "—"
        phoneScreenOff = false
        if !isEnabled {
            statusText = "Off"
        }
    }

    /// Stops only the currently mirroring device while keeping TCP/UDP listeners ready for the next session.
    /// Returns the stopped session's paired device ID, if one was active.
    @discardableResult
    func disconnectActiveSession() -> String? {
        let stoppedId = activeSession?.deviceId
        audioPlayer.stop()
        netQueue.async { [weak self] in
            guard let self else { return }
            self.activeSession?.conn.cancel()
            self.activeSession = nil
            self.udpAssemblies.removeAll()
            self.lastCompletedFrameId = 0
            self.waitingForKeyframe = true
            self.udpGapCount = 0
            self.teardownDecoder()
        }
        connectedDeviceName = nil
        videoSizeText = "—"
        fpsText = "—"
        phoneScreenOff = false
        if isEnabled {
            let ipHint = RemoteInputServer.localIPv4Addresses().first.map { "\($0):\(Self.tcpPort)" } ?? "port \(Self.tcpPort)"
            statusText = "Waiting on \(ipHint)"
        }
        return stoppedId
    }

    private func startUdpVideoListener() {
        guard let uPort = NWEndpoint.Port(rawValue: Self.udpVideoPort) else { return }
        do {
            let params = NWParameters.udp
            params.allowLocalEndpointReuse = true
            let ul = try NWListener(using: params, on: uPort)
            ul.stateUpdateHandler = { [weak self] state in
                if case .ready = state {
                    Task { @MainActor in
                        self?.logTrace?("MIRROR UDP video listener ready on port \(Self.udpVideoPort)")
                    }
                }
            }
            ul.newConnectionHandler = { [weak self] conn in
                conn.start(queue: self?.netQueue ?? .global())
                self?.receiveNextUdp(on: conn)
            }
            udpListener = ul
            ul.start(queue: netQueue)
        } catch {
            logTrace?("MIRROR UDP start failed: \(error.localizedDescription)")
        }
    }

    nonisolated private func receiveNextUdp(on conn: NWConnection) {
        conn.receiveMessage { [weak self] content, _, _, error in
            guard let self else { return }
            if let data = content, !data.isEmpty {
                self.handleUdpVideoPacket(data)
            }
            if error == nil {
                self.receiveNextUdp(on: conn)
            }
        }
    }

    nonisolated private func handleUdpVideoPacket(_ packet: Data) {
        guard let session = activeSession, let key = session.derivedKey else { return }
        let headerLen = 1 + 8 + Self.gcmNonceLen
        guard packet.count >= headerLen + Self.gcmTagLen + 18 else { return }
        let version = packet[packet.startIndex]
        guard version == Self.packetVersion else { return }

        let seqStart = packet.startIndex + 1
        let seqBe = packet.subdata(in: seqStart..<(seqStart + 8))
        let seq = seqBe.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        guard seq > 0 else { return }

        // 64-packet sliding anti-replay window for UDP datagrams.
        if seq <= session.udpMaxSeq {
            let delta = session.udpMaxSeq - seq
            if delta >= 64 || ((session.udpSeenMask >> delta) & 1) != 0 {
                udpReplayDrops += 1
                return
            }
        }

        let nonceStart = seqStart + 8
        let nonce = packet.subdata(in: nonceStart..<(nonceStart + Self.gcmNonceLen))
        let ctAndTag = packet.subdata(in: (nonceStart + Self.gcmNonceLen)..<packet.endIndex)
        let splitIdx = ctAndTag.endIndex - Self.gcmTagLen
        guard splitIdx >= ctAndTag.startIndex,
              let gcmNonce = try? AES.GCM.Nonce(data: nonce),
              let sealed = try? AES.GCM.SealedBox(
                  nonce: gcmNonce,
                  ciphertext: ctAndTag[ctAndTag.startIndex..<splitIdx],
                  tag: ctAndTag[splitIdx..<ctAndTag.endIndex]
              )
        else { return }

        var aad = Data("IH-MIRROR-U1".utf8)
        aad.append(version)
        aad.append(seqBe)
        guard let pt = try? AES.GCM.open(sealed, using: key, authenticating: aad),
              !pt.isEmpty else {
            udpDecryptFails += 1
            return
        }

        // Handle encrypted audio packets (48 kHz stereo 16-bit PCM -> Mac default output device).
        if pt[pt.startIndex] == Self.opAudio {
            guard pt.count > 6 else { return }
            let sr = Double(Self.readUInt32Le(pt, offset: 1))
            let ch = Int(pt[pt.startIndex + 5])
            if seq > session.udpMaxSeq {
                let shift = seq - session.udpMaxSeq
                session.udpSeenMask = shift >= 64 ? 1 : ((session.udpSeenMask << shift) | 1)
                session.udpMaxSeq = seq
            } else {
                let delta = session.udpMaxSeq - seq
                session.udpSeenMask |= (UInt64(1) << delta)
            }
            let pcm = pt.subdata(in: (pt.startIndex + 6)..<pt.endIndex)
            udpAudioRxCount += 1
            let now = CFAbsoluteTimeGetCurrent()
            if now - lastAudioStatLog >= 3.0 {
                let rx = udpAudioRxCount
                let rd = udpReplayDrops
                let df = udpDecryptFails
                udpAudioRxCount = 0
                udpReplayDrops = 0
                udpDecryptFails = 0
                lastAudioStatLog = now
                Task { @MainActor [weak self] in
                    self?.logTrace?("MIRROR audio udpRx=\(rx) replayDrop=\(rd) decryptFail=\(df)")
                }
            }
            audioPlayer.enqueuePcm16(data: pcm, sampleRate: sr, channels: ch)
            return
        }

        guard pt.count > 18,
              pt[pt.startIndex] == Self.opH264 else { return }

        // Commit anti-replay sequence.
        if seq > session.udpMaxSeq {
            let shift = seq - session.udpMaxSeq
            session.udpSeenMask = shift >= 64 ? 1 : ((session.udpSeenMask << shift) | 1)
            session.udpMaxSeq = seq
        } else {
            let delta = session.udpMaxSeq - seq
            session.udpSeenMask |= (UInt64(1) << delta)
        }

        let fid = Self.readUInt32Le(pt, offset: 1)
        let fragIdx = Int(Self.readUInt16Le(pt, offset: 5))
        let fragCount = Int(Self.readUInt16Le(pt, offset: 7))
        let isKey = pt[pt.startIndex + 9] != 0
        let ptsUs = Self.readInt64Le(pt, offset: 10)
        let chunk = pt.subdata(in: (pt.startIndex + 18)..<pt.endIndex)

        guard fragCount > 0, fragIdx >= 0, fragIdx < fragCount else { return }
        if lastCompletedFrameId > 0 && fid <= lastCompletedFrameId { return }

        var asm = udpAssemblies[fid] ?? UdpFrameAssembly(totalFrags: fragCount, isKey: isKey, ptsUs: ptsUs)
        asm.chunks[fragIdx] = chunk
        if asm.chunks.count == asm.totalFrags {
            var full = Data()
            for i in 0..<asm.totalFrags {
                if let c = asm.chunks[i] { full.append(c) }
            }
            udpAssemblies.removeValue(forKey: fid)

            // Evict any older incomplete frames; if we skipped a frame, ask for a fast IDR sync frame.
            let staleIds = udpAssemblies.keys.filter { $0 < fid }
            for sid in staleIds { udpAssemblies.removeValue(forKey: sid) }
            let hadGap = (lastCompletedFrameId > 0 && fid > lastCompletedFrameId + 1 && !asm.isKey)
            lastCompletedFrameId = fid

            if hadGap {
                udpGapCount += 1
                // Never decode broken P-frames after a missing frame: freeze last clean frame
                // briefly and wait for a complete IDR keyframe so zero distortion/smear appears.
                waitingForKeyframe = true
                let now = CFAbsoluteTimeGetCurrent()
                if now - lastKeyframeReqTime >= 0.25 {
                    lastKeyframeReqTime = now
                    sendControl(Data([Self.opReqKeyframe]))
                }
                return
            }

            if waitingForKeyframe {
                if asm.isKey {
                    waitingForKeyframe = false
                } else {
                    let now = CFAbsoluteTimeGetCurrent()
                    if now - lastKeyframeReqTime >= 0.25 {
                        lastKeyframeReqTime = now
                        sendControl(Data([Self.opReqKeyframe]))
                    }
                    return
                }
            }
            processAnnexBFrame(full, isKeyframe: asm.isKey, ptsUs: asm.ptsUs)
        } else {
            udpAssemblies[fid] = asm
            // Bound partial assembly map to prevent buildup.
            if udpAssemblies.count > 8, let minKey = udpAssemblies.keys.min() {
                udpAssemblies.removeValue(forKey: minKey)
            }
        }
    }

    private func startBonjour() {
        stopBonjour()
        let service = NetService(
            domain: "local.",
            type: Self.bonjourType,
            name: Host.current().localizedName ?? "Mac",
            port: Int32(Self.tcpPort)
        )
        service.publish()
        self.netService = service
    }

    private func stopBonjour() {
        netService?.stop()
        netService = nil
    }

    // MARK: - Control senders (Mac -> Android)

    /// action: 0 = DOWN, 1 = MOVE, 2 = UP. Coordinates normalized in 0.0...1.0.
    func sendTouch(action: UInt8, nx: Float, ny: Float) {
        var payload = Data([Self.opTouch, action])
        Self.appendFloat32Le(max(0, min(1, nx)), to: &payload)
        Self.appendFloat32Le(max(0, min(1, ny)), to: &payload)
        sendControl(payload)
    }

    func sendScroll(nx: Float, ny: Float, hScroll: Float, vScroll: Float) {
        var payload = Data([Self.opScroll])
        Self.appendFloat32Le(max(0, min(1, nx)), to: &payload)
        Self.appendFloat32Le(max(0, min(1, ny)), to: &payload)
        Self.appendFloat32Le(hScroll, to: &payload)
        Self.appendFloat32Le(vScroll, to: &payload)
        sendControl(payload)
    }

    func sendAndroidKey(keyCode: Int32, metaState: Int32 = 0) {
        var payload = Data([Self.opKey])
        Self.appendInt32Le(keyCode, to: &payload)
        Self.appendInt32Le(metaState, to: &payload)
        sendControl(payload)
    }

    /// Sends printable text (never logged!).
    func sendText(_ text: String) {
        let utf8 = Data(text.utf8)
        guard !utf8.isEmpty, utf8.count <= 256 else { return }
        var payload = Data([Self.opText])
        var lenLe = UInt16(utf8.count).littleEndian
        withUnsafeBytes(of: &lenLe) { payload.append(contentsOf: $0) }
        payload.append(utf8)
        sendControl(payload)
    }

    /// nav: 1=BACK, 2=HOME, 3=RECENTS, 4=WAKE
    func sendNav(_ nav: UInt8) {
        sendControl(Data([Self.opNav, nav]))
    }

    /// Turns the phone/tablet's physical display panel off or back on while mirroring,
    /// and remembers the preference so future mirroring sessions auto-apply it.
    func setScreenOffPreference(_ turnOff: Bool) {
        preferPhoneScreenOff = turnOff
        phoneScreenOff = turnOff
        sendControl(Data([Self.opScreenPower, turnOff ? 0 : 1]))
    }

    /// action: 0 = BEGIN, 1 = UPDATE, 2 = END. scale starts at 1.0 (>1 zooms in, <1 zooms out).
    func sendPinch(action: UInt8, nx: Float, ny: Float, scale: Float) {
        var payload = Data([Self.opPinch, action])
        Self.appendFloat32Le(max(0, min(1, nx)), to: &payload)
        Self.appendFloat32Le(max(0, min(1, ny)), to: &payload)
        Self.appendFloat32Le(max(0.15, min(4.0, scale)), to: &payload)
        sendControl(payload)
    }

    nonisolated private func sendControl(_ plaintext: Data) {
        netQueue.async { [weak self] in
            guard let self, let session = self.activeSession, let key = session.derivedKey else { return }
            session.txSeq &+= 1
            var seqBe = Data(count: 8)
            for i in 0..<8 {
                seqBe[i] = UInt8((session.txSeq >> ((7 - i) * 8)) & 0xFF)
            }
            var aad = Data("IH-MIRROR-V1".utf8)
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
                // Best-effort control frame.
            }
        }
    }

    // MARK: - Networking (strict FIFO on netQueue)

    nonisolated private func acceptIncoming(_ conn: NWConnection) {
        netQueue.async { [weak self] in
            guard let self else { return }
            let session = ClientSession(conn: conn)
            conn.stateUpdateHandler = { [weak self] state in
                switch state {
                case .failed, .cancelled:
                    self?.netQueue.async {
                        guard let self else { return }
                        if self.activeSession?.id == session.id {
                            self.activeSession = nil
                            self.audioPlayer.stop()
                            self.teardownDecoder()
                            Task { @MainActor in
                                self.connectedDeviceName = nil
                                self.fpsText = "—"
                                self.videoSizeText = "—"
                                self.phoneScreenOff = false
                                if self.isEnabled {
                                    let ipHint = RemoteInputServer.localIPv4Addresses().first.map { "\($0):\(Self.tcpPort)" } ?? "port \(Self.tcpPort)"
                                    self.statusText = "Waiting on \(ipHint)"
                                }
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
        session.conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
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
        let base = session.rxBuffer.startIndex
        while (session.rxBuffer.count - session.rxReadOffset) >= 4 {
            let s = base + session.rxReadOffset
            let frameLen = (Int(session.rxBuffer[s]) << 24)
                | (Int(session.rxBuffer[s + 1]) << 16)
                | (Int(session.rxBuffer[s + 2]) << 8)
                | Int(session.rxBuffer[s + 3])
            guard frameLen >= 1 + 8 + Self.gcmNonceLen + Self.gcmTagLen + 1,
                  frameLen <= Self.maxFrameBytes else {
                session.conn.cancel()
                return
            }
            guard (session.rxBuffer.count - session.rxReadOffset) >= 4 + frameLen else { break }
            let frame = session.rxBuffer.subdata(in: (s + 4)..<(s + 4 + frameLen))
            session.rxReadOffset += 4 + frameLen
            handleEncryptedFrame(frame, session: session)
        }
        // Compact once buffer is fully drained or >128 KB consumed (avoids O(N) shift per frame).
        if session.rxReadOffset == session.rxBuffer.count {
            session.rxBuffer.removeAll(keepingCapacity: true)
            session.rxReadOffset = 0
        } else if session.rxReadOffset >= 131_072 {
            session.rxBuffer.removeFirst(session.rxReadOffset)
            session.rxReadOffset = 0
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

        var aad = Data("IH-MIRROR-V1".utf8)
        aad.append(version)
        aad.append(seqBe)

        if let key = session.derivedKey {
            guard let pt = try? AES.GCM.open(sealed, using: key, authenticating: aad) else {
                session.conn.cancel()
                return
            }
            session.lastRxSeq = seq
            handlePlaintext(pt, session: session)
            return
        }

        for entry in cachedDeviceKeys {
            let candidate = HKDF<SHA256>.deriveKey(
                inputKeyMaterial: SymmetricKey(data: entry.key),
                salt: Data("IH-MIRROR-SALT-V1".utf8),
                info: Data("IH-MIRROR-KEY-V1".utf8),
                outputByteCount: 32
            )
            if let pt = try? AES.GCM.open(sealed, using: candidate, authenticating: aad) {
                session.deviceId = entry.id
                session.derivedKey = candidate
                session.lastRxSeq = seq
                if let old = activeSession, old.id != session.id {
                    old.conn.cancel()
                }
                activeSession = session
                udpAssemblies.removeAll()
                lastCompletedFrameId = 0
                waitingForKeyframe = true
                udpGapCount = 0
                teardownDecoder()
                handlePlaintext(pt, session: session)
                return
            }
        }
        session.conn.cancel()
    }

    nonisolated private func handlePlaintext(_ data: Data, session: ClientSession) {
        guard !data.isEmpty else { return }
        switch data[data.startIndex] {
        case Self.opHello:
            guard data.count >= 2 else { return }
            let nLen = Int(data[data.startIndex + 1])
            guard data.count >= 2 + nLen else { return }
            let nameData = data.subdata(in: (data.startIndex + 2)..<(data.startIndex + 2 + nLen))
            let name = String(data: nameData, encoding: .utf8) ?? "Android"
            session.displayName = name
            Task { @MainActor in
                self.connectedDeviceName = name
                self.statusText = "Connected: \(name)"
                self.logTrace?("MIRROR authenticated device=\(name)")
                self.onDeviceConnected?()
                if self.preferPhoneScreenOff {
                    self.phoneScreenOff = true
                    self.sendControl(Data([Self.opScreenPower, 0]))
                    self.logTrace?("MIRROR auto screen-off applied")
                }
            }

        case Self.opConfig:
            guard data.count >= 11 else { return }
            let lw = Int(Self.readUInt16Le(data, offset: 1))
            let lh = Int(Self.readUInt16Le(data, offset: 3))
            let ew = Int(Self.readUInt16Le(data, offset: 5))
            let eh = Int(Self.readUInt16Le(data, offset: 7))
            let fps = Int(data[data.startIndex + 10])
            let useHevc = (data.count >= 12) ? (data[data.startIndex + 11] == 1) : false
            isHevcStream = useHevc
            teardownDecoder()
            Task { @MainActor in
                self.logicalWidth = max(1, lw)
                self.logicalHeight = max(1, lh)
                self.videoSizeText = "\(ew)×\(eh) @ \(fps)"
                self.logTrace?("MIRROR config codec=\(useHevc ? "HEVC" : "H264") disp=\(lw)x\(lh) enc=\(ew)x\(eh)@\(fps)")
            }

        case Self.opH264:
            guard data.count > 10 else { return }
            let isKey = data[data.startIndex + 1] != 0
            let ptsUs = Self.readInt64Le(data, offset: 2)
            let annexB = data.subdata(in: (data.startIndex + 10)..<data.endIndex)
            processAnnexBFrame(annexB, isKeyframe: isKey, ptsUs: ptsUs)

        case Self.opAudio:
            guard data.count > 6 else { return }
            let sr = Double(Self.readUInt32Le(data, offset: 1))
            let ch = Int(data[data.startIndex + 5])
            let pcm = data.subdata(in: (data.startIndex + 6)..<data.endIndex)
            audioPlayer.enqueuePcm16(data: pcm, sampleRate: sr, channels: ch)

        case Self.opStop:
            session.conn.cancel()

        case Self.opPing:
            break

        default:
            break
        }
    }

    // MARK: - Hardware VideoToolbox decoding

    nonisolated private func processAnnexBFrame(_ annexB: Data, isKeyframe: Bool, ptsUs: Int64) {
        let nalus = Self.splitAnnexBNALUs(annexB)
        guard !nalus.isEmpty else { return }

        var cfgChanged = false
        var sliceNalus: [Data] = []
        if isHevcStream {
            for nalu in nalus {
                guard nalu.count >= 2 else { continue }
                let nalType = (nalu[nalu.startIndex] >> 1) & 0x3F
                switch nalType {
                case 32: // VPS
                    if vpsData != nalu { vpsData = nalu; cfgChanged = true }
                case 33: // SPS
                    if spsData != nalu { spsData = nalu; cfgChanged = true }
                case 34: // PPS
                    if ppsData != nalu { ppsData = nalu; cfgChanged = true }
                case 0...21: // VCL slice NALUs (non-IDR & IDR/CRA/BLA)
                    sliceNalus.append(nalu)
                default:
                    break
                }
            }
            if cfgChanged, let vps = vpsData, let sps = spsData, let pps = ppsData {
                rebuildHevcDecoder(vps: vps, sps: sps, pps: pps)
            }
        } else {
            for nalu in nalus {
                guard !nalu.isEmpty else { continue }
                switch nalu[nalu.startIndex] & 0x1F {
                case 7:
                    if spsData != nalu { spsData = nalu; cfgChanged = true }
                case 8:
                    if ppsData != nalu { ppsData = nalu; cfgChanged = true }
                case 1, 5:
                    sliceNalus.append(nalu)
                default:
                    break
                }
            }
            if cfgChanged, let sps = spsData, let pps = ppsData {
                rebuildDecoder(sps: sps, pps: pps)
            }
        }
        guard let session = decompressionSession, let fmt = formatDesc, !sliceNalus.isEmpty else { return }

        var avcc = Data()
        for nalu in sliceNalus {
            var len = UInt32(nalu.count).bigEndian
            withUnsafeBytes(of: &len) { avcc.append(contentsOf: $0) }
            avcc.append(nalu)
        }

        var blockBuffer: CMBlockBuffer?
        let avccLen = avcc.count
        let status = avcc.withUnsafeBytes { raw -> OSStatus in
            guard let base = raw.baseAddress else { return -1 }
            var bb: CMBlockBuffer?
            var st = CMBlockBufferCreateWithMemoryBlock(
                allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: avccLen,
                blockAllocator: kCFAllocatorDefault, customBlockSource: nil,
                offsetToData: 0, dataLength: avccLen, flags: 0, blockBufferOut: &bb
            )
            if st == kCMBlockBufferNoErr, let bb {
                st = CMBlockBufferReplaceDataBytes(with: base, blockBuffer: bb, offsetIntoDestination: 0, dataLength: avccLen)
                blockBuffer = bb
            }
            return st
        }
        guard status == kCMBlockBufferNoErr, let bb = blockBuffer else { return }

        var timing = CMSampleTimingInfo(
            duration: CMTime(value: 1, timescale: 60),
            presentationTimeStamp: CMTime(value: ptsUs, timescale: 1_000_000),
            decodeTimeStamp: .invalid
        )
        var sampleSize = avccLen
        var sb: CMSampleBuffer?
        guard CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault, dataBuffer: bb, formatDescription: fmt,
            sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing,
            sampleSizeEntryCount: 1, sampleSizeArray: &sampleSize, sampleBufferOut: &sb
        ) == noErr, let sampleBuffer = sb else { return }

        if isKeyframe, let arr = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: true) {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(arr, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanFalse).toOpaque()
            )
        }
        var flagsOut: VTDecodeInfoFlags = []
        VTDecompressionSessionDecodeFrame(
            session, sampleBuffer: sampleBuffer,
            flags: [._EnableAsynchronousDecompression], frameRefcon: nil, infoFlagsOut: &flagsOut
        )
    }

    nonisolated private func rebuildHevcDecoder(vps: Data, sps: Data, pps: Data) {
        teardownDecoder(keepParamSets: true)
        var newDesc: CMVideoFormatDescription?
        let st: OSStatus = vps.withUnsafeBytes { vpsRaw in
            sps.withUnsafeBytes { spsRaw in
                pps.withUnsafeBytes { ppsRaw in
                    guard let vp = vpsRaw.bindMemory(to: UInt8.self).baseAddress,
                          let sp = spsRaw.bindMemory(to: UInt8.self).baseAddress,
                          let pp = ppsRaw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                    return CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                        allocator: kCFAllocatorDefault, parameterSetCount: 3,
                        parameterSetPointers: [vp, sp, pp], parameterSetSizes: [vps.count, sps.count, pps.count],
                        nalUnitHeaderLength: 4, extensions: nil, formatDescriptionOut: &newDesc
                    )
                }
            }
        }
        guard st == noErr, let desc = newDesc else {
            Task { @MainActor in self.logTrace?("MIRROR HEVC formatDesc failed status=\(st)") }
            return
        }
        createVideoToolboxSession(desc: desc, label: "HEVC")
    }

    nonisolated private func rebuildDecoder(sps: Data, pps: Data) {
        teardownDecoder(keepParamSets: true)
        var newDesc: CMVideoFormatDescription?
        let st: OSStatus = sps.withUnsafeBytes { spsRaw in
            pps.withUnsafeBytes { ppsRaw in
                guard let sp = spsRaw.bindMemory(to: UInt8.self).baseAddress,
                      let pp = ppsRaw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault, parameterSetCount: 2,
                    parameterSetPointers: [sp, pp], parameterSetSizes: [sps.count, pps.count],
                    nalUnitHeaderLength: 4, formatDescriptionOut: &newDesc
                )
            }
        }
        guard st == noErr, let desc = newDesc else { return }
        createVideoToolboxSession(desc: desc, label: "H264")
    }

    nonisolated private func createVideoToolboxSession(desc: CMVideoFormatDescription, label: String) {
        formatDesc = desc

        let attrs: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: Any],
            kCVPixelBufferMetalCompatibilityKey as String: true,
        ]
        let refcon = Unmanaged.passUnretained(self).toOpaque()
        var cb = VTDecompressionOutputCallbackRecord(
            decompressionOutputCallback: { refcon, _, status, _, imageBuffer, _, _ in
                guard status == noErr, let refcon, let pb = imageBuffer else { return }
                let recv = Unmanaged<ScreenMirrorReceiver>.fromOpaque(refcon).takeUnretainedValue()
                let retained = pb
                DispatchQueue.main.async { [weak recv] in
                    guard let recv else { return }
                    recv.decodedCount += 1
                    recv.fpsLogCount += 1
                    let now = CFAbsoluteTimeGetCurrent()
                    let elapsed = now - recv.fpsWindowStart
                    if elapsed >= 1.0 {
                        recv.fpsText = String(format: "%.1f fps", Double(recv.decodedCount) / elapsed)
                        recv.decodedCount = 0
                        recv.fpsWindowStart = now
                    }
                    let logElapsed = now - recv.fpsLogWindowStart
                    if logElapsed >= 3.0 {
                        let fpsVal = Double(recv.fpsLogCount) / logElapsed
                        recv.logTrace?(String(format: "MIRROR fps=%.1f", fpsVal))
                        recv.fpsLogCount = 0
                        recv.fpsLogWindowStart = now
                    }
                    recv.onDecodedFrame?(retained)
                }
            },
            decompressionOutputRefCon: refcon
        )
        let decoderSpec: [String: Any] = [
            kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder as String: true
        ]
        var session: VTDecompressionSession?
        if VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault, formatDescription: desc,
            decoderSpecification: decoderSpec as CFDictionary,
            imageBufferAttributes: attrs as CFDictionary, outputCallback: &cb, decompressionSessionOut: &session
        ) == noErr, let session {
            VTSessionSetProperty(session, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
            VTSessionSetProperty(session, key: kVTDecompressionPropertyKey_MaximizePowerEfficiency, value: kCFBooleanFalse)
            decompressionSession = session
            Task { @MainActor in self.logTrace?("MIRROR VideoToolbox \(label) HW RealTime session ready") }
        }
    }

    nonisolated private func teardownDecoder(keepParamSets: Bool = false) {
        if let s = decompressionSession {
            VTDecompressionSessionInvalidate(s)
            decompressionSession = nil
        }
        formatDesc = nil
        if !keepParamSets {
            vpsData = nil
            spsData = nil
            ppsData = nil
        }
    }

    // MARK: - Helpers

    nonisolated private static func splitAnnexBNALUs(_ data: Data) -> [Data] {
        var result: [Data] = []
        data.withUnsafeBytes { raw in
            guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            let n = raw.count
            var i = 0
            var start = -1
            while i < n {
                var sc = 0
                if ptr[i] == 0 && i + 2 < n && ptr[i + 1] == 0 {
                    if ptr[i + 2] == 1 {
                        sc = 3
                    } else if i + 3 < n && ptr[i + 2] == 0 && ptr[i + 3] == 1 {
                        sc = 4
                    }
                }
                if sc > 0 {
                    if start >= 0 && i > start {
                        result.append(Data(bytes: ptr + start, count: i - start))
                    }
                    i += sc
                    start = i
                } else {
                    i += 1
                }
            }
            if start >= 0 && start < n {
                result.append(Data(bytes: ptr + start, count: n - start))
            }
        }
        return result
    }

    nonisolated private static func readUInt32Le(_ data: Data, offset: Int) -> UInt32 {
        let s = data.startIndex + offset
        return UInt32(data[s])
            | (UInt32(data[s + 1]) << 8)
            | (UInt32(data[s + 2]) << 16)
            | (UInt32(data[s + 3]) << 24)
    }

    nonisolated private static func readUInt16Le(_ data: Data, offset: Int) -> UInt16 {
        let s = data.startIndex + offset
        return UInt16(data[s]) | (UInt16(data[s + 1]) << 8)
    }

    nonisolated private static func readInt64Le(_ data: Data, offset: Int) -> Int64 {
        let s = data.startIndex + offset
        var val: UInt64 = 0
        for i in 0..<8 { val |= UInt64(data[s + i]) << (i * 8) }
        return Int64(bitPattern: val)
    }

    private static func appendFloat32Le(_ v: Float, to data: inout Data) {
        var le = v.bitPattern.littleEndian
        withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
    }

    private static func appendInt32Le(_ v: Int32, to data: inout Data) {
        var le = v.littleEndian
        withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
    }
}
