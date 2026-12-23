package com.qrwake.app.ui.shmup

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.qrwake.app.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Bitmap sprites generated with Google Flow and bundled in drawable-nodpi. */
class ShmupSprites(
    val player: ImageBitmap,
    val scout: ImageBitmap,
    val heavy: ImageBitmap,
    val boss: ImageBitmap,
    val background: ImageBitmap
)

@Composable
fun rememberShmupSprites(): ShmupSprites {
    val player = ImageBitmap.imageResource(R.drawable.shmup_player)
    val scout = ImageBitmap.imageResource(R.drawable.shmup_enemy_scout)
    val heavy = ImageBitmap.imageResource(R.drawable.shmup_enemy_heavy)
    val boss = ImageBitmap.imageResource(R.drawable.shmup_boss)
    val background = ImageBitmap.imageResource(R.drawable.shmup_bg_space)
    return remember(player, scout, heavy, boss, background) {
        ShmupSprites(player, scout, heavy, boss, background)
    }
}

/** Reusable native paints for crisp arcade HUD text on the Compose canvas. */
class ShmupHudPainter {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }

    fun measure(text: String, sizePx: Float): Float {
        fillPaint.textSize = sizePx
        return fillPaint.measureText(text)
    }

    fun fitSize(text: String, maxWidth: Float, preferredSize: Float): Float {
        val measured = measure(text, preferredSize)
        if (measured <= 0f || measured <= maxWidth) return preferredSize
        return preferredSize * (maxWidth / measured)
    }

    fun drawText(
        canvas: Canvas,
        text: String,
        x: Float,
        baseline: Float,
        sizePx: Float,
        colorArgb: Int,
        align: Paint.Align = Paint.Align.LEFT,
        glowColorArgb: Int? = null
    ) {
        fillPaint.textSize = sizePx
        fillPaint.textAlign = align
        fillPaint.color = colorArgb
        if (glowColorArgb != null) {
            glowPaint.textSize = sizePx
            glowPaint.textAlign = align
            glowPaint.color = glowColorArgb
            glowPaint.strokeWidth = (sizePx * 0.11f).coerceAtLeast(2f)
            canvas.drawText(text, x, baseline, glowPaint)
        }
        canvas.drawText(text, x, baseline, fillPaint)
    }
}

// -------------------------------------------------------------------------
// Palette
// -------------------------------------------------------------------------

private val HudCyan = Color(0xFF6CEBFF)
private val HudWhite = Color(0xFFF4FAFF)
private val HudCrimson = Color(0xFFFF4466)
private val HudAmber = Color(0xFFFFC24D)
private val HudGold = Color(0xFFFFE066)
private val HudEmerald = Color(0xFF48FFA8)
private val HudDim = Color(0xFF9DB0CC)
private val HudDeep = Color(0xFF04030E)

private const val ARGB_CYAN = 0xFF6CEBFF.toInt()
private const val ARGB_WHITE = 0xFFF4FAFF.toInt()
private const val ARGB_CRIMSON = 0xFFFF4466.toInt()
private const val ARGB_AMBER = 0xFFFFC24D.toInt()
private const val ARGB_GOLD = 0xFFFFE066.toInt()
private const val ARGB_EMERALD = 0xFF48FFA8.toInt()
private const val ARGB_DIM = 0xFF9DB0CC.toInt()

private val PowerUpLabelFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    textAlign = Paint.Align.CENTER
    style = Paint.Style.FILL
}
private val PowerUpLabelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    textAlign = Paint.Align.CENTER
    style = Paint.Style.STROKE
    strokeJoin = Paint.Join.ROUND
}

// -------------------------------------------------------------------------
// Frame entry point
// -------------------------------------------------------------------------

/**
 * Draws one complete frame of the emergency shmup: scrolling background,
 * parallax stars, particles, sprites, neon bullets and the arcade HUD.
 */
fun DrawScope.drawShmupFrame(
    engine: ShmupEngine,
    sprites: ShmupSprites,
    hud: ShmupHudPainter,
    alarmLabel: String,
    ringingUsername: String
) {
    val w = size.width
    val h = size.height
    if (w <= 1f || h <= 1f) return

    drawScrollingBackground(sprites.background, engine.bgScrollOffset, w, h)
    drawParallaxStars(engine.particles.stars, w, h)

    val shake = engine.shakeIntensity
    val elapsed = engine.elapsedSeconds
    val shakeX = if (shake > 0.001f) sin(elapsed * 133f) * w * 0.015f * shake else 0f
    val shakeY = if (shake > 0.001f) cos(elapsed * 171f) * h * 0.010f * shake else 0f

    translate(left = shakeX, top = shakeY) {
        drawShockwaves(engine.particles.shockwaves, w, h)
        drawParticles(engine.particles.particles, w, h)
        drawPowerUps(engine.powerUps, w, h, elapsed)
        drawEnemyBullets(engine.enemyBullets, w, h)
        drawPlayerBullets(engine.playerBullets, w, h)
        drawEnemies(engine.enemies, sprites, w, h)
        engine.boss?.let { boss -> drawBoss(boss, sprites.boss, w, h, elapsed) }
        drawPlayer(engine.player, sprites.player, w, h, elapsed)
        drawBossWarningWash(engine, w, h)
    }

    drawHud(engine, hud, alarmLabel, ringingUsername, w, h)
    drawPhaseOverlays(engine, hud, w, h)
}

