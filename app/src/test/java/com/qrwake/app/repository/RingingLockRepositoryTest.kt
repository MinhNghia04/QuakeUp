package com.qrwake.app.repository

import com.qrwake.app.data.db.AlarmDao
import com.qrwake.app.data.db.AlarmEntity
import com.qrwake.app.data.db.RingingLockDao
import com.qrwake.app.data.db.RingingLockEntity
import com.qrwake.app.data.db.SessionDao
import com.qrwake.app.data.db.SessionEntity
import com.qrwake.app.data.db.UserDao
import com.qrwake.app.data.db.UserEntity
import com.qrwake.app.data.repository.QrWakeRepository
import com.qrwake.app.domain.model.QrVerificationResult
import com.qrwake.app.domain.model.RepeatDays
import com.qrwake.app.domain.model.RingingLockedException
import com.qrwake.app.domain.security.QrSecretManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end repository tests backed by in-memory fake DAOs (no Android/Room runtime needed).
 */
class RingingLockRepositoryTest {

    // ---------------------------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------------------------

    private class FakeUserDao : UserDao {
        private val users = linkedMapOf<String, UserEntity>()
        private val state = MutableStateFlow<List<UserEntity>>(emptyList())

        override fun observeAll(): Flow<List<UserEntity>> = state

        override fun observeById(userId: String): Flow<UserEntity?> =
            state.map { list -> list.firstOrNull { it.id == userId } }

        override suspend fun getById(userId: String): UserEntity? = users[userId]

        override suspend fun getByNormalizedUsername(normalizedUsername: String): UserEntity? =
            users.values.firstOrNull { it.usernameNormalized == normalizedUsername }

        override suspend fun insert(user: UserEntity) {
            require(!users.containsKey(user.id)) { "duplicate id" }
            require(users.values.none { it.usernameNormalized == user.usernameNormalized }) {
                "duplicate normalized username"
            }
            users[user.id] = user
            publish()
        }

        override suspend fun update(user: UserEntity) {
            if (!users.containsKey(user.id)) return
            users[user.id] = user
            publish()
        }

        override suspend fun deleteById(userId: String) {
            users.remove(userId)
            publish()
        }

        private fun publish() {
            state.value = users.values.toList()
        }

        fun snapshot(): List<UserEntity> = users.values.toList()
    }

    private class FakeAlarmDao : AlarmDao {
        private val alarms = linkedMapOf<Long, AlarmEntity>()
        private var nextId = 1L
        private val state = MutableStateFlow<List<AlarmEntity>>(emptyList())

        override fun observeForUser(userId: String): Flow<List<AlarmEntity>> =
            state.map { list -> list.filter { it.userId == userId } }

        override fun observeAll(): Flow<List<AlarmEntity>> = state

        override suspend fun getById(alarmId: Long): AlarmEntity? = alarms[alarmId]

        override suspend fun getForUser(userId: String): List<AlarmEntity> =
            alarms.values.filter { it.userId == userId }

        override suspend fun getEnabled(): List<AlarmEntity> = alarms.values.filter { it.enabled }

        override suspend fun insert(alarm: AlarmEntity): Long {
            val id = if (alarm.id != 0L) alarm.id else nextId++
            if (id >= nextId) nextId = id + 1
            alarms[id] = alarm.copy(id = id)
            publish()
            return id
        }

        override suspend fun update(alarm: AlarmEntity) {
            alarms[alarm.id] = alarm
            publish()
        }

        override suspend fun deleteById(alarmId: Long) {
            alarms.remove(alarmId)
            publish()
        }

        private fun publish() {
            state.value = alarms.values.toList()
        }

        fun snapshot(): List<AlarmEntity> = alarms.values.toList()
    }

    private class FakeRingingLockDao : RingingLockDao {
        private val state = MutableStateFlow<RingingLockEntity?>(null)

        override fun observe(): Flow<RingingLockEntity?> = state

        override suspend fun get(): RingingLockEntity? = state.value

        override suspend fun upsert(lock: RingingLockEntity) {
            state.value = lock
        }

        override suspend fun clear() {
            state.value = null
        }
    }

    private class FakeSessionDao : SessionDao {
        private val state = MutableStateFlow<SessionEntity?>(null)

        override fun observe(): Flow<SessionEntity?> = state

