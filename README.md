# CarMode

A personal Android app. When the phone connects to the car's Bluetooth (`HandsFreeLink`), it
starts **Yandex Navigator** and **Yandex Music**. When the car is switched off and Bluetooth drops,
it pauses the music, closes Navigator and clears their cards from Recents.

Target device: Pixel 10 Pro, Android 17 (SDK 37), English UI. The app is installed with adb and is
not on Google Play. Package: `am.amsoft.carmode`.

## What happens

**Car connects** (`ACL_CONNECTED` for a device whose name contains the configured name):

| Music mode (setting) | Sequence |
|---|---|
| `background` (default) | +3 s open Navigator · +5 s press Play on Yandex Music's session (its screen never opens) |
| `off` | +3 s open Navigator |

**Car disconnects** (`ACL_DISCONNECTED`):
1. Pause music right away, so it does not carry on through the phone speaker.
2. Wait 5 s. A reconnect within that time cancels everything, which covers short Bluetooth drops.
3. Go Home, `killBackgroundProcesses(navi)`, then open Navigator's *App info* page and click
   **Force stop** → **OK**.
4. Open Recents and swipe away the cards of **Settings** (the App info page from step 3),
   **Yandex Navi** and **Yandex Music**. CarMode removes its own card with
   `AppTask.finishAndRemoveTask()`.
5. Go Home.

If the phone is locked at step 3, closing is deferred until `USER_PRESENT`, i.e. the next unlock.
Settings cannot be clicked over the keyguard.

## Design

- **Everything runs in an AccessibilityService** (`CarModeService`). This is deliberate:
  - an accessibility service is bound by the system and stays alive, so the app needs no launch
    before a drive, and swiping CarMode out of Recents does not stop it;
  - apps with a system-bound accessibility service are exempt from the background
    activity-start restrictions, so it can open Navigator from the background;
  - it is the only way without root to force-stop another app and to swipe Recents cards.
- The Bluetooth receiver is registered at runtime in `onServiceConnected` with **`RECEIVER_EXPORTED`**.
  `ACL_CONNECTED/DISCONNECTED` are sent by the Bluetooth app (uid 1002), not by the system, so a
  `RECEIVER_NOT_EXPORTED` receiver silently never gets them (that bug made the app react only to the
  test buttons). They are protected broadcasts, so other apps cannot fake them. The test actions have
  their own `RECEIVER_NOT_EXPORTED` receiver. Reading the device name needs the runtime permission
  `BLUETOOTH_CONNECT`.
- There are no AndroidX or other dependencies. The UI is plain `android.app.Activity` built in code.
- Settings live in SharedPreferences `carmode` (`Prefs.kt`): `device`, `musicMode` (`background` or
  `off`; the removed `open` mode reads as `background`), `close`, and
  `log`, the last 40 events shown on the main screen.

## Android 17 gotchas (learned the hard way)

- **Settings and the Recents carousel are Jetpack Compose.** `findAccessibilityNodeInfosByText()`
  returns **nothing** on them, and they do not reliably send accessibility events. The service
  therefore **polls every 400 ms** (`tick`) and **walks the node tree manually** (`findByText`,
  `findCard`). Do not "simplify" this back to `findAccessibilityNodeInfosByText` or event-driven
  logic.
- In Settings, the "Force stop" label is a non-clickable `TextView`. Its clickable parent is what
  gets clicked (`clickable()`). The confirm button is `android:id/button1` ("OK").
- Recents cards are `com.google.android.apps.nexuslauncher:id/snapshot` nodes. Their
  `contentDescription` starts with the app label ("Yandex Navi", "Yandex Music", "Settings").
  Newest cards sit in the middle and older ones to the left. Scrolling picks its direction by
  whether the card gets closer to the screen centre. A swipe is sent only once the card's bounds
  are stable, because a card still sliding ignores the gesture. Swipes are retried up to 3 times.
  Scrolling stops after 3 tries when the card is absent, so the service never wanders through
  Recents.
- **Starting Yandex Music in the background.** Its `MusicBrowserService` rejects third-party
  clients (allow-list for Android Auto and similar), its `MediaSessionService` is not exported, and
  when it is idle the system media key `KEYCODE_MEDIA_PLAY` lands in its no-op
  `DebugMediaButtonReceiver`. What works is `MediaController.transportControls.play()` on its
  active session (tag `androidx.media3.session.id.`), obtained with
  `MediaSessionManager.getActiveSessions()`. That needs **notification access** for the empty
  `MediaListener` service (step 4 in the app). If Music has no session (its process is dead),
  `playMusic()` logs it and falls back to the system key. Use `PLAY`/`PAUSE`, never `PLAY_PAUSE`:
  those two are idempotent. Shell check: `(echo play; sleep 5; echo q) | adb shell cmd media_session
  monitor androidx.media3.session.id.`
- **Force-stopping CarMode itself** (`am force-stop`, or *Force stop* in its App info) unbinds the
  accessibility service, and it does **not** come back by itself. A plain process kill or crash is
  fine: the system rebinds. To re-enable it from adb, see below.
- Each `adb install` of an app outside the Store triggers Play Protect's "Send app for security
  check" dialog on the phone. That is expected during development.

## Build, install, test

```bash
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Toolchain: Gradle 8.12, AGP 8.9.1, Kotlin 2.1.0, compileSdk/targetSdk 35, minSdk 31, debug signing.

First-time setup on a phone (the in-app screen also walks the user through it):

```bash
adb shell pm grant am.amsoft.carmode android.permission.BLUETOOTH_CONNECT
adb shell settings put secure enabled_accessibility_services am.amsoft.carmode/am.amsoft.carmode.CarModeService
adb shell settings put secure accessibility_enabled 1
adb shell cmd notification allow_listener am.amsoft.carmode/am.amsoft.carmode.MediaListener
```

The second command **replaces** the list of enabled accessibility services. Read it first with
`settings get` and append, if others are enabled.

Simulating the car without a car. Use `-f 0x10008000` (NEW_TASK|CLEAR_TASK): if CarMode is already
on screen, Android 17 hands the intent to the open activity without a new `onCreate`, and the test
is ignored.

```bash
adb shell am start -f 0x10008000 -n am.amsoft.carmode/.MainActivity --es test connect
adb shell am start -f 0x10008000 -n am.amsoft.carmode/.MainActivity --es test disconnect
adb logcat -s CarMode        # every step is logged, and also shown in the app's log panel
```

Useful checks: `adb shell pidof ru.yandex.yandexnavi` (empty means Navigator is stopped),
`adb shell dumpsys activity recents | grep 'Recent #'`,
`adb shell dumpsys media_session | grep -A12 package=ru.yandex.music | grep state=`,
`adb shell dumpsys accessibility | grep 'Bound services'`.

## Files

- `app/src/main/java/am/amsoft/carmode/CarModeService.kt`: all of the behaviour (Bluetooth,
  launching, music, force stop, Recents cleanup).
- `app/src/main/java/am/amsoft/carmode/MainActivity.kt`: setup and status screen, settings, test
  buttons, log.
- `app/src/main/java/am/amsoft/carmode/MediaListener.kt`: empty notification listener; it only
  exists so notification access can be granted for media session control.
- `app/src/main/java/am/amsoft/carmode/Prefs.kt`: settings, package names and the event log.
- `app/src/main/res/xml/accessibility_config.xml`: service capabilities (window content, gestures).

## Ideas not done yet

- Spotify as an alternative music app (the user asked for it as a next step).