// -------------------------------------------------------------------------
// Background & stars
// -------------------------------------------------------------------------

private fun DrawScope.drawScrollingBackground(image: ImageBitmap, scrollOffset: Float, w: Float, h: Float) {
    // Two vertically stacked copies of the seamless space nebula scroll down
    // forever while the ship flies up. Tile height equals the viewport height.
    val tileHeight = h + 2f
    val aspect = image.width.toFloat() / image.height.toFloat()
    val tileWidth = maxOf(w, tileHeight * aspect)
    val x = floor((w - tileWidth) * 0.5f).toInt()
    val tileW = ceil(tileWidth).toInt()
    val tileH = ceil(tileHeight).toInt()
    val offset = (((scrollOffset % 1f) + 1f) % 1f) * h
    val topA = floor(offset - h).toInt()
    val topB = floor(offset).toInt()
    val srcSize = IntSize(image.width, image.height)

    drawImage(
        image = image,
        srcOffset = IntOffset.Zero,
        srcSize = srcSize,
        dstOffset = IntOffset(x, topA),
        dstSize = IntSize(tileW, tileH),
        filterQuality = FilterQuality.Low
    )
    drawImage(
        image = image,
        srcOffset = IntOffset.Zero,
        srcSize = srcSize,
        dstOffset = IntOffset(x, topB),
        dstSize = IntSize(tileW, tileH),
        filterQuality = FilterQuality.Low
    )

    // Gentle darkening scrim so neon projectiles and sprites pop off the nebula.
    drawRect(color = Color(0x2E02030C), topLeft = Offset.Zero, size = Size(w, h))
}

private fun DrawScope.drawParallaxStars(stars: List<ParallaxStar>, w: Float, h: Float) {
    for (star in stars) {
        val twinkle = 0.55f + 0.45f * sin(star.phase)
        val alpha = (star.baseAlpha * twinkle).coerceIn(0f, 1f)
        if (alpha <= 0.02f) continue
        val center = Offset(star.x * w, star.y * h)
        val color = Color(star.colorArgb)
        val radius = if (star.layer == 0) {
            (star.size * w * 0.55f).coerceAtLeast(0.8f)
        } else {
            (star.size * w * 0.90f).coerceAtLeast(1.1f)
        }
        if (star.layer == 1) {
            drawCircle(color = color.copy(alpha = alpha * 0.22f), radius = radius * 2.7f, center = center)
        }
        drawCircle(color = color.copy(alpha = alpha), radius = radius, center = center)
    }
}

// -------------------------------------------------------------------------
// Particles & shockwaves
// -------------------------------------------------------------------------

private fun DrawScope.drawShockwaves(rings: List<ShockwaveRing>, w: Float, h: Float) {
    for (ring in rings) {
        if (!ring.active) continue
        val t = ring.lifeFraction
        if (t <= 0f) continue
        val radius = ring.radius * h
        if (radius <= 1f) continue
        val color = Color(ring.colorArgb)
        val alpha = (t * t).coerceIn(0f, 1f)
        val stroke = (ring.strokeWidth * h * (0.35f + 0.65f * t)).coerceAtLeast(1.5f)
        val center = Offset(ring.x * w, ring.y * h)
        drawCircle(
            color = color.copy(alpha = alpha * 0.30f),
            radius = radius,
            center = center,
            style = Stroke(width = stroke * 2.8f)
        )
        drawCircle(
            color = color.copy(alpha = alpha),
            radius = radius,
            center = center,
            style = Stroke(width = stroke)
        )
    }
}

