package com.qrwake.app.ui.shmup

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pure-Kotlin, deterministic-friendly simulation for the 60-second easy
 * emergency shoot 'em up.
 *
 * All coordinates are normalised (x in 0..1, y in 0..1), so the simulation is
 * completely independent of device resolution and runs in plain JVM unit tests.
 */
class ShmupEngine(private val seed: Long = DEFAULT_SEED) {

    companion object {
        const val DEFAULT_SEED = 20261223L

        // Playfield bounds for the player-controlled ship.
        const val PLAYER_MIN_X = 0.06f
        const val PLAYER_MAX_X = 0.94f
        const val PLAYER_MIN_Y = 0.15f
        const val PLAYER_MAX_Y = 0.92f
        const val PLAYER_START_X = 0.5f
        const val PLAYER_START_Y = 0.82f

        // Player tuning.
        const val PLAYER_MAX_HP = 10
        const val PLAYER_HITBOX_RADIUS = 0.032f
        const val PLAYER_INVULNERABILITY_SECONDS = 0.75f
        const val PLAYER_FIRE_INTERVAL = 0.15f
        const val PLAYER_NOSE_OFFSET = 0.046f
        const val HEAL_AMOUNT = 2
        /** Auto-fire stays active while holding screen or for 2.5s after last touch/drag. */
        const val ACTIVE_TOUCH_WINDOW_SECONDS = 2.5f

        // Tilt animation tuning.
        private const val TILT_GAIN = 6.0f
        private const val MAX_TILT_DEGREES = 24f
        private const val TILT_RESPONSE = 14f

        // Timeline (seconds).
        const val WAVE_ONE_END_SECONDS = 20f
        const val WAVE_TWO_END_SECONDS = 40f
        const val BOSS_WARNING_START_SECONDS = 40f
        const val BOSS_SPAWN_SECONDS = 42f
        const val BOSS_WARNING_DURATION = BOSS_SPAWN_SECONDS - BOSS_WARNING_START_SECONDS
        const val TARGET_DURATION_SECONDS = 60f
        const val OVERDRIVE_START_SECONDS = 60f
        const val OVERDRIVE_MULTIPLIER = 1.5f
        const val VICTORY_CELEBRATION_SECONDS = 1.2f
        const val VICTORY_BONUS_SCORE = 1000

        // Boss tuning.
        const val BOSS_SPAWN_Y = -0.15f
        const val BOSS_ENTRY_Y = 0.22f
        const val BOSS_ENTRY_SPEED = 0.30f
        const val BOSS_SWEEP_AMPLITUDE = 0.20f
        const val BOSS_SWEEP_FREQUENCY = 1.15f
        const val BOSS_FIRE_INTERVAL = 1.55f
        private const val BOSS_HIT_FLASH_SECONDS = 0.055f

        // Misc tuning.
        const val BG_SCROLL_SPEED = 0.06f
        const val HIT_FLASH_SECONDS = 0.10f
        private const val SPAWN_Y = -0.08f
        private const val ENEMY_FIRE_MIN_Y = 0.08f
        private const val ENEMY_FIRE_MAX_Y = 0.68f
        private const val MAX_SUBSTEP = 1f / 60f
        private const val MAX_FRAME_BUDGET = 5f
        private const val PICKUP_RADIUS = 0.075f
        private const val POWERUP_MAGNET_RADIUS = 0.26f
        private const val POWERUP_MAGNET_SPEED = 0.62f
        private const val POWERUP_FALL_SPEED = 0.17f
        private const val POWERUP_SPAWN_Y = 0.14f
        private const val TWO_PI = 6.2831855f
        private const val SHAKE_DECAY_PER_SECOND = 2.4f
    }

    private data class DropEvent(val time: Float, val type: PowerUpType, val x: Float)

    /** Fixed, deterministic power-up drops so every groggy player gets the same help. */
    private val dropSchedule = listOf(
        DropEvent(10.0f, PowerUpType.SPREAD_SHOT, 0.50f),
        DropEvent(22.5f, PowerUpType.SHIELD_HEAL, 0.50f),
        DropEvent(29.0f, PowerUpType.SPREAD_SHOT, 0.42f),
        DropEvent(35.0f, PowerUpType.SHIELD_HEAL, 0.58f)
    )

    // ---------------------------------------------------------------------
    // Public observable state
    // ---------------------------------------------------------------------

    val player = PlayerShip()

    var phase: ShmupPhase = ShmupPhase.PLAYING
        private set

    /** Total simulated run time in seconds. Frozen once the run ends. */
    var elapsedSeconds: Float = 0f
        private set

    var score: Int = 0
        private set

