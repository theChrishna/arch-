import AppKit
import CoreGraphics
import CoreImage
import CoreMedia
import CoreVideo
import CryptoKit
import Foundation
import Network
import VideoToolbox

/// Isolated encrypted webcam receiver (TCP 49557) with:
/// - Hardware VideoToolbox H.264 decoding for the local preview window.
/// - Localhost-only (127.0.0.1:49558) raw Annex-B H.264 relay for OBS Virtual Camera.
///
/// Security:
/// - Default OFF (explicit toggle in menu bar).
/// - Separate HKDF-SHA256 AES-256-GCM key ("IH-WEBCAM-KEY-V1") per paired device.
/// - OBS relay binds ONLY to 127.0.0.1 (never exposed to Wi-Fi/LAN).
/// - NEVER logs frame bytes, keys, or nonces.
@MainActor
final class WebcamReceiver: ObservableObject {
    static let tcpPort: UInt16 = 49557
    static let obsRelayPort: UInt16 = 49558
    static let obsStreamURL = "tcp://127.0.0.1:\(obsRelayPort)"

    private static let enabledKey = "webcam_enabled_v1"
    nonisolated private static let packetVersion: UInt8 = 0x01
    nonisolated private static let gcmNonceLen = 12
    nonisolated private static let gcmTagLen = 16
    nonisolated private static let maxFrameBytes = 3 * 1024 * 1024

    nonisolated private static let opHello: UInt8 = 0x01
    nonisolated private static let opConfig: UInt8 = 0x02
    nonisolated private static let opH264: UInt8 = 0x03
    nonisolated private static let opStop: UInt8 = 0x04
    nonisolated private static let opPing: UInt8 = 0x05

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
    @Published var statusText: String = "Off"
    @Published var connectedDeviceName: String?
    @Published var videoSizeText: String = "—"
    @Published var fpsText: String = "—"
    @Published var obsConnectedCount: Int = 0
    @Published var rotationDegrees: Int = 0
    @Published var isMirrored: Bool = false

    var allDeviceKeysProvider: (() -> [(id: String, key: Data)])?
    var logTrace: ((String) -> Void)?
    var onDecodedFrame: ((CVPixelBuffer) -> Void)?

    private final class ClientSession {
        let id = UUID()
        let conn: NWConnection
        var rxBuffer = Data()
        var deviceId: String?
        var displayName = "Android"
        var derivedKey: SymmetricKey?
        var lastRxSeq: UInt64 = 0

        init(conn: NWConnection) {
            self.conn = conn
        }
    }

    private final class ObsClient {
        let id = UUID()
        let conn: NWConnection
        var sentInitialConfig = false
        var isSending = false
        var pendingData = Data()

        init(conn: NWConnection) {
            self.conn = conn
        }
    }

    private let netQueue = DispatchQueue(label: "com.instanthotspot.mac.webcam", qos: .userInteractive)
    private let obsQueue = DispatchQueue(label: "com.instanthotspot.mac.webcam.obs", qos: .userInteractive)

    private var listener: NWListener?
    private var obsListener: NWListener?
    nonisolated(unsafe) private var activeSession: ClientSession?
    nonisolated(unsafe) private var obsClients: [UUID: ObsClient] = [:]

    // VideoToolbox decoder state (accessed exclusively on netQueue).
    nonisolated(unsafe) private var spsData: Data?
    nonisolated(unsafe) private var ppsData: Data?
    nonisolated(unsafe) private var cachedAnnexBConfig = Data()
    nonisolated(unsafe) private var formatDesc: CMVideoFormatDescription?
    nonisolated(unsafe) private var decompressionSession: VTDecompressionSession?
    private var decodedCount = 0
    private var fpsWindowStart = CFAbsoluteTimeGetCurrent()
    nonisolated(unsafe) private var cachedDeviceKeys: [(id: String, key: Data)] = []

