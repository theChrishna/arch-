import Foundation
import Security

enum KeychainStore {
    private static let service = "com.instanthotspot.mac"
    private static let keyAccount = "ble_device_key_v1"
    private static let hotspotSsidAccount = "hotspot_ssid_v1"
    private static let hotspotPasswordAccount = "hotspot_password_v1"
    private static let counterDefaultsKey = "ble_cmd_counter_v1"

    // MARK: - BLE device key

    static func loadDeviceKey() -> Data? {
        guard let data = readItem(account: keyAccount), data.count == BleConstants.keyLen else {
            return nil
        }
        return data
    }

    static func saveDeviceKey(_ key: Data) {
        writeItem(data: key, account: keyAccount)
        UserDefaults.standard.set(0, forKey: counterDefaultsKey)
    }

    static func deleteDeviceKey() {
        deleteItem(account: keyAccount)
    }

    static func nextCounter() -> UInt64 {
        let current = UInt64(max(0, UserDefaults.standard.integer(forKey: counterDefaultsKey)))
        let next = current + 1
        UserDefaults.standard.set(Int(next), forKey: counterDefaultsKey)
        return next
    }

    // MARK: - Hotspot Wi-Fi credentials (never logged)

    static func loadHotspotCredentials() -> (ssid: String, password: String)? {
        guard let ssidData = readItem(account: hotspotSsidAccount),
              let pwdData = readItem(account: hotspotPasswordAccount),
              let ssid = String(data: ssidData, encoding: .utf8), !ssid.isEmpty,
              let password = String(data: pwdData, encoding: .utf8)
        else {
            return nil
        }
        return (ssid, password)
    }

    static func saveHotspotCredentials(ssid: String, password: String) {
        writeItem(data: Data(ssid.utf8), account: hotspotSsidAccount)
        writeItem(data: Data(password.utf8), account: hotspotPasswordAccount)
    }

    static func deleteHotspotCredentials() {
        deleteItem(account: hotspotSsidAccount)
        deleteItem(account: hotspotPasswordAccount)
    }

    // MARK: - Generic helpers

    private static func readItem(account: String) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data else {
            return nil
        }
        return data
    }

    private static func writeItem(data: Data, account: String) {
        deleteItem(account: account)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(query as CFDictionary, nil)
    }

    private static func deleteItem(account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}
