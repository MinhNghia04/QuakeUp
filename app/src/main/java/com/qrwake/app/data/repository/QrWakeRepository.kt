package com.qrwake.app.data.repository

import com.qrwake.app.data.db.AlarmDao
import com.qrwake.app.data.db.AlarmEntity
import com.qrwake.app.data.db.AppDatabase
import com.qrwake.app.data.db.RingingLockDao
import com.qrwake.app.data.db.RingingLockEntity
import com.qrwake.app.data.db.SessionDao
import com.qrwake.app.data.db.SessionEntity
import com.qrwake.app.data.db.UserDao
import com.qrwake.app.data.db.UserEntity
import com.qrwake.app.data.db.toDomain
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.AppRepository
import com.qrwake.app.domain.model.OneTimeQrSecret
import com.qrwake.app.domain.model.QrVerificationResult
import com.qrwake.app.domain.model.RingingLockState
import com.qrwake.app.domain.model.RingingLockedException
import com.qrwake.app.domain.model.UserAccount
import com.qrwake.app.domain.security.PasswordHasher
import com.qrwake.app.domain.security.QrSecretManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.UUID

/**
 * Room-backed implementation of [AppRepository].
 *
 * Invariants enforced here:
 *  - While the persistent ringing lock is active, every mutating account/alarm/QR operation fails
 *    with [RingingLockedException].
 *  - QR verification always checks against the owner of the ringing alarm, never merely the
 *    currently signed-in account.
 *  - Only QR salt/hash/version/timestamp are persisted; the plaintext one-time secret is returned
 *    transiently from [generateNewOneTimeQrForActiveUser] and never written to the database.
 */