        override suspend fun get(): SessionEntity? = state.value

        override suspend fun upsert(session: SessionEntity) {
            state.value = session
        }
    }

    private class Fixture {
        val userDao = FakeUserDao()
        val alarmDao = FakeAlarmDao()
        val lockDao = FakeRingingLockDao()
        val sessionDao = FakeSessionDao()
        val repo = QrWakeRepository(userDao, alarmDao, lockDao, sessionDao)
    }

    // ---------------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------------

    @Test
    fun registrationAndLogin_validateInputsCaseInsensitiveUniquenessAndSession() = runTest {
        val f = Fixture()

        assertTrue(f.repo.registerAccount("   ", "1234").isFailure)
        assertTrue(f.repo.registerAccount("Alice", "123").isFailure)

        val alice = f.repo.registerAccount("  Alice  ", "alice-pass").getOrThrow()
        assertEquals("Alice", alice.username)
        assertEquals(alice.id, f.repo.getActiveUser()?.id)
        assertFalse(alice.hasActiveQr)

        // Case-insensitive uniqueness.
        assertTrue(f.repo.registerAccount("alice", "other-pass").isFailure)
        assertTrue(f.repo.registerAccount("ALICE", "other-pass").isFailure)
        assertEquals(1, f.userDao.snapshot().size)

        // Password must never be stored in plaintext.
        val stored = f.userDao.snapshot().single()
        assertNotEquals("alice-pass", stored.passwordHash)
        assertNotEquals("alice-pass", stored.passwordSalt)
        assertFalse(stored.passwordHash.contains("alice-pass"))
        assertEquals("alice", stored.usernameNormalized)

        f.repo.logout().getOrThrow()
        assertNull(f.repo.getActiveUser())
        assertNull(f.repo.observeActiveUser().first())

        assertTrue(f.repo.loginAccount("Alice", "wrong-password").isFailure)
        assertTrue(f.repo.loginAccount("   ", "alice-pass").isFailure)

        val loggedIn = f.repo.loginAccount("  aLiCe ", "alice-pass").getOrThrow()
        assertEquals(alice.id, loggedIn.id)
        assertEquals(alice.id, f.repo.getActiveUser()?.id)
        assertEquals(alice.id, f.repo.observeActiveUser().first()?.id)

        // Anonymous QR generation is rejected.
        f.repo.logout().getOrThrow()
        assertTrue(f.repo.generateNewOneTimeQrForActiveUser().isFailure)
    }

    @Test
    fun generateQr_persistsOnlySaltHashVersionTimestamp_neverPlaintextSecret() = runTest {
        val f = Fixture()
        val alice = f.repo.registerAccount("Alice", "1234").getOrThrow()

        val secret = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        assertEquals(1, secret.keyVersion)
        assertEquals(alice.id, secret.userId)
        assertEquals("Alice", secret.username)
        assertTrue(secret.createdAt > 0L)

        val parsed = QrSecretManager.parsePayload(secret.payload)
        assertNotNull(parsed)
        parsed!!
        assertEquals(alice.id, parsed.userId)
        assertEquals(1, parsed.keyVersion)

        val stored = f.userDao.snapshot().single()
        assertEquals(1, stored.qrKeyVersion)
        assertNotNull(stored.activeQrSalt)
        assertNotNull(stored.activeQrHash)
        assertNotNull(stored.qrCreatedAt)
        assertNotEquals(secret.payload, stored.activeQrHash)
        assertNotEquals(parsed.secret, stored.activeQrHash)
        assertNotEquals(stored.activeQrSalt, stored.activeQrHash)
        assertFalse(stored.activeQrHash!!.contains(parsed.secret))
        assertFalse(stored.activeQrSalt!!.contains(parsed.secret))

        // No persisted column may contain the plaintext QR secret or full payload.
        listOfNotNull(
            stored.id,
            stored.username,
            stored.usernameNormalized,
            stored.passwordSalt,
            stored.passwordHash,
            stored.activeQrSalt,
            stored.activeQrHash
        ).forEach { field ->
            assertFalse(field.contains(parsed.secret))
            assertFalse(field.contains(secret.payload))
        }

        assertTrue(f.repo.getActiveUser()!!.hasActiveQr)
        assertEquals(stored.qrCreatedAt, f.repo.getActiveUser()!!.qrCreatedAt)
    }

