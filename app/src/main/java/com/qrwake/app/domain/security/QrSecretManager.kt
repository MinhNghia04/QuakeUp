package com.qrwake.app.domain.security

import com.qrwake.app.domain.model.QrVerificationResult
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Parsed representation of a scanned QR payload.
 * [secret] is the transient random token embedded in the QR image; it is never persisted.
 */
data class ParsedQrPayload(
    val userId: String,
    val keyVersion: Int,
    val secret: String
)

/**
 * Material for a newly generated one-time QR key.
 * Only [saltBase64], [hashBase64] and [keyVersion] may ever be persisted.
 * [payload] is transient (RAM only) and must be shown/exported exactly once.
 */
data class QrKeyMaterial(
    val payload: String,
    val saltBase64: String,
    val hashBase64: String,
    val keyVersion: Int
)

/**
 * Generates and verifies QRWake v1 unlock payloads.
 *
 * Payload format: qrwake://v1?u=<userId>&v=<keyVersion>&s=<base64url-32-random-bytes>
 * Stored verification data: per-key random 16-byte salt + SHA-256(saltBytes + payloadUtf8Bytes).
 *
 * Anti-cheat invariant: the plaintext QR secret is NEVER stored in SQLite or preferences.
 * Pure JVM string/Base64 parsing (no android.net.Uri) so JVM unit tests run cleanly.
 */
object QrSecretManager {
    const val SCHEME = "qrwake://v1"
    const val SECRET_LENGTH_BYTES = 32
    const val SALT_LENGTH_BYTES = 16
    const val SALT_BASE64_LENGTH = 24 // 16 bytes -> 24 standard base64 chars with padding
    const val HASH_LENGTH_BYTES = 32
    const val SECRET_BASE64URL_LENGTH = 43 // 32 bytes -> 43 unpadded base64url chars

    private const val PAYLOAD_PATTERN =
        "^qrwake://v1\\?u=([A-Za-z0-9._~-]+)&v=([0-9]+)&s=([A-Za-z0-9_-]+)$"

    private val payloadRegex = Regex(PAYLOAD_PATTERN)
    private val secureRandom = SecureRandom()
    private val urlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder: Base64.Decoder = Base64.getUrlDecoder()

    fun generateKeyMaterial(userId: String, keyVersion: Int): QrKeyMaterial {
        require(userId.isNotBlank()) { "userId must not be blank" }
        require(keyVersion >= 1) { "keyVersion must be >= 1" }

        val secretBytes = ByteArray(SECRET_LENGTH_BYTES)
        secureRandom.nextBytes(secretBytes)
        val secret = urlEncoder.encodeToString(secretBytes)
        val payload = buildPayload(userId, keyVersion, secret)

        val saltBytes = ByteArray(SALT_LENGTH_BYTES)
        secureRandom.nextBytes(saltBytes)
        val saltBase64 = Base64.getEncoder().encodeToString(saltBytes)
        val hashBase64 = computeHashBase64(saltBase64, payload)

        return QrKeyMaterial(
            payload = payload,
            saltBase64 = saltBase64,
            hashBase64 = hashBase64,
            keyVersion = keyVersion
        )
    }

    fun buildPayload(userId: String, keyVersion: Int, secretBase64Url: String): String =
        "$SCHEME?u=$userId&v=$keyVersion&s=$secretBase64Url"

    /**
     * Computes Base64(SHA-256(saltBytes + payloadUtf8Bytes)).
     * Throws IllegalArgumentException if [saltBase64] is not valid Base64.
     */
    fun computeHashBase64(saltBase64: String, payload: String): String {
        val saltBytes = Base64.getDecoder().decode(saltBase64)
        return Base64.getEncoder().encodeToString(sha256(saltBytes, payload.toByteArray(Charsets.UTF_8)))
    }

    private fun sha256(saltBytes: ByteArray, payloadBytes: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(saltBytes)
        digest.update(payloadBytes)
        return digest.digest()
    }

    /**
     * Strictly parses a raw scanned payload. Returns null for anything that is not a canonical
     * qrwake://v1 payload with a 32-byte base64url secret.
     */
    fun parsePayload(raw: String): ParsedQrPayload? {
        val match = payloadRegex.matchEntire(raw) ?: return null
        val userId = match.groupValues[1]
        val versionText = match.groupValues[2]
        val secret = match.groupValues[3]

        if (userId.isBlank()) return null

        val keyVersion = versionText.toIntOrNull() ?: return null
        if (keyVersion < 1) return null
        // Reject non-canonical versions such as "01" or "0001".
        if (keyVersion.toString() != versionText) return null

        if (secret.length != SECRET_BASE64URL_LENGTH) return null
        val secretBytes = try {
            urlDecoder.decode(secret)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (secretBytes.size != SECRET_LENGTH_BYTES) return null
        // Reject non-canonical trailing bits / alternate encodings.
        if (urlEncoder.encodeToString(secretBytes) != secret) return null

        return ParsedQrPayload(userId = userId, keyVersion = keyVersion, secret = secret)
    }

    /**
     * Verifies a scanned payload against the expected account, key version and stored
     * salt/hash material. The plaintext secret never needs to be stored for verification.
     */
    fun verifyPayload(
        rawPayload: String,
        expectedUserId: String,
        expectedVersion: Int,
        storedSaltBase64: String?,
        storedHashBase64: String?
    ): QrVerificationResult {
        val parsed = parsePayload(rawPayload) ?: return QrVerificationResult.MalformedQr

        if (parsed.userId != expectedUserId) {
            return QrVerificationResult.WrongAccount(
                expectedUserId = expectedUserId,
                scannedUserId = parsed.userId
            )
        }

        if (storedSaltBase64.isNullOrBlank() || storedHashBase64.isNullOrBlank()) {
            return QrVerificationResult.RevokedOrInvalid
        }
        if (parsed.keyVersion != expectedVersion) {
            return QrVerificationResult.RevokedOrInvalid
        }

        val saltBytes = try {
            Base64.getDecoder().decode(storedSaltBase64)
        } catch (_: IllegalArgumentException) {
            return QrVerificationResult.RevokedOrInvalid
        }
        val expectedHash = try {
            Base64.getDecoder().decode(storedHashBase64)
        } catch (_: IllegalArgumentException) {
            return QrVerificationResult.RevokedOrInvalid
        }
        if (saltBytes.size != SALT_LENGTH_BYTES || expectedHash.size != HASH_LENGTH_BYTES) {
            return QrVerificationResult.RevokedOrInvalid
        }

        val actualHash = sha256(saltBytes, rawPayload.toByteArray(Charsets.UTF_8))
        if (!MessageDigest.isEqual(actualHash, expectedHash)) {
            return QrVerificationResult.RevokedOrInvalid
        }
        return QrVerificationResult.Valid
    }
}
