import SwiftUI

@main
struct InstantHotspotApp: App {
    @StateObject private var ble: BleManager
    @StateObject private var wifi: WifiJoiner
    @StateObject private var clipboard: ClipboardSyncManager
    @StateObject private var uclipHub: UniversalClipboardHub
    @StateObject private var remoteInput: RemoteInputServer
    @StateObject private var webcam: WebcamReceiver
    @StateObject private var notifSync: NotificationSyncReceiver
    @StateObject private var screenMirror: ScreenMirrorReceiver
    @StateObject private var loginItem = LaunchAtLogin()
    private let webcamPreview: WebcamPreviewWindowController
    private let screenMirrorWindow: ScreenMirrorWindowController

    init() {
        let bleManager = BleManager()
        let wifiJoiner = WifiJoiner()
        let clipManager = ClipboardSyncManager()
        let hub = UniversalClipboardHub()
        let inputServer = RemoteInputServer()
        let webcamReceiver = WebcamReceiver()
        let notifReceiver = NotificationSyncReceiver()
        let mirrorReceiver = ScreenMirrorReceiver()
        let previewController = WebcamPreviewWindowController(receiver: webcamReceiver)
        let mirrorWinController = ScreenMirrorWindowController(receiver: mirrorReceiver)
        Self.wireCallbacks(
            ble: bleManager,
            wifi: wifiJoiner,
            clipboard: clipManager,
            uclipHub: hub,
            remoteInput: inputServer,
            webcam: webcamReceiver,
            webcamPreview: previewController,
            notifSync: notifReceiver,
            screenMirror: mirrorReceiver,
            screenMirrorWindow: mirrorWinController
        )
        _ble = StateObject(wrappedValue: bleManager)
        _wifi = StateObject(wrappedValue: wifiJoiner)
        _clipboard = StateObject(wrappedValue: clipManager)
        _uclipHub = StateObject(wrappedValue: hub)
        _remoteInput = StateObject(wrappedValue: inputServer)
        _webcam = StateObject(wrappedValue: webcamReceiver)
        _notifSync = StateObject(wrappedValue: notifReceiver)
        _screenMirror = StateObject(wrappedValue: mirrorReceiver)
        self.webcamPreview = previewController
        self.screenMirrorWindow = mirrorWinController
    }

