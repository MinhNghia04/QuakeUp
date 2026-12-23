package com.qrwake.app.alarm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.qrwake.app.AlarmRingingActivity
import com.qrwake.app.QrWakeApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/**
 * Foreground alarm service: plays looping loud alarm audio, runs a continuous vibration pattern,
 * holds a partial wake lock, and brings up [AlarmRingingActivity] over the lock screen.
 */
class AlarmRingingService : Service() {

    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isRinging: Boolean = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AlarmNotificationHelper.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP_RINGING -> {
                serviceScope.launch {
                    val stillRinging = runCatching {
                        withContext(Dispatchers.IO) {
                            (application as? QrWakeApplication)?.repository?.getRingingLock()?.isRinging == true
                        }
                    }.getOrDefault(false)
                    if (!stillRinging) {
                        stopRingingAndSelf()
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_START_RINGING, null -> {
                val extraAlarmId = intent?.getLongExtra(EXTRA_ALARM_ID, -1L) ?: -1L
                val extraUserId = intent?.getStringExtra(EXTRA_USER_ID).orEmpty()
                val extraLabel = intent?.getStringExtra(EXTRA_ALARM_LABEL)
                    ?.takeIf { it.isNotBlank() } ?: "QuakeUp Alarm"

                // Enter foreground synchronously first to satisfy Android's 5-second FGS contract.
                val promoted = promoteToForeground(extraAlarmId, extraUserId, extraLabel)
                if (!promoted) {
                    stopRingingAndSelf()
                    return START_NOT_STICKY
                }

                // Reconcile against persisted Room ringing lock (handles sticky restarts and prevents ghost ringing).
                serviceScope.launch {
                    val lock = runCatching {
                        withContext(Dispatchers.IO) {
                            (application as? QrWakeApplication)?.repository?.getRingingLock()
                        }
                    }.getOrNull()

                    if (lock == null || !lock.isRinging) {
                        stopRingingAndSelf()
                        return@launch
                    }

                    val resolvedAlarmId = lock.alarmId ?: extraAlarmId
                    val resolvedUserId = lock.userId ?: extraUserId
                    val resolvedLabel = lock.alarmLabel?.takeIf { it.isNotBlank() } ?: extraLabel
                    promoteToForeground(resolvedAlarmId, resolvedUserId, resolvedLabel)
                    startRingingMediaAndActivity(resolvedAlarmId, resolvedUserId, resolvedLabel)
                }
                return START_STICKY
            }

            else -> return START_NOT_STICKY
        }
    }

    private fun promoteToForeground(alarmId: Long, userId: String, label: String): Boolean {
        val notification = AlarmNotificationHelper.buildRingingNotification(
            context = this,
            alarmId = alarmId,
            userId = userId,
            alarmLabel = label
        )
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
            false
        }
    }

    private fun startRingingMediaAndActivity(alarmId: Long, userId: String, label: String) {
        // Re-triggered while already ringing: keep audio going, just refresh the activity.
        if (isRinging) {
            launchRingingActivity(alarmId, userId, label)
            return
        }
        isRinging = true

        // 2. Make sure the alarm stream is audible (boost to at least 75% if lower).
        ensureAlarmStreamAudible()

        // 3. Loud looping alarm sound.
        startAlarmAudio()

        // 4. Continuous vibration pattern.
        startVibration()

        // 5. Keep CPU awake while ringing (30 min safety timeout).
        acquireWakeLock()

        // 6. Bring up the locked ringing screen.
        launchRingingActivity(alarmId, userId, label)
    }

    private fun ensureAlarmStreamAudible() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val current = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            val target = ceil(maxVolume * MIN_ALARM_VOLUME_FRACTION).toInt().coerceIn(0, maxVolume)
            if (current < target) {
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to boost alarm stream volume", t)
        }
    }

    private fun startAlarmAudio() {
        releaseMediaPlayer()

        val candidates = listOfNotNull(
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }.getOrNull(),
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) }.getOrNull()
        ).distinct()

        for (uri in candidates) {
            if (tryStartPlayer(uri)) return
        }
        Log.e(TAG, "Unable to start alarm audio on any candidate URI")
    }

    private fun tryStartPlayer(uri: Uri): Boolean {
        val player = MediaPlayer()
        return try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            player.setDataSource(this, uri)
            player.isLooping = true
            player.prepare()
            player.start()
            mediaPlayer = player
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed playing alarm URI $uri", t)
            try {
                player.release()
            } catch (_: Throwable) {
                // Ignore.
            }
            false
        }
    }

    private fun startVibration() {
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                ?: getSystemService(Vibrator::class.java)
                ?: return
            if (!vib.hasVibrator()) return
            val pattern = longArrayOf(0, 600, 350, 600, 350)
            vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
            vibrator = vib
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to start vibration", t)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "QuakeUp:AlarmRingingService"
            )
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to acquire wake lock", t)
        }
    }

    private fun launchRingingActivity(alarmId: Long, userId: String, label: String) {
        try {
            val activityIntent = Intent(this, AlarmRingingActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(EXTRA_ALARM_ID, alarmId)
                putExtra(EXTRA_USER_ID, userId)
                putExtra(EXTRA_ALARM_LABEL, label)
            }
            startActivity(activityIntent)
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to launch AlarmRingingActivity", t)
        }
    }

    private fun stopRingingAndSelf() {
        isRinging = false
        releaseMediaPlayer()
        stopVibration()
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            Log.w(TAG, "stopForeground failed", t)
        }
        try {
            stopSelf()
        } catch (_: Throwable) {
            // Ignore.
        }
    }

    private fun releaseMediaPlayer() {
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) {
            try {
                if (player.isPlaying) player.stop()
            } catch (_: Throwable) {
                // Ignore.
            }
            try {
                player.release()
            } catch (_: Throwable) {
                // Ignore.
            }
        }
    }

    private fun stopVibration() {
        val vib = vibrator
        vibrator = null
        if (vib != null) {
            try {
                vib.cancel()
            } catch (_: Throwable) {
                // Ignore.
            }
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock
        wakeLock = null
        if (lock != null) {
            try {
                if (lock.isHeld) lock.release()
            } catch (_: Throwable) {
                // Ignore.
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep ringing even if the task is swiped away.
    }

    override fun onDestroy() {
        isRinging = false
        serviceScope.cancel()
        releaseMediaPlayer()
        stopVibration()
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
            // Ignore.
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AlarmRingingService"

        const val ACTION_START_RINGING = "com.qrwake.app.action.START_RINGING"
        const val ACTION_STOP_RINGING = "com.qrwake.app.action.STOP_RINGING"
        const val EXTRA_ALARM_ID = "com.qrwake.app.extra.ALARM_ID"
        const val EXTRA_USER_ID = "com.qrwake.app.extra.USER_ID"
        const val EXTRA_ALARM_LABEL = "com.qrwake.app.extra.ALARM_LABEL"

        private const val NOTIFICATION_ID = 7_301
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L
        private const val MIN_ALARM_VOLUME_FRACTION = 0.75
    }
}
