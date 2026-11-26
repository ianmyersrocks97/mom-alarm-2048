# Build and status - MOM's: 2048 Reminder 0.4.0 (versionCode 4)

0.4.0 (lane A1 + A2 merged): multi-reminder store (`Store.kt`, prefs `alarm2048v4`; 0.3.0's single schedule migrates on first run as reminder `daily`, old prefs untouched + backup key
`state_0_3_0_backup`), contract recurrence (`Recurrence.kt`), one audio arbiter, per-occurrence PendingIntent identities (`PIds`), outputs (`Outputs.kt`), capability registry (`Caps.kt`),
web bridge (`Bridge.kt`) + `assets/web/android-adapter.js`, Direct Boot (`DirectBoot.kt`), lane A2 adapters in `extra/` (see docs/ADAPTERS.md).
Settings UI = lane V's `ui/` copied into `assets/web/ui/`. **Re-sync + rebuild:**

    node tools/sync_ui.mjs D:/myr5-work/2048-web        # or the w/2048-visual worktree; copies apps/alarm/ui/* and stages.js
    set JAVA_HOME=C:\Tools\jdk-21 && gradlew.bat --no-daemon testDebugUnitTest assembleDebug
    copy appuild\outputspk\debugpp-debug.apk dist\moms-2048-reminder-0.4.0.apk   (then sha256sum > .sha256)

Android 17 audio hardening: systemExempted FGS + exact-alarm + USAGE_ALARM needs no mediaPlayback type (developer.android.com/about/versions/17/changes/bg-audio, WIU waived for exact-alarm
USAGE_ALARM audio). Observed on the API 35 emulator image: with the screen off the alarm FGS gets `AUDIOFOCUS_REQUEST_FAILED` (HardeningEnforcer) yet the USAGE_ALARM MediaPlayer is `started`, unmuted.

---

# Build and status — MOM's: 2048 Reminder (com.mominc.alarm2048) 0.3.0

Visible name **MOM's: 2048 Reminder** (application, activity, every launcher alias, in-app title; `MOM\'s:` escaped in strings.xml). 0.3.0 changes are in the
section below; the 0.2.0 contract after it still applies except where 0.3.0 says otherwise.

    python tools/gen_stage_art.py       # stage faces -> launcher (adaptive/legacy/round), notification large icons, in-app images
    gradlew.bat --no-daemon testDebugUnitTest assembleDebug   # output renamed to dist/moms-2048-reminder-0.3.0.apk (+ .sha256)

## 0.3.0 contract (supersedes the 0.2.0 text where it differs)
- **Stage art**, Ian's upload order, stage 1 = default: stage1 7636, stage2 7634, stage3 7635, stage4 7633 (`D:/outputs/moms-suite-1125/2048-stages/`). Resize/pad only.
- **Launcher**: four `activity-alias` entries targeting `AlarmActivity` (the class formerly `MainActivity`). `.MainActivity` is now the stage 1 alias, so the 0.2.0
  component name (and a pinned shortcut to it) survives the update; `.LauncherStage2..4` start disabled. `StageIcons.sync` enables the wanted alias first and then disables
  the others, and does nothing when the enabled set already matches (`StageIcons.plan`). The logo = highest unresolved stage across reminders, ties to the earliest due, stage 1 when none.
- **Escalation** is measured from the due time T0 (not from delivery): first alert at T0, then gaps of 5 min, 3 min, 1 min, then 30 s (alerts at 0, 300, 480, 540, 570, 600... s from T0), stage 4 from 540 s. One exact alarm per occurrence
  (`REPEAT`, same PendingIntent slot, so a re-schedule replaces it) re-armed to the next deadline; a late delivery posts ONE alert at the current stage; a duplicate for the same slot posts nothing.
  Each alert plays the chosen sound once (RingService, not looped, 20 s safety bound; a new play replaces the previous one, so plays never overlap).
  Notification: title `MOM's: 2048 Reminder`, body per stage, stage face as the large icon, small icon stays the monochrome system alarm glyph, `VISIBILITY_PRIVATE` with a label-free public version.
  Stage 4 adds "Play 2048" and "Reminder settings". There is no one-tap Stop; OS notification controls still work.
- **Opt-in**: the existing "Arm this alarm" confirmation is the opt-in, specifically its **Repeated follow-ups** choice (now labelled "Escalating alerts") together with a chosen sound.
  A 0.2.0 alarm armed with follow-ups on keeps escalating (now on the new timings). One armed with follow-ups OFF stays one notice, and a 0.1.0 migration (no sound) stays one notice:
  they declined or never gave consent, so they were not migrated into escalation. Intensity and the companion notice are gone (stored fields ignored).
