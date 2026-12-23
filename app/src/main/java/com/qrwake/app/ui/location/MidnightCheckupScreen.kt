package com.qrwake.app.ui.location

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.AlarmOff
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qrwake.app.domain.model.MidnightCheckupState
import com.qrwake.app.ui.theme.Amber
import com.qrwake.app.ui.theme.AmberContainer
import com.qrwake.app.ui.theme.CoralOrange
import com.qrwake.app.ui.theme.Crimson
import com.qrwake.app.ui.theme.CrimsonContainer
import com.qrwake.app.ui.theme.ElectricCyan
import com.qrwake.app.ui.theme.Emerald
import com.qrwake.app.ui.theme.EmeraldContainer
import com.qrwake.app.ui.theme.OnAmberContainer
import com.qrwake.app.ui.theme.OnEmeraldContainer
import com.qrwake.app.ui.theme.QRWakeTheme
import kotlinx.coroutines.launch

private sealed interface CheckupViewState {
    data object AwaitingChoice : CheckupViewState
    data object Confirmed : CheckupViewState
    data object Skipped : CheckupViewState
}

/**
 * Full-screen midnight check-up shown when the user taps the midnight push notification (or the
 * in-app check-up banner). All decisions stay on-device; no coordinates are ever displayed.
 */
@Composable
fun MidnightCheckupScreen(
    checkup: MidnightCheckupState,
    onConfirmGoingHome: suspend () -> Result<Unit>,
    onSkipTodayAlarm: suspend () -> Result<Unit>,
    onDismiss: () -> Unit
) {
    QRWakeTheme {
        val scope = rememberCoroutineScope()
        val alarmTimeText = checkup.alarmTimeText?.takeIf { it.isNotBlank() } ?: "--:--"
        val alarmLabel = checkup.alarmLabel?.takeIf { it.isNotBlank() } ?: "Alarm"

        var viewState by remember(checkup.alarmId, checkup.dateKey) {
            mutableStateOf<CheckupViewState>(CheckupViewState.AwaitingChoice)
        }
        var pendingAction by remember { mutableStateOf<CheckupViewState?>(null) }
        var errorMessage by remember { mutableStateOf<String?>(null) }
        val isBusy = pendingAction != null

        BackHandler(enabled = !isBusy) {
            onDismiss()
        }

        fun runAction(
            target: CheckupViewState,
            action: suspend () -> Result<Unit>
        ) {
            if (pendingAction != null) return
            pendingAction = target
            errorMessage = null
            scope.launch {
                val result = try {
                    action()
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                pendingAction = null
                result.onSuccess {
                    viewState = target
                }.onFailure { error ->
                    errorMessage = error.message
                        ?.takeIf { it.isNotBlank() }
                        ?: "Something went wrong. Please try again."
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    when (viewState) {
                        CheckupViewState.AwaitingChoice -> {
                            CheckupPill(
                                icon = {
                                    Icon(
                                        imageVector = Icons.Filled.LocationOn,
                                        contentDescription = null,
                                        tint = ElectricCyan,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                text = "MIDNIGHT CHECK-UP"
                            )

                            Spacer(Modifier.height(20.dp))

                            Box(
                                modifier = Modifier
                                    .size(112.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.LocationOn,
                                    contentDescription = null,
                                    tint = ElectricCyan,
                                    modifier = Modifier.size(56.dp)
                                )
                            }

                            Spacer(Modifier.height(22.dp))

                            Text(
                                text = "Still away from your QR code?",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.ExtraBold,
                                textAlign = TextAlign.Center
                            )

                            Spacer(Modifier.height(14.dp))

                            AlarmSummaryCard(
                                alarmTimeText = alarmTimeText,
                                alarmLabel = alarmLabel
                            )

                            Spacer(Modifier.height(16.dp))

                            Text(
                                text = "Our midnight on-device check noticed you're away from home. " +
                                    "Will you be home to scan your printed QR code for this alarm, " +
                                    "or should we turn it off for today?",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )

                            val error = errorMessage
                            if (!error.isNullOrBlank()) {
                                Spacer(Modifier.height(14.dp))
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    color = CrimsonContainer
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.ErrorOutline,
                                            contentDescription = null,
                                            tint = Crimson,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = error,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(22.dp))

                            Button(
                                onClick = {
                                    runAction(CheckupViewState.Confirmed, onConfirmGoingHome)
                                },
                                enabled = !isBusy,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(56.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Emerald,
                                    contentColor = Color(0xFF052E16)
                                )
                            ) {
                                if (pendingAction == CheckupViewState.Confirmed) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = Color(0xFF052E16)
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.CheckCircle,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Yes, I'm going home tonight",
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }

                            Spacer(Modifier.height(10.dp))

                            OutlinedButton(
                                onClick = {
                                    runAction(CheckupViewState.Skipped, onSkipTodayAlarm)
                                },
                                enabled = !isBusy,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                if (pendingAction == CheckupViewState.Skipped) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = Crimson
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.AlarmOff,
                                        contentDescription = null,
                                        tint = Crimson,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "No, turn off alarm for today",
                                    fontWeight = FontWeight.Bold,
                                    color = Crimson
                                )
                            }

                            Spacer(Modifier.height(16.dp))

                            Text(
                                text = "Nothing is tracked or sent online. This decision stays on your device.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

                        CheckupViewState.Confirmed -> {
                            var animateIn by remember { mutableStateOf(false) }
                            LaunchedEffect(Unit) { animateIn = true }

                            val scale by animateFloatAsState(
                                targetValue = if (animateIn) 1f else 0.35f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessLow
                                ),
                                label = "confirmed_spring_scale"
                            )
                            val glowTransition = rememberInfiniteTransition(label = "confirmed_glow")
                            val glowAlpha by glowTransition.animateFloat(
                                initialValue = 0.35f,
                                targetValue = 0.8f,
                                animationSpec = infiniteRepeatable(
                                    animation = tween(durationMillis = 900),
                                    repeatMode = RepeatMode.Reverse
                                ),
                                label = "confirmed_glow_alpha"
                            )

                            CheckupPill(
                                icon = {
                                    Icon(
                                        imageVector = Icons.Filled.CheckCircle,
                                        contentDescription = null,
                                        tint = Emerald,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                text = "CONFIRMED"
                            )

                            Spacer(Modifier.height(18.dp))

                            Box(
                                modifier = Modifier.size(172.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(150.dp)
                                        .clip(CircleShape)
                                        .background(
                                            Brush.radialGradient(
                                                colors = listOf(
                                                    Emerald.copy(alpha = glowAlpha),
                                                    Emerald.copy(alpha = 0.12f),
                                                    Color.Transparent
                                                )
                                            )
                                        )
                                )
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = "Confirmed",
                                    tint = Emerald,
                                    modifier = Modifier
                                        .size(104.dp)
                                        .graphicsLayer {
                                            scaleX = scale
                                            scaleY = scale
                                        }
                                )
                            }

                            Spacer(Modifier.height(14.dp))

                            Text(
                                text = "Alarm Confirmed! Your $alarmTimeText alarm stays armed.",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Emerald,
                                textAlign = TextAlign.Center
                            )

                            Spacer(Modifier.height(16.dp))

                            AlarmSummaryCard(
                                alarmTimeText = alarmTimeText,
                                alarmLabel = alarmLabel
                            )

                            Spacer(Modifier.height(26.dp))

                            Button(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Emerald,
                                    contentColor = Color(0xFF052E16)
                                )
                            ) {
                                Text(
                                    text = "Done",
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 16.sp
                                )
                            }
                        }

                        CheckupViewState.Skipped -> {
                            var animateIn by remember { mutableStateOf(false) }
                            LaunchedEffect(Unit) { animateIn = true }
                            val scale by animateFloatAsState(
                                targetValue = if (animateIn) 1f else 0.5f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessLow
                                ),
                                label = "skipped_spring_scale"
                            )

                            CheckupPill(
                                icon = {
                                    Icon(
                                        imageVector = Icons.Filled.AlarmOff,
                                        contentDescription = null,
                                        tint = Amber,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                text = "ALARM OFF FOR TODAY"
                            )

                            Spacer(Modifier.height(20.dp))

                            Box(
                                modifier = Modifier
                                    .size(132.dp)
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                    }
                                    .clip(CircleShape)
                                    .background(AmberContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AlarmOff,
                                    contentDescription = null,
                                    tint = Amber,
                                    modifier = Modifier.size(64.dp)
                                )
                            }

                            Spacer(Modifier.height(22.dp))

                            Text(
                                text = "Alarm off for today",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = OnAmberContainer,
                                textAlign = TextAlign.Center
                            )

                            Spacer(Modifier.height(8.dp))

                            Text(
                                text = "Alarm turned off for today. Enjoy your time away!",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center
                            )

                            Spacer(Modifier.height(16.dp))

                            AlarmSummaryCard(
                                alarmTimeText = alarmTimeText,
                                alarmLabel = alarmLabel
                            )

                            Spacer(Modifier.height(26.dp))

                            Button(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = CoralOrange,
                                    contentColor = Color.White
                                )
                            ) {
                                Text(
                                    text = "Done",
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 16.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckupPill(
    icon: @Composable () -> Unit,
    text: String
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            icon()
            Spacer(Modifier.width(6.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AlarmSummaryCard(
    alarmTimeText: String,
    alarmLabel: String
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Alarm,
                    contentDescription = null,
                    tint = ElectricCyan,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = alarmTimeText,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    text = alarmLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = EmeraldContainer
            ) {
                Text(
                    text = "QR Alarm",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = OnEmeraldContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}