    val enemies = ArrayList<Enemy>(32)
    val playerBullets = ArrayList<Projectile>(48)
    val enemyBullets = ArrayList<Projectile>(64)
    val powerUps = ArrayList<PowerUpDrop>(6)
    val particles = ParticleSystem(seed)

    /** The active Snooze Dreadnought, or null outside the boss fight. */
    var boss: Enemy? = null
        private set

    /** Seamless background scroll position in 0..1. */
    var bgScrollOffset: Float = 0f
        private set

    /** Camera shake strength in 0..1 (1.0 on boss destruction). */
    var shakeIntensity: Float = 0f
        private set

    /** Alias matching the HUD/gameplay vocabulary for the same camera shake value. */
    val screenShake: Float
        get() = shakeIntensity

    /** Smoothed horizontal banking angle in degrees, derived from strafing velocity. */
    var playerTiltDegrees: Float = 0f
        private set

    /** Remaining boss HP as a fraction 0..1 while the boss is alive. */
    val bossHpFraction: Float
        get() = boss?.let { (it.hp / it.maxHp).coerceIn(0f, 1f) } ?: 0f

    /** True once the 60 second mark passes during the boss fight (1.5x damage safety net). */
    val isOverdrive: Boolean
        get() = (phase == ShmupPhase.BOSS_FIGHT || phase == ShmupPhase.PLAYING) &&
            elapsedSeconds >= OVERDRIVE_START_SECONDS

    /** Seconds spent in the VICTORY_CELEBRATION phase, in 0..1.2. */
    var celebrationElapsed: Float = 0f
        private set

    /** Number of automatic firing volleys launched this run (useful for tests). */
    var volleysFired: Int = 0
        private set

    /** True when the player hasn't touched or dragged recently so weapons pause (prevents sleeping through win). */
    val isWeaponsPausedForIdle: Boolean
        get() = phase in setOf(ShmupPhase.PLAYING, ShmupPhase.BOSS_FIGHT) &&
            !isTouchHeld &&
            touchActivityRemaining <= 0f

    // ---------------------------------------------------------------------
    // Internal simulation state
    // ---------------------------------------------------------------------

    private var isTouchHeld = false
    private var touchActivityRemaining = 0f

    private var rng = Random(seed)
    private var waveOneSpawnTimer = 0.35f
    private var waveTwoSpawnTimer = 0.25f
    private var waveOneGroupCounter = 0
    private var waveTwoSpawnCounter = 0
    private var waveTwoStarted = false
    private var nextDropIndex = 0
    private var celebrationTimer = 0f

    private var bossEntered = false
    private var bossSweepTime = 0f
    private var bossFireTimer = 0.85f
    private var bossVolleyIndex = 0

    private var nextEnemyId = 1
    private var nextBulletId = 1
    private var nextPowerUpId = 1

    private var lastPlayerX = PLAYER_START_X

    init {
        reset()
    }

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    /** Restores a completely fresh run (10 HP, PLAYING, score 0, cleared field). */
    fun reset() {
        rng = Random(seed)
        player.x = PLAYER_START_X
        player.y = PLAYER_START_Y
        player.hp = PLAYER_MAX_HP
        player.maxHp = PLAYER_MAX_HP
        player.invulnerability = 0f
        player.fireCooldown = 0f
        player.spreadLevel = 0
        player.tiltDegrees = 0f

        phase = ShmupPhase.PLAYING
        elapsedSeconds = 0f
        score = 0
        enemies.clear()
        playerBullets.clear()
        enemyBullets.clear()
        powerUps.clear()
        boss = null
        bgScrollOffset = 0f
        shakeIntensity = 0f
        playerTiltDegrees = 0f
        celebrationElapsed = 0f
        volleysFired = 0
        isTouchHeld = false
        touchActivityRemaining = 0f

        waveOneSpawnTimer = 0.35f
        waveTwoSpawnTimer = 0.25f
        waveOneGroupCounter = 0
        waveTwoSpawnCounter = 0
        waveTwoStarted = false
        nextDropIndex = 0
        celebrationTimer = 0f
        bossEntered = false
        bossSweepTime = 0f
        bossFireTimer = 0.85f
        bossVolleyIndex = 0
        nextEnemyId = 1
        nextBulletId = 1
        nextPowerUpId = 1
        lastPlayerX = PLAYER_START_X

        particles.reset(seed)
    }

    /**
     * Moves the player's target position using normalised playfield coordinates.
     * Values are clamped to the playable area so a groggy finger can drag freely.
     * Also refreshes the active-touch weapons window so weapons fire while playing.
     */
    fun setPlayerTarget(normX: Float, normY: Float) {
        player.x = clampPlayfieldX(normX, PLAYER_MIN_X, PLAYER_MAX_X)
        player.y = clampPlayfieldY(normY, PLAYER_MIN_Y, PLAYER_MAX_Y)
        touchActivityRemaining = ACTIVE_TOUCH_WINDOW_SECONDS
    }

