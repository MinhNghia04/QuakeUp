package com.qrwake.app

import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.qrwake.app.domain.model.QrVerificationResult
import com.qrwake.app.domain.model.RingingLockState
import com.qrwake.app.ui.ringing.NormalAlarmFallbackScreen
import com.qrwake.app.ui.ringing.RingingLockScreen
import com.qrwake.app.ui.shmup.EmergencyShmupScreen
import com.qrwake.app.ui.theme.QRWakeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen lock-screen alarm takeover Activity.
 *
 * Cannot be dismissed via Back. Remains locked on either the CameraX/ML Kit QR scanner
 * or (after verifying the ringing user's account password) the 60-second Emergency Shmup
 * until the ringing lock is genuinely cleared.
 */
class AlarmRingingActivity : ComponentActivity() {

    private val app: QrWakeApplication
        get() = application as QrWakeApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenWindow()

        // Hard block system back at the Activity level in addition to Compose BackHandler.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Intentionally blocked while alarm is ringing.
            }
        })

        setContent {
            QRWakeTheme {
                RingingRootContent()
            }
        }
    }

    private fun configureLockScreenWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(KeyguardManager::class.java)
            runCatching { km?.requestDismissKeyguard(this, null) }
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Composable
    private fun RingingRootContent() {
        val repo = app.repository
        val scheduler = app.alarmScheduler
        val scope = rememberCoroutineScope()

        val lockState by repo.observeRingingLock().collectAsState(initial = null)
        var ringingUsername by remember { mutableStateOf("account") }
        var lastScanFeedback by remember { mutableStateOf<String?>(null) }
        var isScanFeedbackError by remember { mutableStateOf(false) }
        var emergencyPasswordVerified by remember { mutableStateOf(false) }
        var showEmergencyShmup by remember { mutableStateOf(false) }

        val currentLock = lockState

        // Resolve ringing account username and reset emergency state if a different alarm rings.
        LaunchedEffect(currentLock?.userId, currentLock?.triggeredAt) {
            val uid = currentLock?.userId
            if (!uid.isNullOrBlank()) {
                val user = withContext(Dispatchers.IO) { repo.getUserById(uid) }
                ringingUsername = user?.username ?: "account"
            }
            emergencyPasswordVerified = false
            showEmergencyShmup = false
            lastScanFeedback = null
            isScanFeedbackError = false
        }

        // Once the DB confirms no alarm is ringing, silence the service and close cleanly.
        LaunchedEffect(currentLock?.isRinging) {
            if (currentLock != null && !currentLock.isRinging) {
                scheduler.stopRingingService()
                finish()
            }
        }

        val activeLock = currentLock ?: RingingLockState(isRinging = true)

        if (activeLock.isNormalFallback) {
            NormalAlarmFallbackScreen(
                alarmLabel = activeLock.alarmLabel?.takeIf { it.isNotBlank() } ?: "QuakeUp Alarm",
                ringingUsername = ringingUsername,
                onDismissNormalAlarm = {
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            repo.clearNormalFallbackRingingLock()
                        }
                        if (res.isSuccess) {
                            scheduler.stopRingingService()
                            finish()
                        }
                    }
                }
            )
        } else if (showEmergencyShmup && emergencyPasswordVerified) {
            EmergencyShmupScreen(
                alarmLabel = activeLock.alarmLabel?.takeIf { it.isNotBlank() } ?: "Alarm Ringing",
                ringingUsername = ringingUsername,
                onVictory = {
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            repo.clearRingingLockByEmergencyShmup(passwordVerified = emergencyPasswordVerified)
                        }
                        if (res.isSuccess) {
                            scheduler.stopRingingService()
                            val mainIntent = Intent(this@AlarmRingingActivity, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                putExtra(MainActivity.EXTRA_OPEN_QR_TAB, true)
                            }
                            startActivity(mainIntent)
                            finish()
                        }
                    }
                },
                onBackToQrScanner = {
                    // Require re-entering password if user backs out of shmup back to QR scanner.
                    showEmergencyShmup = false
                    emergencyPasswordVerified = false
                }
            )
        } else {
            RingingLockScreen(
                lockState = activeLock,
                ringingUsername = ringingUsername,
                lastScanFeedback = lastScanFeedback,
                isScanFeedbackError = isScanFeedbackError,
                onQrScanned = { rawPayload ->
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            repo.clearRingingLockByQr(rawPayload)
                        }
                        when (result) {
                            is QrVerificationResult.Valid -> {
                                lastScanFeedback = "QR verified! Silencing alarm..."
                                isScanFeedbackError = false
                                scheduler.stopRingingService()
                                finish()
                            }
                            is QrVerificationResult.WrongAccount -> {
                                lastScanFeedback =
                                    "Wrong account! That QR belongs to another user. Scan @$ringingUsername's printed QR."
                                isScanFeedbackError = true
                            }
                            is QrVerificationResult.RevokedOrInvalid -> {
                                lastScanFeedback =
                                    "Old or invalid QR key! Scan the latest QR printed for @$ringingUsername."
                                isScanFeedbackError = true
                            }
                            is QrVerificationResult.MalformedQr -> {
                                lastScanFeedback = "Not a valid QuakeUp unlock code."
                                isScanFeedbackError = true
                            }
                            is QrVerificationResult.NoActiveRingingAlarm -> {
                                scheduler.stopRingingService()
                                finish()
                            }
                        }
                    }
                },
                onVerifyEmergencyPassword = { password ->
                    val capturedTriggeredAt = currentLock?.triggeredAt
                    val capturedUserId = currentLock?.userId
                    val ok = withContext(Dispatchers.IO) {
                        repo.verifyEmergencyPasswordForRingingAlarm(password)
                    }
                    // Guard against delayed results crossing into a newer alarm ring.
                    val stillSameRing = currentLock?.isRinging == true &&
                        currentLock.triggeredAt == capturedTriggeredAt &&
                        currentLock.userId == capturedUserId
                    if (ok && stillSameRing) {
                        emergencyPasswordVerified = true
                        true
                    } else {
                        false
                    }
                },
                onLaunchEmergencyShmup = {
                    if (emergencyPasswordVerified) {
                        showEmergencyShmup = true
                    }
                }
            )
        }
    }
}