- **Stopping**: a win (native re-checks the persisted board holds a 2048 tile) or a loss (native re-checks the persisted board is full AND no equal neighbours horizontally or vertically)
  dismisses THIS occurrence at any stage; no 2048 tile is required for a loss. Opening/tapping/swiping/restarting/abandoning does nothing. `Core.turnOff` refuses while an escalating
  occurrence is younger than T0+540 s (UI shows the countdown) and otherwise disables the reminder (revision bumped, scheduling cancelled, text kept, active occurrence ended as SETTINGS_OFF).
  Changing the reminder's TIME is locked the same way (`Applied.Locked`, checked before the confirmation dialog); from T0+540 s a saved new time ends the occurrence (TIME_CHANGED, revision
  bumped, queued repeats cancelled) and the reminder stays enabled at the new time.
  Emergency stop = hold ~3 s (native refuses < 2.5 s) in the game screen or Settings; ends the occurrence as EMERGENCY, never disables the reminder.
- **State per occurrence** (adapted names): reminderId = `sched.id`; occurrenceId = `occ.id`; dueAt = `occ.due`; stage = derived from T0 (`Core.stageAt`), last alerted slot in `ses.slot`;
  nextDeadline = `ses.nextAt`; enabled = `sched.enabled`; outcome = `occ.state` + `occ.reason` (WIN, LOSS, EMERGENCY, SETTINGS_OFF, MISSED_WHILE_OFF); stage 4 latch = stage derived from elapsed time,
  so it cannot be reset by reopening or restarting a game; revision token = `sched.rev` + `ses.generation`.
