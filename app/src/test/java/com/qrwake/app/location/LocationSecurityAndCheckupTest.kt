package com.qrwake.app.location

import com.qrwake.app.data.db.AlarmDao
import com.qrwake.app.data.db.AlarmEntity
import com.qrwake.app.data.db.LocationCheckStateDao
import com.qrwake.app.data.db.LocationCheckStateEntity
import com.qrwake.app.data.db.RingingLockDao
import com.qrwake.app.data.db.RingingLockEntity
import com.qrwake.app.data.db.SessionDao
import com.qrwake.app.data.db.SessionEntity
import com.qrwake.app.data.db.UserDao
import com.qrwake.app.data.db.UserEntity
import com.qrwake.app.data.db.toDomain
import com.qrwake.app.data.repository.QrWakeRepository
import com.qrwake.app.domain.location.GeofenceEvaluator
import com.qrwake.app.domain.location.ProximityDecision
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.GeoPoint
import com.qrwake.app.domain.model.LocationCheckKind
import com.qrwake.app.domain.model.LocationCheckOutcome
import com.qrwake.app.domain.model.QrVerificationResult
import com.qrwake.app.domain.model.RepeatDays
import com.qrwake.app.domain.model.RingingLockedException
import com.qrwake.app.domain.security.AesGcmLocationCipher
import com.qrwake.app.domain.security.LocationCipher
import com.qrwake.app.domain.security.inMemoryTestCipher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.TimeZone

class LocationSecurityAndCheckupTest {

    private lateinit var originalTimeZone: TimeZone

