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
import android.os.Build
import java.time.ZoneId

/**
 * Android glue around [Core]. Every transition runs load -> pure change -> save -> side effect under ONE lock, so a
 * late callback can never post after a solve / stop has cancelled the occurrence (the check and the post are atomic).
 * Owners: this object owns occurrence + alert-session state; [RingService] owns the ONE alarm sound session.
 */
object Engine {
  const val ACTION_DAILY = "com.mominc.alarm2048.DAILY"
  const val ACTION_REPEAT = "com.mominc.alarm2048.REPEAT"
  const val ACTION_DISMISSED = "com.mominc.alarm2048.DISMISSED"
  const val EXTRA_OCC = "occ"
  const val EXTRA_FULL = "full"
  const val EXTRA_SETTINGS = "settings"
  /** Set by the stage-4 "Reminder settings" action; the web layer reads and clears it with its next context. */
  @Volatile var wantSettings = false
  private const val PREFS = "alarm2048"
  private const val KEY = "state"
  // Stable channel ids. Never delete/recreate them: sound, importance and vibration are the user's once created.
  // (0.1.0's "alarm" channel vibrated; vibration is now opt-in, so notices live on new ids and the old channel is left alone.)
  const val CH_NOTICE = "adhd_notice" // default sound: only used when the alarm sound session cannot start
  const val CH_RING = "adhd_ring" // silent: the alert's sound comes from RingService
  private const val GROUP = "mom-alarm-2048"
  const val SUMMARY_ID = 999
  const val RING_ID = 998
  private val lock = Any()
  val tokens = Tokens()

  private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  fun load(c: Context): State = State.fromJson(prefs(c).getString(KEY, null))
  private fun now() = System.currentTimeMillis()
  /** App-wide logo stage (0-based) for the launcher icon, the in-app logo and large icons. */
  fun stage(s: State, now: Long = now()) = Core.appStage(listOf(s.occ), now)
  private fun zone() = ZoneId.systemDefault()

  /** load -> f -> save -> effect, atomically. */
  fun <T> mutate(c: Context, f: (State) -> Pair<State, T>, effect: (State, State, T) -> Unit = { _, _, _ -> }): T = synchronized(lock) {
    val old = load(c)
    val (new, r) = f(old)
    if (new != old) prefs(c).edit().putString(KEY, new.toJson()).commit()
    effect(old, new, r)
    try { StageIcons.sync(c, stage(new)) } catch (e: Exception) { android.util.Log.w("MomAlarm", "launcher icon not switched: $e") }
    r
  }

