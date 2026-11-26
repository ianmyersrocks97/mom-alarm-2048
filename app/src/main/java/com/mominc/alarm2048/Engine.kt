package com.mominc.alarm2048

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

sealed class SaveRes {
  data class Ok(val def: JSONObject) : SaveRes()
  data class Bad(val field: String) : SaveRes()
  data class Locked(val remainingMs: Long) : SaveRes()
}

/** What the ring service needs, re-derived from persisted state at start (a stale start plays nothing). */
data class RingPlan(val spec: OutSpec, val full: Boolean, val maxMs: Long, val rem: String, val occ: String)

/**
 * Android glue around [Core]. Every transition runs load -> pure change -> save -> side effect under ONE lock, so a late callback can never post
 * after a solve / stop has cancelled the occurrence. Each reminder owns its own [State] inside the [Store]; [RingService] owns the ONE sound session
 * and [Arbiter] decides which occurrence it plays for.
 */
object Engine {
  const val ACTION_DAILY = "com.mominc.alarm2048.DAILY"
  const val ACTION_REPEAT = "com.mominc.alarm2048.REPEAT"
  const val ACTION_DISMISSED = "com.mominc.alarm2048.DISMISSED"
  const val EXTRA_OCC = "occ"
  const val EXTRA_REM = "rem"
  const val EXTRA_FULL = "full"
  const val EXTRA_SETTINGS = "settings"
  const val LEGACY_REM = "daily"
  /** Set by the stage-4 "Reminder settings" action; the web layer reads and clears it with its next context. */
  @Volatile var wantSettings = false
  private const val PREFS = "alarm2048v4"
  private const val KEY = "store"
  private const val OLD_PREFS = "alarm2048"
  private const val OLD_KEY = "state"
  private const val BACKUP_KEY = "state_0_3_0_backup"
  // Stable channel ids. Never delete/recreate them: sound, importance and vibration are the user's once created.
  const val CH_NOTICE = "adhd_notice" // default sound: only used when the alarm sound session cannot start
  const val CH_RING = "adhd_ring" // silent: the alert's sound comes from RingService
  private const val GROUP = "mom-alarm-2048"
  const val SUMMARY_ID = 999
  const val RING_ID = 998
  private val lock = Any()
  val tokens = Tokens()

  private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  fun now() = System.currentTimeMillis()
  private fun device() = ZoneId.systemDefault()
  private fun zoneOf(e: Entry) = Recurrence.zoneOf(e.live?.optJSONObject("tz") ?: e.def.optJSONObject("tz"), device())

  /** Load (and on first run migrate 0.3.0's single schedule, keeping a backup of the old prefs). */
  fun load(c: Context): Store = synchronized(lock) {
    val p = prefs(c)
    Store.fromJson(p.getString(KEY, null))?.let { return it }
    val old = c.applicationContext.getSharedPreferences(OLD_PREFS, Context.MODE_PRIVATE)
    val raw = old.getString(OLD_KEY, null)
    val s = if (raw == null) Store.EMPTY else Store.migrate(State.fromJson(raw))
    p.edit().putString(KEY, s.toJson()).apply { if (raw != null) putString(BACKUP_KEY, raw) }.commit()
    s
  }

  /** App-wide logo stage (0-based): highest unresolved stage across reminders, ties to the earliest due. */
  fun stage(s: Store, now: Long = now()) = Core.appStage(s.occs(), now)

  /** load -> f -> save -> effect, atomically. */
  fun <T> txn(c: Context, f: (Store) -> Pair<Store, T>, effect: (Store, Store, T) -> Unit = { _, _, _ -> }): T = synchronized(lock) {
    val old = load(c)
    val (new, r) = f(old)
    val a = new.toJson()
    if (a != old.toJson()) prefs(c).edit().putString(KEY, a).commit()
    effect(old, new, r)
    try { StageIcons.sync(c, stage(new)) } catch (e: Exception) { android.util.Log.w("MomAlarm", "launcher icon not switched: $e") }
    r
  }

