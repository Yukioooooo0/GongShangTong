import Foundation
import Security

/// 账号凭据存 Keychain（token/session/key/密码不落明文文件）。
enum KeychainStore {
    private static let service = "com.yukioooooo0.yige"
    private static let accountKey = "wanxiao-account"
    private static let leaveKey = "leave-credential"

    // MARK: - 完美校园账号

    static func save(_ account: Account) {
        saveData(try? JSONEncoder().encode(account), key: accountKey)
    }

    static func load() -> Account? {
        guard let data = loadData(key: accountKey) else { return nil }
        return try? JSONDecoder().decode(Account.self, from: data)
    }

    static func clear() {
        clearKey(accountKey)
    }

    // MARK: - 请假平台账号

    static func saveLeaveCredential(_ credential: LeaveCredential) {
        saveData(try? JSONEncoder().encode(credential), key: leaveKey)
    }

    static func loadLeaveCredential() -> LeaveCredential? {
        guard let data = loadData(key: leaveKey) else { return nil }
        return try? JSONDecoder().decode(LeaveCredential.self, from: data)
    }

    static func clearLeaveCredential() {
        clearKey(leaveKey)
    }

    // MARK: - 通用存取

    private static func saveData(_ data: Data?, key: String) {
        guard let data else { return }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
        ]
        SecItemDelete(query as CFDictionary)
        var attrs = query
        attrs[kSecValueData as String] = data
        attrs[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        SecItemAdd(attrs as CFDictionary, nil)
    }

    private static func loadData(key: String) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { return nil }
        return data
    }

    private static func clearKey(_ key: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
        ]
        SecItemDelete(query as CFDictionary)
    }
}
