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

/**
 * Builds the high-importance, full-screen-intent foreground notification used while an alarm rings.
 * The channel has no notification sound because [AlarmRingingService] plays the alarm audio itself.
 */
object AlarmNotificationHelper {

    const val CHANNEL_ID = "qrwake_alarm_ringing"
    private const val CHANNEL_NAME = "Alarm Ringing"
    private const val CHANNEL_DESCRIPTION = "Full-screen ringing alerts that require scanning your printed QR key."

    fun ensureChannel(context: Context) {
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

    fun buildRingingNotification(
        context: Context,
        alarmId: Long,
        userId: String,
        alarmLabel: String
    ): Notification {
        ensureChannel(context)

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

    private fun pendingIntentFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private const val REQUEST_CODE_FULL_SCREEN = 42_001

    @Suppress("unused")
    private fun requiresAtLeastQ(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
}