  // ---- capabilities -------------------------------------------------------------------------------------------
  fun am(c: Context) = c.getSystemService(AlarmManager::class.java)
  fun nm(c: Context) = c.getSystemService(NotificationManager::class.java)
  fun canExact(c: Context) = Build.VERSION.SDK_INT < 31 || am(c).canScheduleExactAlarms()
  fun canNotify(c: Context) =
    nm(c).areNotificationsEnabled() &&
      (Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
  /** Optional full-screen alarm: always allowed below API 34, a user-granted special access on 34+. */
  fun canFullScreen(c: Context) = Build.VERSION.SDK_INT < 34 || nm(c).canUseFullScreenIntent()

  // ---- scheduling ---------------------------------------------------------------------------------------------
  private fun pi(c: Context, code: Int, action: String, fill: Intent.() -> Unit): PendingIntent =
    PendingIntent.getBroadcast(
      c, code, Intent(c, AlarmReceiver::class.java).setAction(action).apply(fill),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

  private fun showIntent(c: Context) = PendingIntent.getActivity(
    c, 0, Intent(c, AlarmActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  /** Re-evaluate capability status and (re)arm the daily clock alarm for the CURRENT schedule revision. */
  fun arm(c: Context) = synchronized(lock) {
    val armed = canExact(c) && canNotify(c)
    val s = mutate(c, { st -> Core.setArmed(st, armed) to Core.setArmed(st, armed) })
    val sc = s.sched ?: return@synchronized
    val p = pi(c, 1, ACTION_DAILY) { putExtra("rev", sc.rev); putExtra("due", sc.nextDue) }
    if (sc.enabled && canExact(c)) am(c).setAlarmClock(AlarmManager.AlarmClockInfo(sc.nextDue, showIntent(c)), p) else am(c).cancel(p)
  }

  private fun scheduleRepeat(c: Context, occ: String, gen: Int, at: Long) {
    val p = pi(c, 2, ACTION_REPEAT) { putExtra(EXTRA_OCC, occ); putExtra("gen", gen) }
    if (canExact(c)) am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
    else am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p) // degraded: inexact
  }

  /** Scope: this occurrence's pending intents, notices and sound. The recurring daily intent (code 1) is never touched. */
  private fun cancelCampaign(c: Context, old: State) {
    am(c).cancel(pi(c, 2, ACTION_REPEAT) { })
    old.ses.posted.forEach { nm(c).cancel(it) }
    nm(c).cancel(SUMMARY_ID)
    stopRing(c)
  }

  /** Confirmed draft -> schedule revision. Returns null when the draft was rejected (no confirmation / bad sound). */
  fun apply(c: Context, d: Draft, confirmedAt: Long?): Applied {
    val r = mutate<Applied>(c, { s -> Core.apply(s, d, confirmedAt, now(), zone()).let { a -> (if (a is Applied.Ok) a.state else s) to a } }) { old, new, _ ->
      if (old.active && !new.active) cancelCampaign(c, old) // a time change after T0+540 s ends the occurrence: sound, notices and queued repeats go
    }
    if (r is Applied.Ok && r.changed) arm(c)
    return r
  }

  // ---- callbacks ----------------------------------------------------------------------------------------------
  fun onDaily(c: Context, rev: Int, due: Long) {
    val first = mutate(c, { s ->
      val n = Core.onDaily(s, rev, due, now(), zone())
      (n ?: s) to (n != null && n.active && n.occ?.id != s.occ?.id)
    })
    arm(c) // next day (or no-op for a stale callback: arm() always reflects the current revision)
    if (first) load(c).let { s -> onRepeat(c, s.occ!!.id, s.gen) }
  }

  /** [ring] is false for a restored campaign: boot / update never starts audio blindly. At most ONE alert per call, always at the current stage. */
  fun onRepeat(c: Context, occId: String, gen: Int, ring: Boolean = true) {
    mutate<Post?>(c, { s -> Core.onRepeat(s, occId, gen, now(), ring).let { p -> (p?.state ?: s) to p } }) { _, _, p ->
      if (p == null) return@mutate
      if (p.post) {
        android.util.Log.i("MomAlarm", "ALERT stage=${p.stage + 1} id=${p.notifId} sinceT0=${now() - (p.state.occ?.due ?: 0)}ms next=${p.nextAt - (p.state.occ?.due ?: 0)}ms")
        val ringing = p.ringMs > 0 && startRing(c, occId, gen, p.ringMs)
        if (p.ringMs > 0 && !ringing) mutate(c, { s -> Core.ringEnded(s, occId, gen) to Unit })
        record(c, p.notifId, if (post(c, occId, p, ringing)) "POSTED" else "BLOCKED")
      }
      if (p.nextAt > 0) scheduleRepeat(c, occId, gen, p.nextAt)
    }
  }

  private fun record(c: Context, id: Int, result: String) { mutate(c, { s -> Core.deliveryResult(s, id, result) to Unit }) }

  /** `deleteIntent`: remembered, never a completion. */
  fun onDismissed(c: Context, occId: String, notifId: Int) { mutate(c, { s -> Core.onDismissed(s, occId, notifId, now()) to Unit }) }

  /** Boot, package update, clock or timezone change. [clockOnly] leaves a running notification chain alone. */
  fun resume(c: Context, clockOnly: Boolean) {
    var fresh = false
    mutate(c, { s ->
      val n = if (clockOnly) Core.reconcile(s, now(), zone()) else Core.resume(s, now(), zone())
      fresh = !clockOnly && n.active && n.ses.state == AlertState.READY
      n to Unit
    })
    arm(c)
    if (fresh) load(c).let { s -> onRepeat(c, s.occ!!.id, s.gen, ring = false) }
  }

  // ---- bridge-facing transitions -----------------------------------------------------------------------------
  /** The person opened the challenge. Sound stops, follow-ups wait out the engagement window. */
  fun ack(c: Context, occ: String) = mutate(c, { s -> Core.ack(s, occ, now()) to Unit }) { o, n, _ -> afterAck(c, o, n) }

  /** Board moves on the alarm: engagement. */
  fun persist(c: Context, occ: String?, board: String?, snap: String, score: Long, moves: Int) =
    mutate(c, { s -> Core.persist(s, occ, board, snap, score, moves, now()) to Unit }) { o, n, _ -> afterAck(c, o, n) }

  /** Acknowledging only silences the current sound; the deadlines never move. */
  private fun afterAck(c: Context, old: State, new: State) { if (old.ses.soundOn && !new.ses.soundOn) stopRing(c) }

  /** A legitimate win dismisses this occurrence at any stage. */
  fun solved(c: Context, occ: String, board: String, tier: Int): Solve =
    mutate<Solve>(c, { s -> Core.solve(s, occ, board, tier, now()).let { (r, n) -> n to r } }) { old, _, r -> if (r == Solve.OK) cancelCampaign(c, old) }

  /** Emergency stop (UI: ~3 s hold): ends this occurrence, never disables the reminder. */
  fun emergency(c: Context, occ: String) = mutate(c, { s -> Core.emergency(s, occ) to Unit }) { old, new, _ -> if (old.active && !new.active) cancelCampaign(c, old) }

  /** A genuine loss (re-checked natively from the persisted board) dismisses this occurrence. Returns whether it did. */
  fun lost(c: Context, occ: String, board: String): Boolean =
    mutate<Boolean>(c, { s -> Core.lose(s, occ, board, now()).let { n -> n to (n.occ != s.occ) } }) { old, _, r -> if (r) cancelCampaign(c, old) }

  /** Settings -> Turn off alarm. The lock is enforced in [Core.turnOff]; on success all sound, notices, queued callbacks and the daily alarm are cancelled. */
  fun turnOff(c: Context): Off =
    mutate<Off>(c, { s -> Core.turnOff(s, now()).let { r -> (if (r is Off.Ok) r.state else s) to r } }) { old, _, r ->
      if (r is Off.Ok) { cancelCampaign(c, old); arm(c) }
    }

  // ---- ringing ------------------------------------------------------------------------------------------------
  /**
   * One alarm sound session. Rechecks eligibility at start: API 34+ systemExempted foreground services require exact-alarm access.
   * Returns false when audio could not start (the notices still run).
   */
  private fun startRing(c: Context, occ: String, gen: Int, ringMs: Long): Boolean {
    if (Build.VERSION.SDK_INT >= 34 && !canExact(c)) return false
    return try {
      c.startForegroundService(Intent(c, RingService::class.java).putExtra(EXTRA_OCC, occ).putExtra("gen", gen).putExtra("ms", ringMs))
      true
    } catch (e: Exception) { // background-start / foreground-service restrictions: degrade to notifications
      android.util.Log.w("MomAlarm", "ring not started: $e")
      false
    }
  }

  fun stopRing(c: Context) { c.stopService(Intent(c, RingService::class.java)) }

  /** RingService asks before it plays: re-reads persisted state + generation. Null = do not ring. */
  fun ringConfig(c: Context, occ: String, gen: Int): Config? = load(c).let { s ->
    val o = s.occ
    if (o != null && s.active && o.id == occ && s.ses.occId == occ && s.ses.generation == gen && s.ses.state == AlertState.ALERTING && s.ses.soundOn) o.cfg else null
  }

  fun ringEnded(c: Context, occ: String, gen: Int) { mutate(c, { s -> Core.ringEnded(s, occ, gen) to Unit }) }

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

  fun openIntent(c: Context, occId: String, code: Int, full: Boolean = false, settings: Boolean = false): PendingIntent = PendingIntent.getActivity(
    c, code, Intent(c, AlarmActivity::class.java).putExtra(EXTRA_OCC, occId).putExtra(EXTRA_FULL, full).putExtra(EXTRA_SETTINGS, settings).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  private val FACES = intArrayOf(R.drawable.stage_face_1, R.drawable.stage_face_2, R.drawable.stage_face_3, R.drawable.stage_face_4)

  /**
   * One alert: the stage face as the large icon (the status-bar icon stays the monochrome system alarm glyph), title, label body, no one-tap stop
   * (the OS notification controls still work; the in-app Emergency stop is a ~3 s hold). Stage 4 adds the game and the reminder's settings.
   * [quiet] = the sound session is playing the chosen sound, so the notification itself must not also make a sound. Lock screen: private by
   * default, i.e. it follows the person's "sensitive content" setting, with a label-free public version.
   */
  private fun post(c: Context, occId: String, p: Post, quiet: Boolean): Boolean {
    if (!canNotify(c)) return false // degraded: status screen already says so
    ensureChannels(c)
    val n = nm(c)
    val st = p.state
    val o = st.occ!!
    val ch = if (quiet) CH_RING else CH_NOTICE
    val face = Icon.createWithResource(c, FACES[p.stage.coerceIn(0, 3)])
    val open = openIntent(c, occId, p.notifId)
    val dismissed = PendingIntent.getBroadcast(
      c, p.notifId, Intent(c, AlarmReceiver::class.java).setAction(ACTION_DISMISSED).putExtra(EXTRA_OCC, occId).putExtra("nid", p.notifId),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val text = Copy.text(p.stage, o.cfg.task)
    val pub = Notification.Builder(c, ch).setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setLargeIcon(face)
      .setContentTitle(Copy.TITLE).setContentText(Copy.PUBLIC).build()
    val b = Notification.Builder(c, ch)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setLargeIcon(face)
      .setContentTitle(Copy.TITLE).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
      .setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(pub)
      .setGroup(GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setContentIntent(open).setDeleteIntent(dismissed).setAutoCancel(false) // tapping or dismissing never ends the occurrence
    if (p.stage >= 3) {
      b.addAction(Notification.Action.Builder(null, "Play 2048", openIntent(c, occId, 100_000 + p.notifId)).build())
      b.addAction(Notification.Action.Builder(null, "Reminder settings", openIntent(c, occId, 200_000 + p.notifId, settings = true)).build())
    }
    n.notify(p.notifId, b.build())
    p.cancelIds.forEach { n.cancel(it) }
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
