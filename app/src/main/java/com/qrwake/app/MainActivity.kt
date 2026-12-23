package com.qrwake.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.qrwake.app.alarm.AlarmNotificationHelper
import com.qrwake.app.alarm.AlarmRingingService
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.ExportResult
import com.qrwake.app.domain.model.MidnightCheckupState
import com.qrwake.app.domain.model.OneTimeQrSecret
import com.qrwake.app.domain.model.RingingLockState
import com.qrwake.app.domain.model.UserAccount
import com.qrwake.app.ui.alarms.AlarmsDashboardScreen
import com.qrwake.app.ui.auth.AuthScreen
import com.qrwake.app.ui.location.MidnightCheckupScreen
import com.qrwake.app.ui.location.QrLocationSetupCard
import com.qrwake.app.ui.qr.QrManagementScreen
import com.qrwake.app.ui.shmup.EmergencyShmupScreen
import com.qrwake.app.ui.theme.Amber
import com.qrwake.app.ui.theme.AmberContainer
import com.qrwake.app.ui.theme.CoralOrange
import com.qrwake.app.ui.theme.ElectricCyan
import com.qrwake.app.ui.theme.Emerald
import com.qrwake.app.ui.theme.OnAmberContainer
import com.qrwake.app.ui.theme.QRWakeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class MainTab { ALARMS, QR_KEY, ACCOUNT }

class MainActivity : ComponentActivity() {

    private val app: QrWakeApplication
        get() = application as QrWakeApplication

    private var canScheduleExactState by mutableStateOf(true)
    private var openQrTabRequested by mutableStateOf(false)
    private var openMidnightCheckupRequested by mutableStateOf(false)

    // Transient RAM-only secret holder wiped on close, tab leave, alarm trigger, or backgrounding.
    private var pendingOneTimeSecretState by mutableStateOf<OneTimeQrSecret?>(null)
    private var pendingQrBitmapState by mutableStateOf<Bitmap?>(null)
    private var exportStatusMessageState by mutableStateOf<String?>(null)
    private var lastExportResultState by mutableStateOf<ExportResult.Success?>(null)
    private var qrSessionEpoch: Long = 0L
    private var qrGenerationJob: Job? = null
    private var qrExportJob: Job? = null
    private var isLaunchingShareSheet: Boolean = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Best-effort notification permission for full-screen alarm alerts */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        canScheduleExactState = app.alarmScheduler.canScheduleExactAlarms()
        handleNavigationExtras(intent)
        requestNotificationPermissionIfNeeded()

