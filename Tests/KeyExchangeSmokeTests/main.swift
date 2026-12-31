import CryptoKit
import Foundation

private func bytes(_ hex: String) -> Data {
    let digits = Array(hex)
    return Data(stride(from: 0, to: digits.count, by: 2).map { UInt8(String(digits[$0...($0 + 1)]), radix: 16)! })
}

// Fixed vector: the watch public key and session key were produced by the Wear OS
// EncryptionManager.kt when given the public key of this (test-only) iPhone private key.
private let phonePrivateKey = try P256.KeyAgreement.PrivateKey(rawRepresentation: Data(repeating: 1, count: 32))
private let watchPublicKey = bytes(
    "048a19955ce6522ecd0478e432fe1fd5c17b77a4349ded0812a43c16f87a848405" +
    "f983b88418b408ecabf89a7a7a3fcb1d209c94ae1090424ed12ffce53a4f3ff5"
)
private let watchSessionKey = bytes("e1c43a8f85d78b2c56f212e5119522ae7dcf90839e3967bb2fde5ac9cfe1bdd8")

// The watch only accepts an uncompressed 65-byte point with the 0x04 prefix.
let sent = EncryptionManager.wireRepresentation(of: phonePrivateKey.publicKey)
precondition(sent.count == 65 && sent.first == 0x04, "iPhone public key is not in the format the watch accepts")

let sessionKey = try EncryptionManager.deriveSessionKey(
    privateKey: phonePrivateKey,
    remotePublicKeyData: watchPublicKey
)
precondition(
    sessionKey.withUnsafeBytes { Data($0) } == watchSessionKey,
    "iPhone and watch derived different session keys"
)

// A key without the prefix is not part of the protocol.
do {
    _ = try EncryptionManager.deriveSessionKey(
        privateKey: phonePrivateKey,
        remotePublicKeyData: watchPublicKey.dropFirst()
    )
    preconditionFailure("A 64-byte key was accepted")
} catch {}

print("Key exchange tests passed")
