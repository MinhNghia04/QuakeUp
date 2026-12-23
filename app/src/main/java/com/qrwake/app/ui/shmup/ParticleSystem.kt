package com.qrwake.app.ui.shmup

import kotlin.math.sqrt
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** Palette shared by particle emission and the Compose renderer. */
object ShmupColors {
    val CYAN: Int = 0xFF5FE9FF.toInt()
    val WHITE: Int = 0xFFFFFFFF.toInt()
    val AMBER: Int = 0xFFFFC24D.toInt()
    val ORANGE: Int = 0xFFFF8A3D.toInt()
    val CRIMSON: Int = 0xFFFF4466.toInt()
    val VIOLET: Int = 0xFFB07CFF.toInt()
    val EMERALD: Int = 0xFF48FFA8.toInt()
    val GOLD: Int = 0xFFFFD65C.toInt()
    val DEEP_BLUE: Int = 0xFF4D7CFF.toInt()
    val HOT_PINK: Int = 0xFFFF7AD9.toInt()
    val SMOKE: Int = 0xFF6A5A8C.toInt()
}

enum class ParticleShape { DOT, SPARK, SMOKE }

/**
 * A lightweight visual-only particle. Coordinates/velocities/sizes are in
 * normalised playfield units (size is relative to playfield height).
 */
data class Particle(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var life: Float,
    val maxLife: Float,
    var size: Float,
    val colorArgb: Int,
    val shape: ParticleShape = ParticleShape.DOT,
    val drag: Float = 2.0f,
    val gravityY: Float = 0f
) {
    val lifeFraction: Float get() = (life / maxLife).coerceIn(0f, 1f)
}

/** An expanding shockwave ring; supports a start delay for staggered boss explosions. */
data class ShockwaveRing(
    val x: Float,
    val y: Float,
    var radius: Float,
    val maxRadius: Float,
    var life: Float,
    val maxLife: Float,
    val colorArgb: Int,
    val strokeWidth: Float,
    var delay: Float = 0f
) {
    val lifeFraction: Float get() = if (delay > 0f) 0f else (life / maxLife).coerceIn(0f, 1f)
    val active: Boolean get() = delay <= 0f && life > 0f
}

/** A star in one of the two parallax layers (layer 0 = far, layer 1 = near). */
data class ParallaxStar(
    val x: Float,
    var y: Float,
    val layer: Int,
    val size: Float,
    val baseAlpha: Float,
    var phase: Float,
    val twinkleSpeed: Float,
    val colorArgb: Int
)

/**
 * Fixed-budget particle, shockwave and parallax-star system.
 *
 * Emission automatically overwrites the oldest slot once the hard caps are
 * reached, keeping frame cost flat and comfortably inside a 60fps budget.
 */
class ParticleSystem(seed: Long = DEFAULT_SEED) {

    companion object {
        const val DEFAULT_SEED = 20261223L
        const val MAX_PARTICLES = 260
        const val MAX_SHOCKWAVES = 28
        const val STAR_COUNT_FAR = 44
        const val STAR_COUNT_NEAR = 24
        private const val TWO_PI = 6.2831855f
        private const val STAR_WRAP_TOP = -0.03f
        private const val STAR_WRAP_BOTTOM = 1.03f
    }

    val particles = ArrayList<Particle>(MAX_PARTICLES)
    val shockwaves = ArrayList<ShockwaveRing>(MAX_SHOCKWAVES)
    val stars = ArrayList<ParallaxStar>(STAR_COUNT_FAR + STAR_COUNT_NEAR)

    private var rng = Random(seed)
    private var recycleParticleIndex = 0
    private var recycleRingIndex = 0
    private var thrusterAccumulator = 0f

    init {
        reset(seed)
    }

    /** Clears all effects and re-seeds the deterministic random generator. */
    fun reset(seed: Long = DEFAULT_SEED) {
        particles.clear()
        shockwaves.clear()
        stars.clear()
        recycleParticleIndex = 0
        recycleRingIndex = 0
        thrusterAccumulator = 0f
        rng = Random(seed)
        seedParallaxStars()
    }

