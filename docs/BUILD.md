# Build and status

JDK `C:\myr5-work\world-bake\tools\jdk-21.0.12.1+1`, SDK `D:\Tools\Android` (local.properties: `sdk.dir=D\:\Tools\Android`).
Toolchain copied from little-boyfriend-live (AGP 9.3.2, Gradle 9.7.1, compile/target SDK 37, min 29); Gradle user home is the shared default.

    set JAVA_HOME=C:\myr5-work\world-bake\tools\jdk-21.0.12.1+1
    gradlew.bat --no-daemon testDebugUnitTest assembleDebug
    node --test test/board.test.mjs

Debug APK is signed with the Android debug key = QA build only. Release signing is UNRESOLVED (no confirmed policy/keystore); do not ship a
different identity silently. Package id `com.mominc.alarm2048` is the stable id.

## Sources reused (recorded revisions)
- Mini-computer: coach-run-hud-1029 @ 16618a6 `modules/rooms/reminders-computer.mjs` + `pod/rooms/console.glb`, three 0.169.0 (see header of `computer.js`).
- 2048 board: site repo @ 83fd46a1 `tv/games/goon/assets/index-gala-classic.js` GalaScene (see header of `board.js`). Logic only; flat DOM render, not the 3D Gala board.

## Behaviour contract
Daily at device-local time. Due -> occurrence ACTIVE -> notification now, then rolling notices every ~30 s (exact alarm, allow-while-idle),
max 3 visible + summary. Tap opens the board. Only a native-validated `solved` (token + occurrence + board + tier>=12 / value 2048) completes it.
No MediaPlayer, no foreground service, no Activity relaunch. Reboot / package update / clock change reconcile (credential-protected storage:
resumes at first unlock, no Direct Boot promise). Force Stop and uninstall are system overrides and cancel everything.

## Emulator evidence (API 35 Play image, swiftshader) 24 Nov 2026
Passed: 3D console renders with the screen projected; free-play swipes merge; daily alarm fired at the set minute; repeat notices ~30 s apart
(1001..1011 observed), tray kept to 3 + summary; real merge into tier 12 -> COMPLETED, tray cleared, menu shown; board restored from native
storage into the alarm board. Not an acceptance of the real-phone gate (Doze, locked screen, reboot, denied permissions, Recents, older Android,
Pixel sound/heads-up) -- all still TODO on a real phone. Emulator note: Play Protect force-stopped the sideloaded app until
`settings put global package_verifier_enable 0` (a Force Stop cancels alarms/notices, as documented).
