package com.qrwake.app.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.qrwake.app.QrWakeApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives AlarmManager triggers. Verifies the alarm still exists and is enabled, enters the
 * persistent ringing lock, starts [AlarmRingingService], and reschedules repeating alarms.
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

        val userId = alarm?.userId ?: extrasUserId
        val label = alarm?.label?.takeIf { it.isNotBlank() } ?: extrasLabel.ifBlank { "QuakeUp Alarm" }
        if (alarmId < 0L && userId.isBlank()) {
            Log.w(TAG, "Ignoring malformed alarm trigger without alarm id or user id")
            return
        }

        // Persist ringing lock BEFORE starting the service so reboot / process death cannot bypass it.
        try {
            app.repository.enterRingingLock(alarmId, userId, label)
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
