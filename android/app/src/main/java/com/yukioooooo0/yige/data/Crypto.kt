package com.yukioooooo0.yige.data

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 与 iOS YigeCrypto / Python 参考实现字节级一致的加密原语（javax.crypto）。
 * 失败一律抛中文 [AppException]，内部细节不进 message、不打日志。
 */
object YigeCrypto {

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

    // ---- 对称加密 ----

    private fun crypt(
        transformation: String,
        mode: Int,
        keyAlgorithm: String,
        key: ByteArray,
        iv: ByteArray?,
        input: ByteArray,
    ): ByteArray = try {
        val cipher = Cipher.getInstance(transformation)
        val keySpec = SecretKeySpec(key, keyAlgorithm)
        if (iv != null) cipher.init(mode, keySpec, IvParameterSpec(iv))
        else cipher.init(mode, keySpec)
        cipher.doFinal(input)
    } catch (e: Exception) {
        throw AppException("操作失败，请稍后重试")
    }

    /** 3DES/CBC/PKCS5（等价 PKCS7），IV=66666666，key 取前 24 字节。 */
    fun tripleDESEncrypt(plain: ByteArray, key: String): ByteArray =
        crypt(
            "DESede/CBC/PKCS5Padding", Cipher.ENCRYPT_MODE, "DESede",
            key.toByteArray(Charsets.UTF_8).copyOf(24),
            "66666666".toByteArray(Charsets.UTF_8), plain,
        )

    fun tripleDESDecrypt(cipher: ByteArray, key: String): ByteArray =
        crypt(
            "DESede/CBC/PKCS5Padding", Cipher.DECRYPT_MODE, "DESede",
            key.toByteArray(Charsets.UTF_8).copyOf(24),
            "66666666".toByteArray(Charsets.UTF_8), cipher,
        )

    /** AES-128/ECB/PKCS5（等价 PKCS7）。 */
    fun aesECBEncrypt(plain: ByteArray, key: ByteArray): ByteArray =
        crypt("AES/ECB/PKCS5Padding", Cipher.ENCRYPT_MODE, "AES", key, null, plain)

    fun aesECBDecrypt(cipher: ByteArray, key: ByteArray): ByteArray =
        crypt("AES/ECB/PKCS5Padding", Cipher.DECRYPT_MODE, "AES", key, null, cipher)

    // ---- RSA-1024 ----

    /**
     * 生成 RSA-1024 密钥对。公钥 [KeyPair.getPublic] 的 encoded 即
     * SubjectPublicKeyInfo DER，与 Python/iOS 导出一致，无需再包装。
     */
    fun generateRSAKeyPair(): KeyPair = try {
        KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
    } catch (e: Exception) {
        throw AppException("操作失败，请稍后重试")
    }

    /** RSA PKCS1v15 解密（exchangeSecretkey 响应）。 */
    fun rsaDecrypt(cipher: ByteArray, privateKey: PrivateKey): ByteArray = try {
        Cipher.getInstance("RSA/ECB/PKCS1Padding").apply {
            init(Cipher.DECRYPT_MODE, privateKey)
        }.doFinal(cipher)
    } catch (e: Exception) {
        throw AppException("操作失败，请稍后重试")
    }
}