    init() {
        let saved = UserDefaults.standard.bool(forKey: Self.enabledKey)
        self.isEnabled = saved
        if saved {
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isEnabled else { return }
                self.start()
            }
        }
    }

    func rotateClockwise() {
        rotationDegrees = (rotationDegrees + 90) % 360
    }

    func toggleMirror() {
        isMirrored.toggle()
    }

    func copyObsStreamURL() {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(Self.obsStreamURL, forType: .string)
    }

    func openOBS() {
        let url = URL(fileURLWithPath: "/Applications/OBS.app")
        if FileManager.default.fileExists(atPath: url.path) {
            NSWorkspace.shared.open(url)
        } else {
            logTrace?("WEBCAM OBS.app not found in /Applications")
        }
    }

    func start() {
        stop()
        cachedDeviceKeys = allDeviceKeysProvider?() ?? KeychainStore.allDeviceKeysWithIds()
        startObsRelay()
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
                        self.statusText = "Waiting on port \(Self.tcpPort)"
                        self.logTrace?("WEBCAM listener ready on TCP \(Self.tcpPort)")
                    case .failed(let err):
                        self.statusText = "Error: \(err.localizedDescription)"
                        self.logTrace?("WEBCAM listener failed: \(err.localizedDescription)")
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
            logTrace?("WEBCAM start threw: \(error.localizedDescription)")
        }
    }

    func stop() {
        listener?.cancel()
        listener = nil
        obsListener?.cancel()
        obsListener = nil
        netQueue.async { [weak self] in
            guard let self else { return }
            self.activeSession?.conn.cancel()
            self.activeSession = nil
            self.teardownDecoderOnNetQueue()
        }
        obsQueue.async { [weak self] in
            guard let self else { return }
            for client in self.obsClients.values {
                client.conn.cancel()
            }
            self.obsClients.removeAll()
            self.cachedAnnexBConfig = Data()
            Task { @MainActor in self.obsConnectedCount = 0 }
        }
        connectedDeviceName = nil
        videoSizeText = "—"
        fpsText = "—"
        if !isEnabled {
            statusText = "Off"
        }
    }

    func disconnectActiveSession() {
        netQueue.async { [weak self] in
            guard let self else { return }
            self.activeSession?.conn.cancel()
            self.activeSession = nil
            self.teardownDecoderOnNetQueue()
        }
        connectedDeviceName = nil
        videoSizeText = "—"
        fpsText = "—"
        if isEnabled {
            statusText = "Waiting on TCP \(Self.tcpPort)"
        }
    }

    private func startObsRelay() {
        guard let port = NWEndpoint.Port(rawValue: Self.obsRelayPort) else { return }
        do {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            params.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: port)
            let tcpOptions = params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options
            tcpOptions?.noDelay = true
            let relay = try NWListener(using: params)
            relay.stateUpdateHandler = { [weak self] state in
                if case .ready = state {
                    Task { @MainActor in
                        self?.logTrace?("WEBCAM OBS loopback relay ready on 127.0.0.1:\(Self.obsRelayPort)")
                    }
                }
            }
            relay.newConnectionHandler = { [weak self] conn in
                self?.acceptObsClient(conn)
            }
            obsListener = relay
            relay.start(queue: obsQueue)
        } catch {
            logTrace?("WEBCAM OBS relay failed: \(error.localizedDescription)")
        }
    }

    nonisolated private func acceptObsClient(_ conn: NWConnection) {
        obsQueue.async { [weak self] in
            guard let self else { return }
            let client = ObsClient(conn: conn)
            conn.stateUpdateHandler = { [weak self] state in
                switch state {
                case .ready:
                    Task { @MainActor in
                        self?.obsConnectedCount = self?.obsClients.count ?? 0
                        self?.logTrace?("WEBCAM OBS client connected")
                    }
                case .failed, .cancelled:
                    self?.obsQueue.async {
                        self?.obsClients.removeValue(forKey: client.id)
                        let count = self?.obsClients.count ?? 0
                        Task { @MainActor in self?.obsConnectedCount = count }
                    }
                default:
                    break
                }
            }
            self.obsClients[client.id] = client
            if !self.cachedAnnexBConfig.isEmpty {
                self.enqueueObsData(self.cachedAnnexBConfig, to: client)
                client.sentInitialConfig = true
            }
            conn.start(queue: self.obsQueue)
        }
    }

    nonisolated private func broadcastToObs(_ annexB: Data, config: Data?) {
        obsQueue.async { [weak self] in
            guard let self else { return }
            if let cfg = config, !cfg.isEmpty {
                self.cachedAnnexBConfig = cfg
            }
            for client in self.obsClients.values {
                if !client.sentInitialConfig && !self.cachedAnnexBConfig.isEmpty {
                    self.enqueueObsData(self.cachedAnnexBConfig, to: client)
                    client.sentInitialConfig = true
                }
                self.enqueueObsData(annexB, to: client)
            }
        }
    }

    nonisolated private func enqueueObsData(_ data: Data, to client: ObsClient) {
        // Keep OBS buffer bounded (max ~2 MB) so slow readers drop instead of growing RAM.
        if client.pendingData.count > 2 * 1024 * 1024 {
            client.pendingData.removeAll(keepingCapacity: true)
        }
        client.pendingData.append(data)
        pumpObsClient(client)
    }

    nonisolated private func pumpObsClient(_ client: ObsClient) {
        guard !client.isSending, !client.pendingData.isEmpty else { return }
        let chunk = client.pendingData
        client.pendingData.removeAll(keepingCapacity: true)
        client.isSending = true
        client.conn.send(content: chunk, completion: .contentProcessed { [weak self] error in
            guard let self else { return }
            self.obsQueue.async {
                client.isSending = false
                if let error {
                    client.conn.cancel()
                    self.obsClients.removeValue(forKey: client.id)
                    let count = self.obsClients.count
                    Task { @MainActor in
                        self.obsConnectedCount = count
                        self.logTrace?("WEBCAM OBS client closed: \(error.localizedDescription)")
                    }
                    return
                }
                self.pumpObsClient(client)
            }
        })
    }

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
                            self.teardownDecoderOnNetQueue()
                            Task { @MainActor in
                                self.connectedDeviceName = nil
                                self.fpsText = "—"
                                self.videoSizeText = "—"
                                if self.isEnabled {
                                    self.statusText = "Waiting on port \(Self.tcpPort)"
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

        var aad = Data("IH-WEBCAM-V1".utf8)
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

        // First frame must authenticate against a paired device key from Keychain.
        let keys = self.cachedDeviceKeys
        for entry in keys {
            let candidate = HKDF<SHA256>.deriveKey(
                inputKeyMaterial: SymmetricKey(data: entry.key),
                salt: Data("IH-WEBCAM-SALT-V1".utf8),
                info: Data("IH-WEBCAM-KEY-V1".utf8),
                outputByteCount: 32
            )
            if let plaintext = try? AES.GCM.open(sealed, using: candidate, authenticating: aad) {
                session.deviceId = entry.id
                session.derivedKey = candidate
                session.lastRxSeq = seq
                if let old = self.activeSession, old.id != session.id {
                    old.conn.cancel()
                }
                self.activeSession = session
                self.teardownDecoderOnNetQueue()
                handlePlaintext(plaintext, session: session)
                return
            }
        }
        session.conn.cancel()
    }

    nonisolated private func handlePlaintext(_ data: Data, session: ClientSession) {
        guard !data.isEmpty else { return }
        let op = data[data.startIndex]
        switch op {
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
                self.logTrace?("WEBCAM authenticated device=\(name)")
            }

        case Self.opConfig:
            guard data.count >= 8 else { return }
            let w = Int(Self.readUInt16Le(data, offset: 1))
            let h = Int(Self.readUInt16Le(data, offset: 3))
            let fps = Int(data[data.startIndex + 5])
            let rot = Int(Self.readUInt16Le(data, offset: 6))
            Task { @MainActor in
                self.videoSizeText = "\(w)×\(h) @ \(fps)"
                self.rotationDegrees = rot
                self.logTrace?("WEBCAM config \(w)x\(h)@\(fps) rot=\(rot)")
            }

        case Self.opH264:
            guard data.count > 10 else { return }
            let isKey = data[data.startIndex + 1] != 0
            let ptsUs = Self.readInt64Le(data, offset: 2)
            let annexB = data.subdata(in: (data.startIndex + 10)..<data.endIndex)
            processAnnexBFrame(annexB, isKeyframe: isKey, ptsUs: ptsUs)

        case Self.opStop:
            session.conn.cancel()

        case Self.opPing:
            break

        default:
            break
        }
    }

    nonisolated private func processAnnexBFrame(_ annexB: Data, isKeyframe: Bool, ptsUs: Int64) {
        let nalus = Self.splitAnnexBNALUs(annexB)
        guard !nalus.isEmpty else { return }

        var cfgChanged = false
        var sliceNalus: [Data] = []
        for nalu in nalus {
            guard !nalu.isEmpty else { continue }
            let nalType = nalu[nalu.startIndex] & 0x1F
            switch nalType {
            case 7: // SPS
                if spsData != nalu {
                    spsData = nalu
                    cfgChanged = true
                }
            case 8: // PPS
                if ppsData != nalu {
                    ppsData = nalu
                    cfgChanged = true
                }
            case 1, 5: // Non-IDR or IDR video slice
                sliceNalus.append(nalu)
            default:
                break
            }
        }

        // Build cached Annex-B SPS+PPS config for newly connecting OBS clients.
        var configAnnexB: Data?
        if cfgChanged, let sps = spsData, let pps = ppsData {
            var buf = Data([0, 0, 0, 1])
            buf.append(sps)
            buf.append(contentsOf: [0, 0, 0, 1])
            buf.append(pps)
            configAnnexB = buf
            rebuildDecoder(sps: sps, pps: pps)
        }

        // Forward raw Annex-B directly to localhost OBS loopback (zero re-encoding!).
        broadcastToObs(annexB, config: configAnnexB)

        guard let session = decompressionSession, let fmt = formatDesc, !sliceNalus.isEmpty else {
            return
        }

        // Convert Annex-B slices -> 4-byte BE AVCC length-prefixed buffer for VideoToolbox.
        var avcc = Data()
        for nalu in sliceNalus {
            var len = UInt32(nalu.count).bigEndian
            withUnsafeBytes(of: &len) { avcc.append(contentsOf: $0) }
            avcc.append(nalu)
        }

        var blockBuffer: CMBlockBuffer?
        let avccLen = avcc.count
        let createStatus = avcc.withUnsafeBytes { raw -> OSStatus in
            guard let base = raw.baseAddress else { return -1 }
            let memPtr = UnsafeMutableRawPointer(mutating: base)
            // Copy into an owned CMBlockBuffer so Data lifetime never matters during async decode.
            var bb: CMBlockBuffer?
            var st = CMBlockBufferCreateWithMemoryBlock(
                allocator: kCFAllocatorDefault,
                memoryBlock: nil,
                blockLength: avccLen,
                blockAllocator: kCFAllocatorDefault,
                customBlockSource: nil,
                offsetToData: 0,
                dataLength: avccLen,
                flags: 0,
                blockBufferOut: &bb
            )
            if st == kCMBlockBufferNoErr, let bb {
                st = CMBlockBufferReplaceDataBytes(with: memPtr, blockBuffer: bb, offsetIntoDestination: 0, dataLength: avccLen)
                blockBuffer = bb
            }
            return st
        }
        guard createStatus == kCMBlockBufferNoErr, let bb = blockBuffer else { return }

        var timing = CMSampleTimingInfo(
            duration: CMTime(value: 1, timescale: 30),
            presentationTimeStamp: CMTime(value: ptsUs, timescale: 1_000_000),
            decodeTimeStamp: .invalid
        )
        var sampleSize = avccLen
        var sampleBuffer: CMSampleBuffer?
        let sbStatus = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: bb,
            formatDescription: fmt,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &sampleSize,
            sampleBufferOut: &sampleBuffer
        )
        guard sbStatus == noErr, let sb = sampleBuffer else { return }

        if isKeyframe, let arr = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true) {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(arr, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanFalse).toOpaque()
            )
        }

        var flagsOut: VTDecodeInfoFlags = []
        VTDecompressionSessionDecodeFrame(
            session,
            sampleBuffer: sb,
            flags: [._EnableAsynchronousDecompression],
            frameRefcon: nil,
            infoFlagsOut: &flagsOut
        )
    }

    nonisolated private func rebuildDecoder(sps: Data, pps: Data) {
        teardownDecoderOnNetQueue(keepParamSets: true)

        var newDesc: CMVideoFormatDescription?
        let status: OSStatus = sps.withUnsafeBytes { spsRaw in
            pps.withUnsafeBytes { ppsRaw in
                guard let spsPtr = spsRaw.bindMemory(to: UInt8.self).baseAddress,
                      let ppsPtr = ppsRaw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                let pointers: [UnsafePointer<UInt8>] = [spsPtr, ppsPtr]
                let sizes: [Int] = [sps.count, pps.count]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault,
                    parameterSetCount: 2,
                    parameterSetPointers: pointers,
                    parameterSetSizes: sizes,
                    nalUnitHeaderLength: 4,
                    formatDescriptionOut: &newDesc
                )
            }
        }
        guard status == noErr, let desc = newDesc else {
            Task { @MainActor in self.logTrace?("WEBCAM formatDesc failed status=\(status)") }
            return
        }
        formatDesc = desc

        let attrs: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: Any],
        ]

        let refcon = Unmanaged.passUnretained(self).toOpaque()
        var callback = VTDecompressionOutputCallbackRecord(
            decompressionOutputCallback: { refcon, _, status, _, imageBuffer, _, _ in
                guard status == noErr, let refcon, let pixelBuffer = imageBuffer else { return }
                let receiver = Unmanaged<WebcamReceiver>.fromOpaque(refcon).takeUnretainedValue()
                receiver.handleDecodedPixelBuffer(pixelBuffer)
            },
            decompressionOutputRefCon: refcon
        )

        var session: VTDecompressionSession?
        let vtStatus = VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: desc,
            decoderSpecification: nil,
            imageBufferAttributes: attrs as CFDictionary,
            outputCallback: &callback,
            decompressionSessionOut: &session
        )
        if vtStatus == noErr, let session {
            decompressionSession = session
            Task { @MainActor in self.logTrace?("WEBCAM VideoToolbox session ready") }
        } else {
            Task { @MainActor in self.logTrace?("WEBCAM VTDecompressionSessionCreate failed status=\(vtStatus)") }
        }
    }

    nonisolated private func handleDecodedPixelBuffer(_ pixelBuffer: CVPixelBuffer) {
        let retained = pixelBuffer
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.decodedCount += 1
            let now = CFAbsoluteTimeGetCurrent()
            let elapsed = now - self.fpsWindowStart
            if elapsed >= 1.0 {
                self.fpsText = String(format: "%.1f fps", Double(self.decodedCount) / elapsed)
                self.decodedCount = 0
                self.fpsWindowStart = now
            }
            self.onDecodedFrame?(retained)
        }
    }

    nonisolated private func teardownDecoderOnNetQueue(keepParamSets: Bool = false) {
        if let session = decompressionSession {
            VTDecompressionSessionInvalidate(session)
            decompressionSession = nil
        }
        formatDesc = nil
        if !keepParamSets {
            spsData = nil
            ppsData = nil
        }
    }

    nonisolated private static func splitAnnexBNALUs(_ data: Data) -> [Data] {
        var result: [Data] = []
        let bytes = [UInt8](data)
        let n = bytes.count
        var i = 0
        var naluStart = -1

        func startCodeLen(at idx: Int) -> Int {
            if idx + 3 < n && bytes[idx] == 0 && bytes[idx + 1] == 0 && bytes[idx + 2] == 0 && bytes[idx + 3] == 1 {
                return 4
            }
            if idx + 2 < n && bytes[idx] == 0 && bytes[idx + 1] == 0 && bytes[idx + 2] == 1 {
                return 3
            }
            return 0
        }

        while i < n {
            let sc = startCodeLen(at: i)
            if sc > 0 {
                if naluStart >= 0 && i > naluStart {
                    result.append(Data(bytes[naluStart..<i]))
                }
                i += sc
                naluStart = i
            } else {
                i += 1
            }
        }
        if naluStart >= 0 && naluStart < n {
            result.append(Data(bytes[naluStart..<n]))
        }
        return result
    }

    nonisolated private static func readUInt16Le(_ data: Data, offset: Int) -> UInt16 {
        let s = data.startIndex + offset
        return UInt16(data[s]) | (UInt16(data[s + 1]) << 8)
    }

    nonisolated private static func readInt64Le(_ data: Data, offset: Int) -> Int64 {
        let s = data.startIndex + offset
        var val: UInt64 = 0
        for i in 0..<8 {
            val |= UInt64(data[s + i]) << (i * 8)
        }
        return Int64(bitPattern: val)
    }
}