class QrWakeRepository(
    private val userDao: UserDao,
    private val alarmDao: AlarmDao,
    private val ringingLockDao: RingingLockDao,
    private val sessionDao: SessionDao,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) : AppRepository {

    // Serializes check-then-write mutations, QR key version increments, and ringing-lock transitions.
    private val stateMutex = Mutex()
    private var verifiedEmergencyLockTimestamp: Long? = null
    private var verifiedEmergencyLockUserId: String? = null

    // ---------------------------------------------------------------------------------------------
    // Observers / getters
    // ---------------------------------------------------------------------------------------------

    override fun observeActiveUser(): Flow<UserAccount?> =
        combine(sessionDao.observe(), userDao.observeAll()) { session, users ->
            val activeId = session?.activeUserId
            if (activeId == null) {
                null
            } else {
                users.firstOrNull { it.id == activeId }?.toDomain()
            }
        }

    override fun observeAllUsers(): Flow<List<UserAccount>> =
        userDao.observeAll().map { users -> users.map { it.toDomain() } }

    override fun observeAlarmsForActiveUser(): Flow<List<AlarmItem>> =
        combine(sessionDao.observe(), alarmDao.observeAll()) { session, alarms ->
            val activeId = session?.activeUserId
            if (activeId == null) {
                emptyList()
            } else {
                alarms
                    .asSequence()
                    .filter { it.userId == activeId }
                    .sortedWith(
                        compareBy<AlarmEntity> { it.hour }
                            .thenBy { it.minute }
                            .thenBy { it.createdAt }
                    )
                    .map { it.toDomain() }
                    .toList()
            }
        }

    override fun observeRingingLock(): Flow<RingingLockState> =
        ringingLockDao.observe().map { entity ->
            (entity ?: RingingLockEntity()).toDomain()
        }

    override suspend fun getActiveUser(): UserAccount? = getActiveUserEntity()?.toDomain()

    override suspend fun getUserById(userId: String): UserAccount? =
        userDao.getById(userId)?.toDomain()

    override suspend fun getAlarmById(alarmId: Long): AlarmItem? =
        alarmDao.getById(alarmId)?.toDomain()

    override suspend fun getEnabledAlarmsForBoot(): List<AlarmItem> =
        alarmDao.getEnabled().map { it.toDomain() }

    override suspend fun getRingingLock(): RingingLockState =
        (ringingLockDao.get() ?: RingingLockEntity()).toDomain()

    // ---------------------------------------------------------------------------------------------
    // Account management
    // ---------------------------------------------------------------------------------------------

    override suspend fun registerAccount(username: String, password: String): Result<UserAccount> =
        stateMutex.withLock {
            if (isRinging()) return@withLock Result.failure(RingingLockedException())

            val trimmedUsername = username.trim()
            if (trimmedUsername.isBlank()) {
                return@withLock Result.failure(IllegalArgumentException("Username must not be blank"))
            }
            if (password.length < MIN_PASSWORD_LENGTH) {
                return@withLock Result.failure(
                    IllegalArgumentException("Password must be at least $MIN_PASSWORD_LENGTH characters")
                )
            }

            val normalized = normalizeUsername(trimmedUsername)
            try {
                if (userDao.getByNormalizedUsername(normalized) != null) {
                    return@withLock Result.failure(IllegalArgumentException("Username is already taken"))
                }

                val (saltBase64, hashBase64) = PasswordHasher.hashPassword(password)
                val now = clock()
                val user = UserEntity(
                    id = idGenerator(),
                    username = trimmedUsername,
                    usernameNormalized = normalized,
                    passwordSalt = saltBase64,
                    passwordHash = hashBase64,
                    activeQrSalt = null,
                    activeQrHash = null,
                    qrKeyVersion = 0,
                    qrCreatedAt = null,
                    createdAt = now
                )
                userDao.insert(user)
                sessionDao.upsert(SessionEntity(singletonId = SINGLETON_ID, activeUserId = user.id))
                Result.success(user.toDomain())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    override suspend fun loginAccount(username: String, password: String): Result<UserAccount> =
        stateMutex.withLock {
            if (isRinging()) return@withLock Result.failure(RingingLockedException())

            val normalized = normalizeUsername(username)
            if (normalized.isBlank()) {
                return@withLock Result.failure(IllegalArgumentException("Invalid username or password"))
            }

            try {
                val user = userDao.getByNormalizedUsername(normalized)
                    ?: return@withLock Result.failure(IllegalArgumentException("Invalid username or password"))

                if (!PasswordHasher.verifyPassword(password, user.passwordSalt, user.passwordHash)) {
                    return@withLock Result.failure(IllegalArgumentException("Invalid username or password"))
                }

                sessionDao.upsert(SessionEntity(singletonId = SINGLETON_ID, activeUserId = user.id))
                Result.success(user.toDomain())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    override suspend fun logout(): Result<Unit> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        try {
            sessionDao.upsert(SessionEntity(singletonId = SINGLETON_ID, activeUserId = null))
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Alarm management
    // ---------------------------------------------------------------------------------------------

    override suspend fun createAlarm(
        label: String,
        hour: Int,
        minute: Int,
        repeatDaysMask: Int,
        enabled: Boolean
    ): Result<AlarmItem> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        if (hour !in 0..23) {
            return@withLock Result.failure(IllegalArgumentException("Hour must be between 0 and 23"))
        }
        if (minute !in 0..59) {
            return@withLock Result.failure(IllegalArgumentException("Minute must be between 0 and 59"))
        }
        if (repeatDaysMask and REPEAT_MASK.inv() != 0) {
            return@withLock Result.failure(IllegalArgumentException("Invalid repeat days mask"))
        }

        val activeUser = getActiveUserEntity()
            ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))

        try {
            val now = clock()
            val entity = AlarmEntity(
                id = 0L,
                userId = activeUser.id,
                label = label.trim().ifBlank { DEFAULT_ALARM_LABEL },
                hour = hour,
                minute = minute,
                repeatDaysMask = repeatDaysMask,
                enabled = enabled,
                createdAt = now,
                updatedAt = now
            )
            val newId = alarmDao.insert(entity)
            Result.success(entity.copy(id = newId).toDomain())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun updateAlarm(alarm: AlarmItem): Result<AlarmItem> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        if (alarm.hour !in 0..23) {
            return@withLock Result.failure(IllegalArgumentException("Hour must be between 0 and 23"))
        }
        if (alarm.minute !in 0..59) {
            return@withLock Result.failure(IllegalArgumentException("Minute must be between 0 and 59"))
        }
        if (alarm.repeatDaysMask and REPEAT_MASK.inv() != 0) {
            return@withLock Result.failure(IllegalArgumentException("Invalid repeat days mask"))
        }

        val activeUser = getActiveUserEntity()
            ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))
        if (alarm.userId != activeUser.id) {
            return@withLock Result.failure(IllegalArgumentException("Alarm does not belong to the active account"))
        }

        try {
            val existing = alarmDao.getById(alarm.id)
                ?: return@withLock Result.failure(IllegalArgumentException("Alarm not found"))
            if (existing.userId != activeUser.id) {
                return@withLock Result.failure(IllegalArgumentException("Alarm does not belong to the active account"))
            }

            val updated = existing.copy(
                label = alarm.label.trim().ifBlank { existing.label },
                hour = alarm.hour,
                minute = alarm.minute,
                repeatDaysMask = alarm.repeatDaysMask,
                enabled = alarm.enabled,
                updatedAt = clock()
            )
            alarmDao.update(updated)
            Result.success(updated.toDomain())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun setAlarmEnabled(alarmId: Long, enabled: Boolean): Result<AlarmItem> =
        stateMutex.withLock {
            if (isRinging()) return@withLock Result.failure(RingingLockedException())

            val activeUser = getActiveUserEntity()
                ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))

            try {
                val existing = alarmDao.getById(alarmId)
                    ?: return@withLock Result.failure(IllegalArgumentException("Alarm not found"))
                if (existing.userId != activeUser.id) {
                    return@withLock Result.failure(IllegalArgumentException("Alarm does not belong to the active account"))
                }

                val updated = existing.copy(enabled = enabled, updatedAt = clock())
                alarmDao.update(updated)
                Result.success(updated.toDomain())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    override suspend fun deleteAlarm(alarmId: Long): Result<Unit> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        val activeUser = getActiveUserEntity()
            ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))

        try {
            val existing = alarmDao.getById(alarmId)
                ?: return@withLock Result.failure(IllegalArgumentException("Alarm not found"))
            if (existing.userId != activeUser.id) {
                return@withLock Result.failure(IllegalArgumentException("Alarm does not belong to the active account"))
            }

            alarmDao.deleteById(alarmId)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // One-time QR key generation
    // ---------------------------------------------------------------------------------------------

    override suspend fun generateNewOneTimeQrForActiveUser(): Result<OneTimeQrSecret> =
        stateMutex.withLock {
            if (isRinging()) return@withLock Result.failure(RingingLockedException())

            val activeUser = getActiveUserEntity()
                ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))

            try {
                val newVersion = if (activeUser.qrKeyVersion < 0) 1 else activeUser.qrKeyVersion + 1
                val material = QrSecretManager.generateKeyMaterial(activeUser.id, newVersion)
                val now = clock()

                // Persist ONLY salt/hash/version/timestamp. The plaintext secret stays transient.
                val updated = activeUser.copy(
                    qrKeyVersion = newVersion,
                    activeQrSalt = material.saltBase64,
                    activeQrHash = material.hashBase64,
                    qrCreatedAt = now
                )
                userDao.update(updated)

                Result.success(
                    OneTimeQrSecret(
                        userId = activeUser.id,
                        username = activeUser.username,
                        keyVersion = newVersion,
                        payload = material.payload,
                        createdAt = now
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    // ---------------------------------------------------------------------------------------------
    // Ringing lock + unlock verification
    // ---------------------------------------------------------------------------------------------

    override suspend fun enterRingingLock(
        alarmId: Long,
        userId: String,
        alarmLabel: String
    ): RingingLockState = stateMutex.withLock {
        // Never allow a second alarm or duplicate test ring to displace an active ringing lock.
        val existing = ringingLockDao.get()
        if (existing != null && existing.isRinging) {
            return@withLock existing.toDomain()
        }

        verifiedEmergencyLockTimestamp = null
        verifiedEmergencyLockUserId = null

        val lock = RingingLockEntity(
            singletonId = SINGLETON_ID,
            isRinging = true,
            alarmId = alarmId,
            userId = userId,
            alarmLabel = alarmLabel,
            triggeredAt = clock()
        )
        ringingLockDao.upsert(lock)
        lock.toDomain()
    }

    override suspend fun verifyScannedQrForRingingAlarm(rawPayload: String): QrVerificationResult =
        stateMutex.withLock {
            verifyScannedQrLocked(rawPayload)
        }

    override suspend fun clearRingingLockByQr(rawPayload: String): QrVerificationResult =
        stateMutex.withLock {
            val lock = ringingLockDao.get()
            if (lock == null || !lock.isRinging) {
                return@withLock QrVerificationResult.NoActiveRingingAlarm
            }

            val result = verifyScannedQrLocked(rawPayload)
            if (result == QrVerificationResult.Valid) {
                clearRingingLockInternal(lock)
            }
            result
        }

    override suspend fun verifyEmergencyPasswordForRingingAlarm(password: String): Boolean =
        stateMutex.withLock {
            val lock = ringingLockDao.get()
            if (lock == null || !lock.isRinging) return@withLock false

            val ownerId = lock.userId ?: return@withLock false
            val owner = userDao.getById(ownerId) ?: return@withLock false
            val ok = PasswordHasher.verifyPassword(password, owner.passwordSalt, owner.passwordHash)
            if (ok) {
                verifiedEmergencyLockTimestamp = lock.triggeredAt
                verifiedEmergencyLockUserId = owner.id
            }
            ok
        }

    override suspend fun clearRingingLockByEmergencyShmup(passwordVerified: Boolean): Result<Unit> =
        stateMutex.withLock {
            if (!passwordVerified) {
                return@withLock Result.failure(
                    IllegalStateException("Emergency password must be verified before clearing the alarm")
                )
            }

            val lock = ringingLockDao.get()
            if (lock == null || !lock.isRinging) {
                return@withLock Result.failure(IllegalStateException("No active ringing alarm"))
            }

            // Require a matching ring-bound password verification recorded in this repository.
            val matchesCurrentRing = verifiedEmergencyLockUserId != null &&
                verifiedEmergencyLockUserId == lock.userId &&
                verifiedEmergencyLockTimestamp == lock.triggeredAt
            if (!matchesCurrentRing) {
                return@withLock Result.failure(
                    IllegalStateException("Emergency verification does not match the current ringing alarm")
                )
            }

            try {
                clearRingingLockInternal(lock)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    private suspend fun verifyScannedQrLocked(rawPayload: String): QrVerificationResult {
        val lock = ringingLockDao.get()
        if (lock == null || !lock.isRinging) {
            return QrVerificationResult.NoActiveRingingAlarm
        }

        val ownerId = lock.userId ?: return QrVerificationResult.RevokedOrInvalid
        val owner = userDao.getById(ownerId) ?: return QrVerificationResult.RevokedOrInvalid

        return QrSecretManager.verifyPayload(
            rawPayload = rawPayload,
            expectedUserId = owner.id,
            expectedVersion = owner.qrKeyVersion,
            storedSaltBase64 = owner.activeQrSalt,
            storedHashBase64 = owner.activeQrHash
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------------------------------------

    private suspend fun isRinging(): Boolean = ringingLockDao.get()?.isRinging == true

    private suspend fun getActiveUserEntity(): UserEntity? {
        val activeId = sessionDao.get()?.activeUserId ?: return null
        return userDao.getById(activeId)
    }

    private suspend fun clearRingingLockInternal(lock: RingingLockEntity) {
        verifiedEmergencyLockTimestamp = null
        verifiedEmergencyLockUserId = null
        ringingLockDao.upsert(RingingLockEntity(singletonId = SINGLETON_ID, isRinging = false))

        val alarmId = lock.alarmId ?: return
        val alarm = alarmDao.getById(alarmId) ?: return
        if (alarm.userId == lock.userId && alarm.repeatDaysMask == 0 && alarm.enabled) {
            alarmDao.update(alarm.copy(enabled = false, updatedAt = clock()))
        }
    }

    private fun normalizeUsername(username: String): String =
        username.trim().lowercase(Locale.ROOT)

    companion object {
        const val MIN_PASSWORD_LENGTH = 4
        const val DEFAULT_ALARM_LABEL = "Alarm"
        private const val SINGLETON_ID = 1
        private const val REPEAT_MASK = 0x7F

        fun fromDatabase(db: AppDatabase): QrWakeRepository = QrWakeRepository(
            userDao = db.userDao(),
            alarmDao = db.alarmDao(),
            ringingLockDao = db.ringingLockDao(),
            sessionDao = db.sessionDao()
        )
    }
}