    @Before
    fun setUp() {
        originalTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalTimeZone)
    }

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

    private class FakeLocationCheckStateDao : LocationCheckStateDao {
        private val state = MutableStateFlow<LocationCheckStateEntity?>(null)

        override fun observe(): Flow<LocationCheckStateEntity?> = state

        override suspend fun get(): LocationCheckStateEntity? = state.value

        override suspend fun upsert(state: LocationCheckStateEntity) {
            this.state.value = state
        }

        fun snapshot(): LocationCheckStateEntity? = state.value
    }

    private class Fixture {
        var now: Long = utcMillis(2026, 12, 23, 0, 0, 0)
        val userDao = FakeUserDao()
        val alarmDao = FakeAlarmDao()
        val lockDao = FakeRingingLockDao()
        val sessionDao = FakeSessionDao()
        val checkStateDao = FakeLocationCheckStateDao()
        val cipher: LocationCipher = inMemoryTestCipher()
        val repo = QrWakeRepository(
            userDao = userDao,
            alarmDao = alarmDao,
            ringingLockDao = lockDao,
            sessionDao = sessionDao,
            clock = { now },
            locationCheckStateDao = checkStateDao,
            locationCipher = cipher
        )

        suspend fun registerWithHome(
            username: String,
            password: String,
            latitude: Double = HOME_LAT,
            longitude: Double = HOME_LNG,
            radiusMeters: Int = 25,
            alarmLabel: String? = null,
            hour: Int = 7,
            minute: Int = 0,
            repeatMask: Int = EVERY_DAY
        ): UserEntity {
            val registered = repo.registerAccount(username, password).getOrThrow()
            repo.setQrHomeLocationForActiveUser(
                password = password,
                point = GeoPoint(latitude, longitude, 8f),
                radiusMeters = radiusMeters
            ).getOrThrow()
            if (alarmLabel != null) {
                repo.createAlarm(alarmLabel, hour, minute, repeatMask).getOrThrow()
            }
            return userDao.getById(registered.id)!!
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Hardware-backed AES-GCM crypto
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aesGcm_roundTripsAndUsesUniqueRandomIvPerEncrypt() {
        val cipher = inMemoryTestCipher()

        val first = cipher.encrypt("user-a", HOME_LAT, HOME_LNG)
        val second = cipher.encrypt("user-a", HOME_LAT, HOME_LNG)

        assertNotEquals("fresh random IV per encrypt", first.ivBase64, second.ivBase64)
        assertNotEquals("fresh GCM ciphertext per encrypt", first.ciphertextBase64, second.ciphertextBase64)
        assertEquals(12, Base64.getDecoder().decode(first.ivBase64).size)
        assertEquals(32, Base64.getDecoder().decode(first.ciphertextBase64).size) // 16 data + 16 tag

        assertEquals(HOME_LAT to HOME_LNG, cipher.decrypt("user-a", first.ivBase64, first.ciphertextBase64))
        assertEquals(HOME_LAT to HOME_LNG, cipher.decrypt("user-a", second.ivBase64, second.ciphertextBase64))

        // Negative coordinates and boundary values round-trip exactly.
        val other = cipher.encrypt("user-b", -33.8688, 151.2093)
        assertEquals(-33.8688 to 151.2093, cipher.decrypt("user-b", other.ivBase64, other.ciphertextBase64))
    }

    @Test
    fun aesGcm_rejectsCrossAccountAadSwapAndTamperedBlobs() {
        val cipher = inMemoryTestCipher()
        val blob = cipher.encrypt("user-a", HOME_LAT, HOME_LNG)

        // AAD binds ciphertext to the owning account id.
        assertEquals("quakeup:loc:v1:user-a", String(AesGcmLocationCipher.buildAad("user-a"), Charsets.UTF_8))
        assertNull(cipher.decrypt("user-b", blob.ivBase64, blob.ciphertextBase64))
        assertNull(cipher.decrypt("user-a:b", blob.ivBase64, blob.ciphertextBase64))
        assertNull(cipher.decrypt("", blob.ivBase64, blob.ciphertextBase64))

        // Tampered ciphertext / IV fails authentication.
        val tamperedCiphertext = Base64.getDecoder().decode(blob.ciphertextBase64)
        tamperedCiphertext[0] = (tamperedCiphertext[0].toInt() xor 0x01).toByte()
        assertNull(
            cipher.decrypt(
                "user-a",
                blob.ivBase64,
                Base64.getEncoder().encodeToString(tamperedCiphertext)
            )
        )

        val tamperedIv = Base64.getDecoder().decode(blob.ivBase64)
        tamperedIv[0] = (tamperedIv[0].toInt() xor 0x01).toByte()
        assertNull(
            cipher.decrypt(
                "user-a",
                Base64.getEncoder().encodeToString(tamperedIv),
                blob.ciphertextBase64
            )
        )

        // Malformed / truncated inputs fail closed.
        assertNull(cipher.decrypt("user-a", "not-base64!!", blob.ciphertextBase64))
        assertNull(cipher.decrypt("user-a", blob.ivBase64, "not-base64!!"))
        assertNull(cipher.decrypt("user-a", "", blob.ciphertextBase64))
        assertNull(cipher.decrypt("user-a", blob.ivBase64, ""))
        assertNull(cipher.decrypt("user-a", Base64.getEncoder().encodeToString(ByteArray(11)), blob.ciphertextBase64))
        assertNull(
            cipher.decrypt(
                "user-a",
                blob.ivBase64,
                Base64.getEncoder().encodeToString(ByteArray(16))
            )
        )

        // Each test cipher instance uses a different random 256-bit key.
        assertNull(inMemoryTestCipher().decrypt("user-a", blob.ivBase64, blob.ciphertextBase64))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Geofence math and pure helpers
    // ---------------------------------------------------------------------------------------------

    @Test
    fun haversine_matchesKnownDistancesAt15_25_100And5000Meters() {
        assertEquals(
            0.0,
            GeofenceEvaluator.haversineMeters(HOME_LAT, HOME_LNG, HOME_LAT, HOME_LNG),
            1e-9
        )

        for (expectedMeters in listOf(15.0, 25.0, 100.0, 5000.0)) {
            val point = pointMetersNorth(expectedMeters)
            val actual = GeofenceEvaluator.haversineMeters(
                HOME_LAT,
                HOME_LNG,
                point.latitude,
                point.longitude
            )
            assertEquals("distance for $expectedMeters m", expectedMeters, actual, 0.01)
        }
    }

    @Test
    fun evaluateProximity_enforcesMockAccuracyRadiusAndIndoorDriftGuard() {
        // Mock GPS is rejected even when it claims to be exactly at home.
        assertEquals(
            ProximityDecision.MockRejected,
            GeofenceEvaluator.evaluateProximity(
                HOME_LAT,
                HOME_LNG,
                pointMetersNorth(0.0, accuracy = 5f, mock = true),
                25
            )
        )

        // Invalid coordinates or unusable accuracy are ignored.
        assertEquals(
            ProximityDecision.LowAccuracyIgnored,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, pointMetersNorth(5.0, accuracy = 0f), 25)
        )
        assertEquals(
            ProximityDecision.LowAccuracyIgnored,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, pointMetersNorth(5.0, accuracy = 81f), 25)
        )
        assertEquals(
            ProximityDecision.LowAccuracyIgnored,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, pointMetersNorth(5.0, accuracy = Float.NaN), 25)
        )
        assertEquals(
            ProximityDecision.LowAccuracyIgnored,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, GeoPoint(Double.NaN, HOME_LNG, 10f), 25)
        )
        assertEquals(
            ProximityDecision.LowAccuracyIgnored,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, GeoPoint(90.5, HOME_LNG, 10f), 25)
        )
        assertEquals(
            ProximityDecision.LowAccuracyIgnored,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, GeoPoint(HOME_LAT, -180.5, 10f), 25)
        )

        // Within radius -> AtHome.
        assertEquals(
            ProximityDecision.AtHome,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, pointMetersNorth(25.0, accuracy = 10f), 25)
        )

        // Comfortably outside radius -> Away with Haversine distance.
        val away = GeofenceEvaluator.evaluateProximity(
            HOME_LAT,
            HOME_LNG,
            pointMetersNorth(100.0, accuracy = 10f),
            25
        )
        assertTrue(away is ProximityDecision.AwayFromHome)
        assertEquals(100.0, (away as ProximityDecision.AwayFromHome).distanceMeters, 0.05)

        // Conservative indoor drift guard: 40 m away with 40 m accuracy -> 40 - 20 = 20 m <= 25 m.
        assertEquals(
            ProximityDecision.AtHome,
            GeofenceEvaluator.evaluateProximity(HOME_LAT, HOME_LNG, pointMetersNorth(40.0, accuracy = 40f), 25)
        )
        // Guard only applies above 35 m accuracy: 40 m away with 30 m accuracy stays Away.
        assertTrue(
            GeofenceEvaluator.evaluateProximity(
                HOME_LAT,
                HOME_LNG,
                pointMetersNorth(40.0, accuracy = 30f),
                25
            ) is ProximityDecision.AwayFromHome
        )
        // Guard still reports Away when conservative distance exceeds radius: 60 - 20 = 40 > 25.
        assertTrue(
            GeofenceEvaluator.evaluateProximity(
                HOME_LAT,
                HOME_LNG,
                pointMetersNorth(60.0, accuracy = 40f),
                25
            ) is ProximityDecision.AwayFromHome
        )
        // Exactly 80 m accuracy is still acceptable.
        assertTrue(
            GeofenceEvaluator.evaluateProximity(
                HOME_LAT,
                HOME_LNG,
                pointMetersNorth(110.0, accuracy = 80f),
                25
            ) is ProximityDecision.AwayFromHome
        )
    }

    @Test
    fun localDateKey_formatsYyyyMmDdInRequestedLocalTimeZone() {
        val instant = utcMillis(2026, 12, 23, 23, 30)
        assertEquals("2026-12-23", GeofenceEvaluator.localDateKey(instant, TimeZone.getTimeZone("UTC")))
        assertEquals("2026-12-24", GeofenceEvaluator.localDateKey(instant, TimeZone.getTimeZone("GMT+02:00")))
        assertEquals(
            "2026-12-23",
            GeofenceEvaluator.localDateKey(utcMillis(2026, 12, 23, 0, 0, 5), TimeZone.getTimeZone("UTC"))
        )
        assertEquals(
            "2026-12-24",
            GeofenceEvaluator.localDateKey(utcMillis(2026, 12, 24, 0, 0, 5), TimeZone.getTimeZone("UTC"))
        )
    }

    @Test
    fun findNextUpcomingAlarmForDate_respectsRepeatMaskSkipDateDisabledAndUpcomingTime() {
        val wednesday = "2026-12-23"
        val thursday = "2026-12-24"
        val utc = TimeZone.getTimeZone("UTC")
        val midnight = utcMillis(2026, 12, 23, 0, 0)

        fun alarm(
            id: Long,
            hour: Int,
            minute: Int,
            mask: Int,
            enabled: Boolean = true,
            skip: String? = null
        ) = AlarmItem(
            id = id,
            userId = "u",
            label = "a$id",
            hour = hour,
            minute = minute,
            repeatDaysMask = mask,
            enabled = enabled,
            createdAt = id,
            updatedAt = id,
            skipDateKey = skip
        )

        val alarms = listOf(
            alarm(1, 7, 0, RepeatDays.THU), // wrong weekday for Wednesday
            alarm(2, 6, 0, RepeatDays.WED, enabled = false), // disabled
            alarm(3, 5, 0, RepeatDays.WED, skip = wednesday), // skipped today
            alarm(4, 6, 30, RepeatDays.WED),
            alarm(5, 6, 0, RepeatDays.WED),
            alarm(6, 6, 45, 0), // one-shot, still upcoming
            alarm(7, 6, 15, RepeatDays.WED)
        )

        // 06:00 is earliest upcoming; 05:00 is skipped, 06:00 disabled entry ignored.
        assertEquals(5L, GeofenceEvaluator.findNextUpcomingAlarmForDate(alarms, midnight, wednesday, utc)?.id)
        // After 06:00 passes the next upcoming alarm is 06:15.
        assertEquals(
            7L,
            GeofenceEvaluator.findNextUpcomingAlarmForDate(alarms, utcMillis(2026, 12, 23, 6, 5), wednesday, utc)?.id
        )
        // If today's 06:15 is also skipped, 06:30 is next.
        val skipped615 = alarms.map { if (it.id == 7L) it.copy(skipDateKey = wednesday) else it }
        assertEquals(
            4L,
            GeofenceEvaluator.findNextUpcomingAlarmForDate(skipped615, utcMillis(2026, 12, 23, 6, 5), wednesday, utc)?.id
        )
        // At 06:35, 06:30 has passed so the one-shot 06:45 is next.
        assertEquals(
            6L,
            GeofenceEvaluator.findNextUpcomingAlarmForDate(alarms, utcMillis(2026, 12, 23, 6, 35), wednesday, utc)?.id
        )
        // At 07:00 everything for today has passed.
        assertNull(
            GeofenceEvaluator.findNextUpcomingAlarmForDate(alarms, utcMillis(2026, 12, 23, 7, 0), wednesday, utc)
        )

        // Tomorrow's date key matches only Thursday's weekday alarm.
        val thursdayAlarm = alarm(10, 7, 0, RepeatDays.THU)
        assertEquals(
            10L,
            GeofenceEvaluator.findNextUpcomingAlarmForDate(
                listOf(thursdayAlarm),
                utcMillis(2026, 12, 23, 23, 0),
                thursday,
                utc
            )?.id
        )
        // Wrong weekday mask yields no alarm for the target date.
        assertNull(
            GeofenceEvaluator.findNextUpcomingAlarmForDate(
                listOf(alarm(20, 7, 0, RepeatDays.MON)),
                midnight,
                wednesday,
                utc
            )
        )
        // Invalid date key fails closed.
        assertNull(
            GeofenceEvaluator.findNextUpcomingAlarmForDate(alarms, midnight, "2026-13-40", utc)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Repository home location management
    // ---------------------------------------------------------------------------------------------

    @Test
    fun setQrHomeLocation_validatesPasswordMockCoordinatesRadiusAndPersistsOnlyCiphertext() = runTest {
        val f = Fixture()
        val alice = f.repo.registerAccount("Alice", "alice-pass").getOrThrow()
        assertFalse(alice.hasQrLocation)
        val home = GeoPoint(HOME_LAT, HOME_LNG, 8f)

        // Wrong password rejected, nothing persisted.
        val wrongPassword = f.repo.setQrHomeLocationForActiveUser("wrong-pass", home, 25)
        assertTrue(wrongPassword.isFailure)
        assertFalse(f.repo.getActiveUser()!!.hasQrLocation)
        assertNull(f.userDao.getById(alice.id)!!.encryptedLocCiphertext)

        // Mock GPS rejected.
        val mock = f.repo.setQrHomeLocationForActiveUser("alice-pass", home.copy(isMock = true), 25)
        assertTrue(mock.isFailure)
        assertTrue(mock.exceptionOrNull()!!.message!!.contains("Mock/spoofed GPS locations are not allowed"))
        assertNull(f.userDao.getById(alice.id)!!.encryptedLocCiphertext)

        // Out-of-range coordinates and invalid radius rejected.
        assertTrue(f.repo.setQrHomeLocationForActiveUser("alice-pass", home.copy(latitude = 90.01), 25).isFailure)
        assertTrue(f.repo.setQrHomeLocationForActiveUser("alice-pass", home.copy(longitude = -180.01), 25).isFailure)
        assertTrue(f.repo.setQrHomeLocationForActiveUser("alice-pass", home.copy(latitude = Double.NaN), 25).isFailure)
        assertTrue(f.repo.setQrHomeLocationForActiveUser("alice-pass", home, 14).isFailure)
        assertTrue(f.repo.setQrHomeLocationForActiveUser("alice-pass", home, 51).isFailure)
        assertNull(f.userDao.getById(alice.id)!!.encryptedLocCiphertext)

        // Valid save: only ciphertext + radius + timestamp persisted.
        f.now = utcMillis(2026, 12, 23, 9, 0)
        val saved = f.repo.setQrHomeLocationForActiveUser("alice-pass", home, 35).getOrThrow()
        assertTrue(saved.hasQrLocation)
        assertEquals(35, saved.qrLocationRadiusMeters)
        assertEquals(f.now, saved.qrLocationUpdatedAt)

        val stored = f.userDao.getById(alice.id)!!
        assertNotNull(stored.encryptedLocIv)
        assertNotNull(stored.encryptedLocCiphertext)
        val storedText = listOfNotNull(stored.encryptedLocIv, stored.encryptedLocCiphertext).joinToString("|")
        assertFalse(storedText.contains("37.422"))
        assertFalse(storedText.contains("-122.084"))
        assertFalse(storedText.contains(HOME_LAT.toString()))
        assertFalse(storedText.contains(HOME_LNG.toString()))

        // Ciphertext decrypts only under Alice's account binding.
        assertEquals(
            HOME_LAT to HOME_LNG,
            f.cipher.decrypt(alice.id, stored.encryptedLocIv!!, stored.encryptedLocCiphertext!!)
        )
        assertNull(f.cipher.decrypt("someone-else", stored.encryptedLocIv!!, stored.encryptedLocCiphertext!!))

        // Re-saving same coordinates produces a fresh random IV / ciphertext.
        f.repo.setQrHomeLocationForActiveUser("alice-pass", home, 35).getOrThrow()
        val storedAgain = f.userDao.getById(alice.id)!!
        assertNotEquals(stored.encryptedLocIv, storedAgain.encryptedLocIv)
        assertNotEquals(stored.encryptedLocCiphertext, storedAgain.encryptedLocCiphertext)

        // Boundary radii 15 and 50 are accepted.
        assertEquals(15, f.repo.setQrHomeLocationForActiveUser("alice-pass", home, 15).getOrThrow().qrLocationRadiusMeters)
        assertEquals(50, f.repo.setQrHomeLocationForActiveUser("alice-pass", home, 50).getOrThrow().qrLocationRadiusMeters)

        // Radius update requires password, existing location and 15..50 range.
        assertTrue(f.repo.updateQrHomeLocationRadiusForActiveUser("bad", 20).isFailure)
        assertTrue(f.repo.updateQrHomeLocationRadiusForActiveUser("alice-pass", 10).isFailure)
        assertTrue(f.repo.updateQrHomeLocationRadiusForActiveUser("alice-pass", 60).isFailure)
        val resized = f.repo.updateQrHomeLocationRadiusForActiveUser("alice-pass", 25).getOrThrow()
        assertEquals(25, resized.qrLocationRadiusMeters)
        assertTrue(resized.hasQrLocation)
        assertEquals(25, f.userDao.getById(alice.id)!!.qrLocationRadiusMeters)

        // Clearing requires password and wipes encrypted columns + timestamp.
        assertTrue(f.repo.clearQrHomeLocationForActiveUser("bad").isFailure)
        assertTrue(f.repo.getActiveUser()!!.hasQrLocation)
        val cleared = f.repo.clearQrHomeLocationForActiveUser("alice-pass").getOrThrow()
        assertFalse(cleared.hasQrLocation)
        assertNull(cleared.qrLocationUpdatedAt)
        val clearedStored = f.userDao.getById(alice.id)!!
        assertNull(clearedStored.encryptedLocIv)
        assertNull(clearedStored.encryptedLocCiphertext)
        assertNull(clearedStored.qrLocationUpdatedAt)

        // A user with no saved location cannot update radius.
        f.repo.registerAccount("Bob", "bob-pass").getOrThrow()
        assertTrue(f.repo.updateQrHomeLocationRadiusForActiveUser("bob-pass", 25).isFailure)
    }

    @Test
    fun clearQrHomeLocation_clearsPendingMidnightCheckupForThatUser() = runTest {
        val f = Fixture()
        val alice = f.registerWithHome("Alice", "alice-pass", alarmLabel = "Wake", hour = 7, repeatMask = EVERY_DAY)
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)

        assertTrue(
            f.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.MIDNIGHT,
                pointMetersNorth(300.0, accuracy = 10f),
                midnight
            ) is LocationCheckOutcome.AwayTriggeredMidnightCheckup
        )
        assertTrue(f.repo.getMidnightCheckup().isPending)

        val cleared = f.repo.clearQrHomeLocationForActiveUser("alice-pass").getOrThrow()
        assertFalse(cleared.hasQrLocation)
        assertFalse(f.repo.getMidnightCheckup().isPending)
        assertNull(f.repo.getMidnightCheckup().alarmId)

        // Alarm itself remains untouched.
        val alarm = f.alarmDao.getForUser(alice.id).single()
        assertTrue(alarm.enabled)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Ringing lock guards
    // ---------------------------------------------------------------------------------------------

    @Test
    fun ringingLock_blocksLocationMutationsAndMidnightCheckupActions() = runTest {
        val f = Fixture()
        val alice = f.registerWithHome("Alice", "alice-pass", alarmLabel = "Wake", hour = 7, repeatMask = EVERY_DAY)
        val storedBefore = f.userDao.getById(alice.id)!!
        val alarm = f.alarmDao.getForUser(alice.id).single()

        f.repo.enterRingingLock(alarm.id, alice.id, alarm.label)

        val setResult = f.repo.setQrHomeLocationForActiveUser("alice-pass", GeoPoint(HOME_LAT, HOME_LNG, 10f), 30)
        assertTrue(setResult.isFailure)
        assertTrue(setResult.exceptionOrNull() is RingingLockedException)

        val radiusResult = f.repo.updateQrHomeLocationRadiusForActiveUser("alice-pass", 30)
        assertTrue(radiusResult.isFailure)
        assertTrue(radiusResult.exceptionOrNull() is RingingLockedException)

        val clearResult = f.repo.clearQrHomeLocationForActiveUser("alice-pass")
        assertTrue(clearResult.isFailure)
        assertTrue(clearResult.exceptionOrNull() is RingingLockedException)

        val confirmResult = f.repo.confirmGoingHomeForMidnightCheckup()
        assertTrue(confirmResult.isFailure)
        assertTrue(confirmResult.exceptionOrNull() is RingingLockedException)

        val skipResult = f.repo.skipTodayAlarmForMidnightCheckup()
        assertTrue(skipResult.isFailure)
        assertTrue(skipResult.exceptionOrNull() is RingingLockedException)

        // Nothing changed while ringing.
        val storedAfter = f.userDao.getById(alice.id)!!
        assertEquals(storedBefore.encryptedLocIv, storedAfter.encryptedLocIv)
        assertEquals(storedBefore.encryptedLocCiphertext, storedAfter.encryptedLocCiphertext)
        assertEquals(25, storedAfter.qrLocationRadiusMeters)
        val alarmAfter = f.alarmDao.getById(alarm.id)!!
        assertTrue(alarmAfter.enabled)
        assertNull(alarmAfter.skipDateKey)
        assertNull(alarmAfter.normalFallbackDateKey)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Scheduled location evaluation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun evaluateScheduledCheck_rejectsMockGpsAndIgnoresLowAccuracyWithoutConsumingQuota() = runTest {
        val f = Fixture()
        val alice = f.registerWithHome("Alice", "alice-pass", alarmLabel = "Wake", hour = 7, repeatMask = EVERY_DAY)
        val alarm = f.alarmDao.getForUser(alice.id).single()
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)

        val mockOutcome = f.repo.evaluateScheduledLocationCheck(
            LocationCheckKind.MIDNIGHT,
            pointMetersNorth(1.0, accuracy = 5f, mock = true),
            midnight
        )
        assertEquals(LocationCheckOutcome.MockLocationRejected, mockOutcome)
        var state = f.checkStateDao.snapshot()!!
        assertEquals("2026-12-23", state.lastCheckDateKey)
        assertEquals(1, state.checksUsedToday)
        assertFalse(state.pendingMidnightCheckup)
        assertNull(f.alarmDao.getById(alarm.id)!!.normalFallbackDateKey)

        // Low accuracy is ignored and does not consume quota or trigger fallback.
        val lowAccuracy = f.repo.evaluateScheduledLocationCheck(
            LocationCheckKind.MIDNIGHT,
            pointMetersNorth(500.0, accuracy = 120f),
            midnight
        )
        assertEquals(LocationCheckOutcome.LowAccuracyIgnored, lowAccuracy)
        state = f.checkStateDao.snapshot()!!
        assertEquals(1, state.checksUsedToday)
        assertFalse(state.pendingMidnightCheckup)

        assertEquals(
            LocationCheckOutcome.LowAccuracyIgnored,
            f.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.MIDNIGHT,
                pointMetersNorth(500.0, accuracy = 0f),
                midnight
            )
        )

        // Valid at-home reading succeeds and uses the second slot.
        val atHome = f.repo.evaluateScheduledLocationCheck(
            LocationCheckKind.MIDNIGHT,
            pointMetersNorth(10.0, accuracy = 15f),
            midnight
        )
        assertEquals(LocationCheckOutcome.AtHome, atHome)
        state = f.checkStateDao.snapshot()!!
        assertEquals(2, state.checksUsedToday)
        assertEquals("2026-12-23", state.lastMidnightCheckDateKey)
        assertNull(state.lastPreAlarmCheckDateKey)
    }

    @Test
    fun evaluateScheduledCheck_enforcesStrictTwoPerDayCapAndResetsNextCalendarDay() = runTest {
        val f = Fixture()
        f.registerWithHome("Alice", "alice-pass", alarmLabel = "Wake", hour = 7, repeatMask = EVERY_DAY)
        val dec23Midnight = utcMillis(2026, 12, 23, 0, 0, 5)
        val dec23PreAlarm = utcMillis(2026, 12, 23, 6, 50)

        assertEquals(
            LocationCheckOutcome.AtHome,
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(5.0), dec23Midnight)
        )
        assertEquals(
            LocationCheckOutcome.AtHome,
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.PRE_ALARM_10M, pointMetersNorth(5.0), dec23PreAlarm)
        )

        var state = f.checkStateDao.snapshot()!!
        assertEquals(2, state.checksUsedToday)
        assertEquals("2026-12-23", state.lastMidnightCheckDateKey)
        assertEquals("2026-12-23", state.lastPreAlarmCheckDateKey)

        // 3rd automatic check of any kind is rejected even when at home.
        assertEquals(
            LocationCheckOutcome.DailyQuotaReached,
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(5.0), dec23PreAlarm)
        )
        assertEquals(
            LocationCheckOutcome.DailyQuotaReached,
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.PRE_ALARM_10M, pointMetersNorth(5.0), dec23PreAlarm)
        )
        // Even a mock reading cannot bypass the quota.
        assertEquals(
            LocationCheckOutcome.DailyQuotaReached,
            f.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.MIDNIGHT,
                pointMetersNorth(5.0, mock = true),
                dec23PreAlarm
            )
        )

        // Next local calendar day resets the daily counter and per-kind markers.
        val dec24Midnight = utcMillis(2026, 12, 24, 0, 0, 5)
        assertEquals(
            LocationCheckOutcome.AtHome,
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(5.0), dec24Midnight)
        )
        state = f.checkStateDao.snapshot()!!
        assertEquals(1, state.checksUsedToday)
        assertEquals("2026-12-24", state.lastCheckDateKey)
        assertEquals("2026-12-24", state.lastMidnightCheckDateKey)
        assertNull(state.lastPreAlarmCheckDateKey)
    }

    @Test
    fun evaluateScheduledCheck_blocksDuplicateKindSameDayAndMockRejectionsConsumeQuota() = runTest {
        val f = Fixture()
        f.registerWithHome("Alice", "alice-pass", alarmLabel = "Wake", hour = 7, repeatMask = EVERY_DAY)
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)
        val preAlarm = utcMillis(2026, 12, 23, 6, 50)

        // First midnight check is away -> triggers pending check-up, count = 1.
        val away = f.repo.evaluateScheduledLocationCheck(
            LocationCheckKind.MIDNIGHT,
            pointMetersNorth(300.0),
            midnight
        )
        assertTrue(away is LocationCheckOutcome.AwayTriggeredMidnightCheckup)
        assertEquals(1, f.checkStateDao.snapshot()!!.checksUsedToday)

        // A second MIDNIGHT check on the same day is blocked even though only 1 of 2 slots is used.
        assertEquals(
            LocationCheckOutcome.DailyQuotaReached,
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(1.0), midnight)
        )

        // Fresh fixture: each mock rejection consumes one of the two daily slots.
        val g = Fixture()
        g.registerWithHome("Bob", "bob-pass", alarmLabel = "Bob Wake", hour = 7, repeatMask = EVERY_DAY)
        assertEquals(
            LocationCheckOutcome.MockLocationRejected,
            g.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.MIDNIGHT,
                pointMetersNorth(1.0, mock = true),
                midnight
            )
        )
        assertEquals(
            LocationCheckOutcome.MockLocationRejected,
            g.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.PRE_ALARM_10M,
                pointMetersNorth(1.0, mock = true),
                preAlarm
            )
        )
        assertEquals(2, g.checkStateDao.snapshot()!!.checksUsedToday)
        assertEquals(
            LocationCheckOutcome.DailyQuotaReached,
            g.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.PRE_ALARM_10M,
                pointMetersNorth(1.0),
                preAlarm
            )
        )
    }

    @Test
    fun evaluateScheduledCheck_distinguishesNoUpcomingAlarmAndNotConfigured() = runTest {
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)

        // No alarms at all.
        val f = Fixture()
        f.repo.registerAccount("Alice", "alice-pass").getOrThrow()
        f.repo.setQrHomeLocationForActiveUser("alice-pass", GeoPoint(HOME_LAT, HOME_LNG, 10f), 25).getOrThrow()
        assertEquals(
            LocationCheckOutcome.NoUpcomingAlarm,
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(5.0), midnight)
        )

        // Alarm exists but its owner has no saved QR home location.
        val g = Fixture()
        g.repo.registerAccount("Bob", "bob-pass").getOrThrow()
        g.repo.createAlarm("Bob Wake", 7, 0, EVERY_DAY).getOrThrow()
        assertEquals(
            LocationCheckOutcome.NotConfigured,
            g.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(5.0), midnight)
        )
        assertEquals(0, g.checkStateDao.snapshot()!!.checksUsedToday)

        // Skipped alarm for today -> NoUpcomingAlarm.
        val h = Fixture()
        val carol = h.registerWithHome("Carol", "carol-pass", alarmLabel = "Carol Wake", hour = 7, repeatMask = EVERY_DAY)
        val carolAlarm = h.alarmDao.getForUser(carol.id).single()
        h.alarmDao.update(carolAlarm.copy(skipDateKey = "2026-12-23"))
        assertEquals(
            LocationCheckOutcome.NoUpcomingAlarm,
            h.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(5.0), midnight)
        )

        // Disabled alarm -> NoUpcomingAlarm.
        h.alarmDao.update(carolAlarm.copy(enabled = false))
        assertEquals(
            LocationCheckOutcome.NoUpcomingAlarm,
            h.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(5.0), midnight)
        )

        // Enabled alarm whose time already passed today -> NoUpcomingAlarm.
        h.alarmDao.update(carolAlarm.copy(enabled = true))
        assertEquals(
            LocationCheckOutcome.NoUpcomingAlarm,
            h.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.MIDNIGHT,
                pointMetersNorth(5.0),
                utcMillis(2026, 12, 23, 8, 0)
            )
        )
    }

    @Test
    fun evaluateScheduledCheck_indoorDriftGuardTreatsNoisyNearbyReadingAsAtHome() = runTest {
        val f = Fixture()
        f.registerWithHome("Alice", "alice-pass", alarmLabel = "Wake", hour = 7, repeatMask = EVERY_DAY)
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)

        // 40 m away with 40 m accuracy -> conservative 20 m <= 25 m radius -> AtHome.
        assertEquals(
            LocationCheckOutcome.AtHome,
            f.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.MIDNIGHT,
                pointMetersNorth(40.0, accuracy = 40f),
                midnight
            )
        )
        assertFalse(f.checkStateDao.snapshot()!!.pendingMidnightCheckup)
    }

    @Test
    fun scheduledCheck_usesAlarmOwnersEncryptedHomeNotActiveAccountOrAnotherUsers() = runTest {
        val f = Fixture()
        val alice = f.registerWithHome(
            "Alice",
            "alice-pass",
            latitude = 37.422,
            longitude = -122.084,
            alarmLabel = "Alice Wake",
            hour = 7,
            repeatMask = EVERY_DAY
        )
        f.repo.logout().getOrThrow()
        val bob = f.repo.registerAccount("Bob", "bob-pass").getOrThrow()
        f.repo.setQrHomeLocationForActiveUser("bob-pass", GeoPoint(40.7128, -74.0060, 8f), 25).getOrThrow()
        f.repo.createAlarm("Bob Wake", 8, 0, EVERY_DAY).getOrThrow()

        // Bob is the active account, but the earliest upcoming alarm (07:00) belongs to Alice.
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)
        val outcome = f.repo.evaluateScheduledLocationCheck(
            LocationCheckKind.MIDNIGHT,
            GeoPoint(40.7128, -74.0060, 8f), // near Bob's home, far from Alice's
            midnight
        )
        assertTrue(outcome is LocationCheckOutcome.AwayTriggeredMidnightCheckup)
        assertEquals("Alice Wake", (outcome as LocationCheckOutcome.AwayTriggeredMidnightCheckup).alarmLabel)
        assertEquals(alice.id, f.repo.getMidnightCheckup().userId)

        // Alice's stored blob cannot be decrypted under Bob's account id (AAD swap rejection).
        val aliceStored = f.userDao.getById(alice.id)!!
        assertNull(
            f.cipher.decrypt(
                bob.id,
                aliceStored.encryptedLocIv!!,
                aliceStored.encryptedLocCiphertext!!
            )
        )
        assertNotNull(
            f.cipher.decrypt(
                alice.id,
                aliceStored.encryptedLocIv!!,
                aliceStored.encryptedLocCiphertext!!
            )
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Midnight check-up + T-10m fallback flows
    // ---------------------------------------------------------------------------------------------

    @Test
    fun midnightCheckup_awayCreatesPending_confirmGoingHomeKeepsAlarmActive() = runTest {
        val f = Fixture()
        val alice = f.registerWithHome("Alice", "alice-pass", alarmLabel = "Morning", hour = 7, minute = 0, repeatMask = EVERY_DAY)
        val alarm = f.alarmDao.getForUser(alice.id).single()
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)

        val outcome = f.repo.evaluateScheduledLocationCheck(
            LocationCheckKind.MIDNIGHT,
            pointMetersNorth(250.0, accuracy = 10f),
            midnight
        )
        assertEquals(
            LocationCheckOutcome.AwayTriggeredMidnightCheckup(
                alarmId = alarm.id,
                alarmLabel = "Morning",
                alarmTimeText = "07:00",
                dateKey = "2026-12-23"
            ),
            outcome
        )

        val pending = f.repo.getMidnightCheckup()
        assertTrue(pending.isPending)
        assertEquals(alice.id, pending.userId)
        assertEquals("2026-12-23", pending.dateKey)
        assertEquals(alarm.id, pending.alarmId)
        assertEquals("Morning", pending.alarmLabel)
        assertEquals("07:00", pending.alarmTimeText)
        assertEquals(midnight, pending.createdAt)
        assertEquals(pending, f.repo.observeMidnightCheckup().first())

        val state = f.checkStateDao.snapshot()!!
        assertEquals(1, state.checksUsedToday)
        assertEquals("2026-12-23", state.lastMidnightCheckDateKey)

        // "Yes, going home" clears the pending prompt but leaves the alarm enabled and intact.
        f.repo.confirmGoingHomeForMidnightCheckup().getOrThrow()
        assertFalse(f.repo.getMidnightCheckup().isPending)
        assertNull(f.repo.getMidnightCheckup().alarmId)
        assertNull(f.repo.getMidnightCheckup().dateKey)
        assertFalse(f.repo.observeMidnightCheckup().first().isPending)

        val alarmAfter = f.alarmDao.getById(alarm.id)!!
        assertTrue(alarmAfter.enabled)
        assertNull(alarmAfter.skipDateKey)
        assertNull(alarmAfter.normalFallbackDateKey)
    }

    @Test
    fun midnightCheckup_skipToday_disablesOneShotAndSkipsOnlyTodayForRepeatingAlarm() = runTest {
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)
        val away = pointMetersNorth(300.0, accuracy = 10f)

        // One-shot alarm: skip disables it and records the skipped date.
        val oneShotFixture = Fixture()
        val alice = oneShotFixture.registerWithHome("Alice", "alice-pass", alarmLabel = "One shot", hour = 7, repeatMask = 0)
        val oneShot = oneShotFixture.alarmDao.getForUser(alice.id).single()
        assertTrue(
            oneShotFixture.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, away, midnight)
                is LocationCheckOutcome.AwayTriggeredMidnightCheckup
        )
        val skippedOneShot = oneShotFixture.repo.skipTodayAlarmForMidnightCheckup().getOrThrow()!!
        assertEquals(oneShot.id, skippedOneShot.id)
        assertFalse(skippedOneShot.enabled)
        assertEquals("2026-12-23", skippedOneShot.skipDateKey)
        val oneShotStored = oneShotFixture.alarmDao.getById(oneShot.id)!!
        assertFalse(oneShotStored.enabled)
        assertEquals("2026-12-23", oneShotStored.skipDateKey)
        assertFalse(oneShotFixture.repo.getMidnightCheckup().isPending)

        // Repeating alarm: skip keeps it enabled and skips ONLY today's occurrence.
        val repeatFixture = Fixture()
        val bob = repeatFixture.registerWithHome("Bob", "bob-pass", alarmLabel = "Repeat", hour = 7, repeatMask = EVERY_DAY)
        val repeating = repeatFixture.alarmDao.getForUser(bob.id).single()
        assertTrue(
            repeatFixture.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, away, midnight)
                is LocationCheckOutcome.AwayTriggeredMidnightCheckup
        )
        val skippedRepeating = repeatFixture.repo.skipTodayAlarmForMidnightCheckup().getOrThrow()!!
        assertEquals(repeating.id, skippedRepeating.id)
        assertTrue(skippedRepeating.enabled)
        assertEquals("2026-12-23", skippedRepeating.skipDateKey)
        val repeatStored = repeatFixture.alarmDao.getById(repeating.id)!!
        assertTrue(repeatStored.enabled)
        assertEquals("2026-12-23", repeatStored.skipDateKey)
        assertFalse(repeatFixture.repo.getMidnightCheckup().isPending)

        // Today's occurrence is skipped (no upcoming alarm on the same date) ...
        assertNull(
            GeofenceEvaluator.findNextUpcomingAlarmForDate(
                repeatFixture.alarmDao.getEnabled().map { it.toDomain() },
                utcMillis(2026, 12, 23, 6, 0),
                "2026-12-23",
                TimeZone.getTimeZone("UTC")
            )
        )
        // ... while the next calendar day still fires normally.
        repeatFixture.now = utcMillis(2026, 12, 24, 0, 0, 5)
        assertEquals(
            LocationCheckOutcome.AtHome,
            repeatFixture.repo.evaluateScheduledLocationCheck(
                LocationCheckKind.MIDNIGHT,
                pointMetersNorth(5.0, accuracy = 10f),
                repeatFixture.now
            )
        )
    }

    @Test
    fun preAlarmCheck_awaySetsNormalFallbackDateKey_andNormalDismissOnlyAllowedForFallbackLocks() = runTest {
        val f = Fixture()
        val alice = f.registerWithHome("Alice", "alice-pass", alarmLabel = "Work", hour = 7, repeatMask = EVERY_DAY)
        val alarm = f.alarmDao.getForUser(alice.id).single()
        val secret = f.repo.generateNewOneTimeQrForActiveUser().getOrThrow()
        val midnight = utcMillis(2026, 12, 23, 0, 0, 5)
        val preAlarm = utcMillis(2026, 12, 23, 6, 50)

        // No ringing lock yet: normal dismiss fails closed.
        assertTrue(f.repo.clearNormalFallbackRingingLock().isFailure)

        // Midnight away creates a pending check-up.
        assertTrue(
            f.repo.evaluateScheduledLocationCheck(LocationCheckKind.MIDNIGHT, pointMetersNorth(300.0), midnight)
                is LocationCheckOutcome.AwayTriggeredMidnightCheckup
        )
        assertTrue(f.repo.getMidnightCheckup().isPending)

        // T-10m pre-alarm check while away sets normalFallbackDateKey and clears the stale pending check-up.
        val outcome = f.repo.evaluateScheduledLocationCheck(
            LocationCheckKind.PRE_ALARM_10M,
            pointMetersNorth(300.0, accuracy = 10f),
            preAlarm
        )
        assertEquals(
            LocationCheckOutcome.AwayTriggeredNormalFallback(alarm.id, "Work", "2026-12-23"),
            outcome
        )
        val stored = f.alarmDao.getById(alarm.id)!!
        assertEquals("2026-12-23", stored.normalFallbackDateKey)
        assertTrue(stored.enabled)
        assertFalse(f.repo.getMidnightCheckup().isPending)
        assertNull(f.repo.getMidnightCheckup().alarmId)
        assertEquals("2026-12-23", f.repo.getAlarmById(alarm.id)!!.normalFallbackDateKey)

        val state = f.checkStateDao.snapshot()!!
        assertEquals(2, state.checksUsedToday)
        assertEquals("2026-12-23", state.lastPreAlarmCheckDateKey)

        // Normal-fallback ringing lock can be dismissed normally.
        val normalLock = f.repo.enterRingingLock(alarm.id, alice.id, alarm.label, isNormalFallback = true)
        assertTrue(normalLock.isRinging)
        assertTrue(normalLock.isNormalFallback)
        // A second ring attempt must not displace the active lock or its fallback flag.
        val displaced = f.repo.enterRingingLock(alarm.id, alice.id, alarm.label, isNormalFallback = false)
        assertEquals(alarm.id, displaced.alarmId)
        assertTrue(displaced.isNormalFallback)

        f.repo.clearNormalFallbackRingingLock().getOrThrow()
        assertFalse(f.repo.getRingingLock().isRinging)
        assertFalse(f.repo.getRingingLock().isNormalFallback)
        // Repeating alarm stays enabled after normal dismissal.
        assertTrue(f.alarmDao.getById(alarm.id)!!.enabled)

        // QR-protected ringing lock refuses normal dismiss with the exact exception.
        val qrLock = f.repo.enterRingingLock(alarm.id, alice.id, alarm.label, isNormalFallback = false)
        assertFalse(qrLock.isNormalFallback)
        val blocked = f.repo.clearNormalFallbackRingingLock()
        assertTrue(blocked.isFailure)
        val error = blocked.exceptionOrNull()
        assertTrue(error is RingingLockedException)
        assertEquals("Normal dismiss is blocked for QR-protected alarms.", error!!.message)
        assertTrue(f.repo.getRingingLock().isRinging)

        // QR unlock still clears the QR-protected ring.
        assertEquals(QrVerificationResult.Valid, f.repo.clearRingingLockByQr(secret.payload))
        assertFalse(f.repo.getRingingLock().isRinging)
        assertTrue(f.alarmDao.getById(alarm.id)!!.enabled)
    }

    companion object {
        private const val HOME_LAT = 37.422
        private const val HOME_LNG = -122.084
        private const val EVERY_DAY =
            RepeatDays.MON or RepeatDays.TUE or RepeatDays.WED or RepeatDays.THU or
                RepeatDays.FRI or RepeatDays.SAT or RepeatDays.SUN
        private const val METERS_PER_DEGREE_LATITUDE = 111_194.92664455873 // 6_371_000 * PI / 180

        private fun utcMillis(
            year: Int,
            month: Int,
            day: Int,
            hour: Int,
            minute: Int,
            second: Int = 0
        ): Long = LocalDateTime.of(year, month, day, hour, minute, second)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()

        private fun pointMetersNorth(
            meters: Double,
            accuracy: Float = 10f,
            mock: Boolean = false,
            baseLat: Double = HOME_LAT,
            baseLng: Double = HOME_LNG
        ): GeoPoint = GeoPoint(
            latitude = baseLat + meters / METERS_PER_DEGREE_LATITUDE,
            longitude = baseLng,
            accuracyMeters = accuracy,
            isMock = mock
        )
    }
}