    /** Tracks whether a finger is currently resting/dragging on the playfield. */
    fun setTouchHeld(held: Boolean) {
        isTouchHeld = held
        if (held) {
            touchActivityRemaining = ACTIVE_TOUCH_WINDOW_SECONDS
        }
    }

    /**
     * Advances the simulation by [dtSeconds]. Large deltas are split into
     * 60Hz-sized substeps so the result stays frame-rate independent while
     * individual steps remain cheap.
     */
    fun step(dtSeconds: Float) {
        if (dtSeconds <= 0f || dtSeconds.isNaN()) return

        if (phase == ShmupPhase.VICTORY || phase == ShmupPhase.DEFEATED) {
            advanceEndedScene(dtSeconds.coerceAtMost(0.05f))
            return
        }

        var remaining = min(dtSeconds, MAX_FRAME_BUDGET)
        while (remaining > 0f && phase != ShmupPhase.VICTORY && phase != ShmupPhase.DEFEATED) {
            val dt = if (remaining > MAX_SUBSTEP) MAX_SUBSTEP else remaining
            substep(dt)
            remaining -= dt
        }
    }

    // ---------------------------------------------------------------------
    // Substep simulation
    // ---------------------------------------------------------------------

    private fun advanceEndedScene(dt: Float) {
        if (dt <= 0f) return
        // Keep fireworks / starfield alive on the defeat and victory overlays.
        bgScrollOffset = (bgScrollOffset + dt * BG_SCROLL_SPEED) % 1f
        shakeIntensity = (shakeIntensity - dt * SHAKE_DECAY_PER_SECOND).coerceAtLeast(0f)
        particles.update(dt, BG_SCROLL_SPEED)
    }

    private fun substep(dt: Float) {
        elapsedSeconds += dt
        bgScrollOffset += dt * BG_SCROLL_SPEED
        if (bgScrollOffset >= 1f) bgScrollOffset -= 1f
        shakeIntensity = (shakeIntensity - dt * SHAKE_DECAY_PER_SECOND).coerceAtLeast(0f)

        if (player.invulnerability > 0f) {
            player.invulnerability = (player.invulnerability - dt).coerceAtLeast(0f)
        }
        for (enemy in enemies) {
            if (enemy.hitFlash > 0f) enemy.hitFlash = (enemy.hitFlash - dt).coerceAtLeast(0f)
        }
        boss?.let { b ->
            if (b.hitFlash > 0f) b.hitFlash = (b.hitFlash - dt).coerceAtLeast(0f)
        }

        particles.update(dt, BG_SCROLL_SPEED)

        if (phase == ShmupPhase.VICTORY_CELEBRATION) {
            updateCelebration(dt)
            return
        }

        // Timeline transitions.
        if (phase == ShmupPhase.PLAYING && elapsedSeconds >= BOSS_WARNING_START_SECONDS) {
            phase = ShmupPhase.BOSS_WARNING
        }
        if (phase == ShmupPhase.BOSS_WARNING && elapsedSeconds >= BOSS_SPAWN_SECONDS) {
            beginBossFight()
        }

        when (phase) {
            ShmupPhase.PLAYING -> {
                updateSpawning(dt)
                updateDropSchedule()
            }
            ShmupPhase.BOSS_FIGHT -> updateBoss(dt)
            else -> Unit
        }

        updatePlayer(dt)
        updateEnemies(dt)
        updatePlayerBullets(dt)
        updateEnemyBullets(dt)
        resolvePlayerBulletHits()
        resolvePlayerBodyAndEnemyBulletHits()
        updatePowerUps(dt)
        cleanupDeadEntities()
    }

    private fun updateCelebration(dt: Float) {
        celebrationTimer += dt
        celebrationElapsed = min(celebrationTimer, VICTORY_CELEBRATION_SECONDS)
        if (celebrationTimer >= VICTORY_CELEBRATION_SECONDS) {
            enterVictory()
        }
    }

    private fun enterVictory() {
        celebrationTimer = VICTORY_CELEBRATION_SECONDS
        celebrationElapsed = VICTORY_CELEBRATION_SECONDS
        if (phase != ShmupPhase.VICTORY) {
            phase = ShmupPhase.VICTORY
            score += VICTORY_BONUS_SCORE
        }
        particles.emitPowerUpPickup(player.x, player.y, ShmupColors.GOLD)
    }