private fun DrawScope.drawParticles(particles: List<Particle>, w: Float, h: Float) {
    for (p in particles) {
        val t = p.lifeFraction
        if (t <= 0f) continue
        val cx = p.x * w
        val cy = p.y * h
        val baseColor = Color(p.colorArgb)
        val radius = p.size * h * (0.35f + 0.65f * t)
        when (p.shape) {
            ParticleShape.SPARK -> {
                val alpha = (0.20f + 0.80f * t).coerceIn(0f, 1f)
                val tailX = cx - p.vx * w * 0.030f
                val tailY = cy - p.vy * h * 0.030f
                drawLine(
                    color = baseColor.copy(alpha = alpha * 0.32f),
                    start = Offset(tailX, tailY),
                    end = Offset(cx, cy),
                    strokeWidth = (radius * 2.0f).coerceAtLeast(2f),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = baseColor.copy(alpha = alpha),
                    start = Offset(tailX, tailY),
                    end = Offset(cx, cy),
                    strokeWidth = (radius * 0.85f).coerceAtLeast(1.4f),
                    cap = StrokeCap.Round
                )
            }
            ParticleShape.DOT -> {
                val alpha = (0.18f + 0.82f * t).coerceIn(0f, 1f)
                val center = Offset(cx, cy)
                drawCircle(color = baseColor.copy(alpha = alpha * 0.30f), radius = radius * 2.1f, center = center)
                drawCircle(color = baseColor.copy(alpha = alpha), radius = radius.coerceAtLeast(1f), center = center)
                drawCircle(
                    color = Color.White.copy(alpha = alpha * 0.55f),
                    radius = (radius * 0.42f).coerceAtLeast(0.7f),
                    center = center
                )
            }
            ParticleShape.SMOKE -> {
                val alpha = (t * t * 0.55f).coerceIn(0f, 1f)
                drawCircle(
                    color = baseColor.copy(alpha = alpha),
                    radius = (radius * 1.55f).coerceAtLeast(2f),
                    center = Offset(cx, cy)
                )
            }
        }
    }
}

// -------------------------------------------------------------------------
// Power-ups
// -------------------------------------------------------------------------

private fun DrawScope.drawPowerUps(drops: List<PowerUpDrop>, w: Float, h: Float, elapsed: Float) {
    val canvas = drawContext.canvas.nativeCanvas
    for (drop in drops) {
        if (!drop.alive) continue
        val cx = drop.x * w
        val cy = drop.y * h
        val typeColor = when (drop.type) {
            PowerUpType.SPREAD_SHOT -> Color(0xFF4DE8FF)
            PowerUpType.SHIELD_HEAL -> HudEmerald
        }
        val pulse = 0.88f + 0.12f * sin((elapsed + drop.age) * 6.5f)
        val radius = 0.049f * w * pulse
        val center = Offset(cx, cy)

        // Halo glow.
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    typeColor.copy(alpha = 0.52f),
                    typeColor.copy(alpha = 0.16f),
                    Color.Transparent
                ),
                center = center,
                radius = radius * 2.5f
            ),
            radius = radius * 2.5f,
            center = center
        )
        // Capsule body.
        drawCircle(color = Color(0xDD04101E), radius = radius, center = center)
        drawCircle(color = typeColor.copy(alpha = 0.22f), radius = radius * 0.86f, center = center)
        drawCircle(
            color = typeColor,
            radius = radius,
            center = center,
            style = Stroke(width = (radius * 0.13f).coerceAtLeast(2.2f))
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.75f),
            radius = radius * 0.72f,
            center = center,
            style = Stroke(width = (radius * 0.055f).coerceAtLeast(1.1f))
        )

        // Literal arcade pickup glyph: "3x" for spread shot, "+HP" for shield heal.
        val label = when (drop.type) {
            PowerUpType.SPREAD_SHOT -> "3x"
            PowerUpType.SHIELD_HEAL -> "+HP"
        }
        val labelSize = radius * if (drop.type == PowerUpType.SPREAD_SHOT) 0.80f else 0.56f
        val baseline = cy + labelSize * 0.36f
        PowerUpLabelStroke.textSize = labelSize
        PowerUpLabelStroke.strokeWidth = (labelSize * 0.17f).coerceAtLeast(2.5f)
        PowerUpLabelStroke.color = 0xEE04101E.toInt()
        canvas.drawText(label, cx, baseline, PowerUpLabelStroke)
        PowerUpLabelFill.textSize = labelSize
        PowerUpLabelFill.color = ARGB_WHITE
        canvas.drawText(label, cx, baseline, PowerUpLabelFill)
    }
}

// -------------------------------------------------------------------------
// Projectiles
// -------------------------------------------------------------------------

private fun DrawScope.drawPlayerBullets(bullets: List<Projectile>, w: Float, h: Float) {
    for (b in bullets) {
        if (!b.alive) continue
        val head = Offset(b.x * w, b.y * h)
        val headingX = b.vx * w
        val headingY = b.vy * h
        val headingLen = hypot(headingX, headingY)
        val dirX = if (headingLen > 1e-4f) headingX / headingLen else 0f
        val dirY = if (headingLen > 1e-4f) headingY / headingLen else -1f
        val length = h * 0.050f
        val width = w * 0.0105f
        val tail = Offset(head.x - dirX * length, head.y - dirY * length)

        // Wide soft glow, saturated body, white-hot core.
        drawLine(
            color = Color(0xFF3BD8FF).copy(alpha = 0.22f),
            start = tail,
            end = head,
            strokeWidth = width * 3.4f,
            cap = StrokeCap.Round
        )
        drawLine(
            color = Color(0xFF5FE9FF).copy(alpha = 0.88f),
            start = tail,
            end = head,
            strokeWidth = width * 1.35f,
            cap = StrokeCap.Round
        )
        drawLine(
            color = Color.White,
            start = Offset(head.x - dirX * length * 0.82f, head.y - dirY * length * 0.82f),
            end = head,
            strokeWidth = width * 0.55f,
            cap = StrokeCap.Round
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color.White.copy(alpha = 0.85f), Color(0xFF5FE9FF).copy(alpha = 0.35f), Color.Transparent),
                center = head,
                radius = width * 2.1f
            ),
            radius = width * 2.1f,
            center = head
        )
    }
}

