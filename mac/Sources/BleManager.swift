import CoreBluetooth
import CryptoKit
import Foundation

@MainActor
final class BleManager: NSObject, ObservableObject {
    @Published var connectionStatus: String = "Starting..."
    @Published var isConnected: Bool = false
    @Published var isPaired: Bool = false
    @Published var pairedDevices: [PairedDeviceRecord] = []
    @Published var activeDeviceId: String? = nil
    @Published var isAddingDevice: Bool = false
    @Published var hotspotLabel: String = "Unknown"
    @Published var isBusy: Bool = false
    @Published var pairingCode: String? = nil
    @Published var pairingActive: Bool = false
    @Published var lastResult: String = "—"
    @Published var lastError: String = "None"

    /// Fired once when a user-initiated ON click is confirmed ON by the phone.
    var onHotspotConfirmedOn: (() -> Void)?
    /// Fired when the user explicitly taps "Connect Mac to Hotspot" on the phone.
    var onJoinMacRequested: (() -> Void)?
    /// Fired when encrypted hotspot credentials are decrypted from the phone. Never log them.
    /// Returns true if the stored Keychain value changed.
    var onApCredsReceived: ((String, String) -> Bool)?
    /// Fired when a credential sync fails (error message is non-secret).
    var onApCredsSyncFailed: ((String) -> Void)?
    /// Clipboard sync hooks (low priority — hotspot commands always preempt).
    var onClipEventReceived: ((_ deviceKey: Data, _ seq: UInt64, _ createdAtMs: Int64, _ gcmNonce: Data, _ ctAndTag: Data) -> Void)?
    var onClipAckReceived: ((_ ok: Bool, _ status: String) -> Void)?
    var onHelperStoppedChanged: ((Bool) -> Void)?
    var onReadyForClipFlush: (() -> Void)?
    /// Provides the Mac's current preferred LAN IPv4 + UDP port so it can auto-fill on paired devices.
    var macEndpointProvider: (() -> (host: String, port: Int)?)?
    private var pendingClipPacketBuilder: ((_ deviceKey: Data, _ counterBe: Data, _ challenge: Data) -> Data?)?
    private var pendingClipCreatedAtMs: Int64 = 0
    private var waitingToNotifyOn = false
    private var shouldSyncCredsWhenIdle = false
    private var shouldSendMacEndpointWhenIdle = false
    private var pendingStartMirrorAfterEndpoint = false
    private var pendingStartWebcamAfterEndpoint = false

    private let serviceCBUUID = CBUUID(string: BleConstants.serviceUUID)
    private let pairCharCBUUID = CBUUID(string: BleConstants.pairCharUUID)
    private let cmdCharCBUUID = CBUUID(string: BleConstants.commandCharUUID)
    private let rspCharCBUUID = CBUUID(string: BleConstants.responseCharUUID)

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var pairChar: CBCharacteristic?
    private var cmdChar: CBCharacteristic?
    private var rspChar: CBCharacteristic?

    private var deviceKey: Data?
    private var msgId: UInt8 = 1
    private let pairReassembler = BleFraming.Reassembler()
    private let rspReassembler = BleFraming.Reassembler()

    // Pending commit-then-reveal pairing session
    private struct PendingPair {
        var commitPhone: Data?
        var privateKey: P256.KeyAgreement.PrivateKey?
        var pubMac: Data?
        var nonceMac: Data?
        var pubPhone: Data?
        var noncePhone: Data?
        var deviceKey: Data?
        var sasCode: String?
    }
    private var pendingPair: PendingPair?

    // Pending command awaiting a fresh challenge / reply
    private var pendingCommand: UInt8?
    private var signedCommandSentAt: Date?
    private var signedCommandSeqBaseline: UInt64 = 0
    private var inflightChallenge: Data?
    private var lastEventSeq: UInt64 = 0
    private var commandTimeoutWork: DispatchWorkItem?
    private var transitionCheckWork: DispatchWorkItem?
    private var transitionStartedAt: Date?
    private var expectedTargetState: UInt8?
    private var isPollingTransition = false
    private var isRecheckingStatus = false

    private static let transitionPollInterval: TimeInterval = 3.0
    private static let transitionMaxDuration: TimeInterval = 30.0

    private static let logFilePath = "/tmp/instanthotspot_mac.log"
    private func trace(_ line: String) {
        let ts = ISO8601DateFormatter().string(from: Date())
        let full = "[\(ts)] \(line)\n"
        print(full, terminator: "")
        if let data = full.data(using: .utf8) {
            let url = URL(fileURLWithPath: Self.logFilePath)
            if FileManager.default.fileExists(atPath: Self.logFilePath),
               let handle = try? FileHandle(forWritingTo: url) {
                defer { try? handle.close() }
                _ = try? handle.seekToEnd()
                try? handle.write(contentsOf: data)
            } else {
                try? data.write(to: url)
            }
        }
    }

    private var stressCyclesTarget = 0
    private var stressCompleted = 0
    private var stressPhase = "idle" // idle, waiting_off, waiting_on
    private var stressWaitWork: DispatchWorkItem?
    private var stressFailures = 0

    override init() {
        super.init()
        reloadPairedDevices()
        if let idx = CommandLine.arguments.firstIndex(of: "--stress-test"),
           idx + 1 < CommandLine.arguments.count,
           let n = Int(CommandLine.arguments[idx + 1]), n > 0 {
            stressCyclesTarget = n
            trace("STRESS test armed: \(n) OFF/ON cycles")
        }
        central = CBCentralManager(delegate: self, queue: .main)
    }