    // ---------------------------------------------------------------------
    // Spawning
    // ---------------------------------------------------------------------

    private fun updateSpawning(dt: Float) {
        if (elapsedSeconds < WAVE_ONE_END_SECONDS) {
            // Wave 1 (0s..20s): gentle scout waves with smooth sine paths.
            waveOneSpawnTimer -= dt
            if (waveOneSpawnTimer <= 0f) {
                waveOneSpawnTimer += 1.35f
                waveOneGroupCounter++
                if (waveOneGroupCounter % 4 == 0) {
                    spawnScout(baseX = 0.24f + rng.nextFloat() * 0.06f, waveTwo = false, phaseOverride = rng.nextFloat() * TWO_PI)
                    spawnScout(baseX = 0.70f + rng.nextFloat() * 0.06f, waveTwo = false, phaseOverride = rng.nextFloat() * TWO_PI)
                } else {
                    spawnScout(baseX = 0.15f + rng.nextFloat() * 0.70f, waveTwo = false)
                }
            }
        } else {
            // Wave 2 (20s..40s): scouts mixed with tougher violet heavy gunships.
            if (!waveTwoStarted) {
                waveTwoStarted = true
                waveTwoSpawnTimer = 0.25f
            }
            waveTwoSpawnTimer -= dt
            if (waveTwoSpawnTimer <= 0f) {
                waveTwoSpawnTimer += 0.95f
                waveTwoSpawnCounter++
                val spawnHeavy = waveTwoSpawnCounter % 3 == 0
                if (spawnHeavy) {
                    spawnHeavy(baseX = 0.18f + rng.nextFloat() * 0.64f)
                } else {
                    spawnScout(baseX = 0.15f + rng.nextFloat() * 0.70f, waveTwo = true)
                }
            }
        }
    }

    private fun spawnScout(baseX: Float, waveTwo: Boolean, phaseOverride: Float? = null) {
        // Wave 1 scouts are extra gentle: roughly one in three only needs a single hit.
        val hp = if (!waveTwo && rng.nextFloat() < 0.30f) 1f else EnemyType.SCOUT.baseHp
        val amplitude = 0.05f + rng.nextFloat() * 0.08f
        val phase = phaseOverride ?: (rng.nextFloat() * TWO_PI)
        val enemy = Enemy(
            id = nextEnemyId++,
            type = EnemyType.SCOUT,
            x = (baseX + sin(phase) * amplitude).coerceIn(0.06f, 0.94f),
            y = SPAWN_Y,
            hp = hp,
            maxHp = hp,
            age = 0f,
            baseX = baseX,
            amplitude = amplitude,
            angularSpeed = 1.3f + rng.nextFloat() * 1.2f,
            phase = phase,
            fallSpeed = (if (waveTwo) 0.130f else 0.112f) + rng.nextFloat() * 0.032f,
            fireTimer = (if (waveTwo) 1.10f else 1.45f) + rng.nextFloat() * 1.05f,
            fireInterval = (if (waveTwo) 2.5f else 2.8f) + rng.nextFloat() * 1.2f
        )
        enemies.add(enemy)
    }

    private fun spawnHeavy(baseX: Float) {
        val hp = EnemyType.HEAVY.baseHp
        val phase = rng.nextFloat() * TWO_PI
        val amplitude = 0.05f + rng.nextFloat() * 0.06f
        val enemy = Enemy(
            id = nextEnemyId++,
            type = EnemyType.HEAVY,
            x = baseX,
            y = -0.13f,
            hp = hp,
            maxHp = hp,
            age = 0f,
            baseX = baseX,
            amplitude = amplitude,
            angularSpeed = 0.8f + rng.nextFloat() * 0.5f,
            phase = phase,
            fallSpeed = 0.070f + rng.nextFloat() * 0.022f,
            fireTimer = 1.45f + rng.nextFloat() * 0.75f,
            fireInterval = 2.9f + rng.nextFloat() * 0.7f
        )
        enemies.add(enemy)
    }

    private fun updateDropSchedule() {
        while (nextDropIndex < dropSchedule.size && elapsedSeconds >= dropSchedule[nextDropIndex].time) {
            val drop = dropSchedule[nextDropIndex]
            powerUps.add(
                PowerUpDrop(
                    id = nextPowerUpId++,
                    type = drop.type,
                    x = drop.x,
                    y = POWERUP_SPAWN_Y
                )
            )
            nextDropIndex++
        }
    }

    // ---------------------------------------------------------------------
    // Player
    // ---------------------------------------------------------------------

