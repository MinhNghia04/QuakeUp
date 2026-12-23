package com.qrwake.app.ui.qr

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.qrwake.app.domain.model.ExportResult
import com.qrwake.app.domain.model.OneTimeQrSecret
import com.qrwake.app.domain.model.UserAccount
import com.qrwake.app.ui.theme.Amber
import com.qrwake.app.ui.theme.AmberContainer
import com.qrwake.app.ui.theme.CoralOrange
import com.qrwake.app.ui.theme.ElectricCyan
import com.qrwake.app.ui.theme.Emerald
import com.qrwake.app.ui.theme.OnAmberContainer
import com.qrwake.app.ui.theme.QRWakeTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * QR key management tab. Only non-secret metadata is ever displayed here; the transient one-time
 * secret is forwarded straight into [OneTimeQrRevealDialog].
 */
@Composable
fun QrManagementScreen(
    activeUser: UserAccount,
    pendingOneTimeSecret: OneTimeQrSecret?,
    pendingQrBitmap: Bitmap?,
    exportStatusMessage: String?,
    lastExportResult: ExportResult.Success?,
    onGenerateNewQr: () -> Unit,
    onExportPng: (OneTimeQrSecret) -> Unit,
    onExportPdf: (OneTimeQrSecret) -> Unit,
    onShareExport: (ExportResult.Success) -> Unit,
    onWipeAndCloseSecret: () -> Unit,
    locationSection: @Composable () -> Unit = {}
) {
    QRWakeTheme {
        var showRevokeConfirm by remember { mutableStateOf(false) }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "QR Key",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Your printed QR key is the only way to silence a ringing alarm.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(18.dp))

                // Secret-hidden shield card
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Shield,
                                    contentDescription = null,
                                    tint = Emerald,
                                    modifier = Modifier
                                        .padding(10.dp)
                                        .size(28.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Secret Hidden — Never Stored",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "QuakeUp does not keep your QR secret on this device.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Spacer(Modifier.height(16.dp))

                        if (activeUser.hasActiveQr) {
                            StatusRow(
                                label = "Active Key",
                                value = "Key #v${activeUser.qrKeyVersion}"
                            )
                            Spacer(Modifier.height(8.dp))
                            StatusRow(
                                label = "Account",
                                value = activeUser.username
                            )
                            Spacer(Modifier.height(8.dp))
                            StatusRow(
                                label = "Created",
                                value = formatTimestamp(activeUser.qrCreatedAt)
                            )
                        } else {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                color = AmberContainer
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Warning,
                                        contentDescription = null,
                                        tint = Amber
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "No active QR key yet. Generate one, save the PNG/PDF, and print it before relying on alarms.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OnAmberContainer
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = null,
                                tint = ElectricCyan,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "How one-time keys work",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "When you generate a new key, the QR code is shown exactly once. " +
                                "Save it as PNG or PDF and print it immediately — after you close the reveal screen, " +
                                "QuakeUp cannot show it again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (!exportStatusMessage.isNullOrBlank() && pendingOneTimeSecret == null) {
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            text = exportStatusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                Spacer(Modifier.height(22.dp))

                Button(
                    onClick = {
                        if (activeUser.hasActiveQr) {
                            showRevokeConfirm = true
                        } else {
                            onGenerateNewQr()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = CoralOrange)
                ) {
                    Icon(
                        imageVector = if (activeUser.hasActiveQr) {
                            Icons.Filled.Autorenew
                        } else {
                            Icons.Filled.QrCode2
                        },
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (activeUser.hasActiveQr) "Generate New QR Key" else "Generate QR Key",
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.QrCode2,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Generating a new key immediately revokes the old printed QR.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(Modifier.height(20.dp))

                // Optional on-device QR home location setup card (defaults to no-op for existing callers).
                locationSection()
            }
        }

        if (showRevokeConfirm) {
            AlertDialog(
                onDismissRequest = { showRevokeConfirm = false },
                icon = {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = Amber
                    )
                },
                title = { Text("Generate New QR Key?") },
                text = {
                    Text(
                        "Generating a new key immediately revokes Key #v${activeUser.qrKeyVersion}. " +
                            "Any QR code you already printed for this account will permanently stop working."
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showRevokeConfirm = false
                            onGenerateNewQr()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CoralOrange)
                    ) {
                        Text("Revoke & Generate", fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showRevokeConfirm = false }) {
                        Text("Cancel")
                    }
                }
            )
        }

        if (pendingOneTimeSecret != null && pendingQrBitmap != null) {
            OneTimeQrRevealDialog(
                secret = pendingOneTimeSecret,
                qrBitmap = pendingQrBitmap,
                exportStatusMessage = exportStatusMessage,
                lastExportResult = lastExportResult,
                onExportPng = onExportPng,
                onExportPdf = onExportPdf,
                onShareExport = onShareExport,
                onDismissAndWipe = onWipeAndCloseSecret
            )
        }
    }
}

@Composable
private fun StatusRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = ElectricCyan
        )
    }
}

private fun formatTimestamp(timestamp: Long?): String {
    if (timestamp == null) return "Unknown"
    return try {
        SimpleDateFormat("MMM d, yyyy • h:mm a", Locale.getDefault()).format(Date(timestamp))
    } catch (_: Throwable) {
        timestamp.toString()
    }
}