    private fun seedParallaxStars() {
        repeat(STAR_COUNT_FAR) {
            val tintRoll = rng.nextFloat()
            val color = when {
                tintRoll < 0.18f -> ShmupColors.DEEP_BLUE
                tintRoll < 0.28f -> ShmupColors.VIOLET
                else -> ShmupColors.WHITE
            }
            stars.add(
                ParallaxStar(
                    x = rng.nextFloat(),
                    y = rng.nextFloat(),
                    layer = 0,
                    size = 0.0015f + rng.nextFloat() * 0.0017f,
                    baseAlpha = 0.30f + rng.nextFloat() * 0.35f,
                    phase = rng.nextFloat() * TWO_PI,
                    twinkleSpeed = 0.7f + rng.nextFloat() * 1.5f,
                    colorArgb = color
                )
            )
        }
        repeat(STAR_COUNT_NEAR) {
            val tintRoll = rng.nextFloat()
            val color = when {
                tintRoll < 0.45f -> ShmupColors.WHITE
                tintRoll < 0.75f -> ShmupColors.CYAN
                tintRoll < 0.90f -> ShmupColors.HOT_PINK
                else -> ShmupColors.AMBER
            }
            stars.add(
                ParallaxStar(
                    x = rng.nextFloat(),
                    y = rng.nextFloat(),
                    layer = 1,
                    size = 0.0027f + rng.nextFloat() * 0.0024f,
                    baseAlpha = 0.62f + rng.nextFloat() * 0.38f,
                    phase = rng.nextFloat() * TWO_PI,
                    twinkleSpeed = 1.1f + rng.nextFloat() * 2.2f,
                    colorArgb = color
                )
            )
        }
    }

    // ---------------------------------------------------------------------
    // Simulation
    // ---------------------------------------------------------------------

    /**
     * Advances stars, particles and shockwaves.
     *
     * @param scrollSpeed background scroll in playfield-heights per second.
     *                   Stars derive their two parallax layer speeds from it.
     */
    fun update(dt: Float, scrollSpeed: Float = 0.06f) {
        if (dt <= 0f) return
        val safeDt = dt.coerceAtMost(0.05f)

        // Parallax stars (not counted against the particle budget).
        val farStep = scrollSpeed * 0.62f * safeDt
        val nearStep = scrollSpeed * 1.75f * safeDt
        for (index in stars.indices) {
            val star = stars[index]
            star.y += if (star.layer == 0) farStep else nearStep
            if (star.y > STAR_WRAP_BOTTOM) star.y -= (STAR_WRAP_BOTTOM - STAR_WRAP_TOP)
            star.phase += star.twinkleSpeed * safeDt
            if (star.phase > TWO_PI) star.phase -= TWO_PI
        }

        // Particles (swap-remove keeps this O(n) with zero allocations).
        var i = particles.size - 1
        while (i >= 0) {
            val p = particles[i]
            p.life -= safeDt
            if (p.life <= 0f) {
                val last = particles.size - 1
                particles[i] = particles[last]
                particles.removeAt(last)
            } else {
                val damp = (1f - p.drag * safeDt).coerceAtLeast(0f)
                p.vx *= damp
                p.vy = p.vy * damp + p.gravityY * safeDt
                p.x += p.vx * safeDt
                p.y += p.vy * safeDt
            }
            i--
        }

        // Shockwave rings.
        var r = shockwaves.size - 1
        while (r >= 0) {
            val ring = shockwaves[r]
            if (ring.delay > 0f) {
                ring.delay -= safeDt
            } else {
                ring.life -= safeDt
                if (ring.life <= 0f) {
                    val last = shockwaves.size - 1
                    shockwaves[r] = shockwaves[last]
                    shockwaves.removeAt(last)
                } else {
                    val progress = 1f - (ring.life / ring.maxLife).coerceIn(0f, 1f)
                    val eased = 1f - (1f - progress) * (1f - progress)
                    ring.radius = ring.maxRadius * eased
                }
            }
            r--
        }
    }

    // ---------------------------------------------------------------------
    // Emission helpers
    // ---------------------------------------------------------------------

