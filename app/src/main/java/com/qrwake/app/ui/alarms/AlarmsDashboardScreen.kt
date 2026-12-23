package com.qrwake.app.ui.alarms

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.RepeatDays
import com.qrwake.app.domain.model.UserAccount
import com.qrwake.app.ui.theme.Amber
import com.qrwake.app.ui.theme.AmberContainer
import com.qrwake.app.ui.theme.CoralOrange
import com.qrwake.app.ui.theme.ElectricCyan
import com.qrwake.app.ui.theme.Emerald
import com.qrwake.app.ui.theme.OnAmberContainer
import com.qrwake.app.ui.theme.QRWakeTheme

@Composable
fun AlarmsDashboardScreen(
    activeUser: UserAccount,
    alarms: List<AlarmItem>,
    canScheduleExactAlarms: Boolean,
    onRequestExactAlarmPermission: () -> Unit,
    onCreateAlarm: (label: String, hour: Int, minute: Int, repeatDaysMask: Int) -> Unit,
    onUpdateAlarm: (AlarmItem) -> Unit,
    onToggleAlarm: (Long, Boolean) -> Unit,
    onDeleteAlarm: (Long) -> Unit,
    onTriggerTestRing: () -> Unit,
    onNavigateToQrTab: () -> Unit
) {
    QRWakeTheme {
        var showEditor by remember { mutableStateOf(false) }
        var editingAlarm by remember { mutableStateOf<AlarmItem?>(null) }

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            floatingActionButton = {
                FloatingActionButton(
                    onClick = {
                        editingAlarm = null
                        showEditor = true
                    },
                    containerColor = CoralOrange,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Icon(Icons.Filled.Add, contentDescription = "Add alarm")
                }
            }
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "header") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Alarms",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Signed in as @${activeUser.username}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                item(key = "qr_status") {
                    QrReadinessCard(
                        activeUser = activeUser,
                        onNavigateToQrTab = onNavigateToQrTab
                    )
                }

                if (!canScheduleExactAlarms) {
                    item(key = "exact_alarm_warning") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = AmberContainer
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Filled.Schedule,
                                        contentDescription = null,
                                        tint = Amber
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "Exact alarm permission needed",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = OnAmberContainer
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "Without exact alarm access, alarms may ring late. Grant the permission so QuakeUp can ring on time.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = OnAmberContainer
                                )
                                Spacer(Modifier.height(10.dp))
                                OutlinedButton(onClick = onRequestExactAlarmPermission) {
                                    Text("Grant Exact Alarm Permission", color = Amber)
                                }
                            }
                        }
                    }
                }

                item(key = "test_ring") {
                    TestRingCard(
                        enabled = activeUser.hasActiveQr,
                        onTriggerTestRing = onTriggerTestRing,
                        onNavigateToQrTab = onNavigateToQrTab
                    )
                }

                if (alarms.isEmpty()) {
                    item(key = "empty") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Alarm,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(44.dp)
                                )
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    text = "No alarms yet",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "Tap + to create your first QuakeUp alarm.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    items(alarms, key = { it.id }) { alarm ->
                        AlarmRowCard(
                            alarm = alarm,
                            onToggle = { enabled -> onToggleAlarm(alarm.id, enabled) },
                            onEdit = {
                                editingAlarm = alarm
                                showEditor = true
                            },
                            onDelete = { onDeleteAlarm(alarm.id) }
                        )
                    }
                }

                item(key = "footer_hint") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Shield,
                            contentDescription = null,
                            tint = ElectricCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "No dismiss button — only your printed QR key or emergency unlock stops an alarm.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (showEditor) {
            AlarmEditorDialog(
                initialAlarm = editingAlarm,
                onDismiss = {
                    showEditor = false
                    editingAlarm = null
                },
                onSave = { label, hour, minute, repeatMask ->
                    val safeLabel = label.ifBlank { "Alarm" }
                    val existing = editingAlarm
                    if (existing == null) {
                        onCreateAlarm(safeLabel, hour, minute, repeatMask)
                    } else {
                        onUpdateAlarm(
                            existing.copy(
                                label = safeLabel,
                                hour = hour,
                                minute = minute,
                                repeatDaysMask = repeatMask
                            )
                        )
                    }
                    showEditor = false
                    editingAlarm = null
                }
            )
        }
    }
}

@Composable
private fun QrReadinessCard(
    activeUser: UserAccount,
    onNavigateToQrTab: () -> Unit
) {
    if (!activeUser.hasActiveQr) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = AmberContainer
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = Amber
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "No active QR key for @${activeUser.username}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = OnAmberContainer
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Generate and print your QR key first. Without a printed QR key you could get locked out when an alarm rings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = OnAmberContainer
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onNavigateToQrTab,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Amber,
                        contentColor = Color(0xFF1F1500)
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.QrCode2,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Generate & Print QR Key", fontWeight = FontWeight.Bold)
                }
            }
        }
    } else {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer
                ) {
                    Icon(
                        imageVector = Icons.Filled.QrCode2,
                        contentDescription = null,
                        tint = Emerald,
                        modifier = Modifier
                            .padding(10.dp)
                            .size(26.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "QR Key #v${activeUser.qrKeyVersion} active",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Keep your printed QR key somewhere safe. It is the only way to stop an alarm.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onNavigateToQrTab,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("QR Key")
                }
            }
        }
    }
}

@Composable
private fun TestRingCard(
    enabled: Boolean,
    onTriggerTestRing: () -> Unit,
    onNavigateToQrTab: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Text(
                text = "Test Ring",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (enabled) {
                    "Rings immediately so you can test scanning your printed QR key or try the emergency shmup."
                } else {
                    "Generate your QR key first to enable the test ring."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onTriggerTestRing,
                    enabled = enabled,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CoralOrange,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(
                        imageVector = Icons.Filled.NotificationsActive,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Test Ring", fontWeight = FontWeight.Bold)
                }
                if (!enabled) {
                    OutlinedButton(
                        onClick = onNavigateToQrTab,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("QR Key")
                    }
                }
            }
        }
    }
}

@Composable
private fun AlarmRowCard(
    alarm: AlarmItem,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onEdit),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = alarm.formattedTime(),
                    fontSize = 40.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = if (alarm.enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Text(
                    text = alarm.label.ifBlank { "Alarm" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = RepeatDays.formatSummary(alarm.repeatDaysMask),
                        style = MaterialTheme.typography.bodySmall,
                        color = ElectricCyan
                    )
                    if (!alarm.enabled) {
                        Text(
                            text = " • Off",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Column(horizontalAlignment = Alignment.End) {
                Switch(
                    checked = alarm.enabled,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = CoralOrange
                    )
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onEdit) {
                        Icon(
                            imageVector = Icons.Filled.Edit,
                            contentDescription = "Edit alarm",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = "Delete alarm",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}
