package com.qrwake.app.shmup

import com.qrwake.app.ui.shmup.Enemy
import com.qrwake.app.ui.shmup.EnemyType
import com.qrwake.app.ui.shmup.ParticleSystem
import com.qrwake.app.ui.shmup.PowerUpType
import com.qrwake.app.ui.shmup.Projectile
import com.qrwake.app.ui.shmup.ShmupColors
import com.qrwake.app.ui.shmup.ShmupEngine
import com.qrwake.app.ui.shmup.ShmupPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShmupEngineTest {

    private val frame = 1f / 60f

    private fun ShmupEngine.runSeconds(seconds: Float) {
        val steps = (seconds * 60f).toInt().coerceAtLeast(1)
        repeat(steps) { step(frame) }
    }

    private fun overlappingEnemyBullet(id: Int, x: Float, y: Float) = Projectile(
        id = id,
        owner = com.qrwake.app.ui.shmup.BulletOwner.ENEMY,
        x = x,
        y = y,
        vx = 0f,
        vy = 0f,
        radius = 0.02f,
        damage = 1f
    )

    @Test
    fun playerPositionClampsToPlayfieldBounds() {
        val engine = ShmupEngine()

        assertEquals(0.5f, engine.player.x, 1e-4f)
        assertEquals(0.82f, engine.player.y, 1e-4f)
        assertEquals(10, engine.player.hp)

        engine.setPlayerTarget(-3f, -3f)
        assertEquals(ShmupEngine.PLAYER_MIN_X, engine.player.x, 1e-4f)
        assertEquals(ShmupEngine.PLAYER_MIN_Y, engine.player.y, 1e-4f)

        engine.setPlayerTarget(3f, 3f)
        assertEquals(ShmupEngine.PLAYER_MAX_X, engine.player.x, 1e-4f)
        assertEquals(ShmupEngine.PLAYER_MAX_Y, engine.player.y, 1e-4f)

        engine.setPlayerTarget(0.25f, 0.60f)
        assertEquals(0.25f, engine.player.x, 1e-4f)
        assertEquals(0.60f, engine.player.y, 1e-4f)

        // NaN input must never corrupt ship state.
        engine.setPlayerTarget(Float.NaN, Float.NaN)
        assertEquals(0.5f, engine.player.x, 1e-4f)
        assertEquals(0.535f, engine.player.y, 1e-4f)
    }

    @Test
    fun autoFireSpawnsBulletsDamagesEnemyAndSpawnsExplosionParticles() {
        val engine = ShmupEngine()
        engine.setPlayerTarget(0.5f, 0.82f)

        // Controlled target placed straight ahead in the laser stream.
        engine.enemies.add(
            Enemy(
                id = 999,
                type = EnemyType.SCOUT,
                x = 0.5f,
                y = 0.68f,
                hp = 2f,
                maxHp = 2f,
                baseX = 0.5f,
                fallSpeed = 0.02f,
                fireTimer = 99f,
                fireInterval = 99f
            )
        )

        // First frame: auto-fire should immediately launch a bolt and emit muzzle particles.
        engine.step(frame)
        assertTrue("auto-fire should have launched a volley", engine.volleysFired >= 1)
        assertTrue("player bullets should exist", engine.playerBullets.isNotEmpty())
        assertTrue("muzzle flash particles should exist", engine.particles.particles.isNotEmpty())
        assertEquals(0f, engine.score.toFloat(), 0.001f)

        // 0.3 seconds is enough for two hits (0.15s apart) to remove a 2 HP scout.
        var sawDamageOrFlash = false
        repeat(18) {
            engine.step(frame)
            val enemy = engine.enemies.firstOrNull { it.id == 999 }
            if (enemy != null && enemy.hp < 2f) sawDamageOrFlash = true
        }
        assertTrue("enemy should have taken laser damage", sawDamageOrFlash)
        assertTrue("controlled enemy should be destroyed", engine.enemies.none { it.id == 999 })
        assertEquals(EnemyType.SCOUT.scoreValue, engine.score)
        assertTrue("explosion should leave particles behind", engine.particles.particles.isNotEmpty())
        assertTrue("explosion should emit a shockwave ring", engine.particles.shockwaves.isNotEmpty())

        // Rapid fire continues on its 0.15s cadence (initial volley + one per 0.15s).
        assertTrue("expected rapid auto-fire volleys, got ${engine.volleysFired}", engine.volleysFired in 2..4)
    }

    @Test
    fun timelineSpawnsScoutsThenHeaviesThenBossWarningAndBossFight() {
        val engine = ShmupEngine()
        engine.setTouchHeld(true)
        engine.setPlayerTarget(0.5f, 0.82f)

        var sawScout = false
        var sawHeavy = false
        var warningAt = -1f
        var bossFightAt = -1f
        var boss = false

        var elapsed = 0f
        while (elapsed < 46f && engine.phase != ShmupPhase.DEFEATED && engine.phase != ShmupPhase.VICTORY) {
            engine.step(frame)
            elapsed += frame

            if (engine.phase == ShmupPhase.PLAYING && engine.elapsedSeconds < 20f) {
                if (engine.enemies.any { it.type == EnemyType.SCOUT }) sawScout = true
            }
            if (engine.phase == ShmupPhase.PLAYING && engine.elapsedSeconds >= 20f && engine.elapsedSeconds < 40f) {
                if (engine.enemies.any { it.type == EnemyType.HEAVY }) sawHeavy = true
            }
            if (engine.phase == ShmupPhase.BOSS_WARNING && warningAt < 0f) {
                warningAt = engine.elapsedSeconds
            }
            if (engine.phase == ShmupPhase.BOSS_FIGHT && bossFightAt < 0f) {
                bossFightAt = engine.elapsedSeconds
                boss = engine.boss != null
            }
        }

        assertTrue("Wave 1 should spawn crimson scouts", sawScout)
        assertTrue("Wave 2 should spawn violet heavy gunships", sawHeavy)
        assertTrue("Boss warning should start at ~40s, got $warningAt", warningAt in 40.0f..40.1f)
        assertTrue("Boss fight should start at ~42s, got $bossFightAt", bossFightAt in 42.0f..42.1f)
        assertTrue("Boss should exist when the fight starts", boss)

        // After 46s the boss should have descended into the playfield and be sweeping.
        assertEquals(ShmupPhase.BOSS_FIGHT, engine.phase)
        val activeBoss = engine.boss
        assertNotNull(activeBoss)
        assertTrue("boss should be on screen, y=${activeBoss!!.y}", activeBoss.y in 0.18f..0.26f)
        assertTrue("boss HP should be damaged or full", engine.bossHpFraction in 0f..1f)
        assertTrue("boss should be shifting horizontally", activeBoss.x in 0.25f..0.75f)
    }

    @Test
    fun playerDamageActivatesInvulnerabilityAndZeroHpIsDefeatNotVictory() {
        val engine = ShmupEngine()

        // Direct hit from an overlapping enemy orb.
        engine.enemyBullets.add(overlappingEnemyBullet(9001, engine.player.x, engine.player.y))
        engine.step(frame)
        assertEquals(9, engine.player.hp)
        assertTrue("invulnerability frames should start after damage", engine.player.invulnerability > 0.70f)
        assertTrue("damage should trigger camera shake", engine.shakeIntensity > 0.30f)
        assertTrue("damage should emit hit particles", engine.particles.particles.isNotEmpty())

        // A second overlapping orb during i-frames must be ignored.
        engine.enemyBullets.add(overlappingEnemyBullet(9002, engine.player.x, engine.player.y))
        engine.step(frame)
        assertEquals("damage during invulnerability frames must be ignored", 9, engine.player.hp)

        // Stay out of trouble while i-frames tick down, then finish the ship off with direct hits.
        var guard = 0
        while (engine.phase != ShmupPhase.DEFEATED && guard < 6000) {
            if (engine.player.invulnerability <= 0.0001f && engine.player.hp > 0) {
                engine.enemyBullets.add(overlappingEnemyBullet(10_000 + guard, engine.player.x, engine.player.y))
            }
            engine.step(frame)
            guard++
        }

        assertEquals(ShmupPhase.DEFEATED, engine.phase)
        assertEquals(0, engine.player.hp)
        assertNotEquals(ShmupPhase.VICTORY, engine.phase)
        assertTrue("defeat should arrive long before the boss could die", engine.elapsedSeconds < 20f)

        // Defeat freezes the run until the user taps Try Again.
        val defeatedAt = engine.elapsedSeconds
        engine.step(1f)
        assertTrue(engine.phase == ShmupPhase.DEFEATED)
        assertEquals(defeatedAt, engine.elapsedSeconds, 0.001f)

        // Reset cleanly restores every important value.
        engine.reset()
        assertEquals(ShmupPhase.PLAYING, engine.phase)
        assertEquals(10, engine.player.hp)
        assertEquals(engine.player.maxHp, engine.player.hp)
        assertEquals(0, engine.score)
        assertEquals(0f, engine.elapsedSeconds, 1e-5f)
        assertEquals(0.5f, engine.player.x, 1e-4f)
        assertEquals(0.82f, engine.player.y, 1e-4f)
        assertEquals(0.75f, ShmupEngine.PLAYER_INVULNERABILITY_SECONDS, 1e-4f)
        assertEquals(0f, engine.player.invulnerability, 1e-4f)
        assertTrue(engine.enemies.isEmpty())
        assertTrue(engine.playerBullets.isEmpty())
        assertTrue(engine.enemyBullets.isEmpty())
        assertTrue(engine.powerUps.isEmpty())
        assertTrue(engine.particles.particles.isEmpty())
        assertEquals(0, engine.volleysFired)
    }

    @Test
    fun idleCenterPlayerBeatsBossAroundSixtySecondsThroughCelebrationToVictory() {
        val engine = ShmupEngine()
        // A groggy player holding their finger near the middle: the game is tuned
        // so auto-fire + fixed power-up drops win easily without frame-perfect dodging.
        engine.setTouchHeld(true)
        var bossFightStart = -1f
        var bossKilledAt = -1f
        var celebrationObserved = false
        var victoryAt = -1f
        var maxParticlesObserved = 0
        var sawSpreadShotDrop = false
        var sawHealDrop = false
        var victoryTransitions = 0
        var previousPhase = engine.phase

        var guard = 0
        while (engine.phase != ShmupPhase.VICTORY && guard < 60 * 100) {
            engine.step(frame)
            guard++
            val phase = engine.phase
            if (phase != previousPhase) {
                if (phase == ShmupPhase.BOSS_FIGHT) bossFightStart = engine.elapsedSeconds
                if (phase == ShmupPhase.VICTORY_CELEBRATION) bossKilledAt = engine.elapsedSeconds
                if (phase == ShmupPhase.VICTORY) {
                    victoryAt = engine.elapsedSeconds
                    victoryTransitions++
                }
                previousPhase = phase
            }
            if (phase == ShmupPhase.VICTORY_CELEBRATION) celebrationObserved = true
            if (phase == ShmupPhase.PLAYING || phase == ShmupPhase.BOSS_FIGHT) {
                maxParticlesObserved = maxOf(maxParticlesObserved, engine.particles.particles.size)
                if (engine.powerUps.any { it.type == PowerUpType.SPREAD_SHOT }) sawSpreadShotDrop = true
                if (engine.powerUps.any { it.type == PowerUpType.SHIELD_HEAL }) sawHealDrop = true
            }
        }

        println(
            "Autoplay diagnostics: phase=${engine.phase}, hp=${engine.player.hp}, spread=${engine.player.spreadLevel}, " +
                "bossFightStart=$bossFightStart, bossKilledAt=$bossKilledAt, victoryAt=$victoryAt, " +
                "score=${engine.score}, particles=$maxParticlesObserved, " +
                "drops(seed)=$sawSpreadShotDrop/$sawHealDrop, victoryTransitions=$victoryTransitions"
        )

        assertEquals("run should end in VICTORY", ShmupPhase.VICTORY, engine.phase)
        assertTrue("boss fight should begin around 42s, got $bossFightStart", bossFightStart in 42.0f..42.15f)
        assertTrue("boss should be destroyed around 55-62s, got $bossKilledAt", bossKilledAt in 53.0f..62.5f)
        assertTrue("victory celebration should be entered and observed", celebrationObserved)
        assertTrue("victory should land around 58-64s, got $victoryAt", victoryAt in 57.5f..64.0f)
        assertTrue("boss fight should last at least 10 seconds", bossKilledAt - bossFightStart >= 10f)
        assertEquals("VICTORY must be entered exactly once", 1, victoryTransitions)
        assertEquals("boss HP should read zero when defeated", 0f, engine.bossHpFraction, 1e-5f)
        assertTrue("particles must stay within the 260 budget", maxParticlesObserved <= ParticleSystem.MAX_PARTICLES)
        assertTrue("score should include boss and victory bonuses", engine.score >= 3000)
        assertTrue("spread shots should drop during the run", sawSpreadShotDrop)
        assertTrue("heal drops should appear during the run", sawHealDrop)
        assertTrue("groggy center player should survive", engine.player.hp >= 1)

        // VICTORY freezes the simulation clock.
        val frozenAt = engine.elapsedSeconds
        engine.step(1f)
        assertTrue(engine.phase == ShmupPhase.VICTORY)
        assertEquals(frozenAt, engine.elapsedSeconds, 0.001f)
    }

    @Test
    fun completelyIdleAsleepPlayerCannotWinWithoutTouchingScreen() {
        val engine = ShmupEngine()
        assertTrue("weapons should start paused until touch", engine.isWeaponsPausedForIdle)

        // Advance 70 seconds with zero touch input.
        repeat(60 * 70) { engine.step(frame) }
        assertEquals("asleep player must fire zero volleys", 0, engine.volleysFired)
        assertNotEquals("asleep player must never reach VICTORY", ShmupPhase.VICTORY, engine.phase)
    }

    @Test
    fun victoryCelebrationLastsAboutOnePointTwoSecondsBeforeVictory() {
        val engine = ShmupEngine()
        engine.setTouchHeld(true)
        engine.setPlayerTarget(0.5f, 0.82f)

        // Run until the boss dies, then sample phases closely around the celebration.
        var guard = 0
        while (engine.phase != ShmupPhase.VICTORY_CELEBRATION && engine.phase != ShmupPhase.DEFEATED && guard < 60 * 90) {
            engine.step(frame)
            guard++
        }
        assertEquals(ShmupPhase.VICTORY_CELEBRATION, engine.phase)
        assertTrue("boss explosion should set full camera shake", engine.shakeIntensity > 0.5f)
        assertTrue("boss explosion should emit lots of particles", engine.particles.particles.size > 20)
        assertTrue("boss explosion should emit staggered shockwave rings", engine.particles.shockwaves.size >= 3)
        assertEquals(0f, engine.bossHpFraction, 1e-5f)

        val celebrationStart = engine.elapsedSeconds
        engine.runSeconds(1.0f)
        assertEquals("still celebrating after 1.0s", ShmupPhase.VICTORY_CELEBRATION, engine.phase)
        assertTrue(engine.celebrationElapsed >= 0.95f)

        engine.runSeconds(0.35f)
        assertEquals("victory should arrive after ~1.2s celebration", ShmupPhase.VICTORY, engine.phase)
        val celebrationDuration = engine.elapsedSeconds - celebrationStart
        assertEquals(1.2f, celebrationDuration, 0.08f)
    }

    @Test
    fun overdriveBoostsDamageAfterSixtySecondsSoRunsCannotStall() {
        val engine = ShmupEngine()
        engine.setTouchHeld(true)
        var guard = 0
        while (engine.phase != ShmupPhase.BOSS_FIGHT && guard < 60 * 45) {
            engine.step(frame)
            guard++
        }
        assertEquals(ShmupPhase.BOSS_FIGHT, engine.phase)

        // Keep the boss alive and the ship healthy until the pre-overdrive window.
        while (engine.elapsedSeconds < 58.7f) {
            engine.step(frame)
            engine.player.hp = 10
            engine.player.invulnerability = 1f
            engine.boss?.let { if (it.hp < 60f) it.hp = 60f }
        }
        assertEquals(ShmupPhase.BOSS_FIGHT, engine.phase)
        assertTrue("overdrive must not be active before 60s", !engine.isOverdrive)

        // Fires for 0.5s while tracking the boss, stops firing, then lets every
        // launched bolt land. Returns damage dealt per volley fired in the window.
        fun measureDamagePerVolley(): Float {
            val b = engine.boss ?: error("boss missing")
            engine.playerBullets.clear()
            engine.player.fireCooldown = 0f
            b.hp = 90f
            val volleysBefore = engine.volleysFired
            val hpBefore = b.hp
            repeat(30) {
                engine.setPlayerTarget(b.x, 0.82f)
                engine.player.hp = 10
                engine.player.invulnerability = 1f
                engine.step(frame)
            }
            val volleys = engine.volleysFired - volleysBefore
            assertTrue("expected volleys during measurement", volleys > 0)
            // Stop firing and let all in-flight bolts land.
            engine.player.fireCooldown = 100f
            repeat(45) {
                engine.setPlayerTarget(b.x, 0.82f)
                engine.player.hp = 10
                engine.player.invulnerability = 1f
                engine.step(frame)
            }
            return (hpBefore - b.hp) / volleys
        }

        val preOverdriveDamagePerVolley = measureDamagePerVolley()
        assertTrue("expected measurable pre-overdrive damage", preOverdriveDamagePerVolley > 0f)

        // Wait until after 60s so the next window is fully inside overdrive.
        while (engine.elapsedSeconds < 60.15f) {
            engine.player.hp = 10
            engine.player.invulnerability = 1f
            engine.boss?.let { if (it.hp < 40f) it.hp = 70f }
            engine.step(frame)
        }
        assertEquals(ShmupPhase.BOSS_FIGHT, engine.phase)
        assertTrue("overdrive should be active past 60s", engine.isOverdrive)

        val postOverdriveDamagePerVolley = measureDamagePerVolley()
        assertEquals(
            "overdrive should multiply laser damage per volley by ~1.5x",
            1.5f,
            postOverdriveDamagePerVolley / preOverdriveDamagePerVolley,
            0.25f
        )
    }

    @Test
    fun particleSystemCapsBudgetAndAnimatesTwoParallaxStarLayers() {
        val system = ParticleSystem(seed = 7L)
        val initialParticles = system.particles.size
        val initialRings = system.shockwaves.size
        assertEquals(0, initialParticles)
        assertEquals(0, initialRings)
        assertTrue("two star layers seeded", system.stars.any { it.layer == 0 } && system.stars.any { it.layer == 1 })

        val farStar = system.stars.first { it.layer == 0 }
        val nearStar = system.stars.first { it.layer == 1 }
        val farY = farStar.y
        val nearY = nearStar.y

        repeat(80) {
            system.emitExplosion(0.5f, 0.4f, 2.5f)
        }
        system.emitBossExplosion(0.5f, 0.25f)
        system.emitThruster(0.5f, 0.8f, 0.05f)
        system.emitPlayerHit(0.5f, 0.8f)
        system.emitPowerUpPickup(0.5f, 0.7f, ShmupColors.EMERALD)
        assertTrue("particles capped at ${ParticleSystem.MAX_PARTICLES}", system.particles.size <= ParticleSystem.MAX_PARTICLES)
        assertTrue("shockwave rings capped", system.shockwaves.size <= 28)
        assertEquals(ParticleSystem.MAX_PARTICLES, system.particles.size)
        assertTrue(system.shockwaves.isNotEmpty())

        // Advance time: particles decay, rings expand, stars scroll at layer speeds.
        system.update(0.05f, scrollSpeed = ShmupEngine.BG_SCROLL_SPEED)
        assertTrue(system.stars.first { it.layer == 1 }.y != nearY)
        assertTrue(system.stars.first { it.layer == 0 }.y != farY)
        val ring = system.shockwaves.firstOrNull { it.active }
        assertTrue("at least one active ring", ring != null)

        // After enough time everything expires without unbounded growth.
        repeat(120) { system.update(0.05f, scrollSpeed = ShmupEngine.BG_SCROLL_SPEED) }
        assertTrue("particles should decay away", system.particles.isEmpty())
        assertTrue("rings should decay away", system.shockwaves.isEmpty())
        assertTrue("stars persist", system.stars.isNotEmpty())
    }
}
