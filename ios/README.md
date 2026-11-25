# ADHD for iPhone (AlarmKit, iOS 26+)

Reviewable SwiftUI source for the native iPhone edition of **ADHD — Alarm for the Distracted, Hungry & Disorganized**.
It exists because a web/PWA reminder cannot play a custom horn on a locked iPhone; AlarmKit can (through Silent and Focus).

> **Status: source only. Nothing here has been compiled or run.** It was written on a Windows PC with no Mac, Xcode or Swift toolchain.
> Treat every `// VERIFY:` mark as an unconfirmed API detail (list at the bottom). Do not call this shipped until the device checklist passes.

## What is in here

| Path | What |
| --- | --- |
| `project.yml` | XcodeGen spec (no `.pbxproj` in git). App "ADHD", bundle id placeholder `com.mominc.adhd`, iOS 26.0 target |
| `ADHD/Info.plist` | includes `NSAlarmKitUsageDescription` |
| `ADHDCore/` | Swift package: **pure** state machine (`Core`), session tokens. No AlarmKit/UIKit. Has the unit tests |
| `ADHD/` | App: `AlarmKitAdapter`, `Intents`, `Engine` (serialised actor), `StateStore`, `SoundCatalog`, `Bridge`, `SetupView`, `ADHDApp` |
| `sync-web.py` | copies the Android app's `app/src/main/assets/web` (mini-computer + 2048 board) into `ios/Web/` (git-ignored) |
| `convert-sounds.py` | converts the 4 intense sounds to 16-bit PCM WAV in `Sounds/` + writes `sounds-manifest.json` (sha256, length, asset version) |
| `Sounds/` | the 4 converted files (Air Horn, Train Horn, Industrial Buzzer, Crash Alarm; 5.6–7.4 s) |
| `state-fixtures.json` | language-neutral transition rules (mirrors the Android Core tests) |
| `check-fixtures.py` | reference model for the fixture; runs anywhere: `python check-fixtures.py` |

## Build on a Mac

1. Xcode 26 (iOS 26 SDK), `brew install xcodegen`.
2. `cd ios`
3. `python3 sync-web.py` — required before every build (the web assets are not duplicated in git). `python3 convert-sounds.py --src <dir>` only if the sounds change (needs ffmpeg).
4. `xcodegen generate` → `ADHD.xcodeproj`.
5. Open it, set **Signing & Capabilities → Team**, change the bundle id from the `com.mominc.adhd` placeholder to one you own.
6. Run on a **real iPhone on iOS 26** (AlarmKit does not work meaningfully in the simulator). Allow the alarm permission from the setup flow.
7. Unit tests (no simulator, no signing): `cd ios/ADHDCore && swift test`.

## How it behaves

- **Container:** a `WKWebView` loads the bundled web app from a custom scheme, `adhd-app://bundle/` (no `file://`, no network). Navigation away is cancelled.
- **Bridge:** the web app is unchanged. A document-start user script gives it the same `window.MomAlarmNative.postMessage / onmessage` contract as Android. Native accepts messages **only from the main frame of `adhd-app://bundle`**, and `persist / solved / lost` need **occurrence id + board id + a native-issued session token** (tokens are re-issued by every `context`). A board win counts only if `tier >= 12` (the 2048 tile); a raw tier is never compared with 2048.
- **Setup is native.** The web "Set alarm" button opens the SwiftUI setup sheet instead. The picker is **intense-only** (4 sounds, no gentle option), has **no preselection** for a new alarm, and previews only on tap (stoppable). Every new alarm or change goes to a review screen and nothing is scheduled until **Arm this alarm**. Follow-ups are an explicit opt-in (default off).
- **Sound validation before arming:** the chosen WAV is read in full, its sha256 and length are checked against `sounds-manifest.json` (pinned by sound id + asset version). If anything fails, the alarm stays **unarmed** and the reason is shown. A different sound is never substituted.
- **Scheduling:** `AlarmManager.requestAuthorization()` is called from the setup action only. The main alarm is a weekly `Alarm.Schedule.relative` alarm (survives without the app running). Follow-ups (+30/90/180/300 s) are one-shot `.fixed` alarms **pre-planned for the next due time** (the app cannot run code at fire time), topped up whenever the app, a Stop, or Open challenge runs. Revoked authorization, scheduling failure and `AlarmError.maximumLimitReached` all end in "NOT armed" with the reason; no numeric quota is assumed.
- **State (same semantics as plan B3):** `Occurrence` (PENDING/ACTIVE/COMPLETED/CANCELLED/MISSED) is separate from `AlertSession` (READY/ALERTING/ACKNOWLEDGED/SILENCED), persisted in `Application Support/adhd-state.json` (readable after first unlock).
  - System **Stop** → `SILENCED`, task stays incomplete, that occurrence's follow-ups are cancelled, future weekly occurrences stay. A silenced campaign is never revived by Open challenge.
  - **Open challenge** (secondary button, `.custom` behaviour, carries the alarm id → occurrence) → `ACKNOWLEDGED`; remaining follow-ups slide so none fires within 60 s.
  - Dismissal, tapping, closing or opening the app **never completes** anything. Only a genuine board solve completes it and cancels the follow-ups. Losing starts a new board for the same occurrence.
  - Arming after today's time has passed does not activate today's occurrence (AlarmKit will not fire it).