        setContent {
            QRWakeTheme {
                MainRootContent()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavigationExtras(intent)
    }

    override fun onResume() {
        super.onResume()
        isLaunchingShareSheet = false
        val previouslyExact = canScheduleExactState
        val nowExact = app.alarmScheduler.canScheduleExactAlarms()
        canScheduleExactState = nowExact
        // Enforce hard ringing lock immediately whenever the user re-enters the app.
        lifecycleScope.launch {
            val lock = withContext(Dispatchers.IO) { app.repository.getRingingLock() }
            if (lock.isRinging) {
                wipePendingSecret()
                ensureRingingServiceAndRedirect(lock)
                return@launch
            }
            // If exact alarm permission was just granted, upgrade all enabled alarms to setAlarmClock.
            if (!previouslyExact && nowExact) {
                val enabledAlarms = withContext(Dispatchers.IO) { app.repository.getEnabledAlarmsForBoot() }
                app.alarmScheduler.rescheduleAll(enabledAlarms)
                syncLocationChecksAsync()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Prevent keeping the one-time QR secret visible across backgrounding unless user opened Share Sheet.
        if (!isLaunchingShareSheet) {
            wipePendingSecret()
        }
    }

    override fun onDestroy() {
        wipePendingSecret()
        super.onDestroy()
    }

    private fun handleNavigationExtras(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_QR_TAB, false) == true) {
            openQrTabRequested = true
            intent.removeExtra(EXTRA_OPEN_QR_TAB)
        }
        if (intent?.getBooleanExtra(AlarmNotificationHelper.EXTRA_OPEN_MIDNIGHT_CHECKUP, false) == true) {
            openMidnightCheckupRequested = true
            intent.removeExtra(AlarmNotificationHelper.EXTRA_OPEN_MIDNIGHT_CHECKUP)
        }
    }

    private fun syncLocationChecksAsync() {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val enabledAlarms = app.repository.getEnabledAlarmsForBoot()
                val configuredUserIds = enabledAlarms
                    .map { it.userId }
                    .distinct()
                    .filter { uid -> app.repository.getUserById(uid)?.hasQrLocation == true }
                    .toSet()
                val configuredAlarms = enabledAlarms.filter { it.userId in configuredUserIds }
                app.locationCheckScheduler.syncSchedules(configuredAlarms, configuredUserIds.isNotEmpty())
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivity(intent) }
        }
    }

    private fun wipePendingSecret() {
        qrSessionEpoch++
        qrGenerationJob?.cancel()
        qrGenerationJob = null
        qrExportJob?.cancel()
        qrExportJob = null
        // Detach references cleanly so Compose never draws a prematurely recycled bitmap.
        pendingOneTimeSecretState = null
        pendingQrBitmapState = null
        lastExportResultState = null
        exportStatusMessageState = null
    }

    private fun ensureRingingServiceAndRedirect(lock: RingingLockState) {
        val serviceIntent = Intent(this, AlarmRingingService::class.java).apply {
            action = AlarmRingingService.ACTION_START_RINGING
            putExtra(AlarmRingingService.EXTRA_ALARM_ID, lock.alarmId ?: -1L)
            putExtra(AlarmRingingService.EXTRA_USER_ID, lock.userId.orEmpty())
            putExtra(AlarmRingingService.EXTRA_ALARM_LABEL, lock.alarmLabel ?: "QuakeUp Alarm")
        }
        runCatching {
            ContextCompat.startForegroundService(this, serviceIntent)
        }
        val activityIntent = Intent(this, AlarmRingingActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(AlarmRingingService.EXTRA_ALARM_ID, lock.alarmId ?: -1L)
            putExtra(AlarmRingingService.EXTRA_USER_ID, lock.userId.orEmpty())
            putExtra(AlarmRingingService.EXTRA_ALARM_LABEL, lock.alarmLabel ?: "QuakeUp Alarm")
        }
        startActivity(activityIntent)
    }

    @Composable
    private fun MainRootContent() {
        val repo = app.repository
        val scheduler = app.alarmScheduler
        val exporter = app.qrExporter
        val scope = rememberCoroutineScope()
        val snackbarHostState = remember { SnackbarHostState() }

        val ringingLock by repo.observeRingingLock().collectAsState(initial = RingingLockState())
        val midnightCheckupOrNull by repo.observeMidnightCheckup().collectAsState(initial = null)
        val midnightCheckup = midnightCheckupOrNull ?: MidnightCheckupState()
        val activeUser by repo.observeActiveUser().collectAsState(initial = null)
        val allUsers by repo.observeAllUsers().collectAsState(initial = emptyList())
        val alarms by repo.observeAlarmsForActiveUser().collectAsState(initial = emptyList())

        var selectedTab by remember { mutableStateOf(MainTab.ALARMS) }
        var authError by remember { mutableStateOf<String?>(null) }
        var authBusy by remember { mutableStateOf(false) }
        var practiceShmupOpen by remember { mutableStateOf(false) }
        var activeMidnightCheckupSnapshot by remember { mutableStateOf<MidnightCheckupState?>(null) }

        // Wait until Room emits the actual check-up state before consuming the notification deep-link.
        LaunchedEffect(openMidnightCheckupRequested, midnightCheckupOrNull) {
            val loaded = midnightCheckupOrNull ?: return@LaunchedEffect
            if (openMidnightCheckupRequested) {
                openMidnightCheckupRequested = false
                if (loaded.isPending) {
                    activeMidnightCheckupSnapshot = loaded
                }
            }
        }

        // If user just completed Emergency Shmup, guide them straight to QR Key tab to print a replacement key.
        LaunchedEffect(openQrTabRequested) {
            if (openQrTabRequested) {
                selectedTab = MainTab.QR_KEY
                openQrTabRequested = false
                snackbarHostState.showSnackbar("Emergency unlock complete — generate & print a new QR key!")
            }
        }

        // Reactive hard lock redirect: whenever an alarm is ringing, block all app UI immediately.
        LaunchedEffect(ringingLock.isRinging, ringingLock.triggeredAt) {
            if (ringingLock.isRinging) {
                practiceShmupOpen = false
                activeMidnightCheckupSnapshot = null
                wipePendingSecret()
                ensureRingingServiceAndRedirect(ringingLock)
            }
        }

        // Wipe one-time secret if user leaves QR tab.
        LaunchedEffect(selectedTab) {
            if (selectedTab != MainTab.QR_KEY && pendingOneTimeSecretState != null) {
                wipePendingSecret()
            }
        }

        DisposableEffect(Unit) {
            onDispose { wipePendingSecret() }
        }

        if (ringingLock.isRinging) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = CoralOrange)
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = "Alarm ringing — redirecting to QR scanner...",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                    }
                }
            }
            return
        }

        val currentUser = activeUser
        val checkupSnapshot = activeMidnightCheckupSnapshot
        if (currentUser != null && checkupSnapshot != null && checkupSnapshot.userId == currentUser.id) {
            MidnightCheckupScreen(
                checkup = checkupSnapshot,
                onConfirmGoingHome = {
                    val res = withContext(Dispatchers.IO) {
                        repo.confirmGoingHomeForMidnightCheckup()
                    }
                    if (res.isSuccess) {
                        AlarmNotificationHelper.cancelMidnightCheckupNotification(this@MainActivity)
                        syncLocationChecksAsync()
                    }
                    res
                },
                onSkipTodayAlarm = {
                    val res = withContext(Dispatchers.IO) {
                        repo.skipTodayAlarmForMidnightCheckup()
                    }
                    res.onSuccess { updatedAlarm ->
                        AlarmNotificationHelper.cancelMidnightCheckupNotification(this@MainActivity)
                        if (updatedAlarm != null && !updatedAlarm.enabled) {
                            scheduler.cancel(updatedAlarm.id)
                        }
                        syncLocationChecksAsync()
                    }.map { Unit }
                },
                onDismiss = {
                    activeMidnightCheckupSnapshot = null
                }
            )
            return
        }

        if (currentUser != null && practiceShmupOpen) {
            EmergencyShmupScreen(
                alarmLabel = "Practice Mode",
                ringingUsername = currentUser.username,
                onVictory = {
                    practiceShmupOpen = false
                    scope.launch {
                        snackbarHostState.showSnackbar("Snooze Dreadnought defeated! Practice run cleared.")
                    }
                },
                onBackToQrScanner = {
                    practiceShmupOpen = false
                }
            )
            return
        }

        if (currentUser == null) {
            AuthScreen(
                existingUsers = allUsers,
                errorMessage = authError,
                isBusy = authBusy,
                onLogin = { username, password ->
                    scope.launch {
                        authBusy = true
                        authError = null
                        val res = withContext(Dispatchers.IO) {
                            repo.loginAccount(username, password)
                        }
                        authBusy = false
                        res.onFailure { authError = it.message ?: "Login failed" }
                    }
                },
                onRegister = { username, password ->
                    scope.launch {
                        authBusy = true
                        authError = null
                        val res = withContext(Dispatchers.IO) {
                            repo.registerAccount(username, password)
                        }
                        authBusy = false
                        res.onFailure { authError = it.message ?: "Registration failed" }
                    }
                },
                onClearError = { authError = null }
            )
            return
        }

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    NavigationBarItem(
                        selected = selectedTab == MainTab.ALARMS,
                        onClick = { selectedTab = MainTab.ALARMS },
                        icon = { Icon(Icons.Filled.Alarm, contentDescription = "Alarms") },
                        label = { Text("Alarms") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == MainTab.QR_KEY,
                        onClick = { selectedTab = MainTab.QR_KEY },
                        icon = { Icon(Icons.Filled.QrCode2, contentDescription = "QR Key") },
                        label = { Text("QR Key") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == MainTab.ACCOUNT,
                        onClick = { selectedTab = MainTab.ACCOUNT },
                        icon = { Icon(Icons.Filled.Person, contentDescription = "Account") },
                        label = { Text("Account") }
                    )
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when (selectedTab) {
                    MainTab.ALARMS -> {
                        Column(modifier = Modifier.fillMaxSize()) {
                            if (midnightCheckup.isPending && midnightCheckup.userId == currentUser.id) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    shape = RoundedCornerShape(18.dp),
                                    color = AmberContainer
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.LocationOn,
                                            contentDescription = null,
                                            tint = Amber,
                                            modifier = Modifier.size(22.dp)
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "Midnight Location Check-Up",
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = OnAmberContainer
                                            )
                                            Text(
                                                text = "Going home for your ${midnightCheckup.alarmTimeText ?: "next"} alarm?",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = OnAmberContainer
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Button(
                                            onClick = { activeMidnightCheckupSnapshot = midnightCheckup },
                                            shape = RoundedCornerShape(12.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = Amber,
                                                contentColor = Color(0xFF1F1500)
                                            )
                                        ) {
                                            Text("Confirm", fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                            Box(modifier = Modifier.weight(1f)) {
                                AlarmsDashboardScreen(
                                    activeUser = currentUser,
                                    alarms = alarms,
                                    canScheduleExactAlarms = canScheduleExactState,
                                    onRequestExactAlarmPermission = { openExactAlarmSettings() },
                                    onCreateAlarm = { label, hour, minute, repeatMask ->
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                repo.createAlarm(label, hour, minute, repeatMask, enabled = true)
                                            }
                                            res.onSuccess { created ->
                                                if (!scheduler.schedule(created)) {
                                                    snackbarHostState.showSnackbar("Alarm saved, but OS scheduling failed — check exact alarm permission.")
                                                }
                                                syncLocationChecksAsync()
                                            }.onFailure { err ->
                                                snackbarHostState.showSnackbar(err.message ?: "Could not create alarm")
                                            }
                                        }
                                    },
                                    onUpdateAlarm = { updatedAlarm ->
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                repo.updateAlarm(updatedAlarm)
                                            }
                                            res.onSuccess { saved ->
                                                scheduler.cancel(saved.id)
                                                if (saved.enabled && !scheduler.schedule(saved)) {
                                                    snackbarHostState.showSnackbar("Alarm updated, but OS scheduling failed — check exact alarm permission.")
                                                }
                                                syncLocationChecksAsync()
                                            }.onFailure { err ->
                                                snackbarHostState.showSnackbar(err.message ?: "Could not update alarm")
                                            }
                                        }
                                    },
                                    onToggleAlarm = { alarmId, enabled ->
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                repo.setAlarmEnabled(alarmId, enabled)
                                            }
                                            res.onSuccess { saved ->
                                                if (saved.enabled) {
                                                    if (!scheduler.schedule(saved)) {
                                                        snackbarHostState.showSnackbar("Alarm enabled, but OS scheduling failed — check exact alarm permission.")
                                                    }
                                                } else {
                                                    scheduler.cancel(saved.id)
                                                }
                                                syncLocationChecksAsync()
                                            }.onFailure { err ->
                                                snackbarHostState.showSnackbar(err.message ?: "Could not toggle alarm")
                                            }
                                        }
                                    },
                                    onDeleteAlarm = { alarmId ->
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                repo.deleteAlarm(alarmId)
                                            }
                                            res.onSuccess {
                                                scheduler.cancel(alarmId)
                                                syncLocationChecksAsync()
                                            }.onFailure { err ->
                                                snackbarHostState.showSnackbar(err.message ?: "Could not delete alarm")
                                            }
                                        }
                                    },
                                    onTriggerTestRing = {
                                        if (!currentUser.hasActiveQr) {
                                            selectedTab = MainTab.QR_KEY
                                            return@AlarmsDashboardScreen
                                        }
                                        scope.launch {
                                            val testAlarm = AlarmItem(
                                                id = -1L,
                                                userId = currentUser.id,
                                                label = "Test Alarm",
                                                hour = 0,
                                                minute = 0,
                                                repeatDaysMask = 0,
                                                enabled = true
                                            )
                                            withContext(Dispatchers.IO) {
                                                repo.enterRingingLock(testAlarm.id, testAlarm.userId, testAlarm.label)
                                            }
                                            scheduler.triggerImmediateTestRing(testAlarm)
                                        }
                                    },
                                    onNavigateToQrTab = { selectedTab = MainTab.QR_KEY }
                                )
                            }
                        }
                    }

                    MainTab.QR_KEY -> {
                        QrManagementScreen(
                            activeUser = currentUser,
                            pendingOneTimeSecret = pendingOneTimeSecretState,
                            pendingQrBitmap = pendingQrBitmapState,
                            exportStatusMessage = exportStatusMessageState,
                            lastExportResult = lastExportResultState,
                            onGenerateNewQr = {
                                wipePendingSecret()
                                val capturedEpoch = qrSessionEpoch
                                val expectedUserId = currentUser.id
                                qrGenerationJob = scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        repo.generateNewOneTimeQrForActiveUser()
                                    }
                                    res.onSuccess { secret ->
                                        val bmp = withContext(Dispatchers.Default) {
                                            exporter.generateQrBitmap(secret.payload, 900)
                                        }
                                        // Only reveal if session epoch, tab, user, and non-ringing state all still match.
                                        val lockNow = withContext(Dispatchers.IO) { repo.getRingingLock() }
                                        if (
                                            qrSessionEpoch == capturedEpoch &&
                                            selectedTab == MainTab.QR_KEY &&
                                            secret.userId == expectedUserId &&
                                            !lockNow.isRinging
                                        ) {
                                            pendingOneTimeSecretState = secret
                                            pendingQrBitmapState = bmp
                                        }
                                    }.onFailure { err ->
                                        if (qrSessionEpoch == capturedEpoch) {
                                            exportStatusMessageState = err.message ?: "Failed to generate QR key"
                                        }
                                    }
                                }
                            },
                            onExportPng = { secret ->
                                val capturedEpoch = qrSessionEpoch
                                qrExportJob?.cancel()
                                qrExportJob = scope.launch {
                                    exportStatusMessageState = "Saving PNG..."
                                    val result = withContext(Dispatchers.IO) {
                                        exporter.exportPng(this@MainActivity, secret)
                                    }
                                    if (qrSessionEpoch != capturedEpoch || pendingOneTimeSecretState?.keyVersion != secret.keyVersion) {
                                        return@launch
                                    }
                                    when (result) {
                                        is ExportResult.Success -> {
                                            lastExportResultState = result
                                            exportStatusMessageState = "PNG saved! Ready to share or print."
                                        }
                                        is ExportResult.Error -> {
                                            exportStatusMessageState = "PNG export failed: ${result.message}"
                                        }
                                    }
                                }
                            },
                            onExportPdf = { secret ->
                                val capturedEpoch = qrSessionEpoch
                                qrExportJob?.cancel()
                                qrExportJob = scope.launch {
                                    exportStatusMessageState = "Saving printable PDF poster..."
                                    val result = withContext(Dispatchers.IO) {
                                        exporter.exportPdf(this@MainActivity, secret)
                                    }
                                    if (qrSessionEpoch != capturedEpoch || pendingOneTimeSecretState?.keyVersion != secret.keyVersion) {
                                        return@launch
                                    }
                                    when (result) {
                                        is ExportResult.Success -> {
                                            lastExportResultState = result
                                            exportStatusMessageState = "A4 PDF poster saved! Ready to print."
                                        }
                                        is ExportResult.Error -> {
                                            exportStatusMessageState = "PDF export failed: ${result.message}"
                                        }
                                    }
                                }
                            },
                            onShareExport = { export ->
                                isLaunchingShareSheet = true
                                val shareIntent = exporter.createShareIntent(
                                    context = this@MainActivity,
                                    uriString = export.uriString,
                                    mimeType = export.mimeType,
                                    title = "Share QuakeUp Unlock Key"
                                )
                                runCatching { startActivity(shareIntent) }.onFailure {
                                    isLaunchingShareSheet = false
                                    exportStatusMessageState = "Could not open share sheet"
                                }
                            },
                            onWipeAndCloseSecret = {
                                wipePendingSecret()
                            },
                            locationSection = {
                                QrLocationSetupCard(user = currentUser)
                            }
                        )
                    }

                    MainTab.ACCOUNT -> {
                        AccountProfileScreen(
                            user = currentUser,
                            alarmCount = alarms.size,
                            onLaunchPracticeShmup = {
                                practiceShmupOpen = true
                            },
                            onLogout = {
                                scope.launch {
                                    wipePendingSecret()
                                    val res = withContext(Dispatchers.IO) { repo.logout() }
                                    res.onFailure { err ->
                                        snackbarHostState.showSnackbar(err.message ?: "Cannot sign out right now")
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_QR_TAB = "com.qrwake.app.extra.OPEN_QR_TAB"
    }
}

@Composable
private fun AccountProfileScreen(
    user: UserAccount,
    alarmCount: Int,
    onLaunchPracticeShmup: () -> Unit,
    onLogout: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp)
        ) {
            Text(
                text = "Account",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.ExtraBold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Offline account-bound alarm security",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(20.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Person,
                                contentDescription = null,
                                tint = ElectricCyan,
                                modifier = Modifier
                                    .padding(10.dp)
                                    .size(28.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "@${user.username}",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (user.hasActiveQr) {
                                    "Active QR Key #v${user.qrKeyVersion}"
                                } else {
                                    "No active QR key yet"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (user.hasActiveQr) Emerald else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Configured Alarms",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = alarmCount.toString(),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = ElectricCyan
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Shield,
                            contentDescription = null,
                            tint = Emerald,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Account Isolation & Anti-Cheat",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "• Your QR code is cryptographically bound to @${user.username}. Another user's QR cannot silence your alarm.\n" +
                            "• Switching accounts, editing alarms, or generating new QR keys is locked while an alarm is ringing.\n" +
                            "• Lost your printed QR? Enter your password on the ringing screen and clear the 60-second Dreadnought arcade challenge.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            OutlinedButton(
                onClick = onLaunchPracticeShmup,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.RocketLaunch,
                    contentDescription = null,
                    tint = ElectricCyan,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Playtest Emergency Shmup (Practice)",
                    fontWeight = FontWeight.Bold,
                    color = ElectricCyan
                )
            }

            Spacer(Modifier.height(12.dp))

            Button(
                onClick = onLogout,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = CoralOrange)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Logout,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Sign Out / Switch Account",
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }
        }
    }
}
