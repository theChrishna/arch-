import CoreLocation
import CoreWLAN
import Foundation

/// Joins the user's phone hotspot using CoreWLAN and manages macOS Location permission
/// required for Wi-Fi scanning. Never logs the hotspot name (SSID) or password.
@MainActor
final class WifiJoiner: NSObject, ObservableObject, CLLocationManagerDelegate {
    private static let autoConnectKey = "auto_connect_after_on_v1"
    private static let maxJoinDuration: TimeInterval = 20.0
    private static let retryDelaySeconds: TimeInterval = 2.0

    @Published var autoConnectEnabled: Bool {
        didSet {
            UserDefaults.standard.set(autoConnectEnabled, forKey: Self.autoConnectKey)
        }
    }
    @Published var hasSavedCredentials: Bool = false
    @Published var savedHint: String = "Not set"
    @Published var joinStatus: String? = nil
    @Published var joinError: String? = nil
    @Published var isJoining: Bool = false
    @Published var locationPermissionGranted: Bool = false
    @Published var showCredentialEditor: Bool = false
    @Published var ssidInput: String = ""
    @Published var passwordInput: String = ""

    /// Called once when CoreWLAN reports an authentication failure so the app can
    /// pull updated hotspot credentials from the phone and retry joining.
    var onAuthFailureNeedsSync: (() -> Void)?
    private var hasRetriedAfterSync = false

    private let locationManager = CLLocationManager()
    private let workQueue = DispatchQueue(label: "com.instanthotspot.mac.wifi", qos: .userInitiated)
    private var cancelFlag = false
    private var cachedCredentials: (ssid: String, password: String)?

    override init() {
        self.autoConnectEnabled = UserDefaults.standard.bool(forKey: Self.autoConnectKey)
        super.init()
        locationManager.delegate = self
        updateLocationAuthState()
        loadSavedCredentials()
    }

    func loadSavedCredentials() {
        if let creds = KeychainStore.loadHotspotCredentials() {
            cachedCredentials = creds
            hasSavedCredentials = true
            savedHint = "Saved in Keychain"
        } else {
            cachedCredentials = nil
            hasSavedCredentials = false
            savedHint = "Not set"
        }
    }

    func saveCredentials(ssid: String, password: String) {
        let trimmedSsid = ssid.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedSsid.isEmpty else {
            joinError = "Enter your hotspot name"
            return
        }
        guard password.isEmpty || password.count >= 8 else {
            joinError = "Wi-Fi password must be at least 8 characters (or blank for open network)"
            return
        }
        KeychainStore.saveHotspotCredentials(ssid: trimmedSsid, password: password)
        cachedCredentials = (trimmedSsid, password)
        hasSavedCredentials = true
        savedHint = "Saved in Keychain"
        joinError = nil
        requestLocationPermissionIfNeeded()
    }

    /// Updates Keychain only when synced credentials differ from what is already stored.
    /// Never logs SSID or password. Returns true if Keychain was updated.
    @discardableResult
    func applySyncedCredentials(ssid: String, password: String) -> Bool {
        guard !ssid.isEmpty else { return false }
        let current = cachedCredentials ?? KeychainStore.loadHotspotCredentials()
        let changed = (current?.ssid != ssid || current?.password != password)
        if changed {
            KeychainStore.saveHotspotCredentials(ssid: ssid, password: password)
            cachedCredentials = (ssid, password)
        } else if cachedCredentials == nil {
            cachedCredentials = current
        }
        hasSavedCredentials = true
        savedHint = "Synced from phone (in Keychain)"
        showCredentialEditor = false
        joinError = nil
        if autoConnectEnabled {
            requestLocationPermissionIfNeeded()
        }
        return changed
    }

    func retryJoinAfterCredsSync(updated: Bool) {
        if updated && !isJoining {
            hasRetriedAfterSync = true
            joinHotspot(resetRetryFlag: false, force: true)
        } else if !updated && hasRetriedAfterSync {
            joinError = "Could not join hotspot — check saved password"
        }
    }

    func forgetCredentials() {
        KeychainStore.deleteHotspotCredentials()
        cachedCredentials = nil
        hasSavedCredentials = false
        savedHint = "Not set"
        joinStatus = nil
        joinError = nil
    }

    func requestLocationPermissionIfNeeded() {
        let status = locationManager.authorizationStatus
        if status == .notDetermined {
            locationManager.requestWhenInUseAuthorization()
        }
        updateLocationAuthState()
    }

    private func updateLocationAuthState() {
        let status = locationManager.authorizationStatus
        locationPermissionGranted = (status == .authorizedAlways || status == .authorized)
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        Task { @MainActor in
            self.updateLocationAuthState()
        }
    }

    func cancelJoin() {
        cancelFlag = true
        isJoining = false
    }

    func clearStatus() {
        joinStatus = nil
        joinError = nil
    }