    private fun addParticle(particle: Particle) {
        if (particles.size < MAX_PARTICLES) {
            particles.add(particle)
        } else {
            particles[recycleParticleIndex] = particle
            recycleParticleIndex = (recycleParticleIndex + 1) % MAX_PARTICLES
        }
    }

    private fun addShockwave(ring: ShockwaveRing) {
        if (shockwaves.size < MAX_SHOCKWAVES) {
            shockwaves.add(ring)
        } else {
            shockwaves[recycleRingIndex] = ring
            recycleRingIndex = (recycleRingIndex + 1) % MAX_SHOCKWAVES
        }
    }

    /** Emits cyan/amber exhaust sparks behind the player ship at a rate of ~42/s. */
    fun emitThruster(x: Float, y: Float, dt: Float) {
        if (dt <= 0f) return
        thrusterAccumulator += dt * 42f
        var count = thrusterAccumulator.toInt()
        if (count > 4) {
            count = 4
            thrusterAccumulator = 0f
        } else {
            thrusterAccumulator -= count
        }
        repeat(count) {
            val roll = rng.nextFloat()
            val color = when {
                roll < 0.58f -> ShmupColors.CYAN
                roll < 0.80f -> ShmupColors.WHITE
                else -> ShmupColors.AMBER
            }
            val life = 0.14f + rng.nextFloat() * 0.16f
            addParticle(
                Particle(
                    x = x + (rng.nextFloat() - 0.5f) * 0.026f,
                    y = y + rng.nextFloat() * 0.012f,
                    vx = (rng.nextFloat() - 0.5f) * 0.10f,
                    vy = 0.26f + rng.nextFloat() * 0.34f,
                    life = life,
                    maxLife = life,
                    size = 0.0034f + rng.nextFloat() * 0.0048f,
                    colorArgb = color,
                    shape = ParticleShape.DOT,
                    drag = 2.3f
                )
            )
        }
    }

    /** A small burst of forward sparks when the ship fires. */
    fun emitMuzzleFlash(x: Float, y: Float) {
        repeat(4) {
            val life = 0.065f + rng.nextFloat() * 0.075f
            addParticle(
                Particle(
                    x = x + (rng.nextFloat() - 0.5f) * 0.018f,
                    y = y,
                    vx = (rng.nextFloat() - 0.5f) * 0.16f,
                    vy = -(0.22f + rng.nextFloat() * 0.32f),
                    life = life,
                    maxLife = life,
                    size = 0.0028f + rng.nextFloat() * 0.0038f,
                    colorArgb = if (rng.nextFloat() < 0.55f) ShmupColors.CYAN else ShmupColors.WHITE,
                    shape = ParticleShape.SPARK,
                    drag = 3.2f
                )
            )
        }
    }

    /** Tiny sparks when a bullet strikes an enemy or the boss. */
    fun emitHitSpark(x: Float, y: Float, colorArgb: Int = ShmupColors.CYAN, count: Int = 5) {
        repeat(count) {
            val angle = rng.nextFloat() * TWO_PI
            val speed = 0.12f + rng.nextFloat() * 0.30f
            val life = 0.11f + rng.nextFloat() * 0.17f
            addParticle(
                Particle(
                    x = x,
                    y = y,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = 0.0032f + rng.nextFloat() * 0.0046f,
                    colorArgb = if (rng.nextFloat() < 0.45f) ShmupColors.WHITE else colorArgb,
                    shape = ParticleShape.SPARK,
                    drag = 2.6f
                )
            )
        }
    }

