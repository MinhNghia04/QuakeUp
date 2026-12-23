package com.qrwake.app.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.qrwake.app.MainActivity
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.AlarmSchedulerContract
import com.qrwake.app.domain.model.RepeatDays
import java.util.Calendar

/**
 * Pure helper that computes the next epoch-millis trigger for an alarm schedule.
 *
 * [repeatDaysMask] uses bits 0..6 for Mon..Sun (matching [RepeatDays]); 0 means a one-shot alarm
 * that fires at the next occurrence of [hour]:[minute] (today if still in the future, else tomorrow).
 */
fun computeNextTriggerMillis(
    hour: Int,
    minute: Int,
    repeatDaysMask: Int,
    nowMillis: Long
): Long = AlarmScheduler.computeNextTriggerMillis(hour, minute, repeatDaysMask, nowMillis)

class AlarmScheduler(private val context: Context) : AlarmSchedulerContract {

    private val appContext: Context = context.applicationContext

    private fun alarmManager(): AlarmManager? =
        appContext.getSystemService(AlarmManager::class.java)

    override fun canScheduleExactAlarms(): Boolean {
        val manager = alarmManager() ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.canScheduleExactAlarms()
        } else {
            true
        }
    }

    override fun schedule(alarm: AlarmItem): Boolean {
        if (!alarm.enabled) return false
        val manager = alarmManager() ?: return false
        val triggerAt = computeNextTriggerMillis(
            hour = alarm.hour,
            minute = alarm.minute,
            repeatDaysMask = alarm.repeatDaysMask,
            nowMillis = System.currentTimeMillis()
        )

        val fireIntent = Intent(appContext, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_TRIGGER_ALARM
            putExtra(AlarmReceiver.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmReceiver.EXTRA_USER_ID, alarm.userId)
            putExtra(AlarmReceiver.EXTRA_ALARM_LABEL, alarm.label)
            putExtra(AlarmReceiver.EXTRA_IS_TEST, false)
        }
        val firePendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCodeFor(alarm.id),
            fireIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val showIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val showPendingIntent = PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_SHOW,
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return try {
            if (canScheduleExactAlarms()) {
                manager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerAt, showPendingIntent),
                    firePendingIntent
                )
            } else {
                // Exact alarm permission not granted: fall back to an inexact, doze-friendly alarm.
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, firePendingIntent)
            }
            true
        } catch (_: SecurityException) {
            // Safety net if the platform rejects exact alarms despite the capability check.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, firePendingIntent)
                } else {
                    manager.set(AlarmManager.RTC_WAKEUP, triggerAt, firePendingIntent)
                }
                true
            } catch (_: Exception) {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun cancel(alarmId: Long) {
        val manager = alarmManager() ?: return
        val fireIntent = Intent(appContext, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_TRIGGER_ALARM
        }
        val existing = PendingIntent.getBroadcast(
            appContext,
            requestCodeFor(alarmId),
            fireIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (existing != null) {
            manager.cancel(existing)
            existing.cancel()
        }
    }

    override fun rescheduleAll(alarms: List<AlarmItem>) {
        alarms.forEach { alarm ->
            cancel(alarm.id)
            if (alarm.enabled) {
                schedule(alarm)
            }
        }
    }

    override fun triggerImmediateTestRing(alarm: AlarmItem) {
        AlarmNotificationHelper.ensureChannel(appContext)
        val intent = Intent(appContext, AlarmRingingService::class.java).apply {
            action = AlarmRingingService.ACTION_START_RINGING
            putExtra(AlarmRingingService.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmRingingService.EXTRA_USER_ID, alarm.userId)
            putExtra(AlarmRingingService.EXTRA_ALARM_LABEL, alarm.label.ifBlank { "Test Alarm" })
            putExtra(EXTRA_IS_TEST_RING, true)
        }
        try {
            androidx.core.content.ContextCompat.startForegroundService(appContext, intent)
        } catch (_: Exception) {
            try {
                appContext.startService(intent)
            } catch (_: Exception) {
                // Ignore: nothing else we can do if the OS refuses to start the service.
            }
        }
    }

    override fun stopRingingService() {
        val serviceIntent = Intent(appContext, AlarmRingingService::class.java)
        val stopIntent = Intent(appContext, AlarmRingingService::class.java).apply {
            action = AlarmRingingService.ACTION_STOP_RINGING
        }
        try {
            appContext.startService(stopIntent)
        } catch (_: Exception) {
            // Service may not be running or OS may restrict background starts; stopService below handles it.
        }
        try {
            appContext.stopService(serviceIntent)
        } catch (_: Exception) {
            // Ignore.
        }
    }

    companion object {
        private const val REQUEST_CODE_SHOW = 42_002
        internal const val EXTRA_IS_TEST_RING = "com.qrwake.app.extra.IS_TEST_RING"

        internal fun requestCodeFor(alarmId: Long): Int =
            (alarmId xor (alarmId ushr 32)).toInt() and 0x7FFF_FFFF

        /**
         * Pure helper computing the next trigger time in epoch millis.
         */
        @JvmStatic
        fun computeNextTriggerMillis(
            hour: Int,
            minute: Int,
            repeatDaysMask: Int,
            nowMillis: Long
        ): Long {
            val safeHour = ((hour % 24) + 24) % 24
            val safeMinute = ((minute % 60) + 60) % 60

            val cal = Calendar.getInstance()
            cal.timeInMillis = nowMillis
            cal.set(Calendar.HOUR_OF_DAY, safeHour)
            cal.set(Calendar.MINUTE, safeMinute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            if (cal.timeInMillis <= nowMillis) {
                cal.add(Calendar.DAY_OF_MONTH, 1)
            }
            if (repeatDaysMask == 0) {
                return cal.timeInMillis
            }
            for (offset in 0..7) {
                val bit = dayOfWeekBit(cal.get(Calendar.DAY_OF_WEEK))
                if (bit != 0 && (repeatDaysMask and bit) != 0) {
                    return cal.timeInMillis
                }
                cal.add(Calendar.DAY_OF_MONTH, 1)
            }
            return cal.timeInMillis
        }

        private fun dayOfWeekBit(calendarDayOfWeek: Int): Int = when (calendarDayOfWeek) {
            Calendar.MONDAY -> RepeatDays.MON
            Calendar.TUESDAY -> RepeatDays.TUE
            Calendar.WEDNESDAY -> RepeatDays.WED
            Calendar.THURSDAY -> RepeatDays.THU
            Calendar.FRIDAY -> RepeatDays.FRI
            Calendar.SATURDAY -> RepeatDays.SAT
            Calendar.SUNDAY -> RepeatDays.SUN
            else -> 0
        }
    }
}
