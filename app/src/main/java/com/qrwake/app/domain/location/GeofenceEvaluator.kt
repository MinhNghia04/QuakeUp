package com.qrwake.app.domain.location

import com.qrwake.app.domain.model.AlarmItem
import com.qrwake.app.domain.model.GeoPoint
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.TimeZone
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

sealed class ProximityDecision {
    data object AtHome : ProximityDecision()
    data class AwayFromHome(val distanceMeters: Double) : ProximityDecision()
    data object MockRejected : ProximityDecision()
    data object LowAccuracyIgnored : ProximityDecision()
}

/**
 * Pure geofence math and pure helpers for location check scheduling decisions.
 * No Android dependencies so every branch is directly testable on the JVM.
 */
object GeofenceEvaluator {
    const val MAX_ACCEPTABLE_ACCURACY_METERS = 80f
    const val CONSERVATIVE_DRIFT_ACCURACY_THRESHOLD_METERS = 35f
    const val CONSERVATIVE_DRIFT_FACTOR = 0.5

    private const val EARTH_RADIUS_METERS = 6_371_000.0

    /**
     * Great-circle distance in meters between two WGS-84 coordinates (Haversine formula).
     */
    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val deltaPhi = Math.toRadians(lat2 - lat1)
        val deltaLambda = Math.toRadians(lng2 - lng1)

        val sinHalfPhi = sin(deltaPhi / 2.0)
        val sinHalfLambda = sin(deltaLambda / 2.0)
        val a = sinHalfPhi.pow(2.0) + cos(phi1) * cos(phi2) * sinHalfLambda.pow(2.0)
        val c = 2.0 * asin(sqrt(min(1.0, a.coerceAtLeast(0.0))))
        return EARTH_RADIUS_METERS * c
    }

    fun isValidCoordinate(latitude: Double, longitude: Double): Boolean =
        latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0

    /**
     * Evaluates one ephemeral GPS reading against the encrypted home coordinates.
     *
     * Anti-spoofing: mock providers are always rejected first.
     * Anti-noise: unusable accuracy is ignored, and for noisy indoor readings (> 35 m accuracy)
     * half of the reported accuracy is subtracted conservatively so a user is never falsely
     * considered away when they are likely still at home (keeps QR protection enabled).
     */
    fun evaluateProximity(
        homeLat: Double,
        homeLng: Double,
        current: GeoPoint,
        radiusMeters: Int
    ): ProximityDecision {
        if (current.isMock) return ProximityDecision.MockRejected
        if (!isValidCoordinate(homeLat, homeLng) ||
            !isValidCoordinate(current.latitude, current.longitude)
        ) {
            return ProximityDecision.LowAccuracyIgnored
        }
        if (!current.accuracyMeters.isFinite() ||
            current.accuracyMeters <= 0f ||
            current.accuracyMeters > MAX_ACCEPTABLE_ACCURACY_METERS
        ) {
            return ProximityDecision.LowAccuracyIgnored
        }

        val distance = haversineMeters(homeLat, homeLng, current.latitude, current.longitude)
        val radius = radiusMeters.toDouble()

        if (distance <= radius) return ProximityDecision.AtHome

        if (current.accuracyMeters > CONSERVATIVE_DRIFT_ACCURACY_THRESHOLD_METERS) {
            val conservativeDistance = distance - current.accuracyMeters * CONSERVATIVE_DRIFT_FACTOR
            if (conservativeDistance <= radius) return ProximityDecision.AtHome
        }

        return ProximityDecision.AwayFromHome(distanceMeters = distance)
    }

    /**
     * Formats the local calendar date of [epochMillis] as "YYYY-MM-DD".
     */
    fun localDateKey(
        epochMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val localDate = Instant.ofEpochMilli(epochMillis)
            .atZone(timeZone.toZoneId())
            .toLocalDate()
        return localDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
    }

    /**
     * Finds the earliest enabled alarm that will actually fire on [targetDateKey] and whose
     * scheduled time is still upcoming relative to [nowMillis].
     *
     * - Repeating alarms use the [RepeatDays][com.qrwake.app.domain.model.RepeatDays] bitmask
     *   (Mon = bit 0 .. Sun = bit 6).
     * - One-shot alarms (mask == 0) match only if their next occurrence falls on [targetDateKey].
     * - Alarms whose [AlarmItem.skipDateKey] equals [targetDateKey] are skipped for that day only.
     */
    fun findNextUpcomingAlarmForDate(
        alarms: List<AlarmItem>,
        nowMillis: Long,
        targetDateKey: String,
        timeZone: TimeZone = TimeZone.getDefault()
    ): AlarmItem? {
        val zone: ZoneId = timeZone.toZoneId()
        val targetDate: LocalDate = parseDateKey(targetDateKey) ?: return null
        val nowInstant = Instant.ofEpochMilli(nowMillis)
        val today: LocalDate = nowInstant.atZone(zone).toLocalDate()
        val dayBit = 1 shl (targetDate.dayOfWeek.value - 1)

        return alarms.asSequence()
            .filter { it.enabled && it.skipDateKey != targetDateKey }
            .filter { it.hour in 0..23 && it.minute in 0..59 }
            .mapNotNull { alarm ->
                val alarmTime = LocalTime.of(alarm.hour, alarm.minute)
                val triggerOnTargetDate = ZonedDateTime.of(targetDate, alarmTime, zone)
                    .toInstant()
                    .toEpochMilli()

                val occursOnTargetDate = if (alarm.repeatDaysMask == 0) {
                    val triggerToday = ZonedDateTime.of(today, alarmTime, zone)
                        .toInstant()
                        .toEpochMilli()
                    val nextOccurrenceDate = if (triggerToday >= nowMillis) today else today.plusDays(1)
                    nextOccurrenceDate == targetDate && triggerOnTargetDate >= nowMillis
                } else {
                    (alarm.repeatDaysMask and dayBit) != 0 && triggerOnTargetDate >= nowMillis
                }

                if (occursOnTargetDate) alarm to triggerOnTargetDate else null
            }
            .sortedWith(
                compareBy<Pair<AlarmItem, Long>> { it.second }
                    .thenBy { it.first.createdAt }
                    .thenBy { it.first.id }
            )
            .map { it.first }
            .firstOrNull()
    }

    private fun parseDateKey(dateKey: String): LocalDate? =
        try {
            LocalDate.parse(dateKey, DateTimeFormatter.ISO_LOCAL_DATE)
        } catch (_: DateTimeParseException) {
            null
        }
}
