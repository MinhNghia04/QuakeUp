package com.qrwake.app.domain.model

/**
 * Public user metadata. Password hashes and QR secret hashes NEVER leave the data/security layer.
 */
data class UserAccount(
    val id: String,
    val username: String,
    val qrKeyVersion: Int,
    val qrCreatedAt: Long?,
    val hasActiveQr: Boolean,
    val createdAt: Long
)

/**
 * Alarm schedule belonging to a specific user account.
 * [repeatDaysMask] uses bits 0..6 for Mon..Sun (0 = one-shot).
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
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun formattedTime(): String = String.format("%02d:%02d", hour, minute)
}

/**
 * Persistent ringing lock state. While [isRinging] is true, ALL alarm creation/editing/toggling,
 * QR regeneration, and account switching/logout MUST be strictly blocked.
 */
data class RingingLockState(
    val isRinging: Boolean = false,
    val alarmId: Long? = null,
    val userId: String? = null,
    val alarmLabel: String? = null,
    val triggeredAt: Long? = null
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
