package com.qrwake.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.LocationDefaults
import com.qrwake.app.domain.model.MidnightCheckupState
import com.qrwake.app.domain.model.RingingLockState
import com.qrwake.app.domain.model.UserAccount

@Entity(
    tableName = "users",
    indices = [Index(value = ["usernameNormalized"], unique = true)]
)
data class UserEntity(
    @PrimaryKey val id: String,
    val username: String,
    val usernameNormalized: String,
    val passwordSalt: String,
    val passwordHash: String,
    val activeQrSalt: String?,
    val activeQrHash: String?,
    val qrKeyVersion: Int,
    val qrCreatedAt: Long?,
    val createdAt: Long,
    val encryptedLocIv: String? = null,
    val encryptedLocCiphertext: String? = null,
    @ColumnInfo(defaultValue = "25")
    val qrLocationRadiusMeters: Int = LocationDefaults.DEFAULT_PROXIMITY_RADIUS_METERS,
    val qrLocationUpdatedAt: Long? = null
)

@Entity(
    tableName = "alarms",
    indices = [Index(value = ["userId"])]
)
data class AlarmEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val userId: String,
    val label: String,
    val hour: Int,
    val minute: Int,
    val repeatDaysMask: Int,
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val skipDateKey: String? = null,
    val normalFallbackDateKey: String? = null
)

@Entity(tableName = "ringing_lock")
data class RingingLockEntity(
    @PrimaryKey val singletonId: Int = 1,
    val isRinging: Boolean = false,
    val alarmId: Long? = null,
    val userId: String? = null,
    val alarmLabel: String? = null,
    val triggeredAt: Long? = null,
    @ColumnInfo(defaultValue = "0")
    val isNormalFallback: Boolean = false
)

@Entity(tableName = "session")
data class SessionEntity(
    @PrimaryKey val singletonId: Int = 1,
    val activeUserId: String? = null
)

@Entity(tableName = "location_check_state")
data class LocationCheckStateEntity(
    @PrimaryKey val singletonId: Int = 1,
    val lastCheckDateKey: String? = null,
    val checksUsedToday: Int = 0,
    val lastMidnightCheckDateKey: String? = null,
    val lastPreAlarmCheckDateKey: String? = null,
    val pendingMidnightCheckup: Boolean = false,
    val pendingUserId: String? = null,
    val pendingDateKey: String? = null,
    val pendingAlarmId: Long? = null,
    val pendingAlarmLabel: String? = null,
    val pendingAlarmTimeText: String? = null,
    val pendingCreatedAt: Long? = null
)

fun UserEntity.hasStoredQrLocation(): Boolean =
    !encryptedLocIv.isNullOrBlank() && !encryptedLocCiphertext.isNullOrBlank()

fun UserEntity.toDomain(): UserAccount = UserAccount(
    id = id,
    username = username,
    qrKeyVersion = qrKeyVersion,
    qrCreatedAt = qrCreatedAt,
    hasActiveQr = !activeQrSalt.isNullOrBlank() && !activeQrHash.isNullOrBlank(),
    createdAt = createdAt,
    hasQrLocation = hasStoredQrLocation(),
    qrLocationRadiusMeters = qrLocationRadiusMeters,
    qrLocationUpdatedAt = qrLocationUpdatedAt
)

fun AlarmEntity.toDomain(): AlarmItem = AlarmItem(
    id = id,
    userId = userId,
    label = label,
    hour = hour,
    minute = minute,
    repeatDaysMask = repeatDaysMask,
    enabled = enabled,
    createdAt = createdAt,
    updatedAt = updatedAt,
    skipDateKey = skipDateKey,
    normalFallbackDateKey = normalFallbackDateKey
)

fun RingingLockEntity.toDomain(): RingingLockState = RingingLockState(
    isRinging = isRinging,
    alarmId = alarmId,
    userId = userId,
    alarmLabel = alarmLabel,
    triggeredAt = triggeredAt,
    isNormalFallback = isNormalFallback
)

fun LocationCheckStateEntity.toMidnightCheckupState(): MidnightCheckupState = MidnightCheckupState(
    isPending = pendingMidnightCheckup,
    userId = pendingUserId,
    dateKey = pendingDateKey,
    alarmId = pendingAlarmId,
    alarmLabel = pendingAlarmLabel,
    alarmTimeText = pendingAlarmTimeText,
    createdAt = pendingCreatedAt
)

fun LocationCheckStateEntity.clearedPending(): LocationCheckStateEntity = copy(
    pendingMidnightCheckup = false,
    pendingUserId = null,
    pendingDateKey = null,
    pendingAlarmId = null,
    pendingAlarmLabel = null,
    pendingAlarmTimeText = null,
    pendingCreatedAt = null
)
