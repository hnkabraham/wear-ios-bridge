import Foundation
import CryptoKit
import Security

class EncryptionManager {
    static let shared = EncryptionManager()
    
    private var privateKey: P256.KeyAgreement.PrivateKey?
    private var publicKey: P256.KeyAgreement.PublicKey?
    private var sharedSecret: SymmetricKey?
    private var sessionKey: SymmetricKey?

    private let keychainService = "com.wearosios.encryption"
    private let privateKeyTag = "private_key"
    private let sessionKeyTag = "session_key"
    
    // Constants for key derivation
    private let salt = "WearOS_iOS_Bridge_Salt".data(using: .utf8)!
    private let info = "Handshake_Session".data(using: .utf8)!
    
    init() {
        if !restoreKeysFromKeychain() {
            generateKeys()
        }
        restoreSessionKey()
    }

    // Expose key state for BLE helpers
    var publicKeyData: Data? {
        getPublicKeyData()
    }

    var encryptionEnabled: Bool {
        hasSharedSecret()
    }
    
    private func generateKeys() {
        self.privateKey = P256.KeyAgreement.PrivateKey()
        self.publicKey = self.privateKey?.publicKey
        if let privateKey {
            persistToKeychain(data: privateKey.rawRepresentation, tag: privateKeyTag)
        }
    }
    
    /// Returns the public key to share with the Watch: the uncompressed 65-byte
    /// SEC1/X9.63 form (0x04 || X || Y), which is what the watch's protocol expects.
    /// (CryptoKit's rawRepresentation is the 64-byte X || Y form without the prefix.)
    func getPublicKeyData() -> Data? {
        return publicKey?.x963Representation
    }

    /// Computes the shared secret using the Watch's public key
    func computeSharedSecret(from remotePublicKeyData: Data) throws {
        guard let privateKey = privateKey else { throw EncryptionError.keysNotGenerated }

        // The watch sends the 65-byte X9.63 form; accept the 64-byte raw form too.
        let remotePublicKey = remotePublicKeyData.count == 65
            ? try P256.KeyAgreement.PublicKey(x963Representation: remotePublicKeyData)
            : try P256.KeyAgreement.PublicKey(rawRepresentation: remotePublicKeyData)
        let sharedSecret = try privateKey.sharedSecretFromKeyAgreement(with: remotePublicKey)
        
        // Derive a symmetric session key from the shared secret
        self.sessionKey = sharedSecret.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: salt,
            sharedInfo: info,
            outputByteCount: 32 // AES-256
        )

        if let sessionKey {
            persistToKeychain(data: Data(sessionKey.withUnsafeBytes { Data($0) }), tag: sessionKeyTag)
        }
        
        AppLogger.success("Shared secret established", category: .encryption)
    }
    
    /// Encrypts data using AES-GCM
    func encrypt(_ data: Data) throws -> Data {
        guard let sessionKey = sessionKey else { throw EncryptionError.noSession }
        
        let sealedBox = try AES.GCM.seal(data, using: sessionKey)
        return sealedBox.combined ?? Data()
    }
    
    /// Decrypts data using AES-GCM
    func decrypt(_ data: Data) throws -> Data {
        guard let sessionKey = sessionKey else { throw EncryptionError.noSession }
        
        let sealedBox = try AES.GCM.SealedBox(combined: data)
        let decryptedData = try AES.GCM.open(sealedBox, using: sessionKey)
        return decryptedData
    }
    
    /// Checks if a shared secret/session key has been established
    func hasSharedSecret() -> Bool {
        return sessionKey != nil
    }

    /// Convenience wrapper used by BLE helpers
    func performKeyExchange(with remotePublicKey: Data) throws {
        try computeSharedSecret(from: remotePublicKey)
    }

    /// Resets the encryption session
    func reset() {
        generateKeys()
        sharedSecret = nil
        sessionKey = nil
        deleteFromKeychain(tag: sessionKeyTag)
    }

    /// Convenience alias used by BLE helpers
    func resetSession() {
        reset()
    }

    // MARK: - Keychain helpers

    private func persistToKeychain(data: Data, tag: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: tag
        ]
        SecItemDelete(query as CFDictionary)

        var addQuery = query
        addQuery[kSecValueData as String] = data
        addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        SecItemAdd(addQuery as CFDictionary, nil)
    }

    private func loadFromKeychain(tag: String) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: tag,
            kSecReturnData as String: true
        ]

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecSuccess, let data = item as? Data {
            return data
        }
        return nil
    }

    private func deleteFromKeychain(tag: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: tag
        ]
        SecItemDelete(query as CFDictionary)
    }

    private func restoreKeysFromKeychain() -> Bool {
        guard let privateData = loadFromKeychain(tag: privateKeyTag) else { return false }
        do {
            let restoredPrivate = try P256.KeyAgreement.PrivateKey(rawRepresentation: privateData)
            self.privateKey = restoredPrivate
            self.publicKey = restoredPrivate.publicKey
            return true
        } catch {
            deleteFromKeychain(tag: privateKeyTag)
            return false
        }
    }

    private func restoreSessionKey() {
        guard let data = loadFromKeychain(tag: sessionKeyTag) else { return }
        self.sessionKey = SymmetricKey(data: data)
    }
}

enum EncryptionError: Error {
    case keysNotGenerated
    case noSession
    case encryptionFailed
    case decryptionFailed
}
