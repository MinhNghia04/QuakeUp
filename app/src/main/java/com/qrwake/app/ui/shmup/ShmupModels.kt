package com.qrwake.app.ui.shmup

import kotlin.math.hypot

/**
 * Horizontal aspect correction used for collision checks.
 *
 * Gameplay coordinates are normalised to the portrait playfield:
 *   x in 0f..1f (left..right), y in 0f..1f (top..bottom).
 * One unit of y is roughly twice as many pixels as one unit of x on a phone,
 * so horizontal deltas are scaled by this factor to keep hit detection round.
 */
const val PLAYFIELD_ASPECT_X: Float = 0.55f

/** High level phase of a single alarm-game run. */
enum class ShmupPhase {
    /** Normal waves are spawning and the player is fighting. */
    PLAYING,
    /** 2 second dramatic countdown before the boss arrives. */
    BOSS_WARNING,
    /** The Snooze Dreadnought boss fight. */
    BOSS_FIGHT,
    /** Boss destroyed, 1.2s slow-motion fireworks before victory. */
    VICTORY_CELEBRATION,
    /** Run completed; the screen notifies the host activity exactly once. */
    VICTORY,
    /** The player lost all shield HP; the alarm keeps ringing until retry. */
    DEFEATED
}

/** Enemy archetypes with their base stats (Hp/damage are stored as floats for overdrive). */
enum class EnemyType(
    val baseHp: Float,
    val hitRadius: Float,
    val scoreValue: Int,
    /** Sprite width as a fraction of the playfield width. */
    val spriteWidthFraction: Float
) {
    SCOUT(baseHp = 2f, hitRadius = 0.032f, scoreValue = 100, spriteWidthFraction = 0.14f),
    HEAVY(baseHp = 5f, hitRadius = 0.052f, scoreValue = 250, spriteWidthFraction = 0.19f),
    BOSS(baseHp = 95f, hitRadius = 0.115f, scoreValue = 2000, spriteWidthFraction = 0.40f)
}

/** Power-ups that drop on the fixed timeline (plus none at random, keeping runs deterministic). */
enum class PowerUpType {
    /** Upgrades auto-fire: single -> dual -> triple spread shot. */
    SPREAD_SHOT,
    /** Repairs +2 shield HP (capped at max HP). */
    SHIELD_HEAL
}

/** Who fired a projectile. */
enum class BulletOwner { PLAYER, ENEMY }

/** Mutable player ship state. Positions are normalised playfield coordinates. */
data class PlayerShip(
    var x: Float = 0.5f,
    var y: Float = 0.82f,
    var hp: Int = 10,
    var maxHp: Int = 10,
    /** Remaining invulnerability frames in seconds after taking a hit. */
    var invulnerability: Float = 0f,
    /** Counts down to the next auto-fire volley. */
    var fireCooldown: Float = 0f,
    /** 0 = single laser, 1 = dual laser, 2 = triple spread shot. */
    var spreadLevel: Int = 0,
    var tiltDegrees: Float = 0f
)

/** A scout, heavy gunship, or the boss. */
data class Enemy(
    val id: Int,
    val type: EnemyType,
    var x: Float,
    var y: Float,
    var hp: Float,
    var maxHp: Float,
    /** Seconds since this enemy spawned. */
    var age: Float = 0f,
    /** Horizontal centre of the sine flight path. */
    var baseX: Float = x,
    /** Amplitude of the sine flight path in normalised x. */
    var amplitude: Float = 0f,
    /** Angular speed of the sine flight path in radians per second. */
    var angularSpeed: Float = 0f,
    /** Phase offset of the sine flight path in radians. */
    var phase: Float = 0f,
    /** Downward speed in normalised y per second. */
    var fallSpeed: Float = 0f,
    /** Countdown until the next shot. */
    var fireTimer: Float = 0f,
    /** Delay between shots after firing. */
    var fireInterval: Float = 0f,
    /** Remaining white hit-flash time in seconds. */
    var hitFlash: Float = 0f,
    var alive: Boolean = true
)

/** A laser bolt or enemy energy orb. Velocities are normalised units per second. */
data class Projectile(
    val id: Int,
    val owner: BulletOwner,
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var radius: Float = 0.012f,
    var damage: Float = 1f,
    var age: Float = 0f,
    var alive: Boolean = true
)

/** A collectable power-up orb drifting down the playfield. */
data class PowerUpDrop(
    val id: Int,
    val type: PowerUpType,
    var x: Float,
    var y: Float,
    var age: Float = 0f,
    var alive: Boolean = true
)

/**
 * Distance between two points in normalised playfield space, with the x axis
 * corrected for the portrait aspect ratio so circular hitboxes feel round.
 */
fun playfieldDistance(ax: Float, ay: Float, bx: Float, by: Float): Float {
    val dx = (ax - bx) * PLAYFIELD_ASPECT_X
    val dy = ay - by
    return hypot(dx, dy)
}

/** Clamp helper kept here so engine, particle system and tests share one definition. */
fun clampPlayfieldX(x: Float, minX: Float = 0.06f, maxX: Float = 0.94f): Float =
    if (x.isNaN()) (minX + maxX) * 0.5f else x.coerceIn(minX, maxX)

fun clampPlayfieldY(y: Float, minY: Float = 0.15f, maxY: Float = 0.92f): Float =
    if (y.isNaN()) (minY + maxY) * 0.5f else y.coerceIn(minY, maxY)