private fun DrawScope.drawEnemyBullets(bullets: List<Projectile>, w: Float, h: Float) {
    for (b in bullets) {
        if (!b.alive) continue
        val center = Offset(b.x * w, b.y * h)
        // Larger boss orbs glow amber-gold; scout/heavy shots burn crimson.
        val coreColor = if (b.radius >= 0.0145f) Color(0xFFFFB347) else Color(0xFFFF4466)
        val radius = (b.radius * h * 0.82f).coerceAtLeast(4f)

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    coreColor.copy(alpha = 0.72f),
                    coreColor.copy(alpha = 0.26f),
                    Color.Transparent
                ),
                center = center,
                radius = radius * 3.3f
            ),
            radius = radius * 3.3f,
            center = center
        )
        drawCircle(color = coreColor.copy(alpha = 0.96f), radius = radius, center = center)
        drawCircle(color = Color(0xFFFFF1D6), radius = radius * 0.54f, center = center)
        drawCircle(color = Color.White, radius = radius * 0.25f, center = center)
    }
}

// -------------------------------------------------------------------------
// Ships & sprites
// -------------------------------------------------------------------------

private fun DrawScope.drawEnemies(enemies: List<Enemy>, sprites: ShmupSprites, w: Float, h: Float) {
    for (enemy in enemies) {
        if (!enemy.alive) continue
        val sprite = when (enemy.type) {
            EnemyType.SCOUT -> sprites.scout
            EnemyType.HEAVY -> sprites.heavy
            EnemyType.BOSS -> sprites.boss
        }
        val spriteSize = enemy.type.spriteWidthFraction * w
        val cx = enemy.x * w
        val cy = enemy.y * h
        if (cy < -spriteSize || cy > h + spriteSize) continue

        if (enemy.type == EnemyType.HEAVY) {
            // Violet engine bloom under the twin-hull gunship.
            val glowCenter = Offset(cx, cy - spriteSize * 0.20f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFFB07CFF).copy(alpha = 0.32f), Color.Transparent),
                    center = glowCenter,
                    radius = spriteSize * 0.72f
                ),
                radius = spriteSize * 0.72f,
                center = glowCenter
            )
        }

        val sway = sin(enemy.age * enemy.angularSpeed + enemy.phase) * 7f
        drawCenteredSprite(
            image = sprite,
            cx = cx,
            cy = cy,
            spriteSize = spriteSize,
            rotationDegrees = sway,
            alpha = 1f,
            flashFraction = (enemy.hitFlash / ShmupEngine.HIT_FLASH_SECONDS).coerceIn(0f, 1f)
        )
    }
}

private fun DrawScope.drawBoss(boss: Enemy, sprite: ImageBitmap, w: Float, h: Float, elapsed: Float) {
    val spriteSize = EnemyType.BOSS.spriteWidthFraction * w
    val cx = boss.x * w
    val cy = boss.y * h
    if (cy > h + spriteSize || cy < -spriteSize * 1.2f) return

    val pulse = 0.75f + 0.25f * sin(elapsed * 4.2f)
    val glowCenter = Offset(cx, cy)
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                Color(0xFFFF4466).copy(alpha = 0.30f * pulse),
                Color(0xFFFFB347).copy(alpha = 0.14f * pulse),
                Color.Transparent
            ),
            center = glowCenter,
            radius = spriteSize * 0.95f
        ),
        radius = spriteSize * 0.95f,
        center = glowCenter
    )

    val sway = sin(elapsed * 2.3f) * 3.5f
    drawCenteredSprite(
        image = sprite,
        cx = cx,
        cy = cy,
        spriteSize = spriteSize,
        rotationDegrees = sway,
        alpha = 1f,
        flashFraction = (boss.hitFlash / 0.055f).coerceIn(0f, 1f)
    )
}

