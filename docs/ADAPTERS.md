# Optional adapters (lane A2, package `com.mominc.alarm2048.extra`)

Every adapter is optional and best effort. None can block, replace or delay the 2048 win/loss exits, the emergency stop, or ringing: all calls are try/catch-wrapped and the webhook runs on its own thread. With `Extras.host == null` every surface shows a disconnected/unavailable state.

## What A1 / the integrator must call

1. **Create the identical `extra/ExtrasHost.kt`** (contract text; this branch has it) and implement `ExtrasHost`.
2. **At process start** (Application or first component): `Extras.host = <impl>`; then `ExtrasOutputs.refresh(ctx)` (publishes shortcuts, refreshes widget/tile).
3. **Alarm session** (RingService/Engine, wherever a stage is entered or the occurrence ends):
   - `ExtrasOutputs.onStage(ctx, occId, stage)` each time an occurrence enters stage 1..4 (idempotent per occId+stage; fires webhook once per pair, shows overlay if enabled).
   - `ExtrasOutputs.onIdle(ctx)` when no occurrence is active any more (removes overlay, refreshes widget/tile).
   - `ExtrasOutputs.refresh(ctx)` after reminders are saved/removed/enabled, so the widget's next time updates.
   - `ExtraShortcuts.showQuick(ctx)` after the person confirms a profile (quick 10/30/60 shortcuts reappear).
4. **Host behaviour the adapters rely on**
   - `next`/`active`: no titles. Stage 1..4 (the widget clamps).
   - `checkIn(ctx, occId, kind, proof)`: compare `proof` with `challengeFor(...).nfc` (kind `nfc`) or `.code` (kind `qr`) using `Enroll.same(a, b)`; for kind `motion` the proof is `shake:N` (N >= 10) or `steps:N` (accept when N >= `challenge.steps`). On accept, end the occurrence as outcome `checkin`; return false otherwise. Only accept if that reminder selected that `challenge.extra`.
   - `createQuick` returns null when there is no confirmed profile; the tap then hides the quick shortcuts and just opens the app.
   - `openApp(ctx, occId)`: must work from a non-activity context (the overlay/tile/widget call it) so use `FLAG_ACTIVITY_NEW_TASK`.
5. **Bridge**: route web messages `extras.*` from the trusted frame to `ExtrasBridge.call(ctx, op, argsJson)` (returns JSON `{ok:true,...}` / `{ok:false,error}`); never expose arbitrary intents.
6. **Capabilities**: merge `ExtrasCaps.states(ctx)` (map capId -> (state, reason)) into the adapter's `capabilities()` for qr, nfc, motion, widget, tile, overlay, webhook, watch.
7. **Manifest/gradle** blocks already exist (`extras-perms`, `extras`, `extras` in build.gradle.kts). Merging is a clean append inside `<application>`.

## Bridge ops (web adapter `request`/`save` plumbing)

| op | args | result |
|---|---|---|
| `extras.caps` | - | `{ok, caps:{qr:{state,reason},...}}` |
| `extras.enroll` | `{kind:'nfc'\|'qr'\|'motion', steps?}` | opens the foreground screen (`ok`); NFC/QR store a hash only |
| `extras.enrolled` | `{kind}` | `{ok, hash}` read-and-clear; store as `challenge.nfc` / `challenge.code`. Call on `visibilitychange`/`onResume` after enroll. null = not enrolled (cancelled) |
| `extras.verify` | `{kind, occId, steps?}` | opens the screen; the screen calls `host.checkIn` itself |
| `extras.overlay.request` | - | opens the system "draw over other apps" screen for this app only |
| `extras.overlay.set` | `{on}` | `{ok}` or `{ok:false,error:'permission'}` when on without the grant |
| `extras.webhook.set` | `{url, token?}` (empty url clears) | `{ok}` or `{error: not_https\|ip_literal\|local_name\|userinfo\|single_label\|no_host\|bad_url}` |
| `extras.webhook.get` | - | `{url, hasToken, last}` (`last`: `ok:200` / `fail:<reason>` / null; token never returned) |
| `extras.webhook.test` | - | `{ok}`; result lands in `last` (poll `get`/`caps`) |
| `extras.refresh` | - | refreshes widget/tile/shortcuts |

Motion has nothing to enroll except the step target (`challenge.steps`, chosen in the reminder). `extras.enroll {kind:'motion'}` just demonstrates the sensor works on this phone.

## Behaviour notes
- **Widget**: stage face (`stage_face_1..4` drawables, the four existing images) + next/active due digits; tap -> `ExtraOpenActivity` -> `host.openApp(active occId)`. Added by the user from the launcher; `widget` cap = active only when an instance exists.
- **Tile**: ACTIVE with label `Stage N` while an occurrence runs, else the next time digits; tap opens the app only. No Settings-off path. `tile` cap is active once the system has bound it (flag set in `onTileAdded/onStartListening`).
- **Shortcuts**: all dynamic (static XML needs a `meta-data` on the launcher alias, outside this lane). `New reminder` and `Open board` both call `openApp`; quick 10/30/60 call `createQuick`.
- **NFC**: reader mode, UID + cached NDEF payload hashed (`sha256("mom2048|nfc|uid\0ndef")`); nothing written to the tag. Tags with a random UID and no NDEF will never re-match: enrol a tag with an NDEF record.
- **QR**: CameraX preview + ZXing `MultiFormatReader` (TRY_HARDER), `CAMERA` requested on the scan screen only. A scan is not proof the task was done.
- **Overlay**: 56 dp face, only while an occurrence is active, enabled AND granted. It lives as long as the process (no own service): if the process is killed it disappears until the next `onStage`.
- **Webhook**: POST `{occId, stage, dueAt}` JSON, optional `Authorization: Bearer`, https only, 5 s connect/read, no redirects, IP literals/localhost/private names rejected up front and resolved addresses re-checked before connecting. Token is stored in app-private SharedPreferences (not encrypted).
- **Watch**: no native companion. Phone notifications bridge to Wear OS automatically; cap reports `available` (Wear app present, pairing unverified) or `disconnected`.
- **Smart-home**: covered by the webhook (point it at Home Assistant's webhook endpoint); no separate adapter.

## Dependencies (pinned, all Apache-2.0)
`com.google.zxing:core:3.5.3`, `androidx.camera:camera-camera2|camera-lifecycle|camera-view:1.4.2`, `androidx.activity:activity:1.9.3`.
