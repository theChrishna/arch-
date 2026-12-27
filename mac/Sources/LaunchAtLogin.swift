import Foundation
import ServiceManagement

/// Manages the "Start at login" toggle using SMAppService (macOS 13+).
/// Keeps launch-at-login separate from Bluetooth and hotspot logic.
@MainActor
final class LaunchAtLogin: ObservableObject {
    @Published var isEnabled: Bool = false
    @Published var statusNote: String? = nil

    init() {
        refresh()
    }

    func refresh() {
        let status = SMAppService.mainApp.status
        switch status {
        case .enabled:
            isEnabled = true
            statusNote = nil
        case .requiresApproval:
            isEnabled = false
            statusNote = "Approve in System Settings → General → Login Items"
        case .notRegistered:
            isEnabled = false
            statusNote = nil
        case .notFound:
            isEnabled = false
            statusNote = "Move app to /Applications to enable Start at login"
        @unknown default:
            isEnabled = false
            statusNote = nil
        }
    }

    func setEnabled(_ enabled: Bool) {
        statusNote = nil
        do {
            if enabled {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
        } catch {
            statusNote = "Could not update login item: \(error.localizedDescription)"
        }
        refresh()
    }
}