    private fun updatePlayer(dt: Float) {
        // Smooth banking angle from horizontal velocity between substeps.
        val dx = player.x - lastPlayerX
        lastPlayerX = player.x
        val targetTilt = (-(dx / dt) * TILT_GAIN).coerceIn(-MAX_TILT_DEGREES, MAX_TILT_DEGREES)
        val blend = 1f - exp(-TILT_RESPONSE * dt)
        playerTiltDegrees += (targetTilt - playerTiltDegrees) * blend
        if (abs(playerTiltDegrees) < 0.05f && abs(targetTilt) < 0.05f) playerTiltDegrees = 0f
        player.tiltDegrees = playerTiltDegrees

        // Thruster exhaust.
        particles.emitThruster(player.x, player.y + PLAYER_NOSE_OFFSET, dt)

        // Update active-touch window: keeps gameplay effortless while preventing completely asleep clears.
        if (isTouchHeld) {
            touchActivityRemaining = ACTIVE_TOUCH_WINDOW_SECONDS
        } else if (touchActivityRemaining > 0f) {
            touchActivityRemaining = (touchActivityRemaining - dt).coerceAtLeast(0f)
        }

        // Automatic rapid fire every 0.15 seconds while the player is actively interacting.
        player.fireCooldown -= dt
        if (isTouchHeld || touchActivityRemaining > 0f) {
            var guard = 0
            while (player.fireCooldown <= 0f && guard < 2) {
                firePlayerVolley()
                player.fireCooldown += PLAYER_FIRE_INTERVAL
                guard++
            }
        } else {
            player.fireCooldown = player.fireCooldown.coerceAtLeast(0f)
        }
    }

    private fun firePlayerVolley() {
        val scale = if (isOverdrive) OVERDRIVE_MULTIPLIER else 1f
        val noseY = player.y - PLAYER_NOSE_OFFSET
        when (player.spreadLevel) {
            0 -> {
                spawnPlayerBullet(player.x, noseY, 0f, -1.30f, 1.0f * scale)
            }
            1 -> {
                spawnPlayerBullet(player.x - 0.030f, noseY, 0f, -1.30f, 0.55f * scale)
                spawnPlayerBullet(player.x + 0.030f, noseY, 0f, -1.30f, 0.55f * scale)
            }
            else -> {
                // Triple spread: strong centre bolt plus two weaker angled wing bolts.
                spawnPlayerBullet(player.x, noseY, 0f, -1.20f, 0.55f * scale)
                spawnPlayerBullet(player.x - 0.022f, noseY + 0.008f, -0.20f, -1.18f, 0.30f * scale)
                spawnPlayerBullet(player.x + 0.022f, noseY + 0.008f, 0.20f, -1.18f, 0.30f * scale)
            }
        }
        volleysFired++
        particles.emitMuzzleFlash(player.x, noseY)
    }

    private fun spawnPlayerBullet(x: Float, y: Float, vx: Float, vy: Float, damage: Float) {
        playerBullets.add(
            Projectile(
                id = nextBulletId++,
                owner = BulletOwner.PLAYER,
                x = x,
                y = y,
                vx = vx,
                vy = vy,
                radius = 0.012f,
                damage = damage
            )
        )
    }

    // ---------------------------------------------------------------------
    // Enemies
    // ---------------------------------------------------------------------

    private fun updateEnemies(dt: Float) {
        for (enemy in enemies) {
            if (!enemy.alive) continue
            enemy.age += dt
            enemy.x = (enemy.baseX + sin(enemy.age * enemy.angularSpeed + enemy.phase) * enemy.amplitude)
                .coerceIn(0.04f, 0.96f)
            enemy.y += enemy.fallSpeed * dt
            if (enemy.y > 1.10f) {
                enemy.alive = false
                continue
            }
            // Enemies only shoot while the normal waves are running.
            if (phase == ShmupPhase.PLAYING && enemy.y in ENEMY_FIRE_MIN_Y..ENEMY_FIRE_MAX_Y) {
                enemy.fireTimer -= dt
                if (enemy.fireTimer <= 0f) {
                    fireEnemyVolley(enemy)
                    enemy.fireTimer = enemy.fireInterval
                }
            }
        }
    }

    private fun fireEnemyVolley(enemy: Enemy) {
        when (enemy.type) {
            EnemyType.SCOUT -> {
                // Infrequent slow single crimson bolt, straight down.
                spawnEnemyBullet(
                    x = enemy.x,
                    y = enemy.y + 0.035f,
                    vx = 0f,
                    vy = 0.235f,
                    radius = 0.011f
                )
            }
            EnemyType.HEAVY -> {
                // Slow three-way violet/amber fan.
                val speed = 0.19f
                val originY = enemy.y + 0.045f
                for (angle in floatArrayOf(-0.27f, 0f, 0.27f)) {
                    spawnEnemyBullet(
                        x = enemy.x,
                        y = originY,
                        vx = sin(angle) * speed,
                        vy = cos(angle) * speed,
                        radius = 0.013f
                    )
                }
            }
            EnemyType.BOSS -> Unit // Boss firing is driven by updateBoss.
        }
    }