    @Test
    fun multiUserAccountBinding_rejectsUserBsQrForUserAsRingingAlarm() = runTest {
        val f = Fixture()

        val alice = f.repo.registerAccount("Alice", "alice-pass").getOrThrow()
        val aliceAlarm = f.repo.createAlarm("Alice wake", 6, 30, RepeatDays.MON).getOrThrow()
        val aliceSecret = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        f.repo.logout().getOrThrow()

        val bob = f.repo.registerAccount("Bob", "bob-pass").getOrThrow()
        val bobSecret = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        f.repo.logout().getOrThrow()

        // Alice is signed in again, then her alarm starts ringing.
        f.repo.loginAccount("alice", "alice-pass").getOrThrow()
        val lock = f.repo.enterRingingLock(aliceAlarm.id, alice.id, aliceAlarm.label)
        assertTrue(lock.isRinging)
        assertEquals(alice.id, lock.userId)

        // Bob's perfectly valid QR must be rejected as WrongAccount for Alice's alarm.
        val verifyResult = f.repo.verifyScannedQrForRingingAlarm(bobSecret.payload)
        assertTrue(verifyResult is QrVerificationResult.WrongAccount)
        verifyResult as QrVerificationResult.WrongAccount
        assertEquals(alice.id, verifyResult.expectedUserId)
        assertEquals(bob.id, verifyResult.scannedUserId)

        val clearResult = f.repo.clearRingingLockByQr(bobSecret.payload)
        assertTrue(clearResult is QrVerificationResult.WrongAccount)
        assertTrue(f.repo.getRingingLock().isRinging)

        // Malformed scan also keeps the lock active.
        assertEquals(QrVerificationResult.MalformedQr, f.repo.clearRingingLockByQr("garbage"))
        assertTrue(f.repo.getRingingLock().isRinging)

        // Alice's own QR unlocks the alarm.
        assertEquals(QrVerificationResult.Valid, f.repo.clearRingingLockByQr(aliceSecret.payload))
        assertFalse(f.repo.getRingingLock().isRinging)
    }

    @Test
    fun rotatingQr_immediatelyInvalidatesOldQr_andRotationIsBlockedWhileRinging() = runTest {
        val f = Fixture()
        val alice = f.repo.registerAccount("Alice", "1234").getOrThrow()
        val alarm = f.repo.createAlarm("Wake", 7, 0, 0).getOrThrow()

        val v1 = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        val v2 = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        assertEquals(1, v1.keyVersion)
        assertEquals(2, v2.keyVersion)
        assertNotEquals(v1.payload, v2.payload)
        assertEquals(2, f.userDao.snapshot().single().qrKeyVersion)

        f.repo.enterRingingLock(alarm.id, alice.id, alarm.label)

        // Old QR is immediately revoked (both verify and clear paths).
        assertEquals(QrVerificationResult.RevokedOrInvalid, f.repo.verifyScannedQrForRingingAlarm(v1.payload))
        assertEquals(QrVerificationResult.RevokedOrInvalid, f.repo.clearRingingLockByQr(v1.payload))
        assertTrue(f.repo.getRingingLock().isRinging)

        // Rotation is blocked while ringing.
        val blockedRotation = f.repo.generateNewOneTimeQrForActiveUser()
        assertTrue(blockedRotation.isFailure)
        assertTrue(blockedRotation.exceptionOrNull() is RingingLockedException)
        assertEquals(2, f.userDao.snapshot().single().qrKeyVersion)

        // Latest QR clears the lock; one-shot alarm is disabled.
        assertEquals(QrVerificationResult.Valid, f.repo.clearRingingLockByQr(v2.payload))
        assertFalse(f.repo.getRingingLock().isRinging)
        assertFalse(f.alarmDao.snapshot().single().enabled)
    }

