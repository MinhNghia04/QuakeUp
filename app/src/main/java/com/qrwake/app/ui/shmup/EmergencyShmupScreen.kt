package com.qrwake.app.ui.shmup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.isActive

/** How far above the finger the ship floats (fraction of the playfield height). */
private const val FINGER_LIFT_FRACTION = 0.11f

/**
 * Full-screen 60-second easy emergency shoot 'em up shown while an alarm is
 * ringing. Winning calls [onVictory] exactly once; backing out is intentionally
 * blocked so the only escape hatches are beating the boss, retrying after a
 * defeat, or the explicit "Use QR Instead" shortcut (which returns to the still
 * ringing QR scanner).
 */
@Composable
fun EmergencyShmupScreen(
    alarmLabel: String,
    ringingUsername: String,
    onVictory: () -> Unit,
    onBackToQrScanner: () -> Unit
) {
    val engine = remember { ShmupEngine() }
    val sprites = rememberShmupSprites()
    val hud = remember { ShmupHudPainter() }

    // Updated once per simulation tick; reading it inside Canvas' draw block
    // invalidates only the draw phase, keeping recomposition off the hot path.
    var frameNanos by remember { mutableLongStateOf(0L) }
    var uiPhase by remember { mutableStateOf(ShmupPhase.PLAYING) }
    var weaponsPaused by remember { mutableStateOf(true) }
    var victoryDispatched by remember { mutableStateOf(false) }

    // Trapped: the system back button/gesture must never bypass the alarm.
    BackHandler(enabled = true) {
        // Deliberately swallowed. Use the explicit "Use QR Instead" button.
    }

    // Fixed 60fps simulation loop driven by the frame clock.
    LaunchedEffect(engine) {
        var lastNanos = withFrameNanos { it }
        while (isActive) {
            withFrameNanos { now ->
                val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNanos = now
                engine.step(dt)
                frameNanos = now
                if (engine.phase != uiPhase) uiPhase = engine.phase
                val paused = engine.isWeaponsPausedForIdle
                if (paused != weaponsPaused) weaponsPaused = paused
            }
        }
    }

    // Fire onVictory exactly once when the run reaches ShmupPhase.VICTORY.
    LaunchedEffect(uiPhase) {
        if (uiPhase == ShmupPhase.VICTORY && !victoryDispatched) {
            victoryDispatched = true
            onVictory()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF04030E))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(engine) {
                    // Tap-move on touch down, then smooth 1-finger drag anywhere.
                    // The ship floats slightly above the finger so it is never hidden.
                    fun moveShipTo(pointer: Offset) {
                        val width = size.width.toFloat()
                        val height = size.height.toFloat()
                        if (width <= 0f || height <= 0f) return
                        val normX = pointer.x / width
                        val normY = pointer.y / height - FINGER_LIFT_FRACTION
                        engine.setPlayerTarget(normX, normY)
                    }

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        engine.setTouchHeld(true)
                        moveShipTo(down.position)
                        down.consume()
                        try {
                            drag(down.id) { change ->
                                moveShipTo(change.position)
                                change.consume()
                            }
                        } finally {
                            engine.setTouchHeld(false)
                        }
                    }
                }
        ) {
            // Reading frameNanos here opts this draw scope into per-frame invalidation.
            val tick = frameNanos
            drawShmupFrame(
                engine = engine,
                sprites = sprites,
                hud = hud,
                alarmLabel = alarmLabel,
                ringingUsername = ringingUsername
            )
            if (tick == Long.MIN_VALUE) {
                // Unreachable guard that keeps the state read above alive for the compiler.
                drawRect(color = Color.Transparent)
            }
        }

        // Gentle wake-up prompt whenever weapons are paused for no touch input.
        if (weaponsPaused && (uiPhase == ShmupPhase.PLAYING || uiPhase == ShmupPhase.BOSS_FIGHT)) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 68.dp)
                    .border(1.5.dp, Color(0xCC38BDF8), RoundedCornerShape(50))
                    .background(Color(0xCC060A18), RoundedCornerShape(50))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "TOUCH & DRAG TO FIRE LASERS",
                    color = Color(0xFF5FE9FF),
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.2.sp
                )
            }
        }

        // Small explicit escape hatch back to the QR scanner (which is still ringing).
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .navigationBarsPadding()
                .padding(start = 14.dp, bottom = 12.dp)
                .border(1.dp, Color(0x66A9C8FF), RoundedCornerShape(50))
                .background(Color(0x99060A18), RoundedCornerShape(50))
                .clickable { onBackToQrScanner() }
                .padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Text(
                text = "Use QR Instead",
                color = Color(0xFFB8C9E8),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp
            )
        }

        // Defeat overlay actions: retry keeps the alarm challenge alive.
        if (uiPhase == ShmupPhase.DEFEATED) {
            Button(
                onClick = {
                    engine.reset()
                    victoryDispatched = false
                    uiPhase = engine.phase
                },
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = 24.dp),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFFF4466),
                    contentColor = Color.White
                ),
                border = BorderStroke(2.dp, Color(0xFFFFD166))
            ) {
                Text(
                    text = "TRY AGAIN",
                    modifier = Modifier.padding(horizontal = 26.dp, vertical = 8.dp),
                    fontSize = 20.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 2.sp
                )
            }
        }
    }
}
