package com.myapps.networkmonitor.core.router

import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object HuaweiCrypto {
    private val random = SecureRandom()

    fun randomNonceHex(byteCount: Int = 32): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return bytesToHex(bytes)
    }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(text: String): String =
        bytesToHex(sha256(text.toByteArray(Charsets.UTF_8)))

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    fun pbkdf2HmacSha256(password: String, saltBytes: ByteArray, iterations: Int): ByteArray {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), saltBytes, iterations.coerceAtLeast(1), 256)
        return factory.generateSecret(spec).encoded
    }

    /**
     * Exact port of Huawei HiLink B535 WebUI JS (CryptoJS) SCRAM-SHA256 quirk:
     * `clientKey = HMAC(key = "Client Key", msg = saltedPassword)` (swapped key/msg!)
     */
    fun computeScramClientProofHex(saltedPassword: ByteArray, authMessage: String): String {
        val clientKey = hmacSha256(
            key = "Client Key".toByteArray(Charsets.UTF_8),
            message = saltedPassword,
        )
        val storedKey = sha256(clientKey)
        val clientSignature = hmacSha256(
            key = storedKey,
            message = authMessage.toByteArray(Charsets.UTF_8),
        )
        val proof = ByteArray(clientKey.size) { idx ->
            (clientKey[idx].toInt() xor clientSignature[idx].toInt()).toByte()
        }
        return bytesToHex(proof)
    }

    fun computeScramServerSignatureHex(saltedPassword: ByteArray, authMessage: String): String {
        val serverKey = hmacSha256(
            key = "Server Key".toByteArray(Charsets.UTF_8),
            message = saltedPassword,
        )
        val sig = hmacSha256(
            key = serverKey,
            message = authMessage.toByteArray(Charsets.UTF_8),
        )
        return bytesToHex(sig)
    }

    fun computeLegacyPasswordHash(username: String, password: String, verificationToken: String): String {
        val b64Inner = Base64.getEncoder().encodeToString(sha256Hex(password).toByteArray(Charsets.UTF_8))
        val combined = "$username$b64Inner$verificationToken"
        return Base64.getEncoder().encodeToString(sha256Hex(combined).toByteArray(Charsets.UTF_8))
    }

    fun encryptRsaHex(
        plaintext: String,
        modulusHex: String,
        exponentHex: String,
        useOaep: Boolean = false,
    ): String? = runCatching {
        val modulus = BigInteger(modulusHex.trim(), 16)
        val exponent = BigInteger(exponentHex.trim(), 16)
        val keySpec = RSAPublicKeySpec(modulus, exponent)
        val pubKey = KeyFactory.getInstance("RSA").generatePublic(keySpec)
        val transformation = if (useOaep) {
            "RSA/ECB/OAEPWithSHA-1AndMGF1Padding"
        } else {
            "RSA/ECB/PKCS1Padding"
        }
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.ENCRYPT_MODE, pubKey)
        val bytes = plaintext.toByteArray(Charsets.UTF_8)
        val maxBlockSize = (modulus.bitLength() / 8) - if (useOaep) 42 else 11
        val out = StringBuilder()
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + maxBlockSize.coerceAtLeast(16), bytes.size)
            val encryptedChunk = cipher.doFinal(bytes, offset, end - offset)
            out.append(bytesToHex(encryptedChunk))
            offset = end
        }
        out.toString()
    }.getOrNull()

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