    private fun spawnEnemyBullet(x: Float, y: Float, vx: Float, vy: Float, radius: Float) {
        enemyBullets.add(
            Projectile(
                id = nextBulletId++,
                owner = BulletOwner.ENEMY,
                x = x,
                y = y,
                vx = vx,
                vy = vy,
                radius = radius,
                damage = 1f
            )
        )
    }

    private fun destroyEnemy(enemy: Enemy, awardScore: Boolean = true) {
        if (!enemy.alive) return
        enemy.alive = false
        if (awardScore) score += enemy.type.scoreValue
        val color = when (enemy.type) {
            EnemyType.SCOUT -> ShmupColors.AMBER
            EnemyType.HEAVY -> ShmupColors.VIOLET
            EnemyType.BOSS -> ShmupColors.CRIMSON
        }
        val scale = when (enemy.type) {
            EnemyType.SCOUT -> 1.0f
            EnemyType.HEAVY -> 1.55f
            EnemyType.BOSS -> 2.0f
        }
        val explosionY = enemy.y.coerceIn(0.02f, 0.98f)
        particles.emitExplosion(enemy.x, explosionY, scale, color)
        if (enemy.type == EnemyType.HEAVY) {
            shakeIntensity = max(shakeIntensity, 0.22f)
        }
    }

    // ---------------------------------------------------------------------
    // Boss
    // ---------------------------------------------------------------------

    private fun beginBossFight() {
        // Clear stray enemies and hostile bullets so the boss intro is fair.
        for (enemy in enemies) {
            if (enemy.alive) {
                particles.emitExplosion(
                    enemy.x,
                    enemy.y.coerceIn(0.02f, 0.95f),
                    0.8f,
                    if (enemy.type == EnemyType.HEAVY) ShmupColors.VIOLET else ShmupColors.AMBER
                )
                enemy.alive = false
            }
        }
        enemies.clear()
        enemyBullets.clear()

        val hp = EnemyType.BOSS.baseHp
        boss = Enemy(
            id = nextEnemyId++,
            type = EnemyType.BOSS,
            x = 0.5f,
            y = BOSS_SPAWN_Y,
            hp = hp,
            maxHp = hp,
            age = 0f,
            baseX = 0.5f,
            amplitude = 0f,
            angularSpeed = 0f,
            phase = 0f,
            fallSpeed = BOSS_ENTRY_SPEED,
            fireTimer = BOSS_FIRE_INTERVAL,
            fireInterval = BOSS_FIRE_INTERVAL
        )
        bossEntered = false
        bossSweepTime = 0f
        bossFireTimer = 0.85f
        bossVolleyIndex = 0
        phase = ShmupPhase.BOSS_FIGHT
    }

    private fun updateBoss(dt: Float) {
        val b = boss ?: return
        b.age += dt
        if (!bossEntered) {
            b.x = 0.5f
            b.y = min(BOSS_ENTRY_Y, b.y + BOSS_ENTRY_SPEED * dt)
            if (b.y >= BOSS_ENTRY_Y) {
                bossEntered = true
                bossSweepTime = 0f
                bossFireTimer = 0.85f
            }
            return
        }

        bossSweepTime += dt
        b.x = 0.5f + BOSS_SWEEP_AMPLITUDE * sin(bossSweepTime * BOSS_SWEEP_FREQUENCY)
        b.y = BOSS_ENTRY_Y + 0.012f * sin(bossSweepTime * 2.3f)

        bossFireTimer -= dt
        if (bossFireTimer <= 0f) {
            fireBossVolley(b)
            bossVolleyIndex++
            bossFireTimer = BOSS_FIRE_INTERVAL
        }
    }

    private fun fireBossVolley(b: Enemy) {
        if (bossVolleyIndex % 3 == 2) {
            // Slow 10-orb radial burst. Starting at 0 radians leaves a safe gap
            // straight downward between the 72 and 108 degree orbs.
            val count = 10
            val speed = 0.15f
            for (i in 0 until count) {
                val angle = (i.toFloat() / count) * TWO_PI
                spawnEnemyBullet(
                    x = b.x,
                    y = b.y,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    radius = 0.016f
                )
            }
        } else {
            // Wide-gap downward fan: no orb straight down, easy to weave through.
            val offsets = if (bossVolleyIndex % 2 == 0) {
                floatArrayOf(-0.68f, -0.40f, 0.40f, 0.68f)
            } else {
                floatArrayOf(-0.86f, -0.56f, 0.56f, 0.86f)
            }
            val speed = 0.205f
            val originY = b.y + 0.05f
            for (angle in offsets) {
                spawnEnemyBullet(
                    x = b.x,
                    y = originY,
                    vx = sin(angle) * speed,
                    vy = cos(angle) * speed,
                    radius = 0.016f
                )
            }
        }
    }

