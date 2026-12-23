package com.qrwake.app.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.qrwake.app.AlarmRingingActivity
import com.qrwake.app.MainActivity

/**
 * Builds the high-importance notifications used by QuakeUp:
 *  - the full-screen-intent foreground notification while an alarm rings (sound is played by
 *    [AlarmRingingService] itself), and
 *  - the midnight "Still away from home?" location check-up prompt.
 */
object AlarmNotificationHelper {

    const val CHANNEL_ID = "qrwake_alarm_ringing"
    private const val CHANNEL_NAME = "Alarm Ringing"
    private const val CHANNEL_DESCRIPTION = "Full-screen ringing alerts that require scanning your printed QR key."

    const val LOCATION_CHECKUP_CHANNEL_ID = "quakeup_location_checkup"
    private const val LOCATION_CHECKUP_CHANNEL_NAME = "Location Check-Up"
    private const val LOCATION_CHECKUP_CHANNEL_DESCRIPTION =
        "Two offline location checks per day: midnight check-up and 10 minutes before your next alarm."

    /** Extra read by [MainActivity] to open the midnight check-up screen. Never carries coordinates. */
    const val EXTRA_OPEN_MIDNIGHT_CHECKUP = "com.qrwake.app.extra.OPEN_MIDNIGHT_CHECKUP"
    const val ACTION_OPEN_MIDNIGHT_CHECKUP = "com.qrwake.app.action.OPEN_LOCATION_CHECKUP"

    const val MIDNIGHT_CHECKUP_NOTIFICATION_ID = 43_103
    private const val REQUEST_CODE_MIDNIGHT_CHECKUP = 43_101

    fun ensureChannel(context: Context) {
        ensureRingingChannel(context)
        ensureLocationCheckupChannel(context)
    }

    private fun ensureRingingChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = CHANNEL_DESCRIPTION
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            setSound(null, null)
            enableVibration(false)
            enableLights(true)
            try {
                setBypassDnd(true)
            } catch (_: SecurityException) {
                // Bypassing DND requires policy access on some OEM builds; safe to ignore.
            } catch (_: Throwable) {
                // Ignore OEM-specific channel configuration issues.
            }
        }
        manager.createNotificationChannel(channel)
    }

    fun ensureLocationCheckupChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(LOCATION_CHECKUP_CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            LOCATION_CHECKUP_CHANNEL_ID,
            LOCATION_CHECKUP_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = LOCATION_CHECKUP_CHANNEL_DESCRIPTION
            // Hide "away from home" wording on locked screens for physical privacy.
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(true)
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun buildRingingNotification(
        context: Context,
        alarmId: Long,
        userId: String,
        alarmLabel: String
    ): Notification {
        ensureRingingChannel(context)

        val launchIntent = Intent(context, AlarmRingingActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(AlarmRingingService.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmRingingService.EXTRA_USER_ID, userId)
            putExtra(AlarmRingingService.EXTRA_ALARM_LABEL, alarmLabel)
        }

        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_FULL_SCREEN,
            launchIntent,
            pendingIntentFlags()
        )

        val title = alarmLabel.ifBlank { "QuakeUp Alarm" }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText("Scan your printed QR key to stop the alarm")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSound(null)
            .setVibrate(null)
            .setOnlyAlertOnce(true)
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .build()
    }

    /**
     * Posts the high-priority midnight check-up prompt. The notification and its launch Intent
     * contain ONLY the alarm label and time — never coordinates or location metadata.
     */
    fun showMidnightCheckupNotification(
        context: Context,
        alarmLabel: String,
        alarmTimeText: String
    ) {
        val appContext = context.applicationContext
        ensureLocationCheckupChannel(appContext)

        val safeTime = alarmTimeText.ifBlank { "upcoming" }
        val safeLabel = alarmLabel.ifBlank { "QuakeUp Alarm" }
        val title = "Still away from home?"
        val body =
            "Tap to confirm if you're heading home for your $safeTime ($safeLabel) alarm, or skip it for today."

        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            action = ACTION_OPEN_MIDNIGHT_CHECKUP
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(EXTRA_OPEN_MIDNIGHT_CHECKUP, true)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_MIDNIGHT_CHECKUP,
            openIntent,
            pendingIntentFlags()
        )

        val publicRedacted = NotificationCompat.Builder(appContext, LOCATION_CHECKUP_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("QuakeUp check-up")
            .setContentText("Unlock to confirm your upcoming alarm.")
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()

        val notification = NotificationCompat.Builder(appContext, LOCATION_CHECKUP_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicRedacted)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(contentPendingIntent)
            .build()

        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(MIDNIGHT_CHECKUP_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted on API 33+; the in-app banner still covers this.
        } catch (_: Throwable) {
            // Ignore OEM notification issues.
        }
    }

    fun cancelMidnightCheckupNotification(context: Context) {
        val manager = context.applicationContext.getSystemService(NotificationManager::class.java)
            ?: return
        try {
            manager.cancel(MIDNIGHT_CHECKUP_NOTIFICATION_ID)
        } catch (_: Throwable) {
            // Ignore.
        }
    }

    private fun pendingIntentFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private const val REQUEST_CODE_FULL_SCREEN = 42_001

    @Suppress("unused")
    private fun requiresAtLeastQ(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
}
