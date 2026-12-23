package com.qrwake.app.domain.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Persisted, encrypted representation of an account's home coordinates.
 * Only these Base64 strings are ever written to SQLite; plaintext coordinates stay in RAM.
 */
data class EncryptedLocationBlob(
    val ivBase64: String,
    val ciphertextBase64: String
)

/**
 * Authenticated encryption boundary for home coordinates.
 *
 * Implementations must bind every ciphertext to the owning [userId] via AES-GCM AAD so that a
 * ciphertext stored for one account can never be replayed or swapped onto another account.
 * Implementations must never log plaintext coordinates, IVs or ciphertexts.
 */
interface LocationCipher {
    fun encrypt(userId: String, latitude: Double, longitude: Double): EncryptedLocationBlob
    fun decrypt(userId: String, ivBase64: String, ciphertextBase64: String): Pair<Double, Double>?
}

/**
 * Pure-JVM compatible AES-256-GCM implementation.
 *
 * - 12-byte fresh random IV generated with [SecureRandom] on every encrypt call.
 * - 128-bit authentication tag.
 * - AAD = "quakeup:loc:v1:$userId" (UTF-8) so account binding is cryptographically enforced.
 * - Plaintext = 16 bytes: big-endian IEEE-754 double latitude followed by double longitude.
 */
class AesGcmLocationCipher(
    private val keyProvider: () -> SecretKey
) : LocationCipher {

    private val secureRandom = SecureRandom()

    override fun encrypt(userId: String, latitude: Double, longitude: Double): EncryptedLocationBlob {
        require(userId.isNotBlank()) { "userId must not be blank" }

        val plaintext = ByteBuffer.allocate(PLAINTEXT_LENGTH_BYTES)
            .putDouble(latitude)
            .putDouble(longitude)
            .array()
        val aad = buildAad(userId)
        var iv: ByteArray? = null
        var ciphertext: ByteArray? = null
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Never pass a caller-supplied IV here: Android Keystore keys with
            // setRandomizedEncryptionRequired(true) generate their own hardware-random IV
            // and reject caller IVs with InvalidAlgorithmParameterException.
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
            cipher.updateAAD(aad)
            ciphertext = cipher.doFinal(plaintext)
            iv = cipher.iv
            require(iv != null && iv.size == IV_LENGTH_BYTES) {
                "AES-GCM provider returned invalid IV length"
            }

            return EncryptedLocationBlob(
                ivBase64 = Base64.getEncoder().encodeToString(iv),
                ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext)
            )
        } finally {
            plaintext.fill(0)
            aad.fill(0)
            iv?.fill(0)
            ciphertext?.fill(0)
        }
    }

    override fun decrypt(userId: String, ivBase64: String, ciphertextBase64: String): Pair<Double, Double>? {
        if (userId.isBlank()) return null
        if (ivBase64.isBlank() || ciphertextBase64.isBlank()) return null

        val iv = try {
            Base64.getDecoder().decode(ivBase64)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val ciphertext = try {
            Base64.getDecoder().decode(ciphertextBase64)
        } catch (_: IllegalArgumentException) {
            iv.fill(0)
            return null
        }

        val aad = buildAad(userId)
        var plaintext: ByteArray? = null
        try {
            if (iv.size != IV_LENGTH_BYTES) return null
            if (ciphertext.size != PLAINTEXT_LENGTH_BYTES + TAG_LENGTH_BYTES) return null

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            cipher.updateAAD(aad)
            plaintext = cipher.doFinal(ciphertext)

            if (plaintext.size != PLAINTEXT_LENGTH_BYTES) return null
            val buffer = ByteBuffer.wrap(plaintext)
            val latitude = buffer.double
            val longitude = buffer.double
            if (!latitude.isFinite() || !longitude.isFinite()) return null
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
            return latitude to longitude
        } catch (_: GeneralSecurityException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: RuntimeException) {
            // Android Keystore can throw ProviderException when a key is permanently invalidated.
            return null
        } finally {
            iv.fill(0)
            ciphertext.fill(0)
            aad.fill(0)
            plaintext?.fill(0)
        }
    }

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH_BYTES = 12
        const val TAG_LENGTH_BITS = 128
        const val TAG_LENGTH_BYTES = TAG_LENGTH_BITS / 8
        const val PLAINTEXT_LENGTH_BYTES = 16
        const val KEY_SIZE_BITS = 256
        const val AAD_PREFIX = "quakeup:loc:v1:"

        fun buildAad(userId: String): ByteArray =
            "$AAD_PREFIX$userId".toByteArray(Charsets.UTF_8)
    }
}

/**
 * Factory for the production Android Keystore-backed AES-256-GCM cipher.
 *
 * The key never leaves the Android Keystore (hardware-backed where the device supports it),
 * requires randomized encryption and is restricted to AES/GCM/NoPadding with no padding.
 */
object AndroidKeystoreLocationCipher {
    const val ANDROID_KEYSTORE = "AndroidKeyStore"
    const val KEY_ALIAS = "quakeup_home_location_aes256_v1"
    const val KEY_SIZE_BITS = 256

    fun create(): LocationCipher = AesGcmLocationCipher { getOrCreateKey() }

    @Synchronized
    fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }
}

/**
 * Pure-JVM test helper: random in-memory 256-bit AES key. Never used by production code.
 */
fun inMemoryTestCipher(): LocationCipher {
    val keyBytes = ByteArray(AesGcmLocationCipher.KEY_SIZE_BITS / 8)
    SecureRandom().nextBytes(keyBytes)
    return try {
        val key = SecretKeySpec(keyBytes, "AES")
        AesGcmLocationCipher { key }
    } finally {
        keyBytes.fill(0)
    }
}
