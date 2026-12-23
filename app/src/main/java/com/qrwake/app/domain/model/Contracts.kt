package com.qrwake.app.domain.model

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import kotlinx.coroutines.flow.Flow

interface AppRepository {
    fun observeActiveUser(): Flow<UserAccount?>
    fun observeAllUsers(): Flow<List<UserAccount>>
    fun observeAlarmsForActiveUser(): Flow<List<AlarmItem>>
    fun observeRingingLock(): Flow<RingingLockState>

    suspend fun getActiveUser(): UserAccount?
    suspend fun getUserById(userId: String): UserAccount?
    suspend fun getAlarmById(alarmId: Long): AlarmItem?
    suspend fun getEnabledAlarmsForBoot(): List<AlarmItem>
    suspend fun getRingingLock(): RingingLockState

    suspend fun registerAccount(username: String, password: String): Result<UserAccount>
    suspend fun loginAccount(username: String, password: String): Result<UserAccount>
    suspend fun logout(): Result<Unit>

    suspend fun createAlarm(
        label: String,
        hour: Int,
        minute: Int,
        repeatDaysMask: Int,
        enabled: Boolean = true
    ): Result<AlarmItem>

    suspend fun updateAlarm(alarm: AlarmItem): Result<AlarmItem>
    suspend fun setAlarmEnabled(alarmId: Long, enabled: Boolean): Result<AlarmItem>
    suspend fun deleteAlarm(alarmId: Long): Result<Unit>

    suspend fun generateNewOneTimeQrForActiveUser(): Result<OneTimeQrSecret>

    suspend fun enterRingingLock(alarmId: Long, userId: String, alarmLabel: String): RingingLockState
    suspend fun verifyScannedQrForRingingAlarm(rawPayload: String): QrVerificationResult
    suspend fun clearRingingLockByQr(rawPayload: String): QrVerificationResult

    suspend fun verifyEmergencyPasswordForRingingAlarm(password: String): Boolean
    suspend fun clearRingingLockByEmergencyShmup(passwordVerified: Boolean): Result<Unit>
}

interface QrExporter {
    fun generateQrBitmap(payload: String, sizePx: Int = 900): Bitmap
    fun exportPng(context: Context, secret: OneTimeQrSecret): ExportResult
    fun exportPdf(context: Context, secret: OneTimeQrSecret): ExportResult
    fun createShareIntent(context: Context, uriString: String, mimeType: String, title: String): Intent
}

interface AlarmSchedulerContract {
    fun canScheduleExactAlarms(): Boolean
    fun schedule(alarm: AlarmItem): Boolean
    fun cancel(alarmId: Long)
    fun rescheduleAll(alarms: List<AlarmItem>)
    fun triggerImmediateTestRing(alarm: AlarmItem)
    fun stopRingingService()
}