    func joinHotspot(resetRetryFlag: Bool = true, force: Bool = false) {
        guard autoConnectEnabled || force else { return }
        guard !isJoining else { return }
        if resetRetryFlag {
            hasRetriedAfterSync = false
        }

        guard let creds = cachedCredentials ?? KeychainStore.loadHotspotCredentials() else {
            joinStatus = nil
            joinError = "Enter your hotspot name and password first"
            return
        }
        cachedCredentials = creds

        updateLocationAuthState()
        if locationManager.authorizationStatus == .notDetermined {
            locationManager.requestWhenInUseAuthorization()
        }

        cancelFlag = false
        isJoining = true
        joinStatus = "Connecting..."
        joinError = nil

        let startedAt = Date()
        let ssid = creds.ssid
        let password = creds.password
        let locAuthDenied = (locationManager.authorizationStatus == .denied || locationManager.authorizationStatus == .restricted)

        if locAuthDenied {
            isJoining = false
            joinStatus = nil
            joinError = "Allow Location Services for Instant Hotspot in System Settings → Privacy & Security → Location Services so macOS can scan for your hotspot."
            return
        }

        attemptJoinLoop(ssid: ssid, password: password, startedAt: startedAt, attempt: 1)
    }

    private func attemptJoinLoop(ssid: String, password: String, startedAt: Date, attempt: Int) {
        guard !cancelFlag else { return }

        let authStatus = locationManager.authorizationStatus
        workQueue.async { [weak self] in
            guard let self else { return }
            let outcome = Self.tryScanAndAssociate(ssid: ssid, password: password)

            Task { @MainActor [weak self] in
                guard let self, !self.cancelFlag else { return }
                switch outcome {
                case .connected:
                    self.isJoining = false
                    self.joinStatus = "Connected"
                    self.joinError = nil
                case .noInterface:
                    self.isJoining = false
                    self.joinStatus = nil
                    self.joinError = "Mac Wi-Fi interface not found or turned off"
                case .wifiPoweredOff:
                    self.isJoining = false
                    self.joinStatus = nil
                    self.joinError = "Turn on Wi-Fi on your Mac to connect"
                case .authFailed(let message):
                    self.isJoining = false
                    if !self.hasRetriedAfterSync, let syncCallback = self.onAuthFailureNeedsSync {
                        self.hasRetriedAfterSync = true
                        self.joinStatus = "Refreshing password from phone..."
                        self.joinError = nil
                        syncCallback()
                    } else {
                        self.joinStatus = nil
                        self.joinError = message
                    }
                case .notFoundOrTransient(let lastMsg):
                    let elapsed = Date().timeIntervalSince(startedAt)
                    if elapsed >= Self.maxJoinDuration {
                        self.isJoining = false
                        self.joinStatus = nil
                        if authStatus == .notDetermined || authStatus == .denied || authStatus == .restricted {
                            self.joinError = "Could not find hotspot. Allow Location Services for Instant Hotspot in System Settings so macOS can scan Wi-Fi."
                        } else {
                            self.joinError = lastMsg ?? "Hotspot not found within 20 s"
                        }
                    } else {
                        DispatchQueue.main.asyncAfter(deadline: .now() + Self.retryDelaySeconds) { [weak self] in
                            self?.attemptJoinLoop(ssid: ssid, password: password, startedAt: startedAt, attempt: attempt + 1)
                        }
                    }
                }
            }
        }
    }

    private enum JoinOutcome {
        case connected
        case noInterface
        case wifiPoweredOff
        case authFailed(String)
        case notFoundOrTransient(String?)
    }

    /// Runs off the main thread. Never logs SSID or password.
    nonisolated private static func tryScanAndAssociate(ssid: String, password: String) -> JoinOutcome {
        guard let iface = CWWiFiClient.shared().interface() else {
            return .noInterface
        }
        if !iface.powerOn() {
            return .wifiPoweredOff
        }
        // If already connected to the target hotspot (requires Location permission to read ssid).
        if iface.ssid() == ssid {
            return .connected
        }
        do {
            let networks = try iface.scanForNetworks(withName: ssid)
            guard let target = networks.max(by: { $0.rssiValue < $1.rssiValue }) else {
                return .notFoundOrTransient("Hotspot not visible yet")
            }
            try iface.associate(to: target, password: password.isEmpty ? nil : password)
            return .connected
        } catch let err as NSError {
            // CoreWLAN auth/password failures (errCode -3905/-3906/-3907 etc.) should stop immediately.
            if err.domain == CWErrorDomain {
                switch err.code {
                case -3924 /* kCWInvalidPMKErr */, -3912 /* kCWChallengeFailureErr */:
                    return .authFailed("Could not join hotspot — check saved password")
                default:
                    return .notFoundOrTransient("Wi-Fi join failed (code \(err.code))")
                }
            }
            return .notFoundOrTransient("Wi-Fi join failed: \(err.localizedDescription)")
        }
    }
}