    @Test
    fun allMutatingOperations_returnRingingLockedExceptionWhileRinging() = runTest {
        val f = Fixture()
        val alice = f.repo.registerAccount("Alice", "alice-pass").getOrThrow()
        val alarm = f.repo.createAlarm("Wake", 7, 15, RepeatDays.MON or RepeatDays.TUE).getOrThrow()
        val secret = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        val hashBefore = f.userDao.snapshot().single().activeQrHash

        f.repo.enterRingingLock(alarm.id, alice.id, alarm.label)
        assertTrue(f.repo.observeRingingLock().first().isRinging)

        val results: List<Pair<String, Result<*>>> = listOf(
            "registerAccount" to f.repo.registerAccount("Mallory", "pass1234"),
            "loginAccount" to f.repo.loginAccount("Alice", "alice-pass"),
            "logout" to f.repo.logout(),
            "createAlarm" to f.repo.createAlarm("Sneaky", 8, 0, 0),
            "updateAlarm" to f.repo.updateAlarm(alarm.copy(label = "Tampered", hour = 9)),
            "setAlarmEnabled" to f.repo.setAlarmEnabled(alarm.id, false),
            "deleteAlarm" to f.repo.deleteAlarm(alarm.id),
            "generateNewOneTimeQrForActiveUser" to f.repo.generateNewOneTimeQrForActiveUser()
        )

        for ((name, result) in results) {
            assertTrue("$name must fail while ringing", result.isFailure)
            val error = result.exceptionOrNull()
            assertTrue(
                "$name must fail with RingingLockedException but was $error",
                error is RingingLockedException
            )
        }

        // No state changed despite all blocked calls.
        assertEquals(1, f.userDao.snapshot().size)
        val storedUser = f.userDao.snapshot().single()
        assertEquals(1, storedUser.qrKeyVersion)
        assertEquals(hashBefore, storedUser.activeQrHash)
        assertEquals(alice.id, f.repo.getActiveUser()?.id)

        val storedAlarm = f.alarmDao.snapshot().single()
        assertEquals("Wake", storedAlarm.label)
        assertEquals(7, storedAlarm.hour)
        assertEquals(15, storedAlarm.minute)
        assertTrue(storedAlarm.enabled)
        assertEquals(RepeatDays.MON or RepeatDays.TUE, storedAlarm.repeatDaysMask)

        assertTrue(f.repo.getRingingLock().isRinging)
        assertEquals(1, secret.keyVersion)
    }

    @Test
    fun validQrClear_reEnablesOperations_andDisablesOnlyOneShotAlarm() = runTest {
        val f = Fixture()
        val alice = f.repo.registerAccount("Alice", "1234").getOrThrow()
        val oneShot = f.repo.createAlarm("One shot", 6, 0, 0).getOrThrow()
        val repeating = f.repo.createAlarm("Repeat", 6, 30, RepeatDays.MON or RepeatDays.WED).getOrThrow()
        val secret1 = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()

        f.repo.enterRingingLock(oneShot.id, alice.id, oneShot.label)
        assertEquals(QrVerificationResult.Valid, f.repo.clearRingingLockByQr(secret1.payload))
        assertFalse(f.repo.getRingingLock().isRinging)
        assertFalse(f.alarmDao.getById(oneShot.id)!!.enabled)

        // Create works again.
        val created = f.repo.createAlarm("Created after unlock", 8, 45, RepeatDays.FRI).getOrThrow()
        assertTrue(created.enabled)
        assertEquals(alice.id, created.userId)

        // Edit works again.
        val updated = f.repo.updateAlarm(created.copy(label = "Edited", hour = 9, minute = 10)).getOrThrow()
        assertEquals("Edited", updated.label)
        assertEquals(9, updated.hour)
        assertEquals(10, updated.minute)
        assertEquals("Edited", f.repo.getAlarmById(created.id)?.label)

        // Toggle works again.
        val toggledOff = f.repo.setAlarmEnabled(created.id, false).getOrThrow()
        assertFalse(toggledOff.enabled)
        val toggledOn = f.repo.setAlarmEnabled(created.id, true).getOrThrow()
        assertTrue(toggledOn.enabled)

        // Delete works again.
        f.repo.deleteAlarm(created.id).getOrThrow()
        assertNull(f.alarmDao.getById(created.id))

        // QR rotation works again.
        val secret2 = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        assertEquals(2, secret2.keyVersion)

        // Ringing a repeating alarm and clearing with latest QR keeps it enabled.
        f.repo.enterRingingLock(repeating.id, alice.id, repeating.label)
        assertEquals(QrVerificationResult.RevokedOrInvalid, f.repo.verifyScannedQrForRingingAlarm(secret1.payload))
        assertEquals(QrVerificationResult.Valid, f.repo.clearRingingLockByQr(secret2.payload))
        assertFalse(f.repo.getRingingLock().isRinging)
        assertTrue(f.alarmDao.getById(repeating.id)!!.enabled)

        // Logout / login work again once unlocked.
        f.repo.logout().getOrThrow()
        assertNull(f.repo.getActiveUser())
        assertTrue(f.repo.loginAccount("ALICE", "1234").isSuccess)
    }