    /**
     * Multi-particle explosion plus a shockwave ring.
     * @param scale 1.0 for a scout, ~1.5 for a heavy gunship, 2+ for the player.
     */
    fun emitExplosion(x: Float, y: Float, scale: Float = 1f, colorArgb: Int = ShmupColors.AMBER) {
        val clampedScale = scale.coerceIn(0.5f, 2.5f)
        val ringRadius = 0.045f + 0.036f * clampedScale
        val ringLife = 0.28f + 0.12f * clampedScale
        addShockwave(
            ShockwaveRing(
                x = x,
                y = y,
                radius = 0f,
                maxRadius = ringRadius,
                life = ringLife,
                maxLife = ringLife,
                colorArgb = colorArgb,
                strokeWidth = 0.005f + 0.003f * clampedScale
            )
        )
        if (clampedScale >= 1.6f) {
            addShockwave(
                ShockwaveRing(
                    x = x,
                    y = y,
                    radius = 0f,
                    maxRadius = ringRadius * 1.45f,
                    life = ringLife * 1.25f,
                    maxLife = ringLife * 1.25f,
                    colorArgb = ShmupColors.WHITE,
                    strokeWidth = 0.004f,
                    delay = 0.07f
                )
            )
        }
        val count = (8f * clampedScale + 5f).toInt().coerceIn(7, 38)
        val speedScale = sqrt(clampedScale)
        repeat(count) {
            val angle = rng.nextFloat() * TWO_PI
            val speed = (0.10f + rng.nextFloat() * 0.42f) * speedScale
            val life = 0.24f + rng.nextFloat() * 0.44f
            val colorRoll = rng.nextFloat()
            val color = when {
                colorRoll < 0.50f -> colorArgb
                colorRoll < 0.72f -> ShmupColors.AMBER
                colorRoll < 0.85f -> ShmupColors.WHITE
                colorRoll < 0.93f -> ShmupColors.ORANGE
                else -> ShmupColors.SMOKE
            }
            val shapeRoll = rng.nextFloat()
            val shape = when {
                shapeRoll < 0.45f -> ParticleShape.SPARK
                shapeRoll < 0.85f -> ParticleShape.DOT
                else -> ParticleShape.SMOKE
            }
            addParticle(
                Particle(
                    x = x + (rng.nextFloat() - 0.5f) * 0.02f,
                    y = y + (rng.nextFloat() - 0.5f) * 0.02f,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = (0.0045f + rng.nextFloat() * 0.0075f) * clampedScale.coerceAtMost(1.6f),
                    colorArgb = color,
                    shape = shape,
                    drag = if (shape == ParticleShape.SMOKE) 1.2f else 2.1f,
                    gravityY = if (shape == ParticleShape.SMOKE) -0.05f else 0f
                )
            )
        }
    }

    /** Screen-filling multi-ring boss detonation (capped by the fixed budget). */
    fun emitBossExplosion(x: Float, y: Float) {
        // Staggered rings for a dramatic chain-reaction look.
        val rings = listOf(
            Triple(0.00f, 0.20f, ShmupColors.WHITE),
            Triple(0.05f, 0.13f, ShmupColors.CRIMSON),
            Triple(0.10f, 0.35f, ShmupColors.GOLD),
            Triple(0.19f, 0.46f, ShmupColors.ORANGE),
            Triple(0.29f, 0.58f, ShmupColors.CYAN),
            Triple(0.42f, 0.68f, ShmupColors.WHITE)
        )
        rings.forEachIndexed { index, (delay, radius, color) ->
            val life = 0.62f + radius * 0.75f
            addShockwave(
                ShockwaveRing(
                    x = x + if (index % 2 == 0) 0f else (index - 2) * 0.02f,
                    y = y + if (index % 2 == 0) 0f else 0.015f,
                    radius = 0f,
                    maxRadius = radius,
                    life = life,
                    maxLife = life,
                    colorArgb = color,
                    strokeWidth = 0.017f - index * 0.0015f,
                    delay = delay
                )
            )
        }

        // Initial white-gold flash.
        repeat(18) {
            val angle = rng.nextFloat() * TWO_PI
            val speed = 0.35f + rng.nextFloat() * 0.65f
            val life = 0.28f + rng.nextFloat() * 0.35f
            addParticle(
                Particle(
                    x = x,
                    y = y,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = 0.008f + rng.nextFloat() * 0.013f,
                    colorArgb = if (it % 3 == 0) ShmupColors.CYAN else ShmupColors.WHITE,
                    shape = ParticleShape.SPARK,
                    drag = 2.2f
                )
            )
        }

        // Main debris field.
        repeat(64) { index ->
            val angle = (index * 2.39996f) + (rng.nextFloat() - 0.5f) * 0.7f // golden-angle spread
            val speed = if (index < 14) 0.55f + rng.nextFloat() * 0.40f else 0.10f + rng.nextFloat() * 0.48f
            val life = 0.48f + rng.nextFloat() * 0.78f
            val colorRoll = rng.nextFloat()
            val color = when {
                colorRoll < 0.28f -> ShmupColors.GOLD
                colorRoll < 0.50f -> ShmupColors.CRIMSON
                colorRoll < 0.68f -> ShmupColors.CYAN
                colorRoll < 0.84f -> ShmupColors.WHITE
                colorRoll < 0.94f -> ShmupColors.ORANGE
                else -> ShmupColors.SMOKE
            }
            val shape = when {
                index < 14 -> ParticleShape.SPARK
                index % 5 == 0 -> ParticleShape.SMOKE
                index % 2 == 0 -> ParticleShape.DOT
                else -> ParticleShape.SPARK
            }
            addParticle(
                Particle(
                    x = x + (rng.nextFloat() - 0.5f) * 0.07f,
                    y = y + (rng.nextFloat() - 0.5f) * 0.07f,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = if (shape == ParticleShape.SMOKE) 0.014f + rng.nextFloat() * 0.016f
                    else 0.005f + rng.nextFloat() * 0.011f,
                    colorArgb = color,
                    shape = shape,
                    drag = if (shape == ParticleShape.SMOKE) 1.0f else 1.6f
                )
            )
        }
    }