    private fun defeatBoss(b: Enemy) {
        b.alive = false
        b.hp = 0f
        score += EnemyType.BOSS.scoreValue
        particles.emitBossExplosion(b.x, b.y)
        shakeIntensity = 1.0f
        enemyBullets.clear()
        playerBullets.clear()
        powerUps.clear()
        boss = null
        phase = ShmupPhase.VICTORY_CELEBRATION
        celebrationTimer = 0f
        celebrationElapsed = 0f
    }

    // ---------------------------------------------------------------------
    // Projectiles, collisions & power-ups
    // ---------------------------------------------------------------------

    private fun updatePlayerBullets(dt: Float) {
        for (bullet in playerBullets) {
            if (!bullet.alive) continue
            bullet.age += dt
            bullet.x += bullet.vx * dt
            bullet.y += bullet.vy * dt
            if (bullet.y < -0.08f || bullet.x < -0.10f || bullet.x > 1.10f) {
                bullet.alive = false
            }
        }
    }

    private fun updateEnemyBullets(dt: Float) {
        for (bullet in enemyBullets) {
            if (!bullet.alive) continue
            bullet.age += dt
            bullet.x += bullet.vx * dt
            bullet.y += bullet.vy * dt
            if (bullet.y < -0.06f || bullet.y > 1.06f || bullet.x < -0.06f || bullet.x > 1.06f) {
                bullet.alive = false
            }
        }
    }

    private fun resolvePlayerBulletHits() {
        // Player lasers vs. regular enemies.
        for (bullet in playerBullets) {
            if (!bullet.alive) continue
            for (enemy in enemies) {
                if (!enemy.alive) continue
                val hitRadius = enemy.type.hitRadius + bullet.radius
                if (playfieldDistance(bullet.x, bullet.y, enemy.x, enemy.y) <= hitRadius) {
                    bullet.alive = false
                    enemy.hp -= bullet.damage
                    enemy.hitFlash = HIT_FLASH_SECONDS
                    val sparkColor = when (enemy.type) {
                        EnemyType.SCOUT -> ShmupColors.CRIMSON
                        EnemyType.HEAVY -> ShmupColors.VIOLET
                        EnemyType.BOSS -> ShmupColors.GOLD
                    }
                    particles.emitHitSpark(bullet.x, bullet.y, sparkColor)
                    if (enemy.hp <= 0f) destroyEnemy(enemy)
                    break
                }
            }
        }

        // Player lasers vs. the boss (only once it has entered the playfield).
        val b = boss
        if (b != null && phase == ShmupPhase.BOSS_FIGHT && b.y >= 0f) {
            val hitRadius = b.type.hitRadius + 0.012f
            for (bullet in playerBullets) {
                if (!bullet.alive) continue
                if (playfieldDistance(bullet.x, bullet.y, b.x, b.y) <= hitRadius) {
                    bullet.alive = false
                    b.hp -= bullet.damage
                    b.hitFlash = BOSS_HIT_FLASH_SECONDS
                    particles.emitHitSpark(bullet.x, bullet.y, ShmupColors.GOLD)
                    if (b.hp <= 0f) {
                        defeatBoss(b)
                        break
                    }
                }
            }
        }
    }

    private fun resolvePlayerBodyAndEnemyBulletHits() {
        if (phase != ShmupPhase.PLAYING && phase != ShmupPhase.BOSS_FIGHT) return
        if (player.invulnerability > 0f) return

        // Enemy energy orbs vs. the player's forgiving hitbox.
        for (bullet in enemyBullets) {
            if (!bullet.alive) continue
            val hitRadius = PLAYER_HITBOX_RADIUS + bullet.radius * 0.75f
            if (playfieldDistance(player.x, player.y, bullet.x, bullet.y) <= hitRadius) {
                bullet.alive = false
                damagePlayer(bullet.damage.toInt().coerceAtLeast(1))
                return
            }
        }

        // Ramming a scout or heavy destroys it and costs 1 HP.
        for (enemy in enemies) {
            if (!enemy.alive) continue
            val hitRadius = PLAYER_HITBOX_RADIUS + enemy.type.hitRadius * 0.75f
            if (playfieldDistance(player.x, player.y, enemy.x, enemy.y) <= hitRadius) {
                destroyEnemy(enemy, awardScore = false)
                damagePlayer(1)
                return
            }
        }

        // Touching the boss hull costs 1 HP.
        val b = boss
        if (b != null && phase == ShmupPhase.BOSS_FIGHT) {
            val hitRadius = PLAYER_HITBOX_RADIUS * 0.6f + b.type.hitRadius * 0.6f
            if (playfieldDistance(player.x, player.y, b.x, b.y) <= hitRadius) {
                damagePlayer(1)
            }
        }
    }