private fun DrawScope.drawPlayer(player: PlayerShip, sprite: ImageBitmap, w: Float, h: Float, elapsed: Float) {
    val cx = player.x * w
    val cy = player.y * h
    val spriteSize = 0.205f * w

    // Blue thruster bloom beneath the hull.
    val thrusterPulse = 0.9f + 0.15f * sin(elapsed * 42f)
    val thrusterCenter = Offset(cx, cy + spriteSize * 0.34f)
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                Color(0xFF5FE9FF).copy(alpha = 0.52f * thrusterPulse),
                Color(0xFF5FE9FF).copy(alpha = 0.14f),
                Color.Transparent
            ),
            center = thrusterCenter,
            radius = spriteSize * 0.52f * thrusterPulse
        ),
        radius = spriteSize * 0.52f * thrusterPulse,
        center = thrusterCenter
    )

    // Soft cyan aura around the starfighter.
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color(0xFF5FE9FF).copy(alpha = 0.16f), Color.Transparent),
            center = Offset(cx, cy),
            radius = spriteSize * 0.66f
        ),
        radius = spriteSize * 0.66f,
        center = Offset(cx, cy)
    )

    // Invulnerability blink (12 Hz while i-frames are active).
    val alpha = if (player.invulnerability > 0f) {
        val blinkOn = ((player.invulnerability * 24f).toInt() % 2) == 0
        if (blinkOn) 1f else 0.32f
    } else {
        1f
    }

    drawCenteredSprite(
        image = sprite,
        cx = cx,
        cy = cy,
        spriteSize = spriteSize,
        rotationDegrees = player.tiltDegrees,
        alpha = alpha,
        flashFraction = 0f
    )

    // Flickering shield bubble while invulnerable.
    if (player.invulnerability > 0f) {
        val ringAlpha = (player.invulnerability / ShmupEngine.PLAYER_INVULNERABILITY_SECONDS)
            .coerceIn(0f, 1f) * 0.55f
        drawCircle(
            color = Color(0xFF6EE7FF).copy(alpha = ringAlpha),
            radius = spriteSize * 0.54f,
            center = Offset(cx, cy),
            style = Stroke(width = (w * 0.0055f).coerceAtLeast(2f))
        )
    }
}

private fun DrawScope.drawCenteredSprite(
    image: ImageBitmap,
    cx: Float,
    cy: Float,
    spriteSize: Float,
    rotationDegrees: Float,
    alpha: Float,
    flashFraction: Float
) {
    if (alpha <= 0.01f) return
    val dstSizePx = spriteSize.roundToInt().coerceAtLeast(1)
    val half = dstSizePx / 2
    val srcSize = IntSize(image.width, image.height)
    val dstSize = IntSize(dstSizePx, dstSizePx)

    rotate(degrees = rotationDegrees, pivot = Offset(cx, cy)) {
        drawImage(
            image = image,
            srcOffset = IntOffset.Zero,
            srcSize = srcSize,
            dstOffset = IntOffset((cx - half).roundToInt(), (cy - half).roundToInt()),
            dstSize = dstSize,
            alpha = alpha,
            filterQuality = FilterQuality.Medium
        )
        if (flashFraction > 0.02f) {
            drawImage(
                image = image,
                srcOffset = IntOffset.Zero,
                srcSize = srcSize,
                dstOffset = IntOffset((cx - half).roundToInt(), (cy - half).roundToInt()),
                dstSize = dstSize,
                alpha = alpha,
                colorFilter = ColorFilter.tint(
                    Color(1f, 0.96f, 0.86f, (flashFraction * 0.88f).coerceIn(0f, 0.88f)),
                    BlendMode.SrcAtop
                ),
                filterQuality = FilterQuality.Medium
            )
        }
    }
}

// -------------------------------------------------------------------------
// HUD
// -------------------------------------------------------------------------

private fun formatTimer(elapsedSeconds: Float): String {
    val clamped = elapsedSeconds.coerceIn(0f, 60f)
    val totalSeconds = clamped.toInt().coerceIn(0, 60)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d / 01:00", minutes, seconds)
}