    private func maybeAdvanceStressTest() {
        guard stressCyclesTarget > 0, isConnected, isPaired else { return }
        if stressPhase == "idle" {
            stressPhase = "waiting_off"
            trace("STRESS cycle \(stressCompleted + 1)/\(stressCyclesTarget): sending OFF")
            sendOff()
            armStressWatchdog()
        } else if stressPhase == "waiting_off" && hotspotLabel == "OFF" {
            stressWaitWork?.cancel()
            stressPhase = "waiting_on"
            trace("STRESS cycle \(stressCompleted + 1)/\(stressCyclesTarget): OFF confirmed, sending ON")
            sendOn()
            armStressWatchdog()
        } else if stressPhase == "waiting_on" && hotspotLabel.hasPrefix("ON") {
            stressWaitWork?.cancel()
            stressCompleted += 1
            trace("STRESS cycle \(stressCompleted)/\(stressCyclesTarget): ON confirmed (\(hotspotLabel))")
            if stressCompleted >= stressCyclesTarget {
                trace("STRESS DONE: completed=\(stressCompleted)/\(stressCyclesTarget) failures=\(stressFailures)")
                stressCyclesTarget = 0
                stressPhase = "done"
            } else {
                stressPhase = "waiting_off"
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                    guard let self, self.stressCyclesTarget > 0 else { return }
                    self.trace("STRESS cycle \(self.stressCompleted + 1)/\(self.stressCyclesTarget): sending OFF")
                    self.sendOff()
                    self.armStressWatchdog()
                }
            }
        }
    }

    private func armStressWatchdog() {
        stressWaitWork?.cancel()
        let currentPhase = stressPhase
        let currentCycle = stressCompleted + 1
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.stressCyclesTarget > 0, self.stressPhase == currentPhase else { return }
            self.stressFailures += 1
            self.trace("STRESS FAIL watchdog cycle=\(currentCycle) phase=\(currentPhase) label=\(self.hotspotLabel) err=\(self.lastError)")
            self.stressPhase = "idle"
            self.stressCompleted += 1
            if self.stressCompleted >= self.stressCyclesTarget {
                self.trace("STRESS DONE: completed=\(self.stressCompleted)/\(self.stressCyclesTarget) failures=\(self.stressFailures)")
                self.stressCyclesTarget = 0
            } else {
                self.maybeAdvanceStressTest()
            }
        }
        stressWaitWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 35, execute: work)
    }

    private func reloadPairedDevices() {
        pairedDevices = KeychainStore.loadPairedDevices()
        activeDeviceId = KeychainStore.activeDeviceId()
        if let id = activeDeviceId {
            deviceKey = KeychainStore.loadDeviceKey(for: id)
        } else {
            deviceKey = KeychainStore.loadDeviceKey()
        }
        isPaired = (deviceKey != nil)
    }

    func startAddDevice() {
        isAddingDevice = true
        pairingCode = nil
        pairingActive = false
        pendingPair = nil
        lastError = "None"
        lastResult = "Turn on Enable Pairing on the new device..."
        hotspotLabel = "Unknown"
        if let p = peripheral {
            central.cancelPeripheralConnection(p)
            peripheral = nil
        }
        isConnected = false
        pairChar = nil
        cmdChar = nil
        rspChar = nil
        shouldSyncCredsWhenIdle = false
        shouldSendMacEndpointWhenIdle = false
        clearCommandState()
        cancelTransitionFallback()
        startScanning()
    }

    func cancelAddDevice() {
        isAddingDevice = false
        pairingCode = nil
        pairingActive = false
        pendingPair = nil
        if let p = peripheral {
            central.cancelPeripheralConnection(p)
            peripheral = nil
        }
        isConnected = false
        startScanning()
    }

    func selectDevice(id: String) {
        guard pairedDevices.contains(where: { $0.id == id }) else { return }
        if activeDeviceId == id && !isAddingDevice { return }
        isAddingDevice = false
        KeychainStore.setActiveDevice(id: id)
        reloadPairedDevices()
        hotspotLabel = "Unknown"
        lastEventSeq = 0
        lastError = "None"
        lastResult = "Switching device..."
        if let p = peripheral {
            central.cancelPeripheralConnection(p)
            peripheral = nil
        }
        isConnected = false
        pairChar = nil
        cmdChar = nil
        rspChar = nil
        shouldSyncCredsWhenIdle = false
        shouldSendMacEndpointWhenIdle = false
        clearCommandState()
        cancelTransitionFallback()
        startScanning()
    }

    func removeDevice(id: String) {
        let wasActive = (activeDeviceId == id)
        KeychainStore.removePairedDevice(id: id)
        reloadPairedDevices()
        if wasActive {
            if let p = peripheral {
                central.cancelPeripheralConnection(p)
                peripheral = nil
            }
            isConnected = false
            hotspotLabel = "Unknown"
            lastEventSeq = 0
            lastResult = "Device removed"
            lastError = "None"
            startScanning()
        }
    }

    func startPair() {
        guard isConnected, let pairChar else {
            lastError = "Not connected to phone"
            return
        }
        pendingPair = PendingPair()
        pairingActive = true
        pairingCode = nil
        lastError = "None"
        lastResult = "Starting pairing handshake..."
        writeMessage(Data([BleConstants.msgPairStart]), to: pairChar)
    }

    func unpair() {
        if let id = activeDeviceId {
            removeDevice(id: id)
            return
        }
        KeychainStore.deleteDeviceKey()
        deviceKey = nil
        isPaired = false
        pairingCode = nil
        pairingActive = false
        pendingPair = nil
        lastEventSeq = 0
        hotspotLabel = "Unknown"
        lastResult = "Unpaired"
        lastError = "None"
    }

    func sendMacEndpointIfReady() {
        guard isConnected, isPaired, deviceKey != nil, let ep = macEndpointProvider?(), !ep.host.isEmpty else {
            shouldSendMacEndpointWhenIdle = false
            return
        }
        if isBusy && pendingCommand != BleConstants.msgCmdSetClip {
            shouldSendMacEndpointWhenIdle = true
            return
        }
        if pendingCommand == BleConstants.msgCmdSetClip {
            clearCommandState()
        }
        shouldSendMacEndpointWhenIdle = false
        requestCommand(BleConstants.msgCmdSetMacEndpoint, label: "Syncing Mac IP...")
    }

    func sendStatus() {
        waitingToNotifyOn = false
        cancelTransitionFallback()
        requestCommand(BleConstants.msgCmdStatus, label: "Checking status...")
    }

    func sendOn() {
        waitingToNotifyOn = true
        cancelTransitionFallback()
        requestCommand(BleConstants.msgCmdOn, label: "Turning on...")
    }

    func sendOff() {
        waitingToNotifyOn = false
        cancelTransitionFallback()
        requestCommand(BleConstants.msgCmdOff, label: "Turning off...")
    }

    func sendStartMirror() {
        // Send live Mac IP hint first so Android always connects to the current interface IP.
        if let ep = macEndpointProvider?(), !ep.host.isEmpty {
            pendingStartMirrorAfterEndpoint = true
            requestCommand(BleConstants.msgCmdSetMacEndpoint, label: "Starting mirror...")
        } else {
            requestCommand(BleConstants.msgCmdStartMirror, label: "Starting mirror...")
        }
    }

    func sendStopMirror() {
        requestCommand(BleConstants.msgCmdStopMirror, label: "Stopping mirror...")
    }

    func sendStartWebcam() {
        if let ep = macEndpointProvider?(), !ep.host.isEmpty {
            pendingStartWebcamAfterEndpoint = true
            requestCommand(BleConstants.msgCmdSetMacEndpoint, label: "Starting webcam...")
        } else {
            requestCommand(BleConstants.msgCmdStartWebcam, label: "Starting webcam...")
        }
    }

    func sendStopWebcam() {
        requestCommand(BleConstants.msgCmdStopWebcam, label: "Stopping webcam...")
    }

    func requestApCreds() {
        guard isConnected, isPaired, deviceKey != nil else {
            return
        }
        if isBusy && pendingCommand != BleConstants.msgCmdSetClip {
            shouldSyncCredsWhenIdle = true
            return
        }
        if pendingCommand == BleConstants.msgCmdSetClip {
            // Hotspot/credential requests always preempt clipboard transfers.
            clearCommandState()
        }
        shouldSyncCredsWhenIdle = false
        requestCommand(BleConstants.msgCmdGetApCreds, label: "Syncing Wi-Fi details...")
    }

    func logExternalTrace(_ line: String) {
        trace(line)
    }

    /// Queues an encrypted clipboard write at LOWER priority than hotspot commands.
    /// Returns true if accepted for sending (either immediately or right after the active hotspot command).
    func sendEncryptedClip(
        createdAtMs: Int64,
        builder: @escaping (_ deviceKey: Data, _ counterBe: Data, _ challenge: Data) -> Data?
    ) -> Bool {
        guard isConnected, isPaired, deviceKey != nil, let cmdChar else {
            return false
        }
        pendingClipPacketBuilder = builder
        pendingClipCreatedAtMs = createdAtMs
        // Never interrupt a hotspot command in flight.
        if isBusy {
            trace("CLIP deferred behind active cmd=0x\(String(format: "%02x", pendingCommand ?? 0))")
            return true
        }
        pendingCommand = BleConstants.msgCmdSetClip
        inflightChallenge = nil
        signedCommandSentAt = nil
        isBusy = true
        trace("CLIP request cmd=0x25 -> sending GET_CHALLENGE")
        startCommandTimeout()
        writeMessage(Data([BleConstants.msgGetChallenge]), to: cmdChar)
        return true
    }

    private func requestCommand(_ cmd: UInt8, label: String) {
        guard isConnected, let cmdChar else {
            lastError = "Not connected to phone"
            return
        }
        guard isPaired, deviceKey != nil else {
            lastError = "Pair this Mac with your phone first"
            return
        }
        // Hotspot commands ALWAYS preempt an in-flight clipboard command.
        if pendingCommand == BleConstants.msgCmdSetClip {
            trace("CMD 0x\(String(format: "%02x", cmd)) preempting in-flight CLIP")
            commandTimeoutWork?.cancel()
            commandTimeoutWork = nil
            inflightChallenge = nil
            pendingCommand = nil
            isBusy = false
        }
        pendingCommand = cmd
        signedCommandSentAt = nil
        inflightChallenge = nil
        isBusy = true
        lastError = "None"
        lastResult = label
        if cmd == BleConstants.msgCmdOn {
            hotspotLabel = "Turning on..."
            expectedTargetState = BleConstants.stateOn
            transitionStartedAt = Date()
        } else if cmd == BleConstants.msgCmdOff {
            hotspotLabel = "Turning off..."
            expectedTargetState = BleConstants.stateOff
            transitionStartedAt = Date()
        }
        trace("CMD request cmd=0x\(String(format: "%02x", cmd)) -> sending GET_CHALLENGE")
        startCommandTimeout()
        writeMessage(Data([BleConstants.msgGetChallenge]), to: cmdChar)
    }

    private func startCommandTimeout() {
        commandTimeoutWork?.cancel()
        let timedOutCmd = pendingCommand
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.isBusy else { return }
            self.trace("TIMEOUT waiting for cmd=0x\(String(format: "%02x", timedOutCmd ?? 0)) (inflightChallenge=\(self.inflightChallenge != nil))")
            let hadChallenge = (self.inflightChallenge != nil)
            self.isBusy = false
            self.pendingCommand = nil
            self.inflightChallenge = nil
            let wasToggle = (timedOutCmd == BleConstants.msgCmdOn || timedOutCmd == BleConstants.msgCmdOff)
            if wasToggle {
                self.hotspotLabel = "Unknown (timed out)"
            }
            self.lastError = "Timed out waiting for phone response"
            if !hadChallenge, let peripheral = self.peripheral {
                // Even GET_CHALLENGE got no reply -> stale GATT handle; reconnect cleanly.
                self.trace("TIMEOUT with no challenge -> reconnecting BLE cleanly")
                self.cancelTransitionFallback()
                self.central.cancelPeripheralConnection(peripheral)
            } else if wasToggle && !self.isRecheckingStatus && self.isConnected {
                self.isRecheckingStatus = true
                self.trace("TIMEOUT recovery -> re-checking real STATUS")
                self.sendStatus()
            } else {
                self.isRecheckingStatus = false
            }
        }
        commandTimeoutWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 18, execute: work)
    }

    private func clearCommandState() {
        commandTimeoutWork?.cancel()
        commandTimeoutWork = nil
        isBusy = false
        pendingCommand = nil
        signedCommandSentAt = nil
        isRecheckingStatus = false
    }

    private func cancelTransitionFallback() {
        transitionCheckWork?.cancel()
        transitionCheckWork = nil
        transitionStartedAt = nil
        expectedTargetState = nil
        isPollingTransition = false
    }

    private func scheduleNextTransitionPoll() {
        transitionCheckWork?.cancel()
        guard let startedAt = transitionStartedAt else { return }
        let elapsed = Date().timeIntervalSince(startedAt)
        if elapsed >= Self.transitionMaxDuration {
            cancelTransitionFallback()
            hotspotLabel = "Couldn't confirm"
            lastResult = "Tap Refresh to check the phone's hotspot state"
            trace("POLL limit reached (30 s) -> Couldn't confirm")
            return
        }
        isPollingTransition = true
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.isPollingTransition, self.isConnected else { return }
            if self.isBusy {
                self.scheduleNextTransitionPoll()
                return
            }
            let age = Int(Date().timeIntervalSince(startedAt))
            self.trace("POLL STATUS at +\(age)s (still waiting for target=\(self.expectedTargetState ?? 0))")
            self.requestCommand(BleConstants.msgCmdStatus, label: "Checking status...")
        }
        transitionCheckWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.transitionPollInterval, execute: work)
    }

    private func writeMessage(_ payload: Data, to characteristic: CBCharacteristic) {
        guard let peripheral else { return }
        let maxWrite = max(20, peripheral.maximumWriteValueLength(for: .withResponse))
        let id = msgId
        msgId = msgId &+ 1
        let frames = BleFraming.split(msgId: id, payload: payload, maxFrameSize: maxWrite)
        trace("TX char=\(characteristic.uuid.uuidString) type=0x\(String(format: "%02x", payload.first ?? 0)) payloadLen=\(payload.count) frames=\(frames.count) maxWrite=\(maxWrite)")
        for frame in frames {
            peripheral.writeValue(frame, for: characteristic, type: .withResponse)
        }
    }

    private func maybeFlushDeferredClip() {
        guard isConnected, isPaired, !isBusy else { return }
        if shouldSyncCredsWhenIdle {
            requestApCreds()
            return
        }
        if shouldSendMacEndpointWhenIdle {
            sendMacEndpointIfReady()
            return
        }
        if pendingClipPacketBuilder != nil {
            let b = pendingClipPacketBuilder!
            let ts = pendingClipCreatedAtMs
            _ = sendEncryptedClip(createdAtMs: ts, builder: b)
        } else {
            onReadyForClipFlush?()
        }
    }

    private func shouldAcceptPeripheral(_ candidate: CBPeripheral) -> Bool {
        let candId = candidate.identifier.uuidString
        if isAddingDevice {
            // When adding a new device, skip devices already paired.
            return !pairedDevices.contains(where: { $0.id == candId })
        }
        if let targetId = activeDeviceId {
            // Strictly connect only to the selected paired device (prevents bouncing between phone & tablet!).
            return candId == targetId
        }
        return true
    }

    private func startScanning() {
        guard central.state == .poweredOn else {
            trace("SCAN skipped (central state=\(central.state.rawValue))")
            return
        }
        // Check if the target device is already connected at system level so scanning doesn't miss it.
        let alreadyConnected = central.retrieveConnectedPeripherals(withServices: [serviceCBUUID])
        trace("SCAN start (retrieveConnected count=\(alreadyConnected.count) adding=\(isAddingDevice) target=\(activeDeviceId ?? "any"))")
        if let existing = alreadyConnected.first(where: { shouldAcceptPeripheral($0) }) {
            trace("SCAN found already-connected peripheral \(existing.identifier) state=\(existing.state.rawValue) -> connecting")
            self.peripheral = existing
            existing.delegate = self
            connectionStatus = "Connecting..."
            central.stopScan()
            central.connect(existing, options: nil)
            return
        }
        connectionStatus = isAddingDevice ? "Scanning for new device..." : "Scanning for device..."
        central.scanForPeripherals(
            withServices: [serviceCBUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
    }

    private func handlePairMessage(_ msg: Data) {
        guard !msg.isEmpty else { return }
        let type = msg[msg.startIndex]
        switch type {
        case BleConstants.msgPairCommit:
            guard var session = pendingPair, msg.count == 1 + BleConstants.hashLen else {
                abortPairing("Invalid commit packet")
                return
            }
            let commit = msg.subdata(in: 1..<(1 + BleConstants.hashLen))
            let priv = P256.KeyAgreement.PrivateKey()
            let pubMac = priv.publicKey.x963Representation
            let nonceMac = BleCrypto.randomBytes(BleConstants.nonceLen)
            session.commitPhone = commit
            session.privateKey = priv
            session.pubMac = pubMac
            session.nonceMac = nonceMac
            pendingPair = session

            if let pairChar {
                var hello = Data([BleConstants.msgPairMacHello])
                hello.append(pubMac)
                hello.append(nonceMac)
                writeMessage(hello, to: pairChar)
                lastResult = "Waiting for phone reveal..."
            }

        case BleConstants.msgPairReveal:
            guard var session = pendingPair,
                  let commitPhone = session.commitPhone,
                  let priv = session.privateKey,
                  let pubMac = session.pubMac,
                  let nonceMac = session.nonceMac,
                  msg.count == 1 + BleConstants.pubKeyX963Len + BleConstants.nonceLen
            else {
                abortPairing("Invalid reveal packet")
                return
            }
            let pubPhone = msg.subdata(in: 1..<(1 + BleConstants.pubKeyX963Len))
            let noncePhone = msg.subdata(in: (1 + BleConstants.pubKeyX963Len)..<msg.count)

            // Verify phone's commitment BEFORE deriving or showing any code!
            let recomputed = BleCrypto.computeCommit(pubPhone: pubPhone, noncePhone: noncePhone)
            guard BleCrypto.constantTimeEquals(recomputed, commitPhone) else {
                abortPairing("Commitment mismatch (possible attack) — aborted")
                return
            }

            do {
                let phoneKey = try P256.KeyAgreement.PublicKey(x963Representation: pubPhone)
                let shared = try priv.sharedSecretFromKeyAgreement(with: phoneKey)
                let sharedBytes = shared.withUnsafeBytes { Data($0) }
                let derivedKey = BleCrypto.deriveDeviceKey(
                    sharedSecret: sharedBytes,
                    noncePhone: noncePhone,
                    nonceMac: nonceMac
                )
                let code = BleCrypto.deriveSasCode(
                    pubPhone: pubPhone,
                    noncePhone: noncePhone,
                    pubMac: pubMac,
                    nonceMac: nonceMac,
                    sharedSecret: sharedBytes
                )
                session.pubPhone = pubPhone
                session.noncePhone = noncePhone
                session.deviceKey = derivedKey
                session.sasCode = code
                pendingPair = session

                pairingCode = code
                lastResult = "Enter this 6-digit code on your phone"
                lastError = "None"
            } catch {
                abortPairing("Key agreement failed: \(error.localizedDescription)")
            }

        case BleConstants.msgPairOk:
            guard let session = pendingPair,
                  let dKey = session.deviceKey,
                  let pubPhone = session.pubPhone,
                  let noncePhone = session.noncePhone,
                  let pubMac = session.pubMac,
                  let nonceMac = session.nonceMac,
                  msg.count == 1 + BleConstants.hashLen
            else {
                abortPairing("Unexpected PAIR_OK")
                return
            }
            let providedTag = msg.subdata(in: 1..<(1 + BleConstants.hashLen))
            let expectedTag = BleCrypto.pairOkTag(
                deviceKey: dKey,
                pubPhone: pubPhone,
                noncePhone: noncePhone,
                pubMac: pubMac,
                nonceMac: nonceMac
            )
            guard BleCrypto.constantTimeEquals(providedTag, expectedTag) else {
                abortPairing("Pairing confirmation tag failed")
                return
            }

            if let p = peripheral {
                let rawName = p.name?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                let label = rawName.isEmpty ? "Device \(pairedDevices.count + 1)" : rawName
                KeychainStore.savePairedDevice(id: p.identifier.uuidString, name: label, key: dKey)
                reloadPairedDevices()
            } else {
                KeychainStore.saveDeviceKey(dKey)
                deviceKey = dKey
                isPaired = true
            }
            isAddingDevice = false
            pairingActive = false
            pairingCode = nil
            pendingPair = nil
            lastEventSeq = 0
            lastResult = "Paired successfully"
            lastError = "None"
            shouldSendMacEndpointWhenIdle = true
            sendStatus()

        case BleConstants.msgPairFail:
            let reason = String(data: msg.dropFirst(), encoding: .utf8) ?? "Rejected"
            abortPairing("Pairing rejected: \(reason)")

        default:
            break
        }
    }

    private func abortPairing(_ error: String) {
        pendingPair = nil
        pairingActive = false
        pairingCode = nil
        lastError = error
        lastResult = "Pairing failed"
    }

    private func handleResponseMessage(_ msg: Data) {
        guard !msg.isEmpty else { return }
        let type = msg[msg.startIndex]
        trace("RX RSP full msg len=\(msg.count) type=0x\(String(format: "%02x", type))")

        switch type {
        case BleConstants.msgRspChallenge:
            guard msg.count == 1 + BleConstants.nonceLen,
                  let cmd = pendingCommand,
                  let dKey = deviceKey,
                  let cmdChar
            else {
                trace("RX CHALLENGE ignored (len=\(msg.count) pendingCmd=\(String(describing: pendingCommand)))")
                return
            }
            let challenge = msg.subdata(in: 1..<(1 + BleConstants.nonceLen))
            let counter = KeychainStore.nextCounter(for: activeDeviceId)
            let counterBe = BleCrypto.uint64ToBe(counter)
            if cmd == BleConstants.msgCmdSetClip {
                guard let builder = pendingClipPacketBuilder,
                      let packet = builder(dKey, counterBe, challenge)
                else {
                    clearCommandState()
                    onClipAckReceived?(false, "CLIP_BUILD_ERR")
                    return
                }
                inflightChallenge = challenge
                signedCommandSentAt = Date()
                trace("TX CLIP cmd=0x25 counter=\(counter) len=\(packet.count)")
                writeMessage(packet, to: cmdChar)
                return
            }
            if cmd == BleConstants.msgCmdSetMacEndpoint {
                guard let ep = macEndpointProvider?(), !ep.host.isEmpty else {
                    clearCommandState()
                    maybeFlushDeferredClip()
                    return
                }
                let hostBytes = Data(ep.host.utf8.prefix(64))
                let p = UInt16(clamping: ep.port)
                let portBe = Data([UInt8((p >> 8) & 0xFF), UInt8(p & 0xFF)])
                let hostLen = UInt8(hostBytes.count)
                let tag = BleCrypto.macEndpointTag(
                    deviceKey: dKey,
                    counterBe: counterBe,
                    challenge: challenge,
                    portBe: portBe,
                    hostLen: hostLen,
                    hostBytes: hostBytes
                )
                var packet = Data([cmd])
                packet.append(counterBe)
                packet.append(challenge)
                packet.append(portBe)
                packet.append(hostLen)
                packet.append(hostBytes)
                packet.append(tag)
                inflightChallenge = challenge
                signedCommandSentAt = Date()
                trace("TX MAC_ENDPOINT cmd=0x26 counter=\(counter) ip=\(ep.host):\(ep.port)")
                writeMessage(packet, to: cmdChar)
                return
            }
            let tag = BleCrypto.commandTag(deviceKey: dKey, cmd: cmd, counterBe: counterBe, challenge: challenge)
            var packet = Data([cmd])
            packet.append(counterBe)
            packet.append(challenge)
            packet.append(tag)
            inflightChallenge = challenge
            signedCommandSentAt = Date()
            signedCommandSeqBaseline = lastEventSeq
            trace("TX signed cmd=0x\(String(format: "%02x", cmd)) counter=\(counter) len=\(packet.count) seqBaseline=\(lastEventSeq)")
            writeMessage(packet, to: cmdChar)

        case BleConstants.msgRspError:
            let failedCmd = pendingCommand
            clearCommandState()
            let errText = String(data: msg.dropFirst(), encoding: .utf8) ?? "Unknown error"
            trace("RX ERROR: \(errText)")
            if failedCmd == BleConstants.msgCmdGetApCreds {
                onApCredsSyncFailed?(errText)
                lastResult = "Could not sync Wi-Fi details"
                lastError = "Phone rejected credential sync: \(errText)"
                maybeFlushDeferredClip()
            } else if failedCmd == BleConstants.msgCmdSetClip {
                pendingClipPacketBuilder = nil
                onClipAckReceived?(false, errText)
                maybeFlushDeferredClip()
            } else if failedCmd == BleConstants.msgCmdSetMacEndpoint {
                trace("RX MAC_ENDPOINT error: \(errText)")
                maybeFlushDeferredClip()
            } else {
                lastError = "Phone rejected command: \(errText)"
                lastResult = "Failed"
                maybeFlushDeferredClip()
            }

        case BleConstants.msgRspClipAck:
            guard let expectedChallenge = inflightChallenge, msg.count >= 1 + BleConstants.nonceLen + 2 else {
                return
            }
            let challenge = msg.subdata(in: 1..<(1 + BleConstants.nonceLen))
            guard BleCrypto.constantTimeEquals(challenge, expectedChallenge) else {
                clearCommandState()
                onClipAckReceived?(false, "CHALLENGE_MISMATCH")
                return
            }
            let ok = msg[1 + BleConstants.nonceLen] == 1
            let sLen = Int(msg[2 + BleConstants.nonceLen])
            let sEnd = min(msg.count, 3 + BleConstants.nonceLen + sLen)
            let status = String(data: msg.subdata(in: (3 + BleConstants.nonceLen)..<sEnd), encoding: .utf8) ?? ""
            inflightChallenge = nil
            pendingClipPacketBuilder = nil
            clearCommandState()
            onClipAckReceived?(ok, status)
            maybeFlushDeferredClip()

        case BleConstants.msgEvtClip:
            guard let dKey = deviceKey else { return }
            let headerLen = 1 + 8 + 8 + BleCrypto.gcmNonceLen
            let minLen = headerLen + BleCrypto.gcmTagLen
            guard msg.count >= minLen else {
                trace("RX EVT_CLIP too short: \(msg.count)")
                return
            }
            var o = 1
            let seq = BleCrypto.beToUInt64(msg.subdata(in: o..<(o + 8))); o += 8
            let createdAtMs = BleCrypto.beToInt64(msg.subdata(in: o..<(o + 8))); o += 8
            let gcmNonce = msg.subdata(in: o..<(o + BleCrypto.gcmNonceLen)); o += BleCrypto.gcmNonceLen
            let ctAndTag = msg.subdata(in: o..<msg.count)
            onClipEventReceived?(dKey, seq, createdAtMs, gcmNonce, ctAndTag)

        case BleConstants.msgRspApCreds:
            guard let dKey = deviceKey, let expectedChallenge = inflightChallenge else {
                trace("RX AP_CREDS ignored (no inflightChallenge)")
                return
            }
            let headerLen = 1 + BleConstants.nonceLen + BleCrypto.gcmNonceLen
            let minLen = headerLen + BleCrypto.gcmTagLen + 3
            guard msg.count >= minLen else {
                clearCommandState()
                trace("RX AP_CREDS too short: \(msg.count) < \(minLen)")
                lastError = "Invalid Wi-Fi credentials response"
                onApCredsSyncFailed?("Invalid response length")
                return
            }
            var o = 1
            let challenge = msg.subdata(in: o..<(o + BleConstants.nonceLen)); o += BleConstants.nonceLen
            let gcmNonce = msg.subdata(in: o..<(o + BleCrypto.gcmNonceLen)); o += BleCrypto.gcmNonceLen
            let ctAndTag = msg.subdata(in: o..<msg.count)

            guard BleCrypto.constantTimeEquals(challenge, expectedChallenge) else {
                clearCommandState()
                trace("RX AP_CREDS challenge mismatch")
                lastError = "Wi-Fi credentials challenge mismatch"
                onApCredsSyncFailed?("Challenge mismatch")
                return
            }

            inflightChallenge = nil
            clearCommandState()

            let credsKey = BleCrypto.deriveApCredsKey(deviceKey: dKey)
            let aad = Data("IH-AP-CREDS-V1".utf8) + challenge
            do {
                var plaintext = try BleCrypto.decryptAesGcm(
                    key: credsKey,
                    nonce: gcmNonce,
                    ctAndTag: ctAndTag,
                    aad: aad
                )
                defer {
                    if !plaintext.isEmpty {
                        plaintext.resetBytes(in: plaintext.startIndex..<plaintext.endIndex)
                    }
                }
                guard plaintext.count >= 3 else {
                    throw CryptoKitError.incorrectParameterSize
                }
                var p = plaintext.startIndex
                let ssidLen = Int(plaintext[p]); p += 1
                guard p + ssidLen + 1 <= plaintext.endIndex else {
                    throw CryptoKitError.incorrectParameterSize
                }
                let ssidData = plaintext.subdata(in: p..<(p + ssidLen)); p += ssidLen
                let passLen = Int(plaintext[p]); p += 1
                guard p + passLen + 1 == plaintext.endIndex else {
                    throw CryptoKitError.incorrectParameterSize
                }
                let passData = plaintext.subdata(in: p..<(p + passLen))
                // Never log SSID or password.
                guard let ssid = String(data: ssidData, encoding: .utf8), !ssid.isEmpty,
                      let password = String(data: passData, encoding: .utf8)
                else {
                    throw CryptoKitError.incorrectParameterSize
                }
                let changed = onApCredsReceived?(ssid, password) ?? false
                trace("RX AP_CREDS ok (payloadLen=\(msg.count), updated=\(changed))")
                lastResult = changed ? "Wi-Fi details updated from phone" : "Wi-Fi details up to date"
                lastError = "None"
                maybeFlushDeferredClip()
            } catch {
                trace("RX AP_CREDS decrypt/parse failed: \(error.localizedDescription)")
                lastError = "Could not decrypt Wi-Fi details from phone"
                onApCredsSyncFailed?("Decrypt failed")
            }

        case BleConstants.msgRspResult:
            guard let dKey = deviceKey, let expectedChallenge = inflightChallenge else {
                trace("RX RESULT ignored (no inflightChallenge)")
                return
            }
            let minLen = 1 + 1 + 4 + BleConstants.nonceLen + 1 + BleConstants.hashLen
            guard msg.count >= minLen else {
                trace("RX RESULT too short: \(msg.count) < \(minLen)")
                return
            }
            var o = 1
            let state = msg[o]; o += 1
            let errBe = msg.subdata(in: o..<(o + 4)); o += 4
            let challenge = msg.subdata(in: o..<(o + BleConstants.nonceLen)); o += BleConstants.nonceLen
            let msgLenByte = msg[o]; o += 1
            let msgLen = Int(msgLenByte)
            guard msg.count == o + msgLen + BleConstants.hashLen else {
                trace("RX RESULT length mismatch: \(msg.count) != \(o + msgLen + BleConstants.hashLen)")
                return
            }
            let msgBytes = msg.subdata(in: o..<(o + msgLen)); o += msgLen
            let providedTag = msg.subdata(in: o..<(o + BleConstants.hashLen))

            guard BleCrypto.constantTimeEquals(challenge, expectedChallenge) else {
                clearCommandState()
                trace("RX RESULT challenge mismatch")
                lastError = "Response challenge mismatch"
                return
            }
            let expectedTag = BleCrypto.responseTag(
                deviceKey: dKey,
                state: state,
                errBe: errBe,
                challenge: challenge,
                msgLen: msgLenByte,
                msgBytes: msgBytes
            )
            guard BleCrypto.constantTimeEquals(providedTag, expectedTag) else {
                clearCommandState()
                trace("RX RESULT HMAC mismatch")
                lastError = "Response signature invalid"
                return
            }

            inflightChallenge = nil
            let completedCmd = pendingCommand
            clearCommandState()
            let errCode = BleCrypto.beToInt32(errBe)
            let info = String(data: msgBytes, encoding: .utf8) ?? ""
            trace("RX RESULT ok cmd=0x\(String(format: "%02x", completedCmd ?? 0)) state=\(state) errCode=\(errCode) info=\(info)")
            if completedCmd == BleConstants.msgCmdSetMacEndpoint {
                trace("RX MAC_ENDPOINT ack ok (\(info))")
                if pendingStartMirrorAfterEndpoint {
                    pendingStartMirrorAfterEndpoint = false
                    requestCommand(BleConstants.msgCmdStartMirror, label: "Starting mirror...")
                    return
                }
                if pendingStartWebcamAfterEndpoint {
                    pendingStartWebcamAfterEndpoint = false
                    requestCommand(BleConstants.msgCmdStartWebcam, label: "Starting webcam...")
                    return
                }
            } else if completedCmd == BleConstants.msgCmdStartMirror || completedCmd == BleConstants.msgCmdStopMirror {
                lastResult = info.isEmpty ? (completedCmd == BleConstants.msgCmdStartMirror ? "Mirror started" : "Mirror stopped") : info
                if errCode != 0 { lastError = info }
            } else if completedCmd == BleConstants.msgCmdStartWebcam || completedCmd == BleConstants.msgCmdStopWebcam {
                lastResult = info.isEmpty ? (completedCmd == BleConstants.msgCmdStartWebcam ? "Webcam started" : "Webcam stopped") : info
                if errCode != 0 { lastError = info == "OPEN_APP_FOR_CAM" ? "Open Instant Hotspot on phone for Webcam" : info }
            } else {
                applyHotspotState(state, info: info, errCode: errCode, isEvent: false)
            }
            if shouldSyncCredsWhenIdle && !isBusy && isConnected && isPaired {
                requestApCreds()
            } else if shouldSendMacEndpointWhenIdle && !isBusy && isConnected && isPaired {
                sendMacEndpointIfReady()
            } else {
                maybeFlushDeferredClip()
            }

        case BleConstants.msgRspEvent:
            guard let dKey = deviceKey else { return }
            let minLen = 1 + 1 + 8 + 1 + BleConstants.hashLen
            guard msg.count >= minLen else { return }
            var o = 1
            let state = msg[o]; o += 1
            let seqBe = msg.subdata(in: o..<(o + 8)); o += 8
            let msgLenByte = msg[o]; o += 1
            let msgLen = Int(msgLenByte)
            guard msg.count == o + msgLen + BleConstants.hashLen else { return }
            let msgBytes = msg.subdata(in: o..<(o + msgLen)); o += msgLen
            let providedTag = msg.subdata(in: o..<(o + BleConstants.hashLen))

            let seq = BleCrypto.beToUInt64(seqBe)
            guard seq > lastEventSeq else {
                trace("RX EVENT dropped stale seq=\(seq) last=\(lastEventSeq)")
                return
            }
            let expectedTag = BleCrypto.eventTag(
                deviceKey: dKey,
                state: state,
                seqBe: seqBe,
                msgLen: msgLenByte,
                msgBytes: msgBytes
            )
            guard BleCrypto.constantTimeEquals(providedTag, expectedTag) else {
                trace("RX EVENT HMAC mismatch seq=\(seq)")
                return
            }
            lastEventSeq = seq
            let info = String(data: msgBytes, encoding: .utf8) ?? ""
            trace("RX EVENT ok state=\(state) seq=\(seq) info=\(info)")
            // A verified 0x33 event may finish a pending ON/OFF command ONLY if it arrived
            // AFTER that signed command was sent and matches the expected target state.
            if let pending = pendingCommand,
               let sentAt = signedCommandSentAt,
               Date() >= sentAt,
               seq > signedCommandSeqBaseline,
               (pending == BleConstants.msgCmdOn && state == BleConstants.stateOn) ||
               (pending == BleConstants.msgCmdOff && state == BleConstants.stateOff) {
                trace("RX EVENT satisfies pending cmd=0x\(String(format: "%02x", pending)) -> clearing busy")
                inflightChallenge = nil
                clearCommandState()
            }
            applyHotspotState(state, info: info, errCode: 0, isEvent: true)

        default:
            break
        }
    }

    private func applyHotspotState(_ state: UInt8, info: String, errCode: Int32, isEvent: Bool) {
        if state == BleConstants.stateJoinMac {
            trace("RX EVENT phone requested Mac join hotspot")
            lastResult = "Phone requested Mac Wi-Fi join"
            lastError = "None"
            onJoinMacRequested?()
            return
        }
        if let target = expectedTargetState {
            if state == target {
                cancelTransitionFallback()
            } else if state == BleConstants.stateHelperStopped {
                cancelTransitionFallback()
            } else if !isEvent {
                // Still transitioning or phone hasn't reached target yet -> poll every 3s up to 30s.
                scheduleNextTransitionPoll()
                if state == BleConstants.stateTurningOn || state == BleConstants.stateTurningOff {
                    hotspotLabel = (state == BleConstants.stateTurningOn) ? "Turning on..." : "Turning off..."
                    lastResult = info.isEmpty ? hotspotLabel : info
                } else if state == BleConstants.stateOn {
                    hotspotLabel = info.isEmpty ? "ON" : "ON (\(info))"
                } else if state == BleConstants.stateOff {
                    hotspotLabel = "OFF"
                }
                if errCode != 0 {
                    lastError = "Error \(errCode): \(info)"
                } else {
                    lastError = "None"
                }
                return
            } else {
                // Intermediate 0x33 event (e.g. OFF emitted briefly before ON starts).
                // Keep showing Turning on.../Turning off... while waiting for the target state.
                return
            }
        }

        switch state {
        case BleConstants.stateOn:
            hotspotLabel = info.isEmpty ? "ON" : "ON (\(info))"
            if !isEvent { lastResult = "Hotspot is ON" }
        case BleConstants.stateOff:
            hotspotLabel = "OFF"
            if !isEvent { lastResult = "Hotspot is OFF" }
        case BleConstants.stateTurningOn:
            hotspotLabel = "Turning on..."
            lastResult = info.isEmpty ? "Turning on..." : info
            if expectedTargetState == nil { expectedTargetState = BleConstants.stateOn }
            if transitionStartedAt == nil { transitionStartedAt = Date() }
            scheduleNextTransitionPoll()
        case BleConstants.stateTurningOff:
            hotspotLabel = "Turning off..."
            lastResult = info.isEmpty ? "Turning off..." : info
            if expectedTargetState == nil { expectedTargetState = BleConstants.stateOff }
            if transitionStartedAt == nil { transitionStartedAt = Date() }
            scheduleNextTransitionPoll()
        case BleConstants.stateHelperStopped:
            cancelTransitionFallback()
            hotspotLabel = "Helper stopped on phone"
            lastError = "Open Instant Hotspot on your phone and tap Start Helper"
            onHelperStoppedChanged?(true)
        default:
            hotspotLabel = info.isEmpty ? "Unknown" : info
            if errCode != 0 {
                lastError = "Error \(errCode): \(info)"
            }
        }
        if state != BleConstants.stateHelperStopped {
            onHelperStoppedChanged?(false)
        }
        if errCode == 0 && state != BleConstants.stateHelperStopped {
            lastError = "None"
        }
        if state == BleConstants.stateOn && waitingToNotifyOn {
            waitingToNotifyOn = false
            onHotspotConfirmedOn?()
        } else if state == BleConstants.stateHelperStopped {
            waitingToNotifyOn = false
        }
        maybeAdvanceStressTest()
    }
}

extension BleManager: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        let state = central.state
        Task { @MainActor in
            self.trace("BLE central state=\(state.rawValue)")
            switch state {
            case .poweredOn:
                self.startScanning()
            case .poweredOff:
                self.connectionStatus = "Bluetooth Off"
                self.isConnected = false
                self.pairChar = nil
                self.cmdChar = nil
                self.rspChar = nil
                self.peripheral = nil
                self.clearCommandState()
                self.cancelTransitionFallback()
            case .unauthorized:
                self.connectionStatus = "Bluetooth permission denied"
            default:
                self.connectionStatus = "Bluetooth unavailable"
            }
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        Task { @MainActor in
            guard self.shouldAcceptPeripheral(peripheral) else {
                self.trace("BLE ignored non-target peripheral \(peripheral.identifier)")
                return
            }
            self.trace("BLE discovered \(peripheral.identifier) rssi=\(RSSI)")
            self.peripheral = peripheral
            peripheral.delegate = self
            self.connectionStatus = "Connecting..."
            central.stopScan()
            central.connect(peripheral, options: nil)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Task { @MainActor in
            self.trace("BLE connected \(peripheral.identifier) -> discovering services")
            self.connectionStatus = "Discovering services..."
            self.pairReassembler.reset()
            self.rspReassembler.reset()
            peripheral.discoverServices([self.serviceCBUUID])
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        Task { @MainActor in
            self.trace("BLE disconnected \(peripheral.identifier) err=\(error?.localizedDescription ?? "none")")
            self.isConnected = false
            self.pairChar = nil
            self.cmdChar = nil
            self.rspChar = nil
            self.shouldSyncCredsWhenIdle = false
            self.clearCommandState()
            self.cancelTransitionFallback()
            self.startScanning()
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        Task { @MainActor in
            self.trace("BLE failed to connect \(peripheral.identifier) err=\(error?.localizedDescription ?? "none")")
            self.isConnected = false
            self.lastError = error?.localizedDescription ?? "Failed to connect"
            self.startScanning()
        }
    }
}

extension BleManager: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        Task { @MainActor in
            self.trace("BLE services modified -> re-discovering")
            self.isConnected = false
            self.pairChar = nil
            self.cmdChar = nil
            self.rspChar = nil
            self.clearCommandState()
            self.cancelTransitionFallback()
            peripheral.discoverServices([self.serviceCBUUID])
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        Task { @MainActor in
            if let error {
                self.trace("BLE discoverServices err=\(error.localizedDescription)")
                self.lastError = error.localizedDescription
                return
            }
            guard let service = peripheral.services?.first(where: { $0.uuid == self.serviceCBUUID }) else {
                self.trace("BLE discoverServices missing Instant Hotspot service (count=\(peripheral.services?.count ?? 0))")
                self.lastError = "Instant Hotspot service not found"
                return
            }
            peripheral.discoverCharacteristics(
                [self.pairCharCBUUID, self.cmdCharCBUUID, self.rspCharCBUUID],
                for: service
            )
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        Task { @MainActor in
            if let error {
                self.trace("BLE discoverChars err=\(error.localizedDescription)")
                self.lastError = error.localizedDescription
                return
            }
            for ch in service.characteristics ?? [] {
                if ch.uuid == self.pairCharCBUUID {
                    self.pairChar = ch
                    peripheral.setNotifyValue(true, for: ch)
                } else if ch.uuid == self.cmdCharCBUUID {
                    self.cmdChar = ch
                } else if ch.uuid == self.rspCharCBUUID {
                    self.rspChar = ch
                    peripheral.setNotifyValue(true, for: ch)
                }
            }
            if self.pairChar != nil && self.cmdChar != nil && self.rspChar != nil {
                self.isConnected = true
                self.connectionStatus = "Connected"
                self.lastEventSeq = 0
                if self.isPaired && !self.isAddingDevice {
                    self.shouldSyncCredsWhenIdle = true
                    self.shouldSendMacEndpointWhenIdle = true
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
                        self.sendStatus()
                    }
                }
            }
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        // Copy characteristic.value and metadata synchronously BEFORE any actor hop.
        // CoreBluetooth mutates characteristic.value in place for back-to-back notifications.
        let charUUID = characteristic.uuid
        let errMessage = error?.localizedDescription
        let copiedData: Data? = characteristic.value.map { Data(Array($0)) }
        MainActor.assumeIsolated {
            if let errMessage {
                self.trace("RX err char=\(charUUID.uuidString): \(errMessage)")
                return
            }
            guard let data = copiedData else { return }
            self.trace("RX notify char=\(charUUID.uuidString) len=\(data.count)")
            if charUUID == self.pairCharCBUUID {
                if let full = self.pairReassembler.accept(data) {
                    self.handlePairMessage(full)
                }
            } else if charUUID == self.rspCharCBUUID {
                if let full = self.rspReassembler.accept(data) {
                    self.handleResponseMessage(full)
                }
            }
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didWriteValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        let charUUID = characteristic.uuid
        let errMessage = error?.localizedDescription
        MainActor.assumeIsolated {
            if let errMessage {
                self.trace("TX write ACK err char=\(charUUID.uuidString): \(errMessage)")
                self.lastError = "BLE write failed: \(errMessage)"
            } else {
                self.trace("TX write ACK ok char=\(charUUID.uuidString)")
            }
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        let charUUID = characteristic.uuid
        let isNotifying = characteristic.isNotifying
        let errMessage = error?.localizedDescription
        MainActor.assumeIsolated {
            if let errMessage {
                self.trace("NOTIFY state err char=\(charUUID.uuidString): \(errMessage)")
            } else {
                self.trace("NOTIFY state char=\(charUUID.uuidString) isNotifying=\(isNotifying)")
            }
        }
    }
}