    private fun damagePlayer(amount: Int) {
        if (player.invulnerability > 0f) return
        if (phase != ShmupPhase.PLAYING && phase != ShmupPhase.BOSS_FIGHT) return
        val damage = amount.coerceAtLeast(1)
        player.hp = (player.hp - damage).coerceAtLeast(0)
        player.invulnerability = PLAYER_INVULNERABILITY_SECONDS
        shakeIntensity = max(shakeIntensity, 0.55f)
        particles.emitPlayerHit(player.x, player.y)

        if (player.hp <= 0) {
            phase = ShmupPhase.DEFEATED
            enemyBullets.clear()
            playerBullets.clear()
            particles.emitExplosion(player.x, player.y, 2.2f, ShmupColors.CRIMSON)
            shakeIntensity = 1.0f
        }
    }

    private fun updatePowerUps(dt: Float) {
        for (drop in powerUps) {
            if (!drop.alive) continue
            drop.age += dt
            val dist = playfieldDistance(player.x, player.y, drop.x, drop.y)
            if (dist < PICKUP_RADIUS) {
                drop.alive = false
                collectPowerUp(drop)
                continue
            }
            if (dist < POWERUP_MAGNET_RADIUS) {
                // Gentle magnetism toward the ship makes pickups forgiving.
                val dxNorm = (player.x - drop.x) * PLAYFIELD_ASPECT_X
                val dyNorm = player.y - drop.y
                val len = hypot(dxNorm, dyNorm)
                if (len > 1e-4f) {
                    val step = POWERUP_MAGNET_SPEED * dt
                    drop.x += (dxNorm / len) / PLAYFIELD_ASPECT_X * step
                    drop.y += (dyNorm / len) * step
                }
                if (playfieldDistance(player.x, player.y, drop.x, drop.y) < PICKUP_RADIUS) {
                    drop.alive = false
                    collectPowerUp(drop)
                }
            } else {
                drop.y += POWERUP_FALL_SPEED * dt
                if (drop.y > 1.08f) {
                    drop.alive = false
                    val color = if (drop.type == PowerUpType.SPREAD_SHOT) ShmupColors.CYAN else ShmupColors.EMERALD
                    particles.emitFizzle(drop.x.coerceIn(0.04f, 0.96f), 1.0f, color)
                }
            }
        }
    }

    private fun collectPowerUp(drop: PowerUpDrop) {
        val color = when (drop.type) {
            PowerUpType.SPREAD_SHOT -> ShmupColors.CYAN
            PowerUpType.SHIELD_HEAL -> ShmupColors.EMERALD
        }
        particles.emitPowerUpPickup(player.x, player.y, color)
        when (drop.type) {
            PowerUpType.SPREAD_SHOT -> {
                if (player.spreadLevel < 2) player.spreadLevel++ else score += 150
                score += 50
            }
            PowerUpType.SHIELD_HEAL -> {
                val before = player.hp
                player.hp = (player.hp + HEAL_AMOUNT).coerceAtMost(player.maxHp)
                score += 50 + (player.hp - before) * 25
            }
        }
    }

    private fun cleanupDeadEntities() {
        var i = enemies.size - 1
        while (i >= 0) {
            if (!enemies[i].alive) {
                enemies[i] = enemies[enemies.size - 1]
                enemies.removeAt(enemies.size - 1)
            }
            i--
        }
        i = playerBullets.size - 1
        while (i >= 0) {
            if (!playerBullets[i].alive) {
                playerBullets[i] = playerBullets[playerBullets.size - 1]
                playerBullets.removeAt(playerBullets.size - 1)
            }
            i--
        }
        i = enemyBullets.size - 1
        while (i >= 0) {
            if (!enemyBullets[i].alive) {
                enemyBullets[i] = enemyBullets[enemyBullets.size - 1]
                enemyBullets.removeAt(enemyBullets.size - 1)
            }
            i--
        }
        i = powerUps.size - 1
        while (i >= 0) {
            if (!powerUps[i].alive) {
                powerUps[i] = powerUps[powerUps.size - 1]
                powerUps.removeAt(powerUps.size - 1)
            }
            i--
        }
    }
}