    /** Crimson burst when the player takes damage. */
    fun emitPlayerHit(x: Float, y: Float) {
        addShockwave(
            ShockwaveRing(
                x = x,
                y = y,
                radius = 0f,
                maxRadius = 0.11f,
                life = 0.38f,
                maxLife = 0.38f,
                colorArgb = ShmupColors.CRIMSON,
                strokeWidth = 0.009f
            )
        )
        repeat(16) {
            val angle = rng.nextFloat() * TWO_PI
            val speed = 0.12f + rng.nextFloat() * 0.40f
            val life = 0.20f + rng.nextFloat() * 0.32f
            val color = when {
                it % 4 == 0 -> ShmupColors.WHITE
                it % 3 == 0 -> ShmupColors.ORANGE
                else -> ShmupColors.CRIMSON
            }
            addParticle(
                Particle(
                    x = x,
                    y = y,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = 0.0045f + rng.nextFloat() * 0.0075f,
                    colorArgb = color,
                    shape = if (it % 2 == 0) ParticleShape.SPARK else ParticleShape.DOT,
                    drag = 2.0f
                )
            )
        }
    }

    /** Celebratory sparkle ring when a power-up is collected. */
    fun emitPowerUpPickup(x: Float, y: Float, colorArgb: Int) {
        addShockwave(
            ShockwaveRing(
                x = x,
                y = y,
                radius = 0f,
                maxRadius = 0.075f,
                life = 0.32f,
                maxLife = 0.32f,
                colorArgb = colorArgb,
                strokeWidth = 0.007f
            )
        )
        repeat(12) {
            val angle = (it / 12f) * TWO_PI + rng.nextFloat() * 0.3f
            val speed = 0.12f + rng.nextFloat() * 0.22f
            val life = 0.24f + rng.nextFloat() * 0.20f
            addParticle(
                Particle(
                    x = x,
                    y = y,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = 0.0035f + rng.nextFloat() * 0.0045f,
                    colorArgb = if (it % 3 == 0) ShmupColors.WHITE else colorArgb,
                    shape = ParticleShape.SPARK,
                    drag = 2.4f
                )
            )
        }
    }

    /** Small burst used when a power-up expires or a boss is about to spawn. */
    fun emitFizzle(x: Float, y: Float, colorArgb: Int) {
        repeat(6) {
            val angle = rng.nextFloat() * TWO_PI
            val speed = 0.06f + rng.nextFloat() * 0.14f
            val life = 0.18f + rng.nextFloat() * 0.16f
            addParticle(
                Particle(
                    x = x,
                    y = y,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = life,
                    maxLife = life,
                    size = 0.003f + rng.nextFloat() * 0.0035f,
                    colorArgb = colorArgb,
                    shape = ParticleShape.DOT,
                    drag = 2.2f
                )
            )
        }
    }
}
