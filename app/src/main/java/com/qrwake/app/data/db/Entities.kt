package com.qrwake.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.qrwake.app.domain.model.AlarmItem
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
    val createdAt: Long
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
    val updatedAt: Long
)

@Entity(tableName = "ringing_lock")
data class RingingLockEntity(
    @PrimaryKey val singletonId: Int = 1,
    val isRinging: Boolean = false,
    val alarmId: Long? = null,
    val userId: String? = null,
    val alarmLabel: String? = null,
    val triggeredAt: Long? = null
)

@Entity(tableName = "session")
data class SessionEntity(
    @PrimaryKey val singletonId: Int = 1,
    val activeUserId: String? = null
)

fun UserEntity.toDomain(): UserAccount = UserAccount(
    id = id,
    username = username,
    qrKeyVersion = qrKeyVersion,
    qrCreatedAt = qrCreatedAt,
    hasActiveQr = !activeQrSalt.isNullOrBlank() && !activeQrHash.isNullOrBlank(),
    createdAt = createdAt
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
    updatedAt = updatedAt
)

fun RingingLockEntity.toDomain(): RingingLockState = RingingLockState(
    isRinging = isRinging,
    alarmId = alarmId,
    userId = userId,
    alarmLabel = alarmLabel,
    triggeredAt = triggeredAt
)
