package com.qrwake.app.ui.location

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.qrwake.app.QrWakeApplication
import com.qrwake.app.alarm.AlarmNotificationHelper
import com.qrwake.app.domain.model.LocationCheckSchedulerContract
import com.qrwake.app.domain.model.LocationDefaults
import com.qrwake.app.domain.model.LocationReaderContract
import com.qrwake.app.domain.model.RingingLockedException
import com.qrwake.app.domain.model.UserAccount
import com.qrwake.app.location.LocationCheckScheduler
import com.qrwake.app.location.OnDeviceLocationReader
import com.qrwake.app.ui.theme.Amber
import com.qrwake.app.ui.theme.AmberContainer
import com.qrwake.app.ui.theme.CoralOrange
import com.qrwake.app.ui.theme.Crimson
import com.qrwake.app.ui.theme.ElectricCyan
import com.qrwake.app.ui.theme.Emerald
import com.qrwake.app.ui.theme.EmeraldContainer
import com.qrwake.app.ui.theme.OnAmberContainer
import com.qrwake.app.ui.theme.OnCrimsonContainer
import com.qrwake.app.ui.theme.OnEmeraldContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LocationPasswordAction {
    SET_OR_UPDATE,
    UPDATE_RADIUS,
    CLEAR
}

/**
 * Dark-theme card embedded on the QR Key tab for configuring the on-device QR home location.
 *
 * Privacy invariants:
 *  - Coordinates are read only on-device and sent straight to the encrypted repository call.
 *  - Latitude/longitude values are NEVER rendered, formatted, logged, or put into any Intent.
 *  - Saving or clearing requires re-entering the account password.
 */
