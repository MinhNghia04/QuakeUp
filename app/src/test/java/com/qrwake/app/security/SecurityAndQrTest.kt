package com.qrwake.app.security

import com.qrwake.app.domain.model.QrVerificationResult
import com.qrwake.app.domain.security.PasswordHasher
import com.qrwake.app.domain.security.QrSecretManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class SecurityAndQrTest {

    // ---------------------------------------------------------------------------------------------
    // PasswordHasher
    // ---------------------------------------------------------------------------------------------

    @Test
    fun passwordHasher_usesPbkdf2Sha256WithSalted256BitOutput() {
        assertEquals("PBKDF2WithHmacSHA256", PasswordHasher.ALGORITHM)
        assertEquals(100_000, PasswordHasher.ITERATIONS)
        assertEquals(256, PasswordHasher.KEY_LENGTH_BITS)
        assertEquals(16, PasswordHasher.SALT_LENGTH_BYTES)

        val (saltBase64, hashBase64) = PasswordHasher.hashPassword("correct horse battery staple")
        val saltBytes = Base64.getDecoder().decode(saltBase64)
        val hashBytes = Base64.getDecoder().decode(hashBase64)

        assertEquals(16, saltBytes.size)
        assertEquals(32, hashBytes.size)
        assertTrue(PasswordHasher.verifyPassword("correct horse battery staple", saltBase64, hashBase64))
        assertTrue(PasswordHasher.verify("correct horse battery staple", saltBase64, hashBase64))
        assertFalse(PasswordHasher.verifyPassword("wrong password", saltBase64, hashBase64))
        assertFalse(PasswordHasher.verifyPassword("", saltBase64, hashBase64))
    }

    @Test
    fun passwordHasher_usesFreshRandomSaltPerHash() {
        val first = PasswordHasher.hashPassword("same-password")
        val second = PasswordHasher.hashPassword("same-password")

        assertNotEquals(first.first, second.first)
        assertNotEquals(first.second, second.second)
        assertTrue(PasswordHasher.verifyPassword("same-password", first.first, first.second))
        assertTrue(PasswordHasher.verifyPassword("same-password", second.first, second.second))
        // Cross-salt verification must fail.
        assertFalse(PasswordHasher.verifyPassword("same-password", first.first, second.second))
    }

    @Test
    fun passwordHasher_isDeterministicForSamePasswordAndSalt() {
        val fixedSalt = ByteArray(16) { index -> (index + 1).toByte() }
        val saltBase64 = PasswordHasher.encodeBase64(fixedSalt)

        val hashA = PasswordHasher.hash("1234", fixedSalt)
        val hashB = PasswordHasher.hash("1234", fixedSalt)

        assertEquals(32, hashA.size)
        assertTrue(hashA.contentEquals(hashB))

        val encodedHash = PasswordHasher.encodeBase64(hashA)
        assertTrue(PasswordHasher.verifyPassword("1234", saltBase64, encodedHash))
        assertFalse(PasswordHasher.verifyPassword("12345", saltBase64, encodedHash))
    }

    @Test
    fun passwordHasher_rejectsMalformedStoredBase64() {
        val (saltBase64, hashBase64) = PasswordHasher.hashPassword("1234")

        assertFalse(PasswordHasher.verifyPassword("1234", "!!!not-base64!!!", hashBase64))
        assertFalse(PasswordHasher.verifyPassword("1234", saltBase64, "!!!not-base64!!!"))
        assertFalse(PasswordHasher.verifyPassword("1234", "", hashBase64))
        assertFalse(PasswordHasher.verifyPassword("1234", saltBase64, ""))
    }

    // ---------------------------------------------------------------------------------------------
    // QrSecretManager generation / parsing
    // ---------------------------------------------------------------------------------------------

    @Test
    fun qrSecretManager_generatesCanonicalPayloadAndParsesItStrictly() {
        val material = QrSecretManager.generateKeyMaterial("user-a", 1)

        assertTrue(material.payload.startsWith("qrwake://v1?u=user-a&v=1&s="))
        assertEquals(1, material.keyVersion)

        val parsed = QrSecretManager.parsePayload(material.payload)
        assertNotNull(parsed)
        parsed!!
        assertEquals("user-a", parsed.userId)
        assertEquals(1, parsed.keyVersion)
        assertEquals(43, parsed.secret.length)

        val secretBytes = Base64.getUrlDecoder().decode(parsed.secret)
        assertEquals(32, secretBytes.size)
        assertEquals(parsed.secret, Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes))

        val saltBytes = Base64.getDecoder().decode(material.saltBase64)
        assertEquals(16, saltBytes.size)
        val storedHashBytes = Base64.getDecoder().decode(material.hashBase64)
        assertEquals(32, storedHashBytes.size)

        assertEquals(
            QrVerificationResult.Valid,
            QrSecretManager.verifyPayload(
                material.payload,
                expectedUserId = "user-a",
                expectedVersion = 1,
                storedSaltBase64 = material.saltBase64,
                storedHashBase64 = material.hashBase64
            )
        )
    }

    @Test
    fun qrSecretManager_hashIsSha256OfSaltPlusPayload_andNotPlaintextSecret() {
        val material = QrSecretManager.generateKeyMaterial("user-a", 3)
        val parsed = QrSecretManager.parsePayload(material.payload)!!

        // Anti-cheat invariant: plaintext secret and payload must never equal or appear in the stored hash.
        assertNotEquals(parsed.secret, material.hashBase64)
        assertNotEquals(material.payload, material.hashBase64)
        assertNotEquals(material.saltBase64, material.hashBase64)
        assertFalse(material.hashBase64.contains(parsed.secret))
        assertFalse(material.hashBase64.contains(material.payload))
        assertNotEquals(parsed.secret, material.saltBase64)

        val saltBytes = Base64.getDecoder().decode(material.saltBase64)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(saltBytes)
        digest.update(material.payload.toByteArray(Charsets.UTF_8))
        val expectedHash = Base64.getEncoder().encodeToString(digest.digest())
        assertEquals(expectedHash, material.hashBase64)
        assertEquals(expectedHash, QrSecretManager.computeHashBase64(material.saltBase64, material.payload))
    }

    @Test
    fun qrSecretManager_eachGeneratedKeyIsUnique() {
        val first = QrSecretManager.generateKeyMaterial("user-a", 1)
        val second = QrSecretManager.generateKeyMaterial("user-a", 1)

        assertNotEquals(first.payload, second.payload)
        assertNotEquals(first.saltBase64, second.saltBase64)
        assertNotEquals(first.hashBase64, second.hashBase64)
        assertNotEquals(
            QrSecretManager.parsePayload(first.payload)!!.secret,
            QrSecretManager.parsePayload(second.payload)!!.secret
        )
    }

    // ---------------------------------------------------------------------------------------------
    // QrSecretManager verification outcomes
    // ---------------------------------------------------------------------------------------------

    @Test
    fun qrSecretManager_rejectsOtherAccountsQrWithWrongAccount() {
        val alice = QrSecretManager.generateKeyMaterial("user-alice", 1)
        val bob = QrSecretManager.generateKeyMaterial("user-bob", 1)

        // Bob's valid QR scanned while expected account is Alice.
        val result = QrSecretManager.verifyPayload(
            rawPayload = bob.payload,
            expectedUserId = "user-alice",
            expectedVersion = alice.keyVersion,
            storedSaltBase64 = alice.saltBase64,
            storedHashBase64 = alice.hashBase64
        )
        assertTrue(result is QrVerificationResult.WrongAccount)
        result as QrVerificationResult.WrongAccount
        assertEquals("user-alice", result.expectedUserId)
        assertEquals("user-bob", result.scannedUserId)

        // Even with Bob's own stored material, expected account mismatch still wins.
        val swapped = QrSecretManager.verifyPayload(
            rawPayload = bob.payload,
            expectedUserId = "user-alice",
            expectedVersion = bob.keyVersion,
            storedSaltBase64 = bob.saltBase64,
            storedHashBase64 = bob.hashBase64
        )
        assertTrue(swapped is QrVerificationResult.WrongAccount)

        // Alice's QR is valid for Alice.
        assertEquals(
            QrVerificationResult.Valid,
            QrSecretManager.verifyPayload(
                alice.payload,
                "user-alice",
                alice.keyVersion,
                alice.saltBase64,
                alice.hashBase64
            )
        )
    }

    @Test
    fun qrSecretManager_revokesOldKeyVersionImmediately() {
        val v1 = QrSecretManager.generateKeyMaterial("user-a", 1)
        val v2 = QrSecretManager.generateKeyMaterial("user-a", 2)

        // Old payload against the newly stored material/version.
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(v1.payload, "user-a", 2, v2.saltBase64, v2.hashBase64)
        )
        // Old payload with expected version 1 but rotated hash still fails.
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(v1.payload, "user-a", 1, v2.saltBase64, v2.hashBase64)
        )
        // New payload is valid.
        assertEquals(
            QrVerificationResult.Valid,
            QrSecretManager.verifyPayload(v2.payload, "user-a", 2, v2.saltBase64, v2.hashBase64)
        )
    }

    @Test
    fun qrSecretManager_rejectsTamperedPayloadAndMissingStoredMaterial() {
        val material = QrSecretManager.generateKeyMaterial("user-a", 1)
        val parsed = QrSecretManager.parsePayload(material.payload)!!

        // Tamper with the random secret while keeping valid payload syntax.
        val originalSecret = parsed.secret
        val replacement = if (originalSecret[0] != 'A') 'A' else 'B'
        val tamperedSecret = replacement + originalSecret.substring(1)
        val tamperedPayload = "qrwake://v1?u=user-a&v=1&s=$tamperedSecret"
        assertNotNull(QrSecretManager.parsePayload(tamperedPayload))
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(
                tamperedPayload,
                "user-a",
                1,
                material.saltBase64,
                material.hashBase64
            )
        )

        // Tamper with the stored hash.
        val wrongHash = QrSecretManager.generateKeyMaterial("user-a", 1).hashBase64
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(
                material.payload,
                "user-a",
                1,
                material.saltBase64,
                wrongHash
            )
        )

        // Missing / blank stored verification data.
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(material.payload, "user-a", 1, null, material.hashBase64)
        )
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(material.payload, "user-a", 1, material.saltBase64, null)
        )
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(material.payload, "user-a", 1, "   ", material.hashBase64)
        )
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(material.payload, "user-a", 1, "not-base64!!", material.hashBase64)
        )
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(material.payload, "user-a", 1, material.saltBase64, "not-base64!!")
        )
        // Stored salt/hash with unexpected decoded length.
        assertEquals(
            QrVerificationResult.RevokedOrInvalid,
            QrSecretManager.verifyPayload(
                material.payload,
                "user-a",
                1,
                Base64.getEncoder().encodeToString(ByteArray(8)),
                material.hashBase64
            )
        )
    }

    @Test
    fun qrSecretManager_rejectsMalformedPayloads() {
        val material = QrSecretManager.generateKeyMaterial("user-a", 1)
        val secret = QrSecretManager.parsePayload(material.payload)!!.secret

        val malformed = listOf(
            "",
            "   ",
            "not-a-qr-code",
            "qrwake://v1",
            "https://example.com/?u=user-a&v=1&s=$secret",
            "qrwake://v2?u=user-a&v=1&s=$secret",
            "qrwake://v1?u=user-a&v=1",
            "qrwake://v1?u=user-a&s=$secret&v=1",
            "qrwake://v1?u=user-a&v=abc&s=$secret",
            "qrwake://v1?u=user-a&v=0&s=$secret",
            "qrwake://v1?u=user-a&v=-1&s=$secret",
            "qrwake://v1?u=user-a&v=01&s=$secret",
            "qrwake://v1?u=user-a&v=1&s=${secret.dropLast(1)}",
            "qrwake://v1?u=user-a&v=1&s=${secret}=",
            "qrwake://v1?u=user-a&v=1&s=${secret}A",
            "qrwake://v1?u=user-a&v=1&s=$secret&extra=1",
            "qrwake://v1?u=&v=1&s=$secret",
            "qrwake://v1?u=user-a&v=1&s=$secret\n",
            " $material.payload",
            "${material.payload} ",
            "QRWAKE://v1?u=user-a&v=1&s=$secret"
        )

        for (raw in malformed) {
            assertNull("Expected parsePayload to reject: [$raw]", QrSecretManager.parsePayload(raw))
            assertEquals(
                "Expected MalformedQr for: [$raw]",
                QrVerificationResult.MalformedQr,
                QrSecretManager.verifyPayload(
                    raw,
                    expectedUserId = "user-a",
                    expectedVersion = 1,
                    storedSaltBase64 = material.saltBase64,
                    storedHashBase64 = material.hashBase64
                )
            )
        }
    }
}
