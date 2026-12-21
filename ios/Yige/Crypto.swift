import Foundation
import CommonCrypto
import CryptoKit
import Security

enum CryptoError: LocalizedError {
    case failed(String)

    // 关联值是内部细节（状态码/英文原文），只供调试，展示一律中文通用文案。
    var errorDescription: String? { "操作失败，请稍后重试" }
}

/// 与 Python 参考实现字节级一致的加密原语。
enum YigeCrypto {

    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    // MARK: - 对称加密（CommonCrypto）

    private static func crypt(operation: CCOperation, algorithm: CCAlgorithm,
                              options: CCOptions, key: Data, iv: Data?,
                              input: Data) throws -> Data {
        var outLength = 0
        let outCapacity = input.count + kCCBlockSizeAES128 * 2
        var out = Data(count: outCapacity)
        let ivData = iv ?? Data()
        let status = out.withUnsafeMutableBytes { outBuf in
            input.withUnsafeBytes { inBuf in
                key.withUnsafeBytes { keyBuf in
                    ivData.withUnsafeBytes { ivBuf in
                        CCCrypt(operation, algorithm, options,
                                keyBuf.baseAddress, key.count,
                                iv == nil ? nil : ivBuf.baseAddress,
                                inBuf.baseAddress, input.count,
                                outBuf.baseAddress, outCapacity, &outLength)
                    }
                }
            }
        }
        guard status == kCCSuccess else { throw CryptoError.failed("CCCrypt \(status)") }
        out.count = outLength
        return out
    }

    /// 3DES/CBC/PKCS7，IV=66666666，key 取前 24 字节（与参考实现一致）。
    static func tripleDESEncrypt(_ plain: Data, key: String) throws -> Data {
        let keyData = Data(key.utf8.prefix(24))
        return try crypt(operation: CCOperation(kCCEncrypt),
                         algorithm: CCAlgorithm(kCCAlgorithm3DES),
                         options: CCOptions(kCCOptionPKCS7Padding),
                         key: keyData, iv: Data("66666666".utf8), input: plain)
    }

    static func tripleDESDecrypt(_ cipher: Data, key: String) throws -> Data {
        let keyData = Data(key.utf8.prefix(24))
        return try crypt(operation: CCOperation(kCCDecrypt),
                         algorithm: CCAlgorithm(kCCAlgorithm3DES),
                         options: CCOptions(kCCOptionPKCS7Padding),
                         key: keyData, iv: Data("66666666".utf8), input: cipher)
    }

    /// AES-128/ECB/PKCS7。
    static func aesECBEncrypt(_ plain: Data, key: Data) throws -> Data {
        try crypt(operation: CCOperation(kCCEncrypt),
                  algorithm: CCAlgorithm(kCCAlgorithmAES),
                  options: CCOptions(kCCOptionPKCS7Padding | kCCOptionECBMode),
                  key: key, iv: nil, input: plain)
    }

    static func aesECBDecrypt(_ cipher: Data, key: Data) throws -> Data {
        try crypt(operation: CCOperation(kCCDecrypt),
                  algorithm: CCAlgorithm(kCCAlgorithmAES),
                  options: CCOptions(kCCOptionPKCS7Padding | kCCOptionECBMode),
                  key: key, iv: nil, input: cipher)
    }

    // MARK: - RSA-1024

    /// 生成 RSA-1024 密钥对，返回私钥与 SubjectPublicKeyInfo DER 公钥
    /// （与 Python cryptography 的 SubjectPublicKeyInfo 导出一致）。
    static func generateRSAKeyPair() throws -> (privateKey: SecKey, spkiDER: Data) {
        let attrs: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeRSA,
            kSecAttrKeySizeInBits as String: 1024,
        ]
        var error: Unmanaged<CFError>?
        guard let privateKey = SecKeyCreateRandomKey(attrs as CFDictionary, &error),
              let publicKey = SecKeyCopyPublicKey(privateKey) else {
            throw CryptoError.failed("RSA keygen: \(String(describing: error))")
        }
        var exportError: Unmanaged<CFError>?
        guard let pkcs1 = SecKeyCopyExternalRepresentation(publicKey, &exportError) as Data? else {
            throw CryptoError.failed("RSA export: \(String(describing: exportError))")
        }
        return (privateKey, spkiWrap(pkcs1PublicKey: pkcs1))
    }

    /// PKCS#1 RSAPublicKey -> SubjectPublicKeyInfo:
    /// SEQUENCE { SEQUENCE { OID rsaEncryption, NULL }, BIT STRING { pkcs1 } }
    static func spkiWrap(pkcs1PublicKey: Data) -> Data {
        let algorithmID: [UInt8] = [
            0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86,
            0xF7, 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00,
        ]
        var bitString = Data([0x03])
        bitString.append(derLength(pkcs1PublicKey.count + 1))
        bitString.append(0x00) // unused bits
        bitString.append(pkcs1PublicKey)
        var body = Data(algorithmID)
        body.append(bitString)
        var out = Data([0x30])
        out.append(derLength(body.count))
        out.append(body)
        return out
    }

    private static func derLength(_ length: Int) -> Data {
        if length < 0x80 { return Data([UInt8(length)]) }
        var bytes: [UInt8] = []
        var value = length
        while value > 0 {
            bytes.insert(UInt8(value & 0xFF), at: 0)
            value >>= 8
        }
        return Data([UInt8(0x80 | bytes.count)] + bytes)
    }

    /// RSA PKCS1v15 解密（exchangeSecretkey 响应）。
    static func rsaDecrypt(_ cipher: Data, privateKey: SecKey) throws -> Data {
        var error: Unmanaged<CFError>?
        guard let plain = SecKeyCreateDecryptedData(
            privateKey, .rsaEncryptionPKCS1, cipher as CFData, &error) as Data? else {
            throw CryptoError.failed("RSA decrypt: \(String(describing: error))")
        }
        return plain
    }
}
