import Foundation
import Security

struct PairedDeviceRecord: Codable, Identifiable, Equatable {
    let id: String          // CBPeripheral.identifier.uuidString
    var name: String
    var counter: UInt64
    var addedAtMs: Int64
}

enum KeychainStore {
    private static let service = "com.instanthotspot.mac"
    private static let keyAccount = "ble_device_key_v1"
    private static let keyAccountPrefixV2 = "ble_device_key_v2_"
    private static let hotspotSsidAccount = "hotspot_ssid_v1"
    private static let hotspotPasswordAccount = "hotspot_password_v1"
    private static let counterDefaultsKey = "ble_cmd_counter_v1"
    private static let devicesDefaultsKey = "ble_paired_devices_v2"
    private static let activeDeviceDefaultsKey = "ble_active_device_id_v2"

    // MARK: - Multi-device BLE keys & independent anti-replay counters

    static func loadPairedDevices() -> [PairedDeviceRecord] {
        guard let data = UserDefaults.standard.data(forKey: devicesDefaultsKey),
              let list = try? JSONDecoder().decode([PairedDeviceRecord].self, from: data)
        else {
            return []
        }
        return list
    }

    private static func savePairedDevices(_ list: [PairedDeviceRecord]) {
        if let data = try? JSONEncoder().encode(list) {
            UserDefaults.standard.set(data, forKey: devicesDefaultsKey)
        }
    }

    static func activeDeviceId() -> String? {
        if let id = UserDefaults.standard.string(forKey: activeDeviceDefaultsKey), !id.isEmpty {
            return id
        }
        return loadPairedDevices().first?.id
    }

    static func setActiveDevice(id: String?) {
        if let id, !id.isEmpty {
            UserDefaults.standard.set(id, forKey: activeDeviceDefaultsKey)
        } else {
            UserDefaults.standard.removeObject(forKey: activeDeviceDefaultsKey)
        }
    }

    static func savePairedDevice(id: String, name: String, key: Data) {
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let displayName = trimmedName.isEmpty ? "Android Device" : trimmedName
        writeItem(data: key, account: keyAccountPrefixV2 + id)
        var list = loadPairedDevices()
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        if let idx = list.firstIndex(where: { $0.id == id }) {
            list[idx].name = displayName
            list[idx].counter = 0
            list[idx].addedAtMs = nowMs
        } else {
            list.append(PairedDeviceRecord(id: id, name: displayName, counter: 0, addedAtMs: nowMs))
        }
        savePairedDevices(list)
        setActiveDevice(id: id)
    }

    static func removePairedDevice(id: String) {
        deleteItem(account: keyAccountPrefixV2 + id)
        var list = loadPairedDevices()
        list.removeAll { $0.id == id }
        savePairedDevices(list)
        if activeDeviceId() == id {
            setActiveDevice(id: list.first?.id)
        }
    }

    static func loadDeviceKey(for id: String) -> Data? {
        guard let data = readItem(account: keyAccountPrefixV2 + id),
              data.count == BleConstants.keyLen
        else {
            return nil
        }
        return data
    }

    static func allDeviceKeysWithIds() -> [(id: String, key: Data)] {
        var result: [(id: String, key: Data)] = []
        for dev in loadPairedDevices() {
            if let key = loadDeviceKey(for: dev.id) {
                result.append((dev.id, key))
            }
        }
        if result.isEmpty, let legacy = loadLegacyDeviceKey() {
            result.append(("legacy", legacy))
        }
        return result
    }

    static func nextCounter(for id: String?) -> UInt64 {
        guard let id, !id.isEmpty, id != "legacy" else {
            return nextCounter()
        }
        var list = loadPairedDevices()
        guard let idx = list.firstIndex(where: { $0.id == id }) else {
            return nextCounter()
        }
        list[idx].counter &+= 1
        let val = list[idx].counter
        savePairedDevices(list)
        return val
    }

    static func loadDeviceKey() -> Data? {
        if let activeId = activeDeviceId(), let key = loadDeviceKey(for: activeId) {
            return key
        }
        return loadLegacyDeviceKey()
    }

    private static func loadLegacyDeviceKey() -> Data? {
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
            if status != errSecItemNotFound {
                print("Keychain readItem account=\(account) OSStatus=\(status)")
            }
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