- **No countdown/snooze presentation is used, so no Live Activity / widget extension is included.** Apple's AlarmKit sample states a widget extension is expected only "if an app supports a countdown presentation". If the device test shows alarms being dismissed or not alerting without one, add a minimal WidgetKit extension that implements the alarm Live Activity; that is the only reason to add it.
- Native iPhone alarm vibration stays system-controlled. Tandem notices are not offered on this edition.

## Known gaps (by design, ponytail ceilings)

- Follow-up ladder ends at 300 s (no 5-minute repeat tail); each follow-up is a separate AlarmKit alarm, so the real quota matters (see test 6).
- If the user never opens the app, the next occurrence's follow-ups are planned only when a Stop / Open challenge / launch runs. The weekly main alarm itself always fires.
- The web copy still says "Repeats daily … Notifications are blocked" (Android wording). Web lane owns that text.
- No App Icon / App Store metadata yet.

## Release gates (all still open)

1. **Mac + Xcode 26** to generate and compile this (first compile will surface the `VERIFY` items).
2. **Apple Developer signing** (team, real bundle id, AlarmKit needs a signed device build).
3. **A real iPhone on iOS 26+** for every device test below.
4. **TestFlight / App Store distribution**, review of the `NSAlarmKitUsageDescription` text, icon and privacy answers.

## Device test checklist (plan §8.2, native iPhone)

1. Arm with each of the four sounds: the **custom** sound plays on the locked phone (not the default alarm tone).
2. Airplane mode: the schedule still fires (offline).
3. **Silent switch on** and **Focus on**: the alarm still alerts.
4. Press **Stop** in the system alarm UI: sound stops; the occurrence shows incomplete (re-open the app: the board is still there); **no follow-up alarm fires** for that occurrence; the **next day's alarm still fires**. Kill the app first and repeat (Stop must work from a cold launch).
5. Press **Open challenge**: the app opens on **that occurrence's board** (check the occurrence id after an intervening alarm); a follow-up does not fire inside the next 60 s.
6. Arm with follow-ups on: all 5 alarms are accepted; then try to exceed the OS limit and confirm the "NOT armed … limit" message (no silent partial arming).
7. Deny permission (or revoke in Settings after arming): the app shows NOT armed, nothing fires, setup explains how to recover.
8. Corrupt/missing sound file (delete a WAV from a debug build): arming refuses with the reason, previous state unchanged, no substitute sound.
9. Solve the board with a genuine tier-12 merge: occurrence completes, remaining follow-ups cancelled, tomorrow still scheduled. Dismiss/tap/close without solving: nothing completes.
10. Reboot, change time zone, cross a DST change: next alarm lands on the new local time; no duplicate occurrence.
11. Web assets load under `adhd-app://` (ES modules, importmap, `console.glb` fetch) and the 3D computer renders.
12. Confirm no countdown/paused UI shows anywhere and alarms alert reliably without a widget extension.

## `// VERIFY:` marks (unconfirmed against a compiler)

Confirmed from Apple's docs (developer.apple.com/documentation/alarmkit, JSON endpoint): `AlarmManager.shared`, `requestAuthorization() async throws -> AuthorizationState` (`.authorized/.denied/.notDetermined`), `schedule(id:configuration:) async throws`, `cancel(id:)`, `stop(id:)`, `alarms`, `AlarmConfiguration.alarm(schedule:attributes:stopIntent:secondaryIntent:sound:)` (iOS 26.0), `Alarm.Schedule.fixed(Date)` / `.relative(.init(time:repeats:))`, `AlarmPresentation.Alert(title:secondaryButton:secondaryButtonBehavior:)` (iOS 26.1; the `stopButton:` init is the 26.0 one, deprecated in 26.1), `SecondaryButtonBehavior.custom`, `AlarmMetadata: Codable, Hashable, Sendable`, `AlarmError.maximumLimitReached`. Still marked in code:

- `AlarmKitAdapter.swift`: `import ActivityKit` for `AlertConfiguration.AlertSound`; `.named(_:)` file lookup (main bundle vs `Library/Sounds`); `AlarmManager.authorizationState` as a sync property; `AlarmButton(text:textColor:systemImageName:)` argument labels; the iOS 26.0 `stopButton:` text; `maximumLimitReached` as the only documented error case; `alarms` as a throwing property; `cancel(id:)` / `stop(id:)` as sync throwing.
- `Intents.swift`: `static let openAppWhenRun` satisfying the `AppIntent` requirement.
- `Bridge.swift`: `securityOrigin.protocol/host` values for a custom scheme; the async `WKScriptMessageHandlerWithReply` signature; ES-module/`fetch` loading from a `WKURLSchemeHandler`.
- `project.yml`: Swift 5 language mode chosen to avoid Swift 6 strict-concurrency errors in the first compile.
