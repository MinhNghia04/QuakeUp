# QuakeUp

An offline-first native Android (Kotlin + Jetpack Compose) alarm clock that won't stop ringing until you physically get out of bed and scan your printed, account-bound one-time QR key — with a 60-second Shoot 'em Up emergency unlock if you ever lose your printed QR.

## Core Features

- **Account-Bound QR Keys:** Local multi-user accounts (`PBKDF2WithHmacSHA256`). Each QR payload (`qrwake://v1?u=<userId>&v=<version>&s=<secret>`) is bound to its owning account; another user's QR cannot silence your alarm.
- **One-Time API-Secret Behavior:** Generating a new QR immediately revokes all previous QR keys and displays the new QR **once** (with `FLAG_SECURE`). Only the salted SHA-256 hash is stored in Room SQLite — never the plaintext secret.
- **Printable Exports:** Export your QR key as a high-res **PNG card** (`Pictures/QuakeUp/`) or **A4 PDF wall poster** (`Downloads/QuakeUp/`), plus Android Share Sheet support.
- **Strict Ringing Lock:** Create, edit, toggle, or delete alarms anytime when idle. Once an alarm starts ringing, all alarm/QR/account mutations and Back navigation are locked until you scan your valid QR key (or pass emergency unlock).
- **Encrypted QR Home Location Check-Up (2x/Day, Zero Network):**
  - Save your QR home location with a tight proximity radius (**25m default**, selectable `15m / 25m / 35m / 50m`) protected by account password + hardware-backed **Android Keystore AES-256-GCM** encryption (`userId`-bound AAD).
  - Strictly air-gapped: `INTERNET` and `ACCESS_NETWORK_STATE` permissions are explicitly removed from the final merged manifest (`tools:node="remove"`), zero coordinates are logged/displayed, backups are excluded, and Mock GPS is rejected.
  - Runs **at most 2 automatic on-device GPS checks/day**:
    1. **Midnight (`00:00`):** Sends a lockscreen-redacted push notification if you're away from home so you can confirm heading home (plays animated checkmark confirmation) or skip today's alarm.
    2. **10 minutes before next alarm:** If still away from home, downgrades that occurrence to **Normal Alarm Mode** (dismissable without QR scan).
- **Emergency Unlock (Lost QR):** Re-enter the ringing account's password and clear a ~60-second easy vertical Shoot 'em Up against the **Snooze Dreadnought** mini-boss (1-finger drag, auto-fire while touching screen, 60fps particle effects & Google Flow sprites).

## Build & Run (Android)

Requirements: JDK 17, Android SDK (`platforms;android-34`, `build-tools;34.0.0`).

```powershell
# Run all 30 unit tests
.\gradlew.bat testDebugUnitTest --no-daemon

# Build debug APK
.\gradlew.bat assembleDebug --no-daemon

# Install onto a USB-connected Android phone
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## Playtest the Mini-Game

- **On Android:** Open the **Account** tab (when no alarm is ringing) and tap **Playtest Emergency Shmup (Practice)**.
- **On PC Browser:** Open `playtest/shmup-playtest.html` directly in Chrome/Edge to playtest the exact 60-second wave/boss tuning and sprites with mouse or touch drag.
