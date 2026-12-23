package com.qrwake.app.location

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.qrwake.app.alarm.computeNextTriggerMillis
import com.qrwake.app.domain.location.GeofenceEvaluator
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.LocationCheckSchedulerContract
import com.qrwake.app.domain.model.LocationDefaults
import java.util.Calendar

/**
 * Schedules at most TWO on-device location checks per day when the user has a saved QR home
 * location and at least one enabled alarm:
 *
 *  1. Midnight Check-Up at 00:00:05 local time (asks "still away from home?").
 *  2. T-10 minute pre-alarm check before the next enabled alarm.
 *
 * No other periodic or background polling is ever scheduled.
 */
class LocationCheckScheduler(context: Context) : LocationCheckSchedulerContract {

    private val appContext: Context = context.applicationContext

    private fun alarmManager(): AlarmManager? =
        appContext.getSystemService(AlarmManager::class.java)

    override fun syncSchedules(enabledAlarms: List<AlarmItem>, hasAnyQrLocation: Boolean) {
        val activeAlarms = enabledAlarms.filter { it.enabled }
        if (!hasAnyQrLocation || activeAlarms.isEmpty()) {
            cancelAll()
            return
        }
        val manager = alarmManager()
        if (manager == null) {
            cancelAll()
            return
        }

        val now = System.currentTimeMillis()
        try {
            // 1) Midnight check-up: 00:00:05 local time on the next local day.
            val midnightTriggerAt = computeNextMidnightCheckMillis(now)
            scheduleTrigger(
                manager = manager,
                requestCode = REQUEST_CODE_MIDNIGHT,
                action = ACTION_CHECK_MIDNIGHT,
                triggerAtMillis = midnightTriggerAt
            )

            // 2) T-10 minutes before the earliest upcoming non-skipped enabled alarm.
            val nextAlarmTriggerAt = activeAlarms.mapNotNull { alarm ->
                var trigger = computeNextTriggerMillis(
                    hour = alarm.hour,
                    minute = alarm.minute,
                    repeatDaysMask = alarm.repeatDaysMask,
                    nowMillis = now
                )
                val dateKey = GeofenceEvaluator.localDateKey(trigger)
                if (alarm.skipDateKey == dateKey) {
                    if (alarm.repeatDaysMask == 0) {
                        null
                    } else {
                        computeNextTriggerMillis(
                            hour = alarm.hour,
                            minute = alarm.minute,
                            repeatDaysMask = alarm.repeatDaysMask,
                            nowMillis = trigger + 60_000L
                        )
                    }
                } else {
                    trigger
                }
            }.minOrNull()
            val preAlarmTriggerAt = nextAlarmTriggerAt?.let { it - PRE_ALARM_LEAD_MILLIS }
            if (preAlarmTriggerAt != null && preAlarmTriggerAt > now + MIN_SCHEDULE_LEAD_MILLIS) {
                scheduleTrigger(
                    manager = manager,
                    requestCode = REQUEST_CODE_PRE_ALARM,
                    action = ACTION_CHECK_PRE_ALARM,
                    triggerAtMillis = preAlarmTriggerAt
                )
            } else {
                cancelTrigger(manager, REQUEST_CODE_PRE_ALARM, ACTION_CHECK_PRE_ALARM)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to sync scheduled location checks", t)
        }
    }

    override fun cancelAll() {
        val manager = alarmManager() ?: return
        try {
            cancelTrigger(manager, REQUEST_CODE_MIDNIGHT, ACTION_CHECK_MIDNIGHT)
            cancelTrigger(manager, REQUEST_CODE_PRE_ALARM, ACTION_CHECK_PRE_ALARM)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to cancel scheduled location checks", t)
        }
    }

    private fun scheduleTrigger(
        manager: AlarmManager,
        requestCode: Int,
        action: String,
        triggerAtMillis: Long
    ) {
        val pendingIntent = buildPendingIntent(requestCode, action, PendingIntent.FLAG_UPDATE_CURRENT)
            ?: return
        val exact = canScheduleExactAlarms(manager)
        try {
            if (exact) {
                manager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            } else {
                manager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            }
        } catch (_: SecurityException) {
            // Exact alarm capability can change between check and call; degrade gracefully.
            try {
                manager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to schedule location check action=$action", t)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to schedule location check action=$action", t)
        }
    }

    private fun cancelTrigger(manager: AlarmManager, requestCode: Int, action: String) {
        val existing = buildPendingIntent(requestCode, action, PendingIntent.FLAG_NO_CREATE) ?: return
        manager.cancel(existing)
        existing.cancel()
    }

    private fun buildPendingIntent(requestCode: Int, action: String, flags: Int): PendingIntent? {
        val intent = Intent(appContext, LocationCheckReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            flags or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun canScheduleExactAlarms(manager: AlarmManager): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { manager.canScheduleExactAlarms() }.getOrDefault(false)
        } else {
            true
        }

    companion object {
        private const val TAG = "LocationCheckScheduler"

        const val ACTION_CHECK_MIDNIGHT = "com.qrwake.app.action.CHECK_LOCATION_MIDNIGHT"
        const val ACTION_CHECK_PRE_ALARM = "com.qrwake.app.action.CHECK_LOCATION_PRE_ALARM"

        const val REQUEST_CODE_MIDNIGHT = 43_001
        const val REQUEST_CODE_PRE_ALARM = 43_002

        private const val MIDNIGHT_OFFSET_SECONDS = 5
        private const val PRE_ALARM_LEAD_MILLIS =
            LocationDefaults.PRE_ALARM_LEAD_MINUTES * 60_000L
        private const val MIN_SCHEDULE_LEAD_MILLIS = 5_000L

        /**
         * Next local midnight at 00:00:05. Pure time calculation; never touches location data.
         */
        @JvmStatic
        fun computeNextMidnightCheckMillis(nowMillis: Long): Long {
            val calendar = Calendar.getInstance().apply {
                timeInMillis = nowMillis
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, MIDNIGHT_OFFSET_SECONDS)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_MONTH, 1)
            }
            return calendar.timeInMillis
        }
    }
}