    @Test
    fun emergencyPassword_verifiesRingingLockOwner_andShmupUnlockClearsLock() = runTest {
        val f = Fixture()
        val alice = f.repo.registerAccount("Alice", "alice-1234").getOrThrow()
        val bossAlarm = f.repo.createAlarm("Boss", 5, 0, 0).getOrThrow()

        // Bob is the active account while Alice's alarm is ringing.
        f.repo.logout().getOrThrow()
        f.repo.registerAccount("Bob", "bob-5678").getOrThrow()
        f.repo.enterRingingLock(bossAlarm.id, alice.id, bossAlarm.label)

        assertFalse(f.repo.verifyEmergencyPasswordForRingingAlarm("bob-5678"))
        assertFalse(f.repo.verifyEmergencyPasswordForRingingAlarm("wrong"))
        assertTrue(f.repo.verifyEmergencyPasswordForRingingAlarm("alice-1234"))

        // Unverified shmup victory must fail and leave lock/alarm intact.
        val unverified = f.repo.clearRingingLockByEmergencyShmup(false)
        assertTrue(unverified.isFailure)
        assertTrue(f.repo.getRingingLock().isRinging)
        assertTrue(f.alarmDao.getById(bossAlarm.id)!!.enabled)

        // Verified shmup victory clears lock and disables one-shot alarm.
        f.repo.clearRingingLockByEmergencyShmup(true).getOrThrow()
        assertFalse(f.repo.getRingingLock().isRinging)
        assertFalse(f.alarmDao.getById(bossAlarm.id)!!.enabled)

        // No ringing alarm anymore.
        assertFalse(f.repo.verifyEmergencyPasswordForRingingAlarm("alice-1234"))
        assertTrue(f.repo.clearRingingLockByEmergencyShmup(true).isFailure)
        assertTrue(f.repo.clearRingingLockByEmergencyShmup(false).isFailure)
    }

    @Test
    fun noActiveRingingAlarm_returnsNoActiveRingingAlarm() = runTest {
        val f = Fixture()
        val alice = f.repo.registerAccount("Alice", "1234").getOrThrow()
        val alarm = f.repo.createAlarm("Wake", 7, 0, 0).getOrThrow()
        val secret = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()

        assertFalse(f.repo.getRingingLock().isRinging)
        assertEquals(QrVerificationResult.NoActiveRingingAlarm, f.repo.verifyScannedQrForRingingAlarm(secret.payload))
        assertEquals(QrVerificationResult.NoActiveRingingAlarm, f.repo.clearRingingLockByQr(secret.payload))
        assertFalse(f.repo.verifyEmergencyPasswordForRingingAlarm("1234"))
        assertTrue(f.repo.clearRingingLockByEmergencyShmup(true).isFailure)
        assertTrue(f.repo.clearRingingLockByEmergencyShmup(false).isFailure)

        val lockState = f.repo.enterRingingLock(alarm.id, alice.id, alarm.label)
        assertTrue(lockState.isRinging)
        assertEquals(alice.id, lockState.userId)
        assertEquals(QrVerificationResult.Valid, f.repo.clearRingingLockByQr(secret.payload))
        assertFalse(f.repo.observeRingingLock().first().isRinging)
    }