private fun DrawScope.drawHud(
    engine: ShmupEngine,
    hud: ShmupHudPainter,
    alarmLabel: String,
    ringingUsername: String,
    w: Float,
    h: Float
) {
    val canvas = drawContext.canvas.nativeCanvas

    // Readability gradient behind the top HUD.
    drawRect(
        brush = Brush.verticalGradient(
            colors = listOf(Color(0xE6020410), Color(0xA6020410), Color.Transparent),
            startY = 0f,
            endY = h * 0.21f
        ),
        topLeft = Offset.Zero,
        size = Size(w, h * 0.21f)
    )

    val pad = w * 0.045f
    val sizeTimer = w * 0.052f
    val timerBase = h * 0.028f + sizeTimer
    val timerText = formatTimer(engine.elapsedSeconds)
    val timerColor = when (engine.phase) {
        ShmupPhase.BOSS_FIGHT -> ARGB_AMBER
        ShmupPhase.BOSS_WARNING -> ARGB_CRIMSON
        ShmupPhase.VICTORY, ShmupPhase.VICTORY_CELEBRATION -> ARGB_GOLD
        else -> ARGB_CYAN
    }
    val timerGlow = when (engine.phase) {
        ShmupPhase.BOSS_FIGHT -> 0x99FF8A3D.toInt()
        ShmupPhase.BOSS_WARNING -> 0x99FF1744.toInt()
        else -> 0x993BD8FF.toInt()
    }
    hud.drawText(canvas, timerText, pad, timerBase, sizeTimer, timerColor, Paint.Align.LEFT, timerGlow)

    // Alarm label + user who is being woken up.
    val alarmName = alarmLabel.trim().ifBlank { "WAKE UP!" }.uppercase(Locale.US)
        .let { if (it.length > 20) it.take(19) + "\u2026" else it }
    val wakeUser = ringingUsername.trim().ifBlank { "SLEEPER" }.uppercase(Locale.US)
        .let { if (it.length > 14) it.take(13) + "\u2026" else it }
    val subtitle = "$wakeUser  /  $alarmName"
    val sizeSub = w * 0.027f
    hud.drawText(canvas, subtitle, pad, timerBase + sizeSub * 1.75f, sizeSub, ARGB_DIM)

    // Shield HP: ten arcade segments, colour-coded by danger level.
    val hpLabelSize = w * 0.025f
    val hpLabelBase = timerBase + sizeSub * 3.75f
    val hpTextColor = when {
        engine.player.hp > 4 -> ARGB_EMERALD
        engine.player.hp > 2 -> ARGB_AMBER
        else -> ARGB_CRIMSON
    }
    hud.drawText(
        canvas,
        "SHIELD ${engine.player.hp}/${engine.player.maxHp}",
        pad,
        hpLabelBase,
        hpLabelSize,
        hpTextColor,
        Paint.Align.LEFT,
        0x663DFFA0.toInt()
    )
    val segments = engine.player.maxHp.coerceAtLeast(1)
    val segGap = w * 0.008f
    val segW = w * 0.041f
    val segH = w * 0.019f
    val barTop = hpLabelBase + w * 0.012f
    val corner = CornerRadius(segH * 0.5f, segH * 0.5f)
    for (i in 0 until segments) {
        val left = pad + i * (segW + segGap)
        val filled = i < engine.player.hp
        val segColor = if (filled) {
            when {
                engine.player.hp > 4 -> HudEmerald
                engine.player.hp > 2 -> HudAmber
                else -> HudCrimson
            }
        } else {
            Color(0x5520304A)
        }
        drawRoundRect(
            color = segColor.copy(alpha = if (filled) 0.95f else 0.55f),
            topLeft = Offset(left, barTop),
            size = Size(segW, segH),
            cornerRadius = corner
        )
        if (filled) {
            drawRoundRect(
                color = Color.White.copy(alpha = 0.35f),
                topLeft = Offset(left + segW * 0.12f, barTop + segH * 0.15f),
                size = Size(segW * 0.76f, segH * 0.28f),
                cornerRadius = CornerRadius(segH * 0.14f, segH * 0.14f)
            )
        }
    }

    // Score & current auto-fire mode on the right.
    val sizeScore = w * 0.050f
    val scoreText = String.format(Locale.US, "%06d", engine.score)
    hud.drawText(
        canvas,
        scoreText,
        w - pad,
        timerBase,
        sizeScore,
        ARGB_WHITE,
        Paint.Align.RIGHT,
        0x993BD8FF.toInt()
    )
    val spreadLabel = when (engine.player.spreadLevel) {
        0 -> "SINGLE"
        1 -> "DUAL"
        else -> "TRIPLE SPREAD"
    }
    val modeText = if (engine.isOverdrive) "OVERDRIVE 1.5x" else "AUTO-FIRE $spreadLabel"
    val modeColor = if (engine.isOverdrive) ARGB_AMBER else ARGB_CYAN
    val sizeMode = w * 0.026f
    hud.drawText(canvas, modeText, w - pad, timerBase + sizeMode * 1.75f, sizeMode, modeColor, Paint.Align.RIGHT)

    // Boss health bar during the boss fight.
    if (engine.phase == ShmupPhase.BOSS_FIGHT && engine.boss != null) {
        val barW = w * 0.76f
        val barX = (w - barW) * 0.5f
        val barY = h * 0.132f
        val barH = h * 0.014f
        val labelSize = w * 0.030f
        hud.drawText(
            canvas,
            "SNOOZE DREADNOUGHT",
            w * 0.5f,
            barY - w * 0.014f,
            labelSize,
            ARGB_GOLD,
            Paint.Align.CENTER,
            0xAAFF4466.toInt()
        )
        drawRoundRect(
            color = Color(0xCC12040E),
            topLeft = Offset(barX - 3f, barY - 3f),
            size = Size(barW + 6f, barH + 6f),
            cornerRadius = CornerRadius(barH * 0.5f + 3f, barH * 0.5f + 3f)
        )
        drawRoundRect(
            color = Color(0x66FFE066),
            topLeft = Offset(barX - 3f, barY - 3f),
            size = Size(barW + 6f, barH + 6f),
            cornerRadius = CornerRadius(barH * 0.5f + 3f, barH * 0.5f + 3f),
            style = Stroke(width = 2.2f)
        )
        val fraction = engine.bossHpFraction.coerceIn(0f, 1f)
        if (fraction > 0f) {
            val fillW = (barW * fraction).coerceAtLeast(barH)
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color(0xFFFF2E55), Color(0xFFFF7A3D), HudGold),
                    startX = barX,
                    endX = barX + barW
                ),
                topLeft = Offset(barX, barY),
                size = Size(fillW, barH),
                cornerRadius = CornerRadius(barH * 0.5f, barH * 0.5f)
            )
            drawRoundRect(
                color = Color.White.copy(alpha = 0.30f),
                topLeft = Offset(barX + barH * 0.25f, barY + barH * 0.16f),
                size = Size((fillW - barH * 0.5f).coerceAtLeast(2f), barH * 0.24f),
                cornerRadius = CornerRadius(barH * 0.12f, barH * 0.12f)
            )
        }
    }

    // First-five-seconds flight hint.
    if (engine.phase == ShmupPhase.PLAYING && engine.elapsedSeconds < 5f) {
        val fade = (1f - engine.elapsedSeconds / 5f).coerceIn(0f, 1f)
        val hintSize = w * 0.032f
        val hintAlpha = (fade * 230f).toInt().coerceIn(0, 255)
        hud.drawText(
            canvas,
            "DRAG ANYWHERE TO FLY",
            w * 0.5f,
            h * 0.865f,
            hintSize,
            (hintAlpha shl 24) or 0xEAF6FF,
            Paint.Align.CENTER,
            (hintAlpha shl 24) or 0x3BD8FF
        )
        val subSize = w * 0.026f
        hud.drawText(
            canvas,
            "AUTO-FIRE IS ON  /  COLLECT POWER-UPS",
            w * 0.5f,
            h * 0.865f + subSize * 1.75f,
            subSize,
            (hintAlpha shl 24) or 0x9DB0CC,
            Paint.Align.CENTER
        )
    }
}

