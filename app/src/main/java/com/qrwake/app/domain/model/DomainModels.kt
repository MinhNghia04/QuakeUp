package com.qrwake.app.domain.model

object LocationDefaults {
    const val DEFAULT_PROXIMITY_RADIUS_METERS = 25
    const val MIN_PROXIMITY_RADIUS_METERS = 15
    const val MAX_PROXIMITY_RADIUS_METERS = 50
    const val MAX_AUTOMATIC_CHECKS_PER_DAY = 2
    const val PRE_ALARM_LEAD_MINUTES = 10
    val RADIUS_PRESETS_METERS = listOf(15, 25, 35, 50)
}

/**
 * Public user metadata. Password hashes, QR secret hashes, and encrypted home coordinates
 * NEVER leave the data/security layer in plaintext.
 */
data class UserAccount(
    val id: String,
    val username: String,
    val qrKeyVersion: Int,
    val qrCreatedAt: Long?,
    val hasActiveQr: Boolean,
    val createdAt: Long,
    val hasQrLocation: Boolean = false,
    val qrLocationRadiusMeters: Int = LocationDefaults.DEFAULT_PROXIMITY_RADIUS_METERS,
    val qrLocationUpdatedAt: Long? = null
)

/**
 * Alarm schedule belonging to a specific user account.
 * [repeatDaysMask] uses bits 0..6 for Mon..Sun (0 = one-shot).
 * [skipDateKey] ("YYYY-MM-DD") skips ringing on that single date (from Midnight check-up "No").
 * [normalFallbackDateKey] ("YYYY-MM-DD") disables QR enforcement and rings as a normal dismissable
 * alarm on that single date (from T-10m pre-alarm away check).
 */
data class AlarmItem(
    val id: Long = 0L,
    val userId: String,
    val label: String,
    val hour: Int,
    val minute: Int,
    val repeatDaysMask: Int = 0,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val skipDateKey: String? = null,
    val normalFallbackDateKey: String? = null
) {
    fun formattedTime(): String = String.format("%02d:%02d", hour, minute)
}

/**
 * Persistent ringing lock state. While [isRinging] is true, ALL alarm creation/editing/toggling,
 * QR regeneration, home location edits, and account switching/logout MUST be strictly blocked.
 * When [isNormalFallback] is true, the T-10m away check downgraded this occurrence to a normal
 * dismissable alarm (no QR/shmup required).
 */
data class RingingLockState(
    val isRinging: Boolean = false,
    val alarmId: Long? = null,
    val userId: String? = null,
    val alarmLabel: String? = null,
    val triggeredAt: Long? = null,
    val isNormalFallback: Boolean = false
)

/**
 * Ephemeral in-memory GPS reading. Never persisted to SQLite, logs, notifications, or UI.
 */
data class GeoPoint(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val isMock: Boolean = false
)

enum class LocationCheckKind {
    MIDNIGHT,
    PRE_ALARM_10M
}

sealed class LocationCheckOutcome {
    data object AtHome : LocationCheckOutcome()
    data class AwayTriggeredMidnightCheckup(
        val alarmId: Long,
        val alarmLabel: String,
        val alarmTimeText: String,
        val dateKey: String
    ) : LocationCheckOutcome()

    data class AwayTriggeredNormalFallback(
        val alarmId: Long,
        val alarmLabel: String,
        val dateKey: String
    ) : LocationCheckOutcome()

    data object NotConfigured : LocationCheckOutcome()
    data object NoUpcomingAlarm : LocationCheckOutcome()
    data object MockLocationRejected : LocationCheckOutcome()
    data object LowAccuracyIgnored : LocationCheckOutcome()
    data object DailyQuotaReached : LocationCheckOutcome()
}

/**
 * Persisted pending midnight check-up prompting the user to confirm whether they are heading
 * home for tomorrow's alarm or want to skip today's alarm.
 */
data class MidnightCheckupState(
    val isPending: Boolean = false,
    val userId: String? = null,
    val dateKey: String? = null,
    val alarmId: Long? = null,
    val alarmLabel: String? = null,
    val alarmTimeText: String? = null,
    val createdAt: Long? = null
)

/**
 * Transient, RAM-only one-time QR secret.
 * Behaves like an API secret key: displayed ONCE immediately after generation for PNG/PDF export,
 * NEVER stored in SQLite, SharedPreferences, or DataStore, and wiped once the reveal UI closes.
 */
data class OneTimeQrSecret(
    val userId: String,
    val username: String,
    val keyVersion: Int,
    val payload: String,
    val createdAt: Long
)

sealed class QrVerificationResult {
    data object Valid : QrVerificationResult()
    data class WrongAccount(val expectedUserId: String, val scannedUserId: String) : QrVerificationResult()
    data object RevokedOrInvalid : QrVerificationResult()
    data object MalformedQr : QrVerificationResult()
    data object NoActiveRingingAlarm : QrVerificationResult()
}

sealed class ExportResult {
    data class Success(
        val uriString: String,
        val displayPath: String,
        val mimeType: String
    ) : ExportResult()

    data class Error(val message: String) : ExportResult()
}

class RingingLockedException(
    message: String = "Action blocked while alarm is ringing. Scan your QR code or complete emergency unlock first."
) : IllegalStateException(message)

object RepeatDays {
    const val MON = 1 shl 0
    const val TUE = 1 shl 1
    const val WED = 1 shl 2
    const val THU = 1 shl 3
    const val FRI = 1 shl 4
    const val SAT = 1 shl 5
    const val SUN = 1 shl 6

    val orderedLabels = listOf(
        MON to "Mon",
        TUE to "Tue",
        WED to "Wed",
        THU to "Thu",
        FRI to "Fri",
        SAT to "Sat",
        SUN to "Sun"
    )

    fun formatSummary(mask: Int): String {
        if (mask == 0) return "Once"
        val all = MON or TUE or WED or THU or FRI or SAT or SUN
        if (mask == all) return "Every day"
        val weekdays = MON or TUE or WED or THU or FRI
        if (mask == weekdays) return "Weekdays"
        val weekends = SAT or SUN
        if (mask == weekends) return "Weekends"
        return orderedLabels.filter { (bit, _) -> (mask and bit) != 0 }.joinToString(", ") { it.second }
    }
}
