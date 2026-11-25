# Build and status — ADHD (com.mominc.alarm2048) 0.2.0

Visible name **ADHD**; long name "ADHD — Alarm for the Distracted, Hungry & Disorganized" appears in the menu, notices and the Arm dialog (the launcher label has to stay short).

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