@Composable
fun QrLocationSetupCard(
    user: UserAccount,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val app = context.applicationContext as? QrWakeApplication
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val locationReader: LocationReaderContract = remember(app, context) {
        app?.let { runCatching { it.locationReader }.getOrNull() } ?: OnDeviceLocationReader(context)
    }
    val locationCheckScheduler: LocationCheckSchedulerContract = remember(app, context) {
        app?.let { runCatching { it.locationCheckScheduler }.getOrNull() } ?: LocationCheckScheduler(context)
    }

    var selectedRadius by remember(user.id, user.qrLocationRadiusMeters) {
        mutableStateOf(user.qrLocationRadiusMeters)
    }
    var isBusy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var passwordAction by remember { mutableStateOf<LocationPasswordAction?>(null) }
    var passwordInput by remember { mutableStateOf("") }
    var passwordError by remember { mutableStateOf<String?>(null) }
    var showBackgroundGuide by remember { mutableStateOf(false) }
    var backgroundPromptDismissed by remember { mutableStateOf(false) }
    var pendingAfterSettings by remember { mutableStateOf<LocationPasswordAction?>(null) }
    var pendingAfterFinePermission by remember { mutableStateOf<LocationPasswordAction?>(null) }

    fun resetPasswordDialog() {
        passwordAction = null
        passwordInput = ""
        passwordError = null
    }

    fun cancelPasswordDialog() {
        val action = passwordAction
        pendingAfterSettings = null
        resetPasswordDialog()
        if (action == LocationPasswordAction.UPDATE_RADIUS) {
            selectedRadius = user.qrLocationRadiusMeters
        }
    }

    fun openPasswordDialog(action: LocationPasswordAction) {
        pendingAfterSettings = null
        passwordInput = ""
        passwordError = null
        passwordAction = action
    }

    suspend fun syncSchedulesForUser(updated: UserAccount) {
        try {
            val repository = app?.repository ?: return
            val enabledAlarms = withContext(Dispatchers.IO) {
                repository.getEnabledAlarmsForBoot()
            }
            val hasAnyQrLocation = withContext(Dispatchers.IO) {
                enabledAlarms
                    .map { it.userId }
                    .distinct()
                    .any { userId ->
                        if (userId == updated.id) {
                            updated.hasQrLocation
                        } else {
                            try {
                                repository.getUserById(userId)?.hasQrLocation == true
                            } catch (_: Throwable) {
                                false
                            }
                        }
                    }
            }
            locationCheckScheduler.syncSchedules(enabledAlarms, hasAnyQrLocation)
        } catch (_: Throwable) {
            // Best-effort reschedule; repository state is already persisted.
        }
    }

    fun submitPasswordAction() {
        val action = passwordAction ?: return
        if (isBusy) return
        val repository = app?.repository
        if (repository == null) {
            passwordError = "QuakeUp services are unavailable right now."
            return
        }
        val password = passwordInput
        if (password.isEmpty()) {
            passwordError = "Enter your account password."
            return
        }
        isBusy = true
        passwordError = null
        statusMessage = null
        val radiusToSave = selectedRadius

        scope.launch {
            val result: Result<UserAccount> = withContext(Dispatchers.IO) {
                when (action) {
                    LocationPasswordAction.SET_OR_UPDATE -> {
                        val point = try {
                            locationReader.readSingleHighAccuracyFix(LOCATION_FIX_TIMEOUT_MS)
                        } catch (_: Throwable) {
                            null
                        }
                        if (point == null) {
                            Result.failure(
                                IllegalStateException(
                                    "Could not get a fresh GPS fix. Make sure location is on and try near a window."
                                )
                            )
                        } else {
                            repository.setQrHomeLocationForActiveUser(
                                password = password,
                                point = point,
                                radiusMeters = radiusToSave
                            )
                        }
                    }

                    LocationPasswordAction.UPDATE_RADIUS ->
                        repository.updateQrHomeLocationRadiusForActiveUser(password, radiusToSave)

                    LocationPasswordAction.CLEAR ->
                        repository.clearQrHomeLocationForActiveUser(password)
                }
            }
            isBusy = false
            result.onSuccess { updated ->
                pendingAfterSettings = null
                resetPasswordDialog()
                selectedRadius = updated.qrLocationRadiusMeters
                statusIsError = false
                statusMessage = when (action) {
                    LocationPasswordAction.SET_OR_UPDATE ->
                        "QR Home Location saved — encrypted in Android Keystore."
                    LocationPasswordAction.UPDATE_RADIUS ->
                        "Proximity radius updated to ${updated.qrLocationRadiusMeters}m."
                    LocationPasswordAction.CLEAR ->
                        "QR Home Location cleared — Location Check-Up is off."
                }
                syncSchedulesForUser(updated)
                if (action == LocationPasswordAction.CLEAR) {
                    AlarmNotificationHelper.cancelMidnightCheckupNotification(context)
                }
            }.onFailure { error ->
                if (error is RingingLockedException) {
                    cancelPasswordDialog()
                    statusIsError = true
                    statusMessage = error.message ?: "Action blocked while an alarm is ringing."
                } else {
                    passwordError = error.message ?: "Could not complete that request."
                }
            }
        }
    }

    fun continueAction(action: LocationPasswordAction) {
        val needsBackground = action == LocationPasswordAction.SET_OR_UPDATE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !locationReader.hasBackgroundLocationPermission()
        if (needsBackground && !backgroundPromptDismissed) {
            pendingAfterSettings = action
            showBackgroundGuide = true
            return
        }
        openPasswordDialog(action)
    }

    val finePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val pending = pendingAfterFinePermission
        pendingAfterFinePermission = null
        if (pending != null) {
            if (locationReader.hasFineLocationPermission()) {
                continueAction(pending)
            } else {
                statusIsError = true
                statusMessage = "Location permission is required to save your QR home location."
            }
        }
    }

    fun requestAction(action: LocationPasswordAction) {
        if (isBusy) return
        statusMessage = null
        pendingAfterSettings = null
        if (action != LocationPasswordAction.SET_OR_UPDATE) {
            openPasswordDialog(action)
            return
        }
        if (!locationReader.hasFineLocationPermission()) {
            pendingAfterFinePermission = action
            finePermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        } else {
            continueAction(action)
        }
    }

    fun openAppLocationSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            statusIsError = true
            statusMessage = "Open Android Settings → Apps → QuakeUp → Permissions → Location."
        }
    }

    DisposableEffect(lifecycleOwner, locationReader) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val pending = pendingAfterSettings
                if (pending != null &&
                    locationReader.hasFineLocationPermission() &&
                    locationReader.hasBackgroundLocationPermission()
                ) {
                    pendingAfterSettings = null
                    openPasswordDialog(pending)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val hasFine = locationReader.hasFineLocationPermission()
    val hasBackground = locationReader.hasBackgroundLocationPermission()
    val showBackgroundWarning = hasFine && !hasBackground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    Box(modifier = modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {
                // Header
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Icon(
                            imageVector = Icons.Filled.LocationOn,
                            contentDescription = null,
                            tint = ElectricCyan,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(26.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "QR Home Location",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Offline check-up that knows when you're away from home",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Status badge
                val statusColor = if (user.hasQrLocation) EmeraldContainer else AmberContainer
                val statusTextColor = if (user.hasQrLocation) OnEmeraldContainer else OnAmberContainer
                val statusAccent = if (user.hasQrLocation) Emerald else Amber
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = statusColor
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (user.hasQrLocation) {
                                Icons.Filled.CheckCircle
                            } else {
                                Icons.Filled.Warning
                            },
                            contentDescription = null,
                            tint = statusAccent,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (user.hasQrLocation) {
                                "QR Home Location: Set (AES-256 Encrypted • ${user.qrLocationRadiusMeters}m)"
                            } else {
                                "Not Set — Location Check-Up Off"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = statusTextColor
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Privacy guarantees
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        tint = Emerald,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "100% offline • Zero internet permission • Coordinates encrypted in Android Keystore & never displayed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        imageVector = Icons.Filled.Schedule,
                        contentDescription = null,
                        tint = ElectricCyan,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Checks only at midnight & 10 min before next alarm",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (showBackgroundWarning) {
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = AmberContainer
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = Amber,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Background location is off. Allow \"All the time\" so checks can run while the app is closed.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmberContainer
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Text(
                    text = "Proximity radius",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))

                val radiusOptions = LocationDefaults.RADIUS_PRESETS_METERS
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    radiusOptions.chunked(2).forEach { rowRadii ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowRadii.forEach { radius ->
                                val label = if (radius == LocationDefaults.DEFAULT_PROXIMITY_RADIUS_METERS) {
                                    "${radius}m (Recommended)"
                                } else {
                                    "${radius}m"
                                }
                                RadiusChip(
                                    label = label,
                                    selected = selectedRadius == radius,
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(if (rowRadii.size == 1) 1f else 1f),
                                    onClick = {
                                        if (selectedRadius == radius) return@RadiusChip
                                        selectedRadius = radius
                                        if (user.hasQrLocation) {
                                            requestAction(LocationPasswordAction.UPDATE_RADIUS)
                                        }
                                    }
                                )
                            }
                            if (rowRadii.size < 2) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Button(
                    onClick = { requestAction(LocationPasswordAction.SET_OR_UPDATE) },
                    enabled = !isBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Emerald,
                        contentColor = Color(0xFF052E16)
                    )
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFF052E16)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.MyLocation,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Set / Update QR Home Location",
                        fontWeight = FontWeight.ExtraBold
                    )
                }

                if (user.hasQrLocation) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { requestAction(LocationPasswordAction.CLEAR) },
                        enabled = !isBusy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteOutline,
                            contentDescription = null,
                            tint = Crimson,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Clear Location",
                            fontWeight = FontWeight.Bold,
                            color = Crimson
                        )
                    }
                }

                val message = statusMessage
                if (!message.isNullOrBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (statusIsError) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            EmeraldContainer
                        }
                    ) {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (statusIsError) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                OnEmeraldContainer
                            },
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }
                }
            }
        }

        // Background location guidance dialog (API 29+ requires a separate "Allow all the time" grant)
        if (showBackgroundGuide) {
            val pendingAction = pendingAfterSettings ?: LocationPasswordAction.SET_OR_UPDATE
            AlertDialog(
                onDismissRequest = {
                    showBackgroundGuide = false
                    pendingAfterSettings = null
                    if (selectedRadius != user.qrLocationRadiusMeters && !user.hasQrLocation) {
                        selectedRadius = user.qrLocationRadiusMeters
                    }
                },
                icon = {
                    Icon(
                        imageVector = Icons.Filled.LocationOn,
                        contentDescription = null,
                        tint = ElectricCyan
                    )
                },
                title = { Text("Allow location \"All the time\"?") },
                text = {
                    Text(
                        "QuakeUp runs at most two offline location checks per day — at midnight and 10 minutes " +
                            "before your next alarm — even when the app is closed. Without background location, " +
                            "those checks may not run while the app isn't open.\n\n" +
                            "Tap Open Settings → Permissions → Location → Allow all the time."
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            backgroundPromptDismissed = true
                            showBackgroundGuide = false
                            openAppLocationSettings()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CoralOrange)
                    ) {
                        Text("Open Settings", fontWeight = FontWeight.Bold, color = Color.White)
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            backgroundPromptDismissed = true
                            showBackgroundGuide = false
                            pendingAfterSettings = null
                            openPasswordDialog(pendingAction)
                        }
                    ) {
                        Text("Continue Anyway")
                    }
                }
            )
        }

        // Password confirmation dialog
        val activeAction = passwordAction
        if (activeAction != null) {
            val dialogTitle = when (activeAction) {
                LocationPasswordAction.SET_OR_UPDATE -> "Confirm Password to Save Location"
                LocationPasswordAction.UPDATE_RADIUS -> "Confirm Password to Update Radius"
                LocationPasswordAction.CLEAR -> "Confirm Password to Clear Location"
            }
            val dialogDescription = when (activeAction) {
                LocationPasswordAction.SET_OR_UPDATE ->
                    "Enter your account password for @${user.username}. It encrypts your home coordinates " +
                        "with Android Keystore — nothing leaves your device."
                LocationPasswordAction.UPDATE_RADIUS ->
                    "Enter your account password for @${user.username} to change your proximity radius " +
                        "to ${selectedRadius}m."
                LocationPasswordAction.CLEAR ->
                    "Enter your account password for @${user.username} to remove your encrypted QR home " +
                        "location and turn off Location Check-Up."
            }
            val confirmLabel = when (activeAction) {
                LocationPasswordAction.SET_OR_UPDATE -> "Unlock & Save"
                LocationPasswordAction.UPDATE_RADIUS -> "Confirm Update"
                LocationPasswordAction.CLEAR -> "Confirm Clear"
            }
            AlertDialog(
                onDismissRequest = { if (!isBusy) cancelPasswordDialog() },
                icon = {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        tint = ElectricCyan
                    )
                },
                title = { Text(dialogTitle) },
                text = {
                    Column {
                        Text(
                            text = dialogDescription,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = {
                                passwordInput = it
                                passwordError = null
                            },
                            singleLine = true,
                            enabled = !isBusy,
                            label = { Text("Account password") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = { if (!isBusy) submitPasswordAction() }
                            ),
                            isError = passwordError != null,
                            supportingText = {
                                val error = passwordError
                                if (error != null) {
                                    Text(text = error)
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { submitPasswordAction() },
                        enabled = !isBusy && passwordInput.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (activeAction == LocationPasswordAction.CLEAR) {
                                Crimson
                            } else {
                                Emerald
                            },
                            contentColor = if (activeAction == LocationPasswordAction.CLEAR) {
                                Color.White
                            } else {
                                Color(0xFF052E16)
                            }
                        )
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                        } else {
                            Text(confirmLabel, fontWeight = FontWeight.Bold)
                        }
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { if (!isBusy) cancelPasswordDialog() },
                        enabled = !isBusy
                    ) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
private fun RadiusChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = if (selected) EmeraldContainer else MaterialTheme.colorScheme.surfaceVariant
    val borderColor = if (selected) Emerald else MaterialTheme.colorScheme.outlineVariant
    val contentColor = if (selected) OnEmeraldContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(RoundedCornerShape(50))
            .background(containerColor)
            .border(1.dp, borderColor, RoundedCornerShape(50))
            .clickable(enabled = enabled && !selected, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
            color = contentColor,
            maxLines = 1
        )
    }
}

private const val LOCATION_FIX_TIMEOUT_MS = 15_000L