// -------------------------------------------------------------------------
// Phase overlays: warning banner, defeat, victory celebration
// -------------------------------------------------------------------------

private fun DrawScope.drawBossWarningWash(engine: ShmupEngine, w: Float, h: Float) {
    if (engine.phase != ShmupPhase.BOSS_WARNING) return
    val warningElapsed = (engine.elapsedSeconds - ShmupEngine.BOSS_WARNING_START_SECONDS).coerceAtLeast(0f)
    val pulse = 0.5f + 0.5f * sin(warningElapsed * 15.5f)
    drawRect(
        color = Color(0xFFFF1744).copy(alpha = 0.05f + 0.10f * pulse),
        topLeft = Offset.Zero,
        size = Size(w, h)
    )
}

private fun DrawScope.drawPhaseOverlays(engine: ShmupEngine, hud: ShmupHudPainter, w: Float, h: Float) {
    val canvas = drawContext.canvas.nativeCanvas

    when (engine.phase) {
        ShmupPhase.BOSS_WARNING -> {
            val warningElapsed = (engine.elapsedSeconds - ShmupEngine.BOSS_WARNING_START_SECONDS).coerceAtLeast(0f)
            val pulse = 0.5f + 0.5f * sin(warningElapsed * 15.5f)
            val bannerCenterY = h * 0.40f
            val bannerH = h * 0.155f
            val bannerTop = bannerCenterY - bannerH * 0.5f

            drawRect(
                color = Color(0xE614020A),
                topLeft = Offset(0f, bannerTop),
                size = Size(w, bannerH)
            )
            val stripeColor = Color(0xFFFFC24D).copy(alpha = 0.35f + 0.65f * pulse)
            val stripeH = h * 0.007f
            drawRect(color = stripeColor, topLeft = Offset(0f, bannerTop), size = Size(w, stripeH))
            drawRect(
                color = stripeColor,
                topLeft = Offset(0f, bannerTop + bannerH - stripeH),
                size = Size(w, stripeH)
            )
            // Hazard blocks sliding along the top stripe.
            val blockW = w * 0.07f
            val shift = (warningElapsed * w * 0.45f) % (blockW * 2f)
            var bx = -blockW * 2f + shift
            while (bx < w) {
                drawRect(
                    color = Color(0xFFFF4466).copy(alpha = 0.65f),
                    topLeft = Offset(bx, bannerTop),
                    size = Size(blockW, stripeH)
                )
                bx += blockW * 2f
            }

            val title = "WARNING: SNOOZE DREADNOUGHT"
            val titleSize = hud.fitSize(title, w * 0.90f, w * 0.068f)
            val titleColor = if (pulse > 0.5f) ARGB_GOLD else 0xFFFF5C7A.toInt()
            hud.drawText(
                canvas,
                title,
                w * 0.5f,
                bannerCenterY - w * 0.004f,
                titleSize,
                titleColor,
                Paint.Align.CENTER,
                0xCCFF1744.toInt()
            )
            val sub = "BOSS INBOUND  -  CLEAR THE STRAYS  -  HOLD YOUR NERVE"
            val subSize = hud.fitSize(sub, w * 0.88f, w * 0.028f)
            hud.drawText(
                canvas,
                sub,
                w * 0.5f,
                bannerCenterY + bannerH * 0.28f,
                subSize,
                ARGB_WHITE,
                Paint.Align.CENTER
            )
        }

        ShmupPhase.VICTORY_CELEBRATION -> {
            val progress = (engine.celebrationElapsed / ShmupEngine.VICTORY_CELEBRATION_SECONDS).coerceIn(0f, 1f)
            // Initial white-gold flash.
            val flashAlpha = ((1f - progress * 4f).coerceAtLeast(0f) * 0.55f)
            if (flashAlpha > 0.005f) {
                drawRect(
                    color = Color(1f, 0.96f, 0.82f, flashAlpha),
                    topLeft = Offset.Zero,
                    size = Size(w, h)
                )
            }
            drawCelebrationBanner(hud, canvas, w, h, progress)
        }

        ShmupPhase.VICTORY -> {
            drawCelebrationBanner(hud, canvas, w, h, 1f)
        }

        ShmupPhase.DEFEATED -> {
            drawRect(color = Color(0xD905040C), topLeft = Offset.Zero, size = Size(w, h))
            // Crimson edge vignette.
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(Color.Transparent, Color(0x99FF1744)),
                    center = Offset(w * 0.5f, h * 0.45f),
                    radius = h * 0.70f
                ),
                topLeft = Offset.Zero,
                size = Size(w, h)
            )

            val title = "MISSION FAILED"
            val titleSize = hud.fitSize(title, w * 0.90f, w * 0.088f)
            hud.drawText(
                canvas,
                title,
                w * 0.5f,
                h * 0.315f,
                titleSize,
                ARGB_CRIMSON,
                Paint.Align.CENTER,
                0xCC6A0018.toInt()
            )
            val subSize = w * 0.036f
            hud.drawText(
                canvas,
                "THE ALARM IS STILL RINGING!",
                w * 0.5f,
                h * 0.315f + subSize * 1.85f,
                subSize,
                ARGB_GOLD,
                Paint.Align.CENTER,
                0x99FF4466.toInt()
            )
            val bodySize = w * 0.029f
            hud.drawText(
                canvas,
                "Re-enter the fight below, or scan your QR code instead.",
                w * 0.5f,
                h * 0.315f + subSize * 1.85f + bodySize * 1.9f,
                bodySize,
                ARGB_DIM,
                Paint.Align.CENTER
            )
        }

        else -> Unit
    }
}