    var body: some Scene {
        MenuBarExtra {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Text("Instant Hotspot")
                        .font(.headline)
                    Spacer()
                    Circle()
                        .fill(ble.isConnected ? Color.green : Color.secondary)
                        .frame(width: 8, height: 8)
                }

                Group {
                    LabeledRow("BLE", ble.connectionStatus)
                    LabeledRow("Paired", ble.isPaired ? "Yes" : "No")
                    LabeledRow("Hotspot", displayedHotspotLabel)
                    if let joinStatus = wifi.joinStatus {
                        LabeledRow("Mac Wi-Fi", joinStatus)
                    }
                }
                .font(.caption)

                Divider()

                if ble.isPaired && !ble.isAddingDevice {
                    HStack(spacing: 8) {
                        Button("ON") {
                            wifi.clearStatus()
                            ble.sendOn()
                            if wifi.autoConnectEnabled && !wifi.hasSavedCredentials {
                                ble.requestApCreds()
                            }
                        }
                        .disabled(!ble.isConnected || ble.isBusy || wifi.isJoining)

                        Button("OFF") {
                            wifi.cancelJoin()
                            wifi.clearStatus()
                            ble.sendOff()
                        }
                        .disabled(!ble.isConnected || ble.isBusy)

                        Button("Refresh") { ble.sendStatus() }
                            .disabled(!ble.isConnected || ble.isBusy)
                    }
                    .buttonStyle(.borderedProminent)

                    Toggle("Connect this Mac after turning on", isOn: $wifi.autoConnectEnabled)
                        .font(.caption)
                        .onChange(of: wifi.autoConnectEnabled) { _, enabled in
                            if enabled {
                                wifi.requestLocationPermissionIfNeeded()
                                if !wifi.hasSavedCredentials {
                                    wifi.showCredentialEditor = true
                                }
                            } else {
                                wifi.cancelJoin()
                                wifi.clearStatus()
                            }
                        }

                    if wifi.autoConnectEnabled {
                        if wifi.showCredentialEditor || (!wifi.hasSavedCredentials && !ble.isConnected) {
                            VStack(alignment: .leading, spacing: 6) {
                                Text("Hotspot Wi-Fi (manual backup, stored in Keychain):")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                                TextField("Hotspot name (SSID)", text: $wifi.ssidInput)
                                    .textFieldStyle(.roundedBorder)
                                    .font(.caption)
                                SecureField("Password", text: $wifi.passwordInput)
                                    .textFieldStyle(.roundedBorder)
                                    .font(.caption)
                                HStack {
                                    Button("Save") {
                                        wifi.saveCredentials(ssid: wifi.ssidInput, password: wifi.passwordInput)
                                        if wifi.hasSavedCredentials && wifi.joinError == nil {
                                            wifi.passwordInput = ""
                                            wifi.showCredentialEditor = false
                                        }
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .controlSize(.small)
                                    .disabled(wifi.ssidInput.trimmingCharacters(in: .whitespaces).isEmpty)

                                    if wifi.hasSavedCredentials || ble.isConnected {
                                        Button("Cancel") {
                                            wifi.passwordInput = ""
                                            wifi.showCredentialEditor = false
                                        }
                                        .controlSize(.small)
                                    }
                                }
                            }
                        } else {
                            HStack {
                                Text("Hotspot Wi-Fi: \(wifi.savedHint)")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                                Spacer()
                                Button("Sync") {
                                    ble.requestApCreds()
                                }
                                .buttonStyle(.borderless)
                                .font(.caption2)
                                .disabled(!ble.isConnected || ble.isBusy)
                                Button("Edit") {
                                    wifi.showCredentialEditor = true
                                }
                                .buttonStyle(.borderless)
                                .font(.caption2)
                                if wifi.hasSavedCredentials {
                                    Button("Forget") {
                                        wifi.forgetCredentials()
                                        wifi.ssidInput = ""
                                        wifi.passwordInput = ""
                                    }
                                    .buttonStyle(.borderless)
                                    .font(.caption2)
                                }
                            }
                        }

                        if !wifi.locationPermissionGranted {
                            Button("Allow Location for Wi-Fi Scanning") {
                                wifi.requestLocationPermissionIfNeeded()
                            }
                            .font(.caption2)
                            .buttonStyle(.borderless)
                        }
                    }
                } else {
                    Text(ble.isAddingDevice ? "1. Enable Pairing on the new device." : "1. On your phone, tap Enable Pairing (2 min).")
                        .font(.caption)
                    Text("2. Click Pair below, then type the 6-digit code into your device.")
                        .font(.caption)
                    if let code = ble.pairingCode {
                        Text(code)
                            .font(.system(size: 28, weight: .bold, design: .monospaced))
                            .frame(maxWidth: .infinity, alignment: .center)
                            .padding(.vertical, 6)
                            .background(Color.accentColor.opacity(0.12))
                            .cornerRadius(8)
                    }
                    HStack(spacing: 8) {
                        Button(ble.pairingActive ? "Restart Pair" : "Pair") {
                            ble.startPair()
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(!ble.isConnected)
                        if ble.isAddingDevice {
                            Button("Cancel") {
                                ble.cancelAddDevice()
                            }
                        }
                    }
                }

                if !ble.pairedDevices.isEmpty {
                    Divider()
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text("Paired devices")
                                .font(.caption)
                                .fontWeight(.semibold)
                            Spacer()
                            if ble.isAddingDevice {
                                Button("Cancel") { ble.cancelAddDevice() }
                                    .font(.caption2)
                                    .buttonStyle(.borderless)
                            } else {
                                Button("+ Add Device") { ble.startAddDevice() }
                                    .font(.caption2)
                                    .buttonStyle(.borderless)
                            }
                        }
                        ForEach(ble.pairedDevices) { dev in
                            HStack(spacing: 6) {
                                Button {
                                    ble.selectDevice(id: dev.id)
                                } label: {
                                    HStack(spacing: 4) {
                                        Image(systemName: (ble.activeDeviceId == dev.id && !ble.isAddingDevice) ? "checkmark.circle.fill" : "circle")
                                            .font(.caption2)
                                        Text(dev.name)
                                            .font(.caption2)
                                            .lineLimit(1)
                                    }
                                }
                                .buttonStyle(.plain)
                                Spacer()
                                Button("Remove") {
                                    ble.removeDevice(id: dev.id)
                                }
                                .font(.caption2)
                                .foregroundColor(.secondary)
                                .buttonStyle(.borderless)
                            }
                        }
                    }
                } else if ble.isPaired {
                    HStack {
                        Spacer()
                        Button("+ Add Another Device") { ble.startAddDevice() }
                            .font(.caption2)
                            .buttonStyle(.borderless)
                    }
                }

                Divider()

                LabeledRow("Last result", ble.lastResult)
                    .font(.caption2)
                if ble.lastError != "None" {
                    Text("Error: \(ble.lastError)")
                        .font(.caption2)
                        .foregroundColor(.red)
                }
                if let joinError = wifi.joinError {
                    Text("Wi-Fi: \(joinError)")
                        .font(.caption2)
                        .foregroundColor(.red)
                }

                Divider()

                VStack(alignment: .leading, spacing: 2) {
                    Toggle("Clipboard sync (text & images)", isOn: Binding(
                        get: { clipboard.isEnabled },
                        set: { enabled in
                            clipboard.isEnabled = enabled
                            uclipHub.isEnabled = enabled
                        }
                    ))
                    .font(.caption)
                    LabeledRow("Mesh hub", uclipHub.statusText)
                        .font(.caption2)
                        .foregroundColor(.secondary)
                    LabeledRow("BLE fallback", clipboard.statusText)
                        .font(.caption2)
                        .foregroundColor(clipboard.helperStopped ? .orange : .secondary)
                    if let note = clipboard.permissionNote {
                        Text(note)
                            .font(.caption2)
                            .foregroundColor(.secondary)
                    }
                }

                Divider()

                VStack(alignment: .leading, spacing: 2) {
                    Toggle("Remote trackpad & keyboard", isOn: $remoteInput.isEnabled)
                        .font(.caption)
                    if remoteInput.isEnabled {
                        MultiPinchToggleRow(handler: remoteInput.multiPinch)
                        LabeledRow("Input", remoteInput.statusText)
                            .font(.caption2)
                            .foregroundColor(remoteInput.accessibilityGranted ? .secondary : .orange)
                        if !remoteInput.accessibilityGranted {
                            HStack(spacing: 8) {
                                Button("Allow Accessibility Control") {
                                    remoteInput.requestAccessibility()
                                }
                                .font(.caption2)
                                .buttonStyle(.borderless)
                                Button("Reveal in Finder") {
                                    remoteInput.revealAppInFinder()
                                }
                                .font(.caption2)
                                .buttonStyle(.borderless)
                            }
                        }
                    }
                }

                Divider()

                VStack(alignment: .leading, spacing: 2) {
                    Toggle("Phone webcam (OBS feed)", isOn: $webcam.isEnabled)
                        .font(.caption)
                    if webcam.isEnabled {
                        LabeledRow("Webcam", webcam.statusText)
                            .font(.caption2)
                            .foregroundColor(.secondary)
                        LabeledRow("Stream", "\(webcam.videoSizeText) · \(webcam.fpsText)")
                            .font(.caption2)
                            .foregroundColor(.secondary)
                        if webcam.obsConnectedCount > 0 {
                            LabeledRow("OBS", "Connected (\(webcam.obsConnectedCount))")
                                .font(.caption2)
                                .foregroundColor(.green)
                        }
                        HStack(spacing: 8) {
                            if webcam.connectedDeviceName != nil {
                                Button("Stop Webcam") {
                                    webcam.disconnectActiveSession()
                                    if ble.isConnected && !ble.isBusy {
                                        ble.sendStopWebcam()
                                    }
                                }
                                .font(.caption2)
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                            } else {
                                Button("Start Webcam") {
                                    webcamPreview.show()
                                    ble.sendStartWebcam()
                                }
                                .font(.caption2)
                                .buttonStyle(.borderedProminent)
                                .controlSize(.small)
                                .disabled(!ble.isConnected)
                            }
                            Button("Preview") { webcamPreview.show() }
                                .font(.caption2)
                                .buttonStyle(.borderless)
                            Button("Copy OBS URL") { webcam.copyObsStreamURL() }
                                .font(.caption2)
                                .buttonStyle(.borderless)
                            Button("Open OBS") { webcam.openOBS() }
                                .font(.caption2)
                                .buttonStyle(.borderless)
                        }
                    }
                }

                Divider()

                VStack(alignment: .leading, spacing: 2) {
                    Toggle("Phone notifications", isOn: $notifSync.isEnabled)
                        .font(.caption)
                    if notifSync.isEnabled {
                        LabeledRow("Alerts", notifSync.statusText)
                            .font(.caption2)
                            .foregroundColor(notifSync.permissionGranted ? .secondary : .orange)
                        if !notifSync.permissionGranted {
                            Button("Allow Notifications") {
                                notifSync.requestPermissionIfNeeded()
                            }
                            .font(.caption2)
                            .buttonStyle(.borderless)
                        }
                    }
                }

                Divider()

                VStack(alignment: .leading, spacing: 2) {
                    Toggle("Screen mirroring", isOn: $screenMirror.isEnabled)
                        .font(.caption)
                    if screenMirror.isEnabled {
                        if !ble.pairedDevices.isEmpty {
                            HStack {
                                Text("Device")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                                Spacer()
                                Picker("", selection: Binding(
                                    get: { ble.activeDeviceId ?? ble.pairedDevices.first?.id ?? "" },
                                    set: { newId in
                                        guard !newId.isEmpty, newId != ble.activeDeviceId else { return }
                                        if screenMirror.connectedDeviceName != nil {
                                            screenMirror.disconnectActiveSession()
                                            if ble.isConnected && !ble.isBusy {
                                                ble.sendStopMirror()
                                            }
                                        }
                                        ble.selectDevice(id: newId)
                                    }
                                )) {
                                    ForEach(ble.pairedDevices) { dev in
                                        Text(dev.name).tag(dev.id)
                                    }
                                }
                                .labelsHidden()
                                .controlSize(.mini)
                                .frame(width: 120)
                            }
                        }
                        LabeledRow("Mirror", screenMirror.statusText)
                            .font(.caption2)
                            .foregroundColor(.secondary)
                        if screenMirror.videoSizeText != "—" {
                            LabeledRow("Stream", "\(screenMirror.videoSizeText) · \(screenMirror.fpsText)")
                                .font(.caption2)
                                .foregroundColor(.secondary)
                        }
                        HStack(spacing: 8) {
                            if screenMirror.connectedDeviceName != nil {
                                Button("Stop Mirror") {
                                    screenMirror.disconnectActiveSession()
                                    if ble.isConnected && !ble.isBusy {
                                        ble.sendStopMirror()
                                    }
                                }
                                .font(.caption2)
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                            } else {
                                Button("Start Mirror") {
                                    screenMirrorWindow.show()
                                    ble.sendStartMirror()
                                }
                                .font(.caption2)
                                .buttonStyle(.borderedProminent)
                                .controlSize(.small)
                                .disabled(!ble.isConnected)
                            }
                            Button("USB‑C") {
                                screenMirror.enableUsbTunnel()
                                screenMirrorWindow.show()
                            }
                            .font(.caption2)
                            .buttonStyle(.borderless)
                            Button("Window") { screenMirrorWindow.show() }
                                .font(.caption2)
                                .buttonStyle(.borderless)
                        }
                        HStack {
                            Text("Bar reveal delay")
                                .font(.caption2)
                                .foregroundColor(.secondary)
                            Spacer()
                            Picker("", selection: $screenMirror.barRevealDelay) {
                                ForEach(ScreenMirrorReceiver.barRevealDelayOptions, id: \.self) { sec in
                                    Text(sec == 0 ? "Instant" : String(format: "%.2gs", sec)).tag(sec)
                                }
                            }
                            .labelsHidden()
                            .controlSize(.mini)
                            .frame(width: 82)
                        }
                    }
                }

                Divider()

                VStack(alignment: .leading, spacing: 2) {
                    Toggle("Start at login", isOn: Binding(
                        get: { loginItem.isEnabled },
                        set: { loginItem.setEnabled($0) }
                    ))
                    .font(.caption)
                    if let note = loginItem.statusNote {
                        Text(note)
                            .font(.caption2)
                            .foregroundColor(.secondary)
                    }
                }

                Divider()

                HStack {
                    if ble.isPaired && !ble.isAddingDevice {
                        Button("Unpair") { ble.unpair() }
                            .buttonStyle(.borderless)
                            .font(.caption)
                    }
                    Spacer()
                    Button("Quit") { NSApplication.shared.terminate(nil) }
                        .buttonStyle(.borderless)
                        .font(.caption)
                }
            }
            .padding(12)
            .frame(width: 290)
            .onAppear {
                loginItem.refresh()
                clipboard.updatePermissionNote()
                remoteInput.refreshAccessibility()
                remoteInput.refreshLocalAddress()
                if remoteInput.isEnabled && !remoteInput.isListening {
                    remoteInput.start()
                }
            }
        } label: {
            Image(systemName: iconName)
        }
        .menuBarExtraStyle(.window)
    }

    @MainActor
    private static func wireCallbacks(
        ble: BleManager,
        wifi: WifiJoiner,
        clipboard: ClipboardSyncManager,
        uclipHub: UniversalClipboardHub,
        remoteInput: RemoteInputServer,
        webcam: WebcamReceiver,
        webcamPreview: WebcamPreviewWindowController,
        notifSync: NotificationSyncReceiver,
        screenMirror: ScreenMirrorReceiver,
        screenMirrorWindow: ScreenMirrorWindowController
    ) {
        uclipHub.allDeviceKeysProvider = { KeychainStore.allDeviceKeysWithIds() }
        uclipHub.onPasteboardWritten = { clipboard.noteExternalPasteboardWrite() }
        uclipHub.logTrace = { line in ble.logExternalTrace(line) }
        notifSync.allDeviceKeysProvider = { KeychainStore.allDeviceKeysWithIds() }
        notifSync.logTrace = { line in ble.logExternalTrace(line) }
        screenMirror.allDeviceKeysProvider = { KeychainStore.allDeviceKeysWithIds() }
        screenMirror.logTrace = { line in ble.logExternalTrace(line) }
        screenMirror.onDecodedFrame = { pixelBuffer in
            screenMirrorWindow.updateFrame(pixelBuffer)
        }
        screenMirror.onDeviceConnected = {
            screenMirrorWindow.show()
        }
        screenMirrorWindow.onWindowClosed = {
            let stoppedId = screenMirror.disconnectActiveSession()
            if let stoppedId, stoppedId == ble.activeDeviceId, ble.isConnected && !ble.isBusy {
                ble.sendStopMirror()
            }
        }
        webcam.allDeviceKeysProvider = { KeychainStore.allDeviceKeysWithIds() }
        webcam.logTrace = { line in ble.logExternalTrace(line) }
        webcam.onDecodedFrame = { pixelBuffer in
            webcamPreview.updateFrame(pixelBuffer)
        }
        remoteInput.allDeviceKeysProvider = { KeychainStore.allDeviceKeysWithIds() }
        remoteInput.deviceKeyProvider = { KeychainStore.loadDeviceKey() }
        remoteInput.logTrace = { line in ble.logExternalTrace(line) }
        ble.macEndpointProvider = {
            RemoteInputServer.localIPv4Addresses().first.map { ($0, Int(RemoteInputServer.udpPort)) }
        }
        ble.onHotspotConfirmedOn = {
            if wifi.autoConnectEnabled {
                wifi.joinHotspot()
            }
        }
        ble.onJoinMacRequested = {
            wifi.clearStatus()
            if wifi.hasSavedCredentials {
                wifi.joinHotspot(force: true)
            } else {
                wifi.joinStatus = "Refreshing password from phone..."
                ble.requestApCreds()
            }
        }
        ble.onApCredsReceived = { ssid, password in
            let changed = wifi.applySyncedCredentials(ssid: ssid, password: password)
            if wifi.joinStatus == "Refreshing password from phone..." {
                wifi.retryJoinAfterCredsSync(updated: changed)
            }
            return changed
        }
        ble.onApCredsSyncFailed = { err in
            if wifi.joinStatus == "Refreshing password from phone..." {
                wifi.joinStatus = nil
                wifi.joinError = "Could not refresh password from phone (\(err))"
            } else if !wifi.hasSavedCredentials {
                wifi.joinError = "Auto-sync failed (\(err)) — enter Wi-Fi details manually"
                wifi.showCredentialEditor = true
            }
        }
        wifi.onAuthFailureNeedsSync = {
            ble.requestApCreds()
        }

        // Clipboard sync (lower priority than hotspot commands; BLE skips when TCP hub already covers active device).
        clipboard.isHandledByHub = {
            uclipHub.hasConnectedDevice(id: ble.activeDeviceId) || uclipHub.hasAnyConnectedClient()
        }
        clipboard.isTransportConnected = {
            ble.isConnected && ble.isPaired && !uclipHub.hasAnyConnectedClient()
        }
        clipboard.logTrace = { line in ble.logExternalTrace(line) }
        clipboard.onSendClipRequested = { createdAtMs, builder in
            ble.sendEncryptedClip(createdAtMs: createdAtMs) { deviceKey, counterBe, challenge in
                builder(deviceKey, counterBe, challenge)
            }
        }
        ble.onClipEventReceived = { deviceKey, seq, createdAtMs, gcmNonce, ctAndTag in
            clipboard.handleIncomingFromPhone(
                deviceKey: deviceKey,
                seq: seq,
                createdAtMs: createdAtMs,
                gcmNonce: gcmNonce,
                ctAndTag: ctAndTag
            )
        }
        ble.onClipAckReceived = { ok, status in
            clipboard.onOutgoingClipAck(ok: ok, status: status)
        }
        ble.onHelperStoppedChanged = { stopped in
            clipboard.setHelperStopped(stopped)
        }
        ble.onReadyForClipFlush = {
            clipboard.flushPendingIfReady()
        }
    }

    private var displayedHotspotLabel: String {
        if wifi.isJoining {
            return "Connecting..."
        }
        if wifi.joinStatus == "Connected" && ble.hotspotLabel.hasPrefix("ON") {
            return "Connected"
        }
        return ble.hotspotLabel
    }

    private var iconName: String {
        if !ble.isConnected { return "antenna.radiowaves.left.and.right.slash" }
        if wifi.joinStatus == "Connected" { return "wifi" }
        if ble.hotspotLabel.hasPrefix("ON") { return "personalhotspot" }
        return "personalhotspot.circle"
    }
}

@MainActor
private struct MultiPinchToggleRow: View {
    @ObservedObject var handler: MultiPinchGestureHandler

    var body: some View {
        Toggle("3/4-finger spread & pinch (Desktop / Apps)", isOn: $handler.isEnabled)
            .font(.caption2)
    }
}

private struct LabeledRow: View {
    let label: String
    let value: String

    init(_ label: String, _ value: String) {
        self.label = label
        self.value = value
    }

    var body: some View {
        HStack(alignment: .top) {
            Text("\(label):")
                .fontWeight(.semibold)
            Spacer()
            Text(value)
                .multilineTextAlignment(.trailing)
        }
    }
}