- **Open limits**: the app has ONE reminder (0.2.0's single daily alarm); the pure core is per-occurrence and tested with two independent reminders, but there is no reminder list UI.
  Deadlines use the wall clock (`setAlarmClock`/`setExactAndAllowWhileIdle`), so moving the device clock forward shortens the Settings-off lock; Android gives no 30 s guarantee under Doze.

JDK `C:\Tools\jdk-21` (the `C:\myr5-work\world-bake\tools\...` JDK named in 0.1.0 is gone), SDK `D:\Tools\Android` (local.properties: `sdk.dir=D\:\Tools\Android`).
Toolchain copied from little-boyfriend-live (AGP 9.3.2, Gradle 9.7.1, compile/target SDK 37, min 29); Gradle user home is the shared default.

    set JAVA_HOME=C:\Tools\jdk-21
    gradlew.bat --no-daemon testDebugUnitTest assembleDebug
    node --test test/board.test.mjs
    python tools/gen_sounds.py          # regenerates res/raw/*.ogg + C:/adhd-work/sounds (.mp3 + .ogg)

Result: `dist/ADHD-0.2.0-debug.apk` (+ `.sha256`). versionCode 2, versionName 0.2.0. Signed with the Android **debug** key, the SAME key as 0.1.0
(`apksigner verify --print-certs`: SHA-256 `8cd664e6...aefa753` on both), so it installs over 0.1.0 as an update and keeps the saved alarm.
Release signing is still UNRESOLVED (no confirmed policy/keystore); do not ship a different identity silently. Package id is the stable id.

## Sources reused (recorded revisions)
- Mini-computer: coach-run-hud-1029 @ 16618a6 `modules/rooms/reminders-computer.mjs` + `pod/rooms/console.glb`, three 0.169.0 (see header of `computer.js`).
- 2048 board: site repo @ 83fd46a1 `tv/games/goon/assets/index-gala-classic.js` GalaScene (see header of `board.js`). Logic only; flat DOM render.
- Sounds: original, synthesized by `tools/gen_sounds.py` (numpy + ffmpeg). 4 loops, 5.6-7.4 s, silent at both ends, peak -1 dBFS (buzzer -2 dBFS pre-encode so the lossy encode does not overshoot).

## Behaviour contract (0.2.0)
**Records** (all in one native-owned JSON state, `Engine` is the only writer, one lock, persisted before any side effect):
- *Schedule*: time, daily recurrence, `rev` (kills old alarm intents; also bumped on clock changes), `cfgRev` (moves only when the person confirms), config (sound, intensity 1-3, follow-ups, vibration, tandem, full-screen, optional task), and the *Confirmation* saved with that `cfgRev`.
- *Occurrence* `PENDING / ACTIVE / COMPLETED / CANCELLED / MISSED`, with the config it fired with (later edits never touch a running occurrence), `puzzleSolved`, and a reason.
- *AlertSession* `READY / ALERTING / ACKNOWLEDGED / SILENCED`: stage slot, generation, visible notice ids, ack time, sound-on flag.
- *Delivery*: one row per notice attempt (id, time, stage, MAIN/TANDEM, platform result POSTED/BLOCKED, `dismissedAt`), last 24 kept.

**Completion.** Dismissing, tapping, opening, Home, or a renderer restart NEVER completes. `deleteIntent` only records `dismissedAt`.
A native-validated `solved` (token + occurrence + board + tier >= 12 and value 2048; a raw tier is never compared with 2048) completes an unlabelled alarm (reason PUZZLE).
With a task label the merge only sets `puzzleSolved`; the occurrence stays ACTIVE until an explicit **Task done** (reason TASK_DONE). No legal moves = new board, same occurrence.
Free-play wins never reach native completion. **Stop** (notification action, ring notification, in-app two-tap) ends that campaign as CANCELLED / SILENCED (incomplete) with no restart, not even after boot; tomorrow's occurrence is untouched.
Every delayed callback (repeat, tandem, ring start) rereads persisted state and the generation first, so a stale one after completion/stop/boot posts and plays nothing.

**Arm this alarm (B2).** Setup lives in the mini-computer screen (scrolls inside it): time, optional task, a sound picker with exactly Air Horn / Train Horn / Industrial Buzzer / Crash Alarm and **no preselected sound** (an alarm migrated from 0.1.0 also starts unselected), tap-to-preview with stop, separate checkboxes for follow-ups, companion notice, vibration, full-screen. The final **"Arm this alarm"** summary is a *native dialog* (the 3D screen is too small for a nine-line summary, and the dialog cannot be spoofed by the web layer): Back changes nothing. Any change to time, sound, intensity, follow-ups, vibration, tandem, full-screen or task needs it (`Core.apply` refuses without a confirmation); an unchanged draft is a no-op; the confirmation is saved with the new `cfgRev`.
A 0.1.0 alarm keeps firing exactly as before (silent rolling notices, no sound) until the person reviews and arms it.

**Escalation (B4).** Slots at 0 / 30 / 90 / 180 / 300 s after the occurrence goes ACTIVE, then every ~30 s while the follow-up chain lives. Stage comes from elapsed time, so a late (Doze) callback skips ahead instead of replaying. Copy: "MOM Inc. needs you awake" -> "Still waiting for your check-off" -> "That was quick. Confirm you're actually done" -> "MOM has not received the paperwork". Follow-ups off = one notice only. Intensity 1 stops after the 90 s stage, 2 after the 300 s plateau, 3 keeps going. Opt-in tandem = one companion notice 3 s after a stage's main notice, one pair per stage (stages 0-4), no second sound. Tray cap stays 3 + summary. After an acknowledgement (first touch on the alarm screen, notification tap, or a real board move) the sound stops and follow-ups wait a 60 s engagement window; board moves keep extending it; then they resume if the occurrence is unfinished.

**Ringing (section 6).** Daily alarm = `setAlarmClock()` (exact-alarm checked, `canScheduleExactAlarms()` on API 31+). At the first notice a `systemExempted` foreground service (`RingService`) plays ONE looped `USAGE_ALARM` MediaPlayer (the chosen raw sound, bundled fallback `adhd_air_horn` if it is missing/unreadable), 5 min safety stop (notices continue; a post-ack follow-up re-rings for up to 60 s). API 34+ rechecks exact-alarm eligibility before starting it; failure degrades to notices. It never forces device volume. Vibration only when chosen (alarm usage). Optional full-screen intent only when chosen and `canUseFullScreenIntent()` (API 34+; the UI links to the special-access screen); a full-screen launch alone does not acknowledge. `POST_NOTIFICATIONS`, exact-alarm and full-screen status are shown in the setup screen.
Boot / package update / clock change reconcile: schedules and notices are restored, the campaign gets a NEW generation, and **audio is never started at boot**. A due time missed while the device was off fires once if it is <= 2 h late, otherwise it is recorded MISSED and not rung.
Channels are stable and never recreated: `adhd_notice` (default sound, vibration off) and `adhd_ring` (silent; sound comes from the session). 0.1.0's `alarm` channel (vibrating) is left alone and no longer used.
Force Stop and uninstall are system overrides and cancel everything (not defeated). Active-apps Stop ends the service and audio and leaves the daily alarm scheduled.

## Verified here (24-25 Nov 2026, no device)
- `gradlew.bat --no-daemon testDebugUnitTest assembleDebug` pass; 39 JVM tests (state machine: dismiss != complete, stop -> no restart incl. after boot, free-play win != complete, stale callback after completion/stop posts nothing, stage times, tandem pair cap, three-visible cap, confirmation required for every config change, ack/engagement window, boot never rings, MISSED, v1 -> v2 migration).
- `node --test test/board.test.mjs` pass (11).
- Setup flow rendered in headless Chromium (WebGL on, dev stub): no preselection, Review disabled until a sound is chosen, armed state repaint, scroll inside the projected screen. Evidence `C:/adhd-work/evidence/android/`.

## Open phone gates (NOT proven; the conductor drives a device)
Ring audible on a locked screen under Doze with USAGE_ALARM (Android 17 / target 37); systemExempted start from the exact-alarm broadcast on API 34+; full-screen launch over keyguard + grant screen; alarm stream volume 0 / DND / mute behaviour; vibration pattern; Stop from the notification and from the app; swipe-dismiss recorded; tandem pairs in a real tray (cooldown can swallow sounds); Active-apps Stop vs Force Stop; reboot mid-campaign; timezone/DST; 0.1.0 -> 0.2.0 in-place update keeping the saved alarm; native dialog on small screens; typing the task label in the projected screen; denied notifications / exact alarm.
Emulator note from 0.1.0: Play Protect can force-stop a sideloaded app until `settings put global package_verifier_enable 0` (a Force Stop cancels alarms).
