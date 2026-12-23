package com.qrwake.app.location

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.qrwake.app.QrWakeApplication
import com.qrwake.app.alarm.AlarmNotificationHelper
import com.qrwake.app.domain.model.LocationCheckKind
import com.qrwake.app.domain.model.LocationCheckOutcome
import com.qrwake.app.domain.model.LocationCheckSchedulerContract
import com.qrwake.app.domain.model.LocationReaderContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles the two scheduled on-device location checks (midnight check-up and T-10 minute
 * pre-alarm check). Reads one ephemeral fix, asks the repository to evaluate it, optionally posts
 * the high-priority midnight check-up notification (never containing coordinates), and reschedules
 * the next checks.
 */
class LocationCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val kind = when (intent.action) {
            LocationCheckScheduler.ACTION_CHECK_MIDNIGHT -> LocationCheckKind.MIDNIGHT
            LocationCheckScheduler.ACTION_CHECK_PRE_ALARM -> LocationCheckKind.PRE_ALARM_10M
            else -> return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                handleCheck(appContext, kind)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed handling scheduled location check kind=$kind", t)
            } finally {
                try {
                    pendingResult.finish()
                } catch (_: Throwable) {
                    // Ignore.
                }
            }
        }
    }

    private suspend fun handleCheck(context: Context, kind: LocationCheckKind) {
        val app = context as? QrWakeApplication ?: return
        val reader = resolveLocationReader(app, context)
        val scheduler = resolveLocationCheckScheduler(app, context)

        try {
            val nowMillis = System.currentTimeMillis()
            // Enforce strict daily 2-check quota & eligibility BEFORE waking GPS hardware!
            val eligible = app.repository.canRunScheduledLocationCheck(kind, nowMillis)
            if (!eligible) {
                return
            }

            val point = try {
                reader.readSingleHighAccuracyFix(LOCATION_FIX_TIMEOUT_MS)
            } catch (t: Throwable) {
                Log.w(TAG, "On-device location read failed kind=$kind", t)
                null
            }

            if (point != null) {
                val outcome = app.repository.evaluateScheduledLocationCheck(
                    kind = kind,
                    currentPoint = point,
                    nowMillis = System.currentTimeMillis()
                )
                if (outcome is LocationCheckOutcome.AwayTriggeredMidnightCheckup) {
                    // Notification contains only alarm label/time — NEVER coordinates.
                    AlarmNotificationHelper.showMidnightCheckupNotification(
                        context = context,
                        alarmLabel = outcome.alarmLabel,
                        alarmTimeText = outcome.alarmTimeText
                    )
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed evaluating scheduled location check kind=$kind", t)
        } finally {
            syncNextSchedules(app, scheduler)
        }
    }

    private suspend fun syncNextSchedules(
        app: QrWakeApplication,
        scheduler: LocationCheckSchedulerContract
    ) {
        try {
            val enabledAlarms = try {
                app.repository.getEnabledAlarmsForBoot()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed loading enabled alarms for location reschedule", t)
                return
            }
            val configuredUserIds = enabledAlarms
                .map { it.userId }
                .distinct()
                .filter { userId ->
                    try {
                        app.repository.getUserById(userId)?.hasQrLocation == true
                    } catch (_: Throwable) {
                        false
                    }
                }
                .toSet()
            val configuredAlarms = enabledAlarms.filter { it.userId in configuredUserIds }
            scheduler.syncSchedules(configuredAlarms, configuredUserIds.isNotEmpty())
        } catch (t: Throwable) {
            Log.e(TAG, "Failed syncing next location checks", t)
        }
    }

    private fun resolveLocationReader(
        app: QrWakeApplication,
        context: Context
    ): LocationReaderContract =
        runCatching { app.locationReader }.getOrNull() ?: OnDeviceLocationReader(context)

    private fun resolveLocationCheckScheduler(
        app: QrWakeApplication,
        context: Context
    ): LocationCheckSchedulerContract =
        runCatching { app.locationCheckScheduler }.getOrNull() ?: LocationCheckScheduler(context)

    companion object {
        private const val TAG = "LocationCheckReceiver"
        private const val LOCATION_FIX_TIMEOUT_MS = 12_000L

        const val EXTRA_OPEN_MIDNIGHT_CHECKUP =
            AlarmNotificationHelper.EXTRA_OPEN_MIDNIGHT_CHECKUP
    }
}
