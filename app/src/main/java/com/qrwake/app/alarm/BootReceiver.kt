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
 * Restores alarms after reboot / app update. Re-schedules every enabled alarm and, if the device
 * rebooted while an alarm was still ringing (persistent ringing lock), immediately restarts
 * [AlarmRingingService] so the lock cannot be bypassed by rebooting.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in HANDLED_ACTIONS) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                restoreAfterBoot(appContext)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed restoring alarm state after $action", t)
            } finally {
                try {
                    pendingResult.finish()
                } catch (_: Throwable) {
                    // Ignore.
                }
            }
        }
    }

    private suspend fun restoreAfterBoot(context: Context) {
        val app = context as? QrWakeApplication ?: return

        val enabledAlarms = try {
            app.repository.getEnabledAlarmsForBoot()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed loading alarms for boot reschedule", t)
            emptyList()
        }
        try {
            app.alarmScheduler.rescheduleAll(enabledAlarms)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed rescheduling alarms after boot", t)
        }

        val ringLock = try {
            app.repository.getRingingLock()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed reading ringing lock after boot", t)
            null
        }
        if (ringLock?.isRinging == true) {
            AlarmNotificationHelper.ensureChannel(context)
            val serviceIntent = Intent(context, AlarmRingingService::class.java).apply {
                action = AlarmRingingService.ACTION_START_RINGING
                putExtra(AlarmRingingService.EXTRA_ALARM_ID, ringLock.alarmId ?: -1L)
                putExtra(AlarmRingingService.EXTRA_USER_ID, ringLock.userId.orEmpty())
                putExtra(
                    AlarmRingingService.EXTRA_ALARM_LABEL,
                    ringLock.alarmLabel?.takeIf { it.isNotBlank() } ?: "QuakeUp Alarm"
                )
            }
            try {
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed restarting ringing service after boot", t)
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"

        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }
}