  /** One reminder's transition. [recompute] = recalculate its next due afterwards (fire / save / enable / boot). */
  fun <T> mutate(c: Context, id: String, recompute: Boolean = false, f: (State) -> Pair<State, T>, effect: (Entry?, Entry?, T) -> Unit = { _, _, _ -> }): T =
    txn(c, { s ->
      val e = s.find(id) ?: return@txn s to f(State.EMPTY).second
      val (ns, r) = f(e.st)
      var ne = e.copy(st = ns)
      val o = ns.occ
      if (ns.active && o != null && ne.occDef?.optString("_occ") != o.id) ne = ne.copy(occDef = Rem.copy(ne.live ?: ne.def).put("_occ", o.id)) // the record as it was when this occurrence fired
      if (recompute) ne = Settle.reschedule(ne, now(), device())
      var out = s.replace(ne)
      Settle.ended(id, e.st, ne.st, now())?.let { out = out.addHistory(it) }
      out to r
    }) { old, new, r -> effect(old.find(id), new.find(id), r) }

  fun remOf(c: Context, occ: String?): String? = load(c).byOcc(occ)?.id

  // ---- capabilities used by scheduling ----------------------------------------------------------------------------
  fun am(c: Context) = c.getSystemService(AlarmManager::class.java)
  fun nm(c: Context) = c.getSystemService(NotificationManager::class.java)
  fun canExact(c: Context) = Build.VERSION.SDK_INT < 31 || am(c).canScheduleExactAlarms()
  fun canNotify(c: Context) =
    nm(c).areNotificationsEnabled() &&
      (Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
  /** Optional full-screen alarm: always allowed below API 34, a user-granted special access on 34+. */
  fun canFullScreen(c: Context) = Build.VERSION.SDK_INT < 34 || nm(c).canUseFullScreenIntent()

  // ---- scheduling (explicit component + unique data URI, immutable; the same call recreates the identity to cancel) --
  private fun pi(c: Context, action: String, uri: String, fill: Intent.() -> Unit = {}): PendingIntent =
    PendingIntent.getBroadcast(c, 0, Intent(c, AlarmReceiver::class.java).setAction(action).setData(Uri.parse(uri)).apply(fill), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

  private fun showIntent(c: Context) = PendingIntent.getActivity(c, 0, Intent(c, AlarmActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

  /** Re-evaluate capability status and (re)arm every reminder's next-due clock alarm for its CURRENT schedule revision. */
  fun arm(c: Context) = synchronized(lock) {
    val armed = canExact(c) && canNotify(c)
    val s = txn(c, { st -> st.copy(entries = st.entries.map { it.copy(st = Core.setArmed(it.st, armed)) }).let { it to it } })
    for (e in s.entries) {
      val sc = e.st.sched
      val p = pi(c, ACTION_DAILY, PIds.due(e.id)) { putExtra(EXTRA_REM, e.id); putExtra("rev", sc?.rev ?: 0); putExtra("due", sc?.nextDue ?: 0L) }
      if (sc != null && sc.enabled && sc.nextDue > 0 && canExact(c)) am(c).setAlarmClock(AlarmManager.AlarmClockInfo(sc.nextDue, showIntent(c)), p) else am(c).cancel(p)
      am(c).cancel(DirectBoot.pi(c, e.id, 0, 0)) // unlocked: the normal path owns the clock, so no Direct Boot twin
    }
    DirectBoot.write(c, s)
    cancelLegacy(c)
    ExtrasHook.sync(c, s) // widget / tile / shortcuts / overlay / webhook follow the reminders
  }

  /** 0.3.0 scheduled with request codes 1 (due) and 2 (repeat) and no data URI; those alarms survive an in-place update, so drop them (the per-reminder identities above replace them). */
  private fun cancelLegacy(c: Context) {
    for (code in 1..2) PendingIntent.getBroadcast(c, code, Intent(c, AlarmReceiver::class.java).setAction(if (code == 1) ACTION_DAILY else ACTION_REPEAT), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
      ?.let { am(c).cancel(it); it.cancel() }
  }

  private fun scheduleRepeat(c: Context, rem: String, occ: String, gen: Int, at: Long) {
    val p = pi(c, ACTION_REPEAT, PIds.repeat(rem, occ)) { putExtra(EXTRA_REM, rem); putExtra(EXTRA_OCC, occ); putExtra("gen", gen) }
    if (canExact(c)) am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p) else am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p) // degraded: inexact
  }

  /** Scope: THIS occurrence's pending intent, notices and (if it owns it) the sound. Other reminders and the next-due alarm are never touched. */
  private fun cancelCampaign(c: Context, e: Entry) {
    val o = e.st.occ ?: return
    am(c).cancel(pi(c, ACTION_REPEAT, PIds.repeat(e.id, o.id)))
    e.st.ses.posted.forEach { nm(c).cancel(PIds.nid(e.slot, it)) }
    if (load(c).entries.none { it.id != e.id && it.st.active }) { nm(c).cancel(SUMMARY_ID); ExtrasHook.onIdle(c) } // ROUND 2 call site (no-op until lane A2 is merged)
    stopRing(c, o.id)
  }

  // ---- reminder CRUD (contract save/remove/setEnabled) ---------------------------------------------------------------
  fun list(c: Context): JSONArray {
    val s = load(c)
    return JSONArray(s.entries.map { e ->
      Rem.copy(e.def).put("_next", e.st.sched?.takeIf { it.enabled && it.nextDue > 0 }?.nextDue ?: JSONObject.NULL)
        .put("_armed", e.live != null && e.st.sched?.armed == true && e.st.sched?.enabled == true).put("_live", e.live != null)
        .put("_active", e.st.occ?.takeIf { e.st.active }?.id ?: JSONObject.NULL)
        .put("_unlockAt", Core.offUnlockAt(e.st).takeIf { it > 0 } ?: JSONObject.NULL)
    })
  }

  fun save(c: Context, raw: JSONObject): SaveRes = synchronized(lock) {
    val n = Rem.normalize(raw)
    if (n is Norm.Bad) return SaveRes.Bad(n.field)
    val def = (n as Norm.Ok).def
    val t = now()
    val s0 = load(c)
    val e0 = s0.find(def.getString("id"))
    Rem.rebase(e0?.def, def, t)
    // the change-time lock, exactly as 0.3.0: an escalating occurrence younger than T0+540 s refuses a new time
    val timeChanged = e0?.live != null && e0.live.getString("time") != def.getString("time")
    if (timeChanged) (Core.offUnlockAt(e0!!.st) - t).takeIf { it > 0 }?.let { return SaveRes.Locked(it) }
    if (!def.getBoolean("enabled") && e0 != null && e0.def.getBoolean("enabled")) (Core.offUnlockAt(e0.st) - t).takeIf { it > 0 }?.let { return SaveRes.Locked(it) }
    val confirmedNow = Rem.confirmed(def)
    val live: JSONObject? = when {
      confirmedNow -> Rem.copy(def)
      e0?.live != null -> Rem.copy(e0.live).also { l -> for (k in def.keys()) if (k !in Rem.INTRUSIVE && k != "confirmed" && k != "rev") l.put(k, def.get(k)) }
      else -> null
    }
    var st = e0?.st ?: State.EMPTY
    if (live != null) {
      val (h, m) = Rem.time(live)
      when (val a = Core.apply(st, Draft(h, m, Rem.config(live)), Rem.confirmedAt(live).takeIf { it > 0 } ?: t, t, Recurrence.zoneOf(live.optJSONObject("tz"), device()), def.getString("id"), allowNoSound = !Rem.soundChosen(live))) {
        is Applied.Ok -> st = a.state
        is Applied.Locked -> return SaveRes.Locked(a.remainingMs)
        else -> return SaveRes.Bad("sound")
      }
    }
    var ne = Entry(e0?.slot ?: s0.nextSlot, def, live, e0?.occDef, st, e0?.snoozeUntil ?: 0)
    if (live != null) {
      if (def.getBoolean("enabled")) { if (st.sched?.enabled == false) ne = ne.copy(st = Core.enable(ne.st)) }
      else (Core.turnOff(ne.st, t) as? Off.Ok)?.let { ne = ne.copy(st = it.state) }
      ne = Settle.reschedule(ne, t, device())
      ne = ne.copy(live = Rem.copy(ne.live!!).put("enabled", def.getBoolean("enabled")))
    }
    var out = if (e0 == null) s0.copy(entries = s0.entries + ne, nextSlot = s0.nextSlot + 1) else s0.replace(ne)
    if (e0 != null) Settle.ended(def.getString("id"), e0.st, ne.st, t)?.let { out = out.addHistory(it) }
    txn(c, { _ -> out to Unit })
    if (e0 != null && e0.st.active && !ne.st.active) cancelCampaign(c, e0)
    arm(c)
    if (confirmedNow) try { com.mominc.alarm2048.extra.ExtraShortcuts.showQuick(c) } catch (_: Throwable) {} // quick 10/30/60 shortcuts reappear once a profile is confirmed
    SaveRes.Ok(Rem.copy(ne.def))
  }

  fun remove(c: Context, id: String): Any = synchronized(lock) {
    val e = load(c).find(id) ?: return@synchronized "none"
    val left = Core.offUnlockAt(e.st) - now()
    if (left > 0) return@synchronized SaveRes.Locked(left)
    val ended = e.st.sched?.let { (Core.turnOff(e.st, now()) as? Off.Ok)?.state }
    txn(c, { s -> var o = s.copy(entries = s.entries.filter { it.id != id }); ended?.let { n -> Settle.ended(id, e.st, n, now())?.let { h -> o = o.addHistory(h) } }; o to Unit })
    cancelCampaign(c, e)
    am(c).cancel(pi(c, ACTION_DAILY, PIds.due(id)))
    arm(c)
    "ok"
  }

  fun setEnabled(c: Context, id: String, on: Boolean): Any = synchronized(lock) {
    val e = load(c).find(id) ?: return@synchronized "none"
    val def = Rem.copy(e.def).put("enabled", on)
    if (e.live == null) { txn(c, { s -> s.replace(e.copy(def = def)) to Unit }); return@synchronized "ok" }
    if (!on) {
      val r = Core.turnOff(e.st, now())
      if (r is Off.Locked) return@synchronized SaveRes.Locked(r.remainingMs)
    }
    mutate<Unit>(c, id, recompute = on, f = { s -> (if (on) Core.enable(s) else (Core.turnOff(s, now()) as Off.Ok).state) to Unit }) { old, _, _ -> if (old != null && old.st.active && !on) cancelCampaign(c, old) }
    txn(c, { s -> s.find(id)!!.let { x -> s.replace(x.copy(def = Rem.copy(x.def).put("enabled", on), live = x.live?.let { Rem.copy(it).put("enabled", on) })) to Unit } })
    arm(c)
    "ok"
  }

  // ---- callbacks ----------------------------------------------------------------------------------------------------
  fun onDue(c: Context, rem: String, rev: Int, due: Long) {
    val e0 = load(c).find(rem)
    val first = mutate(c, rem, recompute = true, f = { s ->
      val n = Core.onDaily(s, rev, due, now(), e0?.let { zoneOf(it) } ?: device())
      (n ?: s) to (n != null && n.active && n.occ?.id != s.occ?.id)
    })
    arm(c)
    if (first) load(c).find(rem)?.let { e -> e.st.occ?.let { o -> onRepeat(c, rem, o.id, e.st.gen) } }
  }

  /** [ring] is false for a restored campaign: boot / update never starts audio blindly. At most ONE alert per call, always at the current stage. */
  fun onRepeat(c: Context, rem: String, occId: String, gen: Int, ring: Boolean = true) = synchronized(lock) {
    val t = now()
    val s0 = load(c)
    val e0 = s0.find(rem) ?: return@synchronized
    val mayRing = ring && Arbiter.mayRing(Arbiter.owner(s0.entries, t), occId, e0.snoozeUntil, t) // ONE audio owner across reminders; snooze pauses outputs only
    mutate<Post?>(c, rem, f = { s -> Core.onRepeat(s, occId, gen, t, mayRing).let { p -> (p?.state ?: s) to p } }) { _, ne, p ->
      if (p == null || ne == null) return@mutate
      if (p.post) {
        android.util.Log.i("MomAlarm", "ALERT rem=$rem stage=${p.stage + 1} id=${p.notifId} sinceT0=${t - (p.state.occ?.due ?: 0)}ms next=${p.nextAt - (p.state.occ?.due ?: 0)}ms ring=${p.ringMs > 0}")
        val ringing = p.ringMs > 0 && startRing(c, rem, occId, gen, ringMs(ne, p, t))
        if (p.ringMs > 0 && !ringing) mutate(c, rem, f = { s -> Core.ringEnded(s, occId, gen) to Unit })
        mutate(c, rem, f = { s -> Core.deliveryResult(s, p.notifId, if (post(c, ne, p, ringing || suppressed(ne, mayRing), fsi = !suppressed(ne, mayRing))) "POSTED" else "BLOCKED") to Unit })
        ExtrasHook.onStage(c, occId, p.stage + 1) // ROUND 2: widget / tile / overlay / webhook refresh (no-op until lane A2 is merged)
      }
      if (p.nextAt > 0) scheduleRepeat(c, rem, occId, gen, p.nextAt)
    }
  }

  /** The sound was wanted but another reminder owns the audio (or snooze): its notice stays quiet and does not pop the full-screen alarm over the owner. */
  private fun suppressed(e: Entry, mayRing: Boolean) = !mayRing && e.st.occ?.cfg?.sound != null

  /** burst = one play per alert (bounded); continuous = loop until the next alert replaces it (bounded to 5 min). */
  private fun ringMs(e: Entry, p: Post, t: Long): Long {
    val d = e.occDef ?: e.live ?: e.def
    return if (d.getJSONObject("sound").optString("pattern") == "continuous") (if (p.nextAt > 0) minOf(300_000L, p.nextAt - t + 1_500) else 300_000L) else p.ringMs
  }

  /** `deleteIntent`: remembered, never a completion. */
  fun onDismissed(c: Context, rem: String, occId: String, notifId: Int) { mutate(c, rem, f = { s -> Core.onDismissed(s, occId, notifId, now()) to Unit }) }

  /** Boot, package update, clock or timezone change. [clockOnly] leaves a running notification chain alone. */
  fun resume(c: Context, clockOnly: Boolean) {
    val fresh = ArrayList<Pair<String, String>>()
    for (e in load(c).entries) {
      mutate(c, e.id, recompute = true, f = { s ->
        val n = if (clockOnly) Core.reconcile(s, now(), zoneOf(e)) else Core.resume(s, now(), zoneOf(e))
        if (!clockOnly && n.active && n.ses.state == AlertState.READY) fresh.add(e.id to n.occ!!.id)
        n to Unit
      })
    }
    arm(c)
    for ((rem, occ) in fresh) load(c).find(rem)?.let { onRepeat(c, rem, occ, it.st.gen, ring = false) }
  }

  // ---- bridge-facing transitions -----------------------------------------------------------------------------
  /** The person opened the challenge. Sound stops, follow-ups wait out the engagement window. */
  fun ack(c: Context, occ: String) { val r = remOf(c, occ) ?: return; mutate(c, r, f = { s -> Core.ack(s, occ, now()) to Unit }) { o, n, _ -> afterAck(c, occ, o, n) } }

  /** Board moves on the alarm: engagement. */
  fun persist(c: Context, occ: String?, board: String?, snap: String, score: Long, moves: Int) {
    if (occ == null) { txn(c, { s -> s.copy(free = Free(snap, score, moves)) to Unit }); return }
    val r = remOf(c, occ) ?: return
    mutate(c, r, f = { s -> Core.persist(s, occ, board, snap, score, moves, now()) to Unit }) { o, n, _ -> afterAck(c, occ, o, n) }
  }

  private fun afterAck(c: Context, occ: String, old: Entry?, new: Entry?) { if (old != null && new != null && old.st.ses.soundOn && !new.st.ses.soundOn) stopRing(c, occ) }

  /** A legitimate win dismisses this occurrence at any stage. */
  fun solved(c: Context, occ: String, board: String, tier: Int): Solve {
    val r = remOf(c, occ) ?: return Solve.REJECTED
    return mutate<Solve>(c, r, f = { s -> Core.solve(s, occ, board, tier, now()).let { (x, n) -> n to x } }) { old, _, x -> if (x == Solve.OK && old != null) cancelCampaign(c, old) }
  }

  /** Emergency stop (UI: ~3 s hold): ends this occurrence, never disables the reminder. */
  fun emergency(c: Context, occ: String) { val r = remOf(c, occ) ?: return; mutate(c, r, f = { s -> Core.emergency(s, occ) to Unit }) { old, new, _ -> if (old != null && old.st.active && new?.st?.active != true) cancelCampaign(c, old) } }

  /** A genuine loss (re-checked natively from the persisted board) dismisses this occurrence. Returns whether it did. */
  fun lost(c: Context, occ: String, board: String): Boolean {
    val r = remOf(c, occ) ?: return false
    return mutate<Boolean>(c, r, f = { s -> Core.lose(s, occ, board, now()).let { n -> n to (n.occ != s.occ) } }) { old, _, x -> if (x && old != null) cancelCampaign(c, old) }
  }

  /** An extra game's result (re-judged natively from its final state). Returns whether it dismissed the occurrence. */
  fun gameDone(c: Context, occ: String, board: String, round: String, game: String, rv: Int, outcome: String, fin: org.json.JSONObject?): Boolean {
    val r = remOf(c, occ) ?: return false
    return mutate<Boolean>(c, r, f = { s -> Core.finishGame(s, occ, board, round, game, rv, outcome, fin, now()).let { n -> n to (n.occ != s.occ) } }) { old, _, x -> if (x && old != null) cancelCampaign(c, old) }
  }

  /** Optional alternative exit; the caller (ExtrasHost) has already validated the proof against the reminder's selected challenge. */
  fun checkedIn(c: Context, occ: String): Boolean {
    val r = remOf(c, occ) ?: return false
    return mutate<Boolean>(c, r, f = { s -> Core.checkIn(s, occ, now()).let { n -> n to (n.occ != s.occ) } }) { old, _, x -> if (x && old != null) cancelCampaign(c, old) }
  }

  /** Snooze pauses the approved outputs only: T0, stage, board and the Settings-Off unlock are never touched. Returns the snooze end or 0. */
  fun snooze(c: Context, occ: String): Long {
    val e = load(c).byOcc(occ) ?: return 0
    val secs = (e.occDef ?: e.live ?: e.def).optInt("snooze", 0)
    if (secs <= 0 || !e.st.active) return 0
    val until = now() + secs * 1000L
    txn(c, { s -> s.replace(s.find(e.id)!!.copy(snoozeUntil = until)) to Unit })
    stopRing(c, occ)
    return until
  }

  // ---- ringing ------------------------------------------------------------------------------------------------
  /** Rechecks eligibility at start: API 34+ systemExempted foreground services require exact-alarm access. Returns false when audio could not start. */
  private fun startRing(c: Context, rem: String, occ: String, gen: Int, ringMs: Long): Boolean {
    if (Build.VERSION.SDK_INT >= 34 && !canExact(c)) return false
    return try {
      c.startForegroundService(Intent(c, RingService::class.java).putExtra(EXTRA_REM, rem).putExtra(EXTRA_OCC, occ).putExtra("gen", gen).putExtra("ms", ringMs))
      true
    } catch (e: Exception) { // background-start / foreground-service restrictions: degrade to notifications
      android.util.Log.w("MomAlarm", "ring not started: $e")
      false
    }
  }

  /** Stops the sound session when [occ] owns it (or unconditionally when null). Another reminder's sound is never cut. */
  fun stopRing(c: Context, occ: String? = null) { if (occ == null || RingService.owner?.occ == occ) c.stopService(Intent(c, RingService::class.java)) }

  /** RingService asks before it plays: re-reads persisted state + generation. Null = do not ring. */
  fun ringPlan(c: Context, rem: String, occ: String, gen: Int, ms: Long): RingPlan? {
    val e = load(c).find(rem) ?: return null
    val o = e.st.occ ?: return null
    val ses = e.st.ses
    if (!(e.st.active && o.id == occ && ses.occId == occ && ses.generation == gen && ses.state == AlertState.ALERTING && ses.soundOn)) return null
    val d = e.occDef ?: e.live ?: e.def
    val snd = d.getJSONObject("sound")
    val stage = Core.stageAt(o, now())
    val ramp = snd.optJSONObject("ramp")?.let { Triple(it.getInt("from"), it.getInt("to"), it.getInt("secs")) }
    val vib = d.getJSONObject("vibrate")
    val title = d.optString("title").trim()
    val spec = OutSpec(Rem.pickSound(Rem.stageSounds(d), stage, snd.optBoolean("rotate"), ses.attempts), snd.optString("pattern") == "continuous", snd.optInt("volume", 80), ramp,
      snd.optBoolean("streamBoost"), vib.optString("pattern", "off"), vib.optInt("strength", 100), d.optString("torch", "off"), if (d.optString("speak") == "title" && title.isNotEmpty()) title else null)
    return RingPlan(spec, d.getJSONObject("present").optBoolean("fullScreen"), ms, rem, occ)
  }

  fun ringEnded(c: Context, rem: String, occ: String, gen: Int) { mutate(c, rem, f = { s -> Core.ringEnded(s, occ, gen) to Unit }) }

  /** Observed result of an output (diagnostics): never inferred from an API call alone. */
  fun recordDiag(c: Context, cap: String, ok: Boolean, detail: String) {
    txn(c, { s -> s.copy(diag = Rem.copy(s.diag).put(cap, JSONObject().put("at", now()).put("ok", ok).put("detail", detail))) to Unit })
  }

  // ---- notifications ------------------------------------------------------------------------------------------
  fun ensureChannels(c: Context) {
    val n = nm(c)
    n.createNotificationChannel(NotificationChannel(CH_NOTICE, "MOM's: 2048 Reminder alerts", NotificationManager.IMPORTANCE_HIGH).apply {
      description = "Escalating reminder alerts until you finish a game"
      enableVibration(false)
    })
    n.createNotificationChannel(NotificationChannel(CH_RING, "MOM's: 2048 Reminder sound", NotificationManager.IMPORTANCE_HIGH).apply {
      description = "Shown while the alarm sound plays (the sound itself comes from the alarm session)"
      setSound(null, null)
      enableVibration(false)
    })
  }

  fun openIntent(c: Context, rem: String, occId: String, code: Int, full: Boolean = false, settings: Boolean = false): PendingIntent = PendingIntent.getActivity(
    c, 0, Intent(c, AlarmActivity::class.java).setData(Uri.parse(PIds.open(rem, occId, code))).putExtra(EXTRA_REM, rem).putExtra(EXTRA_OCC, occId).putExtra(EXTRA_FULL, full).putExtra(EXTRA_SETTINGS, settings).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  private val FACES = intArrayOf(R.drawable.stage_face_1, R.drawable.stage_face_2, R.drawable.stage_face_3, R.drawable.stage_face_4)

  /**
   * One alert: the stage face as the large icon (status-bar icon stays the monochrome system alarm glyph), title, label body, no one-tap stop.
   * Stage 4 adds the game and the reminder's settings. [quiet] = the sound session plays, so the notification must not also make a sound.
   * Lock screen: private by default with a label-free public version. A not-ringing alert still offers the full-screen intent when chosen.
   */
  private fun post(c: Context, e: Entry, p: Post, quiet: Boolean, fsi: Boolean): Boolean {
    if (!canNotify(c)) return false // degraded: the capability registry already says so
    ensureChannels(c)
    val n = nm(c)
    val occId = e.st.occ!!.id
    val o = e.st.occ
    val ch = if (quiet) CH_RING else CH_NOTICE
    val face = Icon.createWithResource(c, FACES[p.stage.coerceIn(0, 3)])
    val id = PIds.nid(e.slot, p.notifId)
    val open = openIntent(c, e.id, occId, p.notifId)
    val dismissed = PendingIntent.getBroadcast(
      c, 0, Intent(c, AlarmReceiver::class.java).setAction(ACTION_DISMISSED).setData(Uri.parse(PIds.dismissed(e.id, occId, p.notifId))).putExtra(EXTRA_REM, e.id).putExtra(EXTRA_OCC, occId).putExtra("nid", p.notifId),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val text = Copy.text(p.stage, o.cfg.task)
    val pub = Notification.Builder(c, ch).setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setLargeIcon(face).setContentTitle(Copy.TITLE).setContentText(Copy.PUBLIC).build()
    val b = Notification.Builder(c, ch)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setLargeIcon(face)
      .setContentTitle(Copy.TITLE).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
      .setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(pub)
      .setGroup(GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setContentIntent(open).setDeleteIntent(dismissed).setAutoCancel(false) // tapping or dismissing never ends the occurrence
    val d = e.occDef ?: e.live ?: e.def
    if (fsi && d.getJSONObject("present").optBoolean("fullScreen") && canFullScreen(c)) b.setFullScreenIntent(openIntent(c, e.id, occId, 300_000 + p.notifId, full = true), true)
    if (p.stage >= 3) {
      b.addAction(Notification.Action.Builder(null, "Play 2048", openIntent(c, e.id, occId, 100_000 + p.notifId)).build())
      b.addAction(Notification.Action.Builder(null, "Reminder settings", openIntent(c, e.id, occId, 200_000 + p.notifId, settings = true)).build())
    }
    n.notify(id, b.build())
    p.cancelIds.forEach { n.cancel(PIds.nid(e.slot, it)) }
    n.notify(SUMMARY_ID, Notification.Builder(c, CH_RING)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle(Copy.TITLE)
      .setContentText("Reminder still unfinished")
      .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setContentIntent(open)
      .build())
    return true
  }
}
