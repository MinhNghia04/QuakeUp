package com.qrwake.app.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.qrwake.app.QrWakeApplication
import com.qrwake.app.domain.model.LocationCheckSchedulerContract
import com.qrwake.app.location.LocationCheckScheduler
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives AlarmManager triggers. Verifies the alarm still exists and is enabled, honors
 * single-date [com.qrwake.app.domain.model.AlarmItem.skipDateKey] and
 * [com.qrwake.app.domain.model.AlarmItem.normalFallbackDateKey] overrides, enters the persistent
 * ringing lock, starts [AlarmRingingService], reschedules repeating alarms, and keeps the two
 * daily location checks in sync.
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                handleAlarm(appContext, intent)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed handling alarm broadcast", t)
            } finally {
                try {
                    pendingResult.finish()
                } catch (_: Throwable) {
                    // Ignore.
                }
            }
        }
    }

    private suspend fun handleAlarm(context: Context, intent: Intent) {
        val app = context as? QrWakeApplication ?: return
        val alarmId = intent.getLongExtra(EXTRA_ALARM_ID, -1L)
        val isTest = intent.getBooleanExtra(EXTRA_IS_TEST, false)
        val extrasUserId = intent.getStringExtra(EXTRA_USER_ID).orEmpty()
        val extrasLabel = intent.getStringExtra(EXTRA_ALARM_LABEL).orEmpty()

        val alarm = if (alarmId >= 0L) app.repository.getAlarmById(alarmId) else null

        if (!isTest) {
            // Real alarm: must exist and still be enabled.
            if (alarm == null || !alarm.enabled) {
                Log.w(TAG, "Ignoring alarm trigger for missing or disabled alarm id=$alarmId")
                return
            }
        }

        val todayKey = localDateKey()

        // Midnight check-up "No, turn off alarm for today": do not ring on this date.
        // Repeating alarms still need their next occurrence scheduled; then exit cleanly.
        if (!isTest && alarm != null && alarm.skipDateKey == todayKey) {
            if (alarm.repeatDaysMask != 0 && alarm.enabled) {
                try {
                    app.alarmScheduler.schedule(alarm)
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to reschedule skipped repeating alarm id=${alarm.id}", t)
                }
            }
            syncLocationSchedules(app, context)
            return
        }

        val userId = alarm?.userId ?: extrasUserId
        val label = alarm?.label?.takeIf { it.isNotBlank() } ?: extrasLabel.ifBlank { "QuakeUp Alarm" }
        if (alarmId < 0L && userId.isBlank()) {
            Log.w(TAG, "Ignoring malformed alarm trigger without alarm id or user id")
            return
        }

        // T-10m away check downgraded today's occurrence to a normal dismissable alarm.
        val isNormalFallback = !isTest && alarm != null && alarm.normalFallbackDateKey == todayKey

        // Persist ringing lock BEFORE starting the service so reboot / process death cannot bypass it.
        try {
            app.repository.enterRingingLock(
                alarmId = alarmId,
                userId = userId,
                alarmLabel = label,
                isNormalFallback = isNormalFallback
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to persist ringing lock", t)
        }

        AlarmNotificationHelper.ensureChannel(context)
        val serviceIntent = Intent(context, AlarmRingingService::class.java).apply {
            action = AlarmRingingService.ACTION_START_RINGING
            putExtra(AlarmRingingService.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmRingingService.EXTRA_USER_ID, userId)
            putExtra(AlarmRingingService.EXTRA_ALARM_LABEL, label)
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start AlarmRingingService", t)
        }

        // Repeating alarms need their next occurrence scheduled now.
        if (!isTest && alarm != null && alarm.repeatDaysMask != 0 && alarm.enabled) {
            try {
                app.alarmScheduler.schedule(alarm)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to reschedule repeating alarm id=${alarm.id}", t)
            }
        }

        // Keep the two daily location checks aligned with the next alarm occurrence.
        syncLocationSchedules(app, context)
    }

    private suspend fun syncLocationSchedules(app: QrWakeApplication, context: Context) {
        try {
            val scheduler = resolveLocationCheckScheduler(app, context)
            val enabledAlarms = try {
                app.repository.getEnabledAlarmsForBoot()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed loading enabled alarms for location schedule sync", t)
                return
            }
            val hasAnyQrLocation = enabledAlarms
                .map { it.userId }
                .distinct()
                .any { userId ->
                    try {
                        app.repository.getUserById(userId)?.hasQrLocation == true
                    } catch (_: Throwable) {
                        false
                    }
                }
            scheduler.syncSchedules(enabledAlarms, hasAnyQrLocation)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed syncing location check schedules", t)
        }
    }

    private fun resolveLocationCheckScheduler(
        app: QrWakeApplication,
        context: Context
    ): LocationCheckSchedulerContract =
        runCatching { app.locationCheckScheduler }.getOrNull() ?: LocationCheckScheduler(context)

    private fun localDateKey(nowMillis: Long = System.currentTimeMillis()): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return formatter.format(Date(nowMillis))
    }

    companion object {
        private const val TAG = "AlarmReceiver"

        const val ACTION_TRIGGER_ALARM = "com.qrwake.app.action.TRIGGER_ALARM"
        const val EXTRA_ALARM_ID = "com.qrwake.app.extra.ALARM_ID"
        const val EXTRA_USER_ID = "com.qrwake.app.extra.USER_ID"
        const val EXTRA_ALARM_LABEL = "com.qrwake.app.extra.ALARM_LABEL"
        const val EXTRA_IS_TEST = "com.qrwake.app.extra.IS_TEST"
    }
}