private fun DrawScope.drawCelebrationBanner(
    hud: ShmupHudPainter,
    canvas: Canvas,
    w: Float,
    h: Float,
    progress: Float
) {
    val centerY = h * 0.385f
    val pulse = 0.75f + 0.25f * sin(progress * 18f)
    val bandH = h * 0.19f
    val bandTop = centerY - bandH * 0.5f
    drawRect(
        brush = Brush.verticalGradient(
            colors = listOf(Color(0x0012041C), Color(0xE6140626), Color(0xE6140626), Color(0x0012041C)),
            startY = bandTop,
            endY = bandTop + bandH
        ),
        topLeft = Offset(0f, bandTop),
        size = Size(w, bandH)
    )
    val lineColor = Color(0xFFFFE066).copy(alpha = 0.55f + 0.45f * pulse)
    drawRect(color = lineColor, topLeft = Offset(0f, bandTop + bandH * 0.12f), size = Size(w, h * 0.005f))
    drawRect(
        color = lineColor,
        topLeft = Offset(0f, bandTop + bandH * 0.88f),
        size = Size(w, h * 0.005f)
    )

    val title = "ALARM SILENCED!"
    val titleSize = hud.fitSize(title, w * 0.90f, w * 0.092f) * (0.92f + 0.08f * min(1f, progress * 4f))
    hud.drawText(
        canvas,
        title,
        w * 0.5f,
        centerY - w * 0.004f,
        titleSize,
        ARGB_GOLD,
        Paint.Align.CENTER,
        0xCC4DE8FF.toInt()
    )
    val sub = "SNOOZE DREADNOUGHT DESTROYED"
    val subSize = hud.fitSize(sub, w * 0.88f, w * 0.034f)
    hud.drawText(
        canvas,
        sub,
        w * 0.5f,
        centerY + bandH * 0.28f,
        subSize,
        ARGB_WHITE,
        Paint.Align.CENTER,
        0x99FF4466.toInt()
    )
}
