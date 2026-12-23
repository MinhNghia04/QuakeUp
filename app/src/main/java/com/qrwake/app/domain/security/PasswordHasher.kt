package com.qrwake.app.domain.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Offline password hashing using PBKDF2-HMAC-SHA256.
 *
 * Pure JVM implementation (java.util.Base64, no android.util.Base64) so it can be
 * exercised directly by local JVM unit tests and works on API 26+.
 */
object PasswordHasher {
    const val ALGORITHM = "PBKDF2WithHmacSHA256"
    const val ITERATIONS = 100_000
    const val KEY_LENGTH_BITS = 256
    const val SALT_LENGTH_BYTES = 16

    private val secureRandom = SecureRandom()

    fun generateSalt(lengthBytes: Int = SALT_LENGTH_BYTES): ByteArray {
        val salt = ByteArray(lengthBytes)
        secureRandom.nextBytes(salt)
        return salt
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(value: String): ByteArray? =
        try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            null
        }

    fun hash(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_LENGTH_BITS)
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Returns a freshly generated (saltBase64, hashBase64) pair for [password].
     */
    fun hashPassword(password: String): Pair<String, String> {
        val salt = generateSalt()
        val hash = hash(password, salt)
        return encodeBase64(salt) to encodeBase64(hash)
    }

    /**
     * Verifies [password] against stored Base64 salt and hash using constant-time comparison.
     */
    fun verifyPassword(password: String, saltBase64: String, expectedHashBase64: String): Boolean {
        val salt = decodeBase64(saltBase64) ?: return false
        val expected = decodeBase64(expectedHashBase64) ?: return false
        if (salt.isEmpty() || expected.size != KEY_LENGTH_BITS / 8) return false
        val actual = hash(password, salt)
        return MessageDigest.isEqual(actual, expected)
    }

    /**
     * Alias kept for readability at call sites that just ask "does this password verify?".
     */
    fun verify(password: String, saltBase64: String, expectedHashBase64: String): Boolean =
        verifyPassword(password, saltBase64, expectedHashBase64)
}