    @Test
    fun alarmOperations_areScopedToActiveUserAndObserversReflectActiveSession() = runTest {
        val f = Fixture()

        val alice = f.repo.registerAccount("Alice", "1234").getOrThrow()
        val aliceAlarm = f.repo.createAlarm("Alice alarm", 8, 0, 0).getOrThrow()
        f.repo.logout().getOrThrow()

        val bob = f.repo.registerAccount("Bob", "1234").getOrThrow()
        val bobAlarm = f.repo.createAlarm("Bob alarm", 6, 0, 0).getOrThrow()

        assertEquals(listOf(bobAlarm.id), f.repo.observeAlarmsForActiveUser().first().map { it.id })
        assertEquals(2, f.repo.observeAllUsers().first().size)
        assertEquals(bob.id, f.repo.getUserById(bob.id)?.id)
        assertEquals(alice.id, f.repo.getUserById(alice.id)?.id)
        assertEquals(aliceAlarm.label, f.repo.getAlarmById(aliceAlarm.id)?.label)

        // Bob cannot edit/toggle/delete Alice's alarm.
        assertTrue(f.repo.updateAlarm(aliceAlarm.copy(label = "Hijacked")).isFailure)
        assertTrue(f.repo.setAlarmEnabled(aliceAlarm.id, false).isFailure)
        assertTrue(f.repo.deleteAlarm(aliceAlarm.id).isFailure)
        assertEquals("Alice alarm", f.alarmDao.getById(aliceAlarm.id)!!.label)
        assertTrue(f.alarmDao.getById(aliceAlarm.id)!!.enabled)
        assertTrue(f.repo.getEnabledAlarmsForBoot().any { it.id == aliceAlarm.id })
    }

    @Test
    fun secondAlarmCannotDisplaceActiveRingingOwner_andEmergencyChallengeIsRingBound() = runTest {
        var now = 1_000L
        val userDao = FakeUserDao()
        val alarmDao = FakeAlarmDao()
        val lockDao = FakeRingingLockDao()
        val sessionDao = FakeSessionDao()
        val repo = QrWakeRepository(userDao, alarmDao, lockDao, sessionDao, clock = { now })

        val alice = repo.registerAccount("Alice", "alice-pass").getOrThrow()
        val aliceAlarm = repo.createAlarm("Alice Wake", 6, 0, 0).getOrThrow()
        val aliceQr = repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        repo.logout().getOrThrow()

        val bob = repo.registerAccount("Bob", "bob-pass").getOrThrow()
        val bobAlarm = repo.createAlarm("Bob Wake", 6, 1, 0).getOrThrow()
        val bobQr = repo.generateNewOneTimeQrForActiveUser().getOrThrow()

        // Alice's alarm starts ringing at t=1000.
        val firstLock = repo.enterRingingLock(aliceAlarm.id, alice.id, aliceAlarm.label)
        assertEquals(alice.id, firstLock.userId)
        assertEquals(1_000L, firstLock.triggeredAt)

        // Bob's alarm firing while Alice's alarm is active MUST NOT displace Alice's lock!
        now = 2_000L
        val keptLock = repo.enterRingingLock(bobAlarm.id, bob.id, bobAlarm.label)
        assertEquals(alice.id, keptLock.userId)
        assertEquals(aliceAlarm.id, keptLock.alarmId)
        assertEquals(1_000L, keptLock.triggeredAt)

        // Bob's QR still cannot silence Alice's lock.
        assertTrue(repo.clearRingingLockByQr(bobQr.payload) is QrVerificationResult.WrongAccount)

        // Passing passwordVerified=true WITHOUT verifying Alice's password for THIS ring must fail!
        assertTrue(repo.clearRingingLockByEmergencyShmup(passwordVerified = true).isFailure)
        assertTrue(repo.getRingingLock().isRinging)

        // Verifying Alice's password binds the emergency challenge to this ring and allows shmup unlock.
        assertTrue(repo.verifyEmergencyPasswordForRingingAlarm("alice-pass"))
        assertTrue(repo.clearRingingLockByEmergencyShmup(passwordVerified = true).isSuccess)
        assertFalse(repo.getRingingLock().isRinging)

        // Next ring (now Bob's turn at t=3000) cannot reuse Alice's previous emergency verification!
        now = 3_000L
        repo.enterRingingLock(bobAlarm.id, bob.id, bobAlarm.label)
        assertTrue(repo.clearRingingLockByEmergencyShmup(passwordVerified = true).isFailure)
        assertTrue(repo.clearRingingLockByQr(aliceQr.payload) is QrVerificationResult.WrongAccount)
        assertEquals(QrVerificationResult.Valid, repo.clearRingingLockByQr(bobQr.payload))
        assertFalse(repo.getRingingLock().isRinging)
    }
}
