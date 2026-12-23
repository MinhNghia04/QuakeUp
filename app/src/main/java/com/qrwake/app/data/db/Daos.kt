package com.qrwake.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

@Dao
interface UserDao {
    @Query("SELECT * FROM users ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<UserEntity>>

    @Query("SELECT * FROM users WHERE id = :userId LIMIT 1")
    fun observeById(userId: String): Flow<UserEntity?>

    @Query("SELECT * FROM users WHERE id = :userId LIMIT 1")
    suspend fun getById(userId: String): UserEntity?

    @Query("SELECT * FROM users WHERE usernameNormalized = :normalizedUsername LIMIT 1")
    suspend fun getByNormalizedUsername(normalizedUsername: String): UserEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(user: UserEntity)

    @Update
    suspend fun update(user: UserEntity)

    @Query("DELETE FROM users WHERE id = :userId")
    suspend fun deleteById(userId: String)
}

@Dao
interface AlarmDao {
    @Query("SELECT * FROM alarms WHERE userId = :userId ORDER BY hour ASC, minute ASC, createdAt ASC")
    fun observeForUser(userId: String): Flow<List<AlarmEntity>>

    @Query("SELECT * FROM alarms ORDER BY hour ASC, minute ASC, createdAt ASC")
    fun observeAll(): Flow<List<AlarmEntity>>

    @Query("SELECT * FROM alarms WHERE id = :alarmId LIMIT 1")
    suspend fun getById(alarmId: Long): AlarmEntity?

    @Query("SELECT * FROM alarms WHERE userId = :userId ORDER BY hour ASC, minute ASC, createdAt ASC")
    suspend fun getForUser(userId: String): List<AlarmEntity>

    @Query("SELECT * FROM alarms WHERE enabled = 1 ORDER BY hour ASC, minute ASC, createdAt ASC")
    suspend fun getEnabled(): List<AlarmEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(alarm: AlarmEntity): Long

    @Update
    suspend fun update(alarm: AlarmEntity)

    @Query("DELETE FROM alarms WHERE id = :alarmId")
    suspend fun deleteById(alarmId: Long)
}

@Dao
interface RingingLockDao {
    @Query("SELECT * FROM ringing_lock WHERE singletonId = 1 LIMIT 1")
    fun observe(): Flow<RingingLockEntity?>

    @Query("SELECT * FROM ringing_lock WHERE singletonId = 1 LIMIT 1")
    suspend fun get(): RingingLockEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(lock: RingingLockEntity)

    @Query("DELETE FROM ringing_lock")
    suspend fun clear()
}

@Dao
interface SessionDao {
    @Query("SELECT * FROM session WHERE singletonId = 1 LIMIT 1")
    fun observe(): Flow<SessionEntity?>

    @Query("SELECT * FROM session WHERE singletonId = 1 LIMIT 1")
    suspend fun get(): SessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: SessionEntity)
}

@Dao
interface LocationCheckStateDao {
    @Query("SELECT * FROM location_check_state WHERE singletonId = 1 LIMIT 1")
    fun observe(): Flow<LocationCheckStateEntity?>

    @Query("SELECT * FROM location_check_state WHERE singletonId = 1 LIMIT 1")
    suspend fun get(): LocationCheckStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: LocationCheckStateEntity)
}

/**
 * Pure in-memory fallback implementation used when a repository is constructed directly in
 * JVM tests without a Room database. Production code always supplies the Room DAO.
 */
class InMemoryLocationCheckStateDao : LocationCheckStateDao {
    private val state = MutableStateFlow<LocationCheckStateEntity?>(null)

    override fun observe(): Flow<LocationCheckStateEntity?> = state

    override suspend fun get(): LocationCheckStateEntity? = state.value

    override suspend fun upsert(state: LocationCheckStateEntity) {
        this.state.value = state
    }
}
