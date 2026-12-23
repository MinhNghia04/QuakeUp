package com.qrwake.app.data.repository

import com.qrwake.app.data.db.AlarmDao
import com.qrwake.app.data.db.AlarmEntity
import com.qrwake.app.data.db.AppDatabase
import com.qrwake.app.data.db.InMemoryLocationCheckStateDao
import com.qrwake.app.data.db.LocationCheckStateDao
import com.qrwake.app.data.db.LocationCheckStateEntity
import com.qrwake.app.data.db.RingingLockDao
import com.qrwake.app.data.db.RingingLockEntity
import com.qrwake.app.data.db.SessionDao
import com.qrwake.app.data.db.SessionEntity
import com.qrwake.app.data.db.UserDao
import com.qrwake.app.data.db.UserEntity
import com.qrwake.app.data.db.clearedPending
import com.qrwake.app.data.db.hasStoredQrLocation
import com.qrwake.app.data.db.toDomain
import com.qrwake.app.data.db.toMidnightCheckupState
import com.qrwake.app.domain.location.GeofenceEvaluator
import com.qrwake.app.domain.location.ProximityDecision
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.AppRepository
import com.qrwake.app.domain.model.GeoPoint
import com.qrwake.app.domain.model.LocationCheckKind
import com.qrwake.app.domain.model.LocationCheckOutcome
import com.qrwake.app.domain.model.LocationDefaults
import com.qrwake.app.domain.model.MidnightCheckupState
import com.qrwake.app.domain.model.OneTimeQrSecret
import com.qrwake.app.domain.model.QrVerificationResult
import com.qrwake.app.domain.model.RingingLockState
import com.qrwake.app.domain.model.RingingLockedException
import com.qrwake.app.domain.model.UserAccount
import com.qrwake.app.domain.security.AndroidKeystoreLocationCipher
import com.qrwake.app.domain.security.LocationCipher
import com.qrwake.app.domain.security.PasswordHasher
import com.qrwake.app.domain.security.QrSecretManager
import com.qrwake.app.domain.security.inMemoryTestCipher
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
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val locationCheckStateDao: LocationCheckStateDao = InMemoryLocationCheckStateDao(),
    private val locationCipher: LocationCipher = inMemoryTestCipher()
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

    override fun observeMidnightCheckup(): Flow<MidnightCheckupState> =
        locationCheckStateDao.observe().map { entity ->
            (entity ?: LocationCheckStateEntity()).toMidnightCheckupState()
        }

    override suspend fun getMidnightCheckup(): MidnightCheckupState =
        (locationCheckStateDao.get() ?: LocationCheckStateEntity()).toMidnightCheckupState()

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
                skipDateKey = null,
                normalFallbackDateKey = null,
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

                val updated = existing.copy(
                    enabled = enabled,
                    skipDateKey = null,
                    normalFallbackDateKey = null,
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
    // Encrypted home location + scheduled location checks
    // ---------------------------------------------------------------------------------------------

    override suspend fun setQrHomeLocationForActiveUser(
        password: String,
        point: GeoPoint,
        radiusMeters: Int
    ): Result<UserAccount> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        val activeUser = getActiveUserEntity()
            ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))

        if (!PasswordHasher.verifyPassword(password, activeUser.passwordSalt, activeUser.passwordHash)) {
            return@withLock Result.failure(IllegalArgumentException("Incorrect password"))
        }

        if (point.isMock) {
            return@withLock Result.failure(
                IllegalArgumentException("Mock/spoofed GPS locations are not allowed")
            )
        }

        if (!GeofenceEvaluator.isValidCoordinate(point.latitude, point.longitude)) {
            return@withLock Result.failure(IllegalArgumentException("Invalid home coordinates"))
        }

        if (!point.accuracyMeters.isFinite() ||
            point.accuracyMeters <= 0f ||
            point.accuracyMeters > MAX_HOME_SETUP_ACCURACY_METERS
        ) {
            return@withLock Result.failure(
                IllegalArgumentException(
                    "GPS fix is not accurate enough yet (need <= ${MAX_HOME_SETUP_ACCURACY_METERS.toInt()}m). Move near a window and try again."
                )
            )
        }

        if (radiusMeters !in LocationDefaults.MIN_PROXIMITY_RADIUS_METERS..
            LocationDefaults.MAX_PROXIMITY_RADIUS_METERS
        ) {
            return@withLock Result.failure(
                IllegalArgumentException(
                    "Radius must be between ${LocationDefaults.MIN_PROXIMITY_RADIUS_METERS} " +
                        "and ${LocationDefaults.MAX_PROXIMITY_RADIUS_METERS} meters"
                )
            )
        }

        try {
            val encrypted = locationCipher.encrypt(activeUser.id, point.latitude, point.longitude)
            val updated = activeUser.copy(
                encryptedLocIv = encrypted.ivBase64,
                encryptedLocCiphertext = encrypted.ciphertextBase64,
                qrLocationRadiusMeters = radiusMeters,
                qrLocationUpdatedAt = clock()
            )
            userDao.update(updated)
            clearNormalFallbackForUser(activeUser.id)
            Result.success(updated.toDomain())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun updateQrHomeLocationRadiusForActiveUser(
        password: String,
        radiusMeters: Int
    ): Result<UserAccount> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        val activeUser = getActiveUserEntity()
            ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))

        if (!PasswordHasher.verifyPassword(password, activeUser.passwordSalt, activeUser.passwordHash)) {
            return@withLock Result.failure(IllegalArgumentException("Incorrect password"))
        }

        if (!activeUser.hasStoredQrLocation()) {
            return@withLock Result.failure(IllegalStateException("No QR home location is configured"))
        }

        if (radiusMeters !in LocationDefaults.MIN_PROXIMITY_RADIUS_METERS..
            LocationDefaults.MAX_PROXIMITY_RADIUS_METERS
        ) {
            return@withLock Result.failure(
                IllegalArgumentException(
                    "Radius must be between ${LocationDefaults.MIN_PROXIMITY_RADIUS_METERS} " +
                        "and ${LocationDefaults.MAX_PROXIMITY_RADIUS_METERS} meters"
                )
            )
        }

        try {
            val updated = activeUser.copy(qrLocationRadiusMeters = radiusMeters)
            userDao.update(updated)
            clearNormalFallbackForUser(activeUser.id)
            Result.success(updated.toDomain())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun clearQrHomeLocationForActiveUser(password: String): Result<UserAccount> =
        stateMutex.withLock {
            if (isRinging()) return@withLock Result.failure(RingingLockedException())

            val activeUser = getActiveUserEntity()
                ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))

            if (!PasswordHasher.verifyPassword(password, activeUser.passwordSalt, activeUser.passwordHash)) {
                return@withLock Result.failure(IllegalArgumentException("Incorrect password"))
            }

            try {
                val updated = activeUser.copy(
                    encryptedLocIv = null,
                    encryptedLocCiphertext = null,
                    qrLocationUpdatedAt = null
                )
                userDao.update(updated)
                clearNormalFallbackForUser(activeUser.id)

                val checkState = locationCheckStateDao.get()
                if (checkState != null &&
                    checkState.pendingMidnightCheckup &&
                    checkState.pendingUserId == activeUser.id
                ) {
                    locationCheckStateDao.upsert(checkState.clearedPending())
                }

                Result.success(updated.toDomain())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    override suspend fun canRunScheduledLocationCheck(
        kind: LocationCheckKind,
        nowMillis: Long
    ): Boolean = stateMutex.withLock {
        val todayKey = GeofenceEvaluator.localDateKey(nowMillis)
        val stored = locationCheckStateDao.get()
        if (stored != null && stored.lastCheckDateKey == todayKey) {
            if (stored.checksUsedToday >= LocationDefaults.MAX_AUTOMATIC_CHECKS_PER_DAY) return@withLock false
            if (kind == LocationCheckKind.MIDNIGHT && stored.lastMidnightCheckDateKey == todayKey) return@withLock false
            if (kind == LocationCheckKind.PRE_ALARM_10M && stored.lastPreAlarmCheckDateKey == todayKey) return@withLock false
        }
        resolveNextConfiguredAlarm(kind, nowMillis, todayKey) != null
    }

    override suspend fun evaluateScheduledLocationCheck(
        kind: LocationCheckKind,
        currentPoint: GeoPoint,
        nowMillis: Long
    ): LocationCheckOutcome = stateMutex.withLock {
        val todayKey = GeofenceEvaluator.localDateKey(nowMillis)
        val storedState = locationCheckStateDao.get() ?: LocationCheckStateEntity()
        var state = storedState

        if (storedState.lastCheckDateKey != todayKey) {
            state = storedState.copy(
                singletonId = SINGLETON_ID,
                lastCheckDateKey = todayKey,
                checksUsedToday = 0,
                lastMidnightCheckDateKey = null,
                lastPreAlarmCheckDateKey = null
            )
            locationCheckStateDao.upsert(state)
        }

        // Strict automatic daily quota: at most 2 checks per local calendar day, and no more
        // than one check of each kind per day.
        if (state.checksUsedToday >= LocationDefaults.MAX_AUTOMATIC_CHECKS_PER_DAY ||
            (kind == LocationCheckKind.MIDNIGHT && state.lastMidnightCheckDateKey == todayKey) ||
            (kind == LocationCheckKind.PRE_ALARM_10M && state.lastPreAlarmCheckDateKey == todayKey)
        ) {
            return@withLock LocationCheckOutcome.DailyQuotaReached
        }

        val resolved = resolveNextConfiguredAlarm(kind, nowMillis, todayKey)
        if (resolved == null) {
            val anyUpcomingUnconfigured = GeofenceEvaluator.findNextUpcomingAlarmForDate(
                alarms = alarmDao.getEnabled().map { it.toDomain() },
                nowMillis = nowMillis,
                targetDateKey = todayKey
            ) != null
            return@withLock if (anyUpcomingUnconfigured) {
                LocationCheckOutcome.NotConfigured
            } else {
                LocationCheckOutcome.NoUpcomingAlarm
            }
        }
        val (upcomingAlarm, owner, targetDateKey) = resolved
        val iv = owner.encryptedLocIv!!
        val ciphertext = owner.encryptedLocCiphertext!!

        // Decrypt in RAM only; plaintext coordinates are never persisted, logged, or returned.
        val homeCoordinates = locationCipher.decrypt(owner.id, iv, ciphertext)
            ?: return@withLock LocationCheckOutcome.NotConfigured

        val decision = GeofenceEvaluator.evaluateProximity(
            homeLat = homeCoordinates.first,
            homeLng = homeCoordinates.second,
            current = currentPoint,
            radiusMeters = owner.qrLocationRadiusMeters
        )

        when (decision) {
            ProximityDecision.MockRejected -> {
                locationCheckStateDao.upsert(
                    state.copy(
                        lastCheckDateKey = todayKey,
                        checksUsedToday = state.checksUsedToday + 1
                    )
                )
                LocationCheckOutcome.MockLocationRejected
            }

            ProximityDecision.LowAccuracyIgnored -> LocationCheckOutcome.LowAccuracyIgnored

            ProximityDecision.AtHome -> {
                locationCheckStateDao.upsert(
                    state.copy(
                        lastCheckDateKey = todayKey,
                        checksUsedToday = state.checksUsedToday + 1,
                        lastMidnightCheckDateKey = if (kind == LocationCheckKind.MIDNIGHT) {
                            todayKey
                        } else {
                            state.lastMidnightCheckDateKey
                        },
                        lastPreAlarmCheckDateKey = if (kind == LocationCheckKind.PRE_ALARM_10M) {
                            todayKey
                        } else {
                            state.lastPreAlarmCheckDateKey
                        }
                    )
                )
                LocationCheckOutcome.AtHome
            }

            is ProximityDecision.AwayFromHome -> {
                val checkedState = state.copy(
                    lastCheckDateKey = todayKey,
                    checksUsedToday = state.checksUsedToday + 1,
                    lastMidnightCheckDateKey = if (kind == LocationCheckKind.MIDNIGHT) {
                        todayKey
                    } else {
                        state.lastMidnightCheckDateKey
                    },
                    lastPreAlarmCheckDateKey = if (kind == LocationCheckKind.PRE_ALARM_10M) {
                        todayKey
                    } else {
                        state.lastPreAlarmCheckDateKey
                    }
                )

                when (kind) {
                    LocationCheckKind.MIDNIGHT -> {
                        locationCheckStateDao.upsert(
                            checkedState.copy(
                                pendingMidnightCheckup = true,
                                pendingUserId = owner.id,
                                pendingDateKey = targetDateKey,
                                pendingAlarmId = upcomingAlarm.id,
                                pendingAlarmLabel = upcomingAlarm.label,
                                pendingAlarmTimeText = upcomingAlarm.formattedTime(),
                                pendingCreatedAt = nowMillis
                            )
                        )
                        LocationCheckOutcome.AwayTriggeredMidnightCheckup(
                            alarmId = upcomingAlarm.id,
                            alarmLabel = upcomingAlarm.label,
                            alarmTimeText = upcomingAlarm.formattedTime(),
                            dateKey = targetDateKey
                        )
                    }

                    LocationCheckKind.PRE_ALARM_10M -> {
                        val alarmEntity = alarmDao.getById(upcomingAlarm.id)
                        if (alarmEntity != null) {
                            alarmDao.update(
                                alarmEntity.copy(
                                    normalFallbackDateKey = targetDateKey,
                                    updatedAt = clock()
                                )
                            )
                        }
                        val nextState = if (checkedState.pendingMidnightCheckup &&
                            checkedState.pendingAlarmId == upcomingAlarm.id
                        ) {
                            checkedState.clearedPending()
                        } else {
                            checkedState
                        }
                        locationCheckStateDao.upsert(nextState)
                        LocationCheckOutcome.AwayTriggeredNormalFallback(
                            alarmId = upcomingAlarm.id,
                            alarmLabel = upcomingAlarm.label,
                            dateKey = targetDateKey
                        )
                    }
                }
            }
        }
    }

    override suspend fun confirmGoingHomeForMidnightCheckup(): Result<Unit> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        try {
            val activeUser = getActiveUserEntity()
                ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))
            val state = locationCheckStateDao.get()
            if (state != null && state.pendingMidnightCheckup) {
                if (state.pendingUserId != null && state.pendingUserId != activeUser.id) {
                    return@withLock Result.failure(
                        IllegalStateException("Pending check-up belongs to a different account")
                    )
                }
                locationCheckStateDao.upsert(state.clearedPending())
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun skipTodayAlarmForMidnightCheckup(): Result<AlarmItem?> = stateMutex.withLock {
        if (isRinging()) return@withLock Result.failure(RingingLockedException())

        try {
            val activeUser = getActiveUserEntity()
                ?: return@withLock Result.failure(IllegalStateException("No active account is signed in"))
            val state = locationCheckStateDao.get() ?: return@withLock Result.success(null)
            if (!state.pendingMidnightCheckup) return@withLock Result.success(null)
            if (state.pendingUserId != null && state.pendingUserId != activeUser.id) {
                return@withLock Result.failure(
                    IllegalStateException("Pending check-up belongs to a different account")
                )
            }

            val alarmId = state.pendingAlarmId
            val pendingDateKey = state.pendingDateKey
            if (alarmId == null || pendingDateKey == null) {
                locationCheckStateDao.upsert(state.clearedPending())
                return@withLock Result.success(null)
            }

            val alarm = alarmDao.getById(alarmId)
            if (alarm == null || alarm.userId != activeUser.id || !alarm.enabled) {
                locationCheckStateDao.upsert(state.clearedPending())
                return@withLock Result.success(null)
            }

            val updated = if (alarm.repeatDaysMask == 0) {
                // One-shot alarm: disable it and record the skipped date.
                alarm.copy(
                    enabled = false,
                    skipDateKey = pendingDateKey,
                    updatedAt = clock()
                )
            } else {
                // Repeating alarm: stay enabled, skip ONLY this date's occurrence.
                alarm.copy(
                    enabled = true,
                    skipDateKey = pendingDateKey,
                    updatedAt = clock()
                )
            }
            alarmDao.update(updated)
            locationCheckStateDao.upsert(state.clearedPending())
            Result.success(updated.toDomain())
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
        alarmLabel: String,
        isNormalFallback: Boolean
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
            triggeredAt = clock(),
            isNormalFallback = isNormalFallback
        )
        ringingLockDao.upsert(lock)
        lock.toDomain()
    }

    override suspend fun clearNormalFallbackRingingLock(): Result<Unit> = stateMutex.withLock {
        val lock = ringingLockDao.get()
        if (lock == null || !lock.isRinging) {
            return@withLock Result.failure(IllegalStateException("No active ringing alarm"))
        }
        if (!lock.isNormalFallback) {
            return@withLock Result.failure(
                RingingLockedException("Normal dismiss is blocked for QR-protected alarms.")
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

    private suspend fun resolveNextConfiguredAlarm(
        kind: LocationCheckKind,
        nowMillis: Long,
        todayKey: String
    ): Triple<AlarmItem, UserEntity, String>? {
        val enabledEntities = alarmDao.getEnabled()
        if (enabledEntities.isEmpty()) return null

        val ownersById = mutableMapOf<String, UserEntity>()
        val configuredAlarms = enabledEntities.mapNotNull { entity ->
            val owner = ownersById.getOrPut(entity.userId) {
                userDao.getById(entity.userId) ?: return@mapNotNull null
            }
            if (!owner.hasStoredQrLocation()) return@mapNotNull null
            entity.toDomain()
        }
        if (configuredAlarms.isEmpty()) return null

        // First look for an upcoming alarm on todayKey.
        GeofenceEvaluator.findNextUpcomingAlarmForDate(configuredAlarms, nowMillis, todayKey)?.let { alarm ->
            val owner = ownersById[alarm.userId] ?: return null
            return Triple(alarm, owner, todayKey)
        }

        // For PRE_ALARM_10M late at night (e.g., 23:55 checking a 00:05 alarm), also check tomorrow's date!
        if (kind == LocationCheckKind.PRE_ALARM_10M) {
            val tomorrowMillis = nowMillis + 20 * 60_000L
            val tomorrowKey = GeofenceEvaluator.localDateKey(tomorrowMillis)
            if (tomorrowKey != todayKey) {
                GeofenceEvaluator.findNextUpcomingAlarmForDate(
                    alarms = configuredAlarms,
                    nowMillis = nowMillis,
                    targetDateKey = tomorrowKey
                )?.let { alarm ->
                    val owner = ownersById[alarm.userId] ?: return null
                    return Triple(alarm, owner, tomorrowKey)
                }
            }
        }
        return null
    }

    private suspend fun clearNormalFallbackForUser(userId: String) {
        val alarms = alarmDao.getForUser(userId)
        for (alarm in alarms) {
            if (alarm.normalFallbackDateKey != null) {
                alarmDao.update(alarm.copy(normalFallbackDateKey = null, updatedAt = clock()))
            }
        }
    }

    private suspend fun clearRingingLockInternal(lock: RingingLockEntity) {
        verifiedEmergencyLockTimestamp = null
        verifiedEmergencyLockUserId = null
        ringingLockDao.upsert(RingingLockEntity(singletonId = SINGLETON_ID, isRinging = false))

        val alarmId = lock.alarmId ?: return
        val alarm = alarmDao.getById(alarmId) ?: return
        if (alarm.userId == lock.userId) {
            val disableOneShot = alarm.repeatDaysMask == 0 && alarm.enabled
            val clearFallback = alarm.normalFallbackDateKey != null
            if (disableOneShot || clearFallback) {
                alarmDao.update(
                    alarm.copy(
                        enabled = if (disableOneShot) false else alarm.enabled,
                        normalFallbackDateKey = null,
                        updatedAt = clock()
                    )
                )
            }
        }
    }

    private fun normalizeUsername(username: String): String =
        username.trim().lowercase(Locale.ROOT)

    companion object {
        const val MIN_PASSWORD_LENGTH = 4
        const val DEFAULT_ALARM_LABEL = "Alarm"
        const val MAX_HOME_SETUP_ACCURACY_METERS = 50f
        private const val SINGLETON_ID = 1
        private const val REPEAT_MASK = 0x7F

        fun fromDatabase(
            db: AppDatabase,
            locationCipher: LocationCipher = AndroidKeystoreLocationCipher.create()
        ): QrWakeRepository = QrWakeRepository(
            userDao = db.userDao(),
            alarmDao = db.alarmDao(),
            ringingLockDao = db.ringingLockDao(),
            sessionDao = db.sessionDao(),
            locationCheckStateDao = db.locationCheckStateDao(),
            locationCipher = locationCipher
        )
    }
}
