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
  const val ACTION_TANDEM = "com.mominc.alarm2048.TANDEM"
  const val ACTION_STOP = "com.mominc.alarm2048.STOP"
  const val ACTION_DISMISSED = "com.mominc.alarm2048.DISMISSED"
  const val EXTRA_OCC = "occ"
  const val EXTRA_FULL = "full"
  private const val PREFS = "alarm2048"
  private const val KEY = "state"
  // Stable channel ids. Never delete/recreate them: sound, importance and vibration are the user's once created.
  // (0.1.0's "alarm" channel vibrated; vibration is now opt-in, so notices live on new ids and the old channel is left alone.)
  const val CH_NOTICE = "adhd_notice"
  const val CH_RING = "adhd_ring"
  private const val GROUP = "mom-alarm-2048"
  const val SUMMARY_ID = 999
  const val RING_ID = 998
  private val lock = Any()
  val tokens = Tokens()

  private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  fun load(c: Context): State = State.fromJson(prefs(c).getString(KEY, null))
  private fun now() = System.currentTimeMillis()
  private fun zone() = ZoneId.systemDefault()

  /** load -> f -> save -> effect, atomically. */
  fun <T> mutate(c: Context, f: (State) -> Pair<State, T>, effect: (State, State, T) -> Unit = { _, _, _ -> }): T = synchronized(lock) {
    val old = load(c)
    val (new, r) = f(old)
    if (new != old) prefs(c).edit().putString(KEY, new.toJson()).commit()
    effect(old, new, r)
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
    c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  /** Re-evaluate capability status and (re)arm the daily clock alarm for the CURRENT schedule revision. */
  fun arm(c: Context) = synchronized(lock) {
    val armed = canExact(c) && canNotify(c)
    val s = mutate(c, { st -> Core.setArmed(st, armed) to Core.setArmed(st, armed) })
    val sc = s.sched ?: return@synchronized
    val p = pi(c, 1, ACTION_DAILY) { putExtra("rev", sc.rev); putExtra("due", sc.nextDue) }
    if (canExact(c)) am(c).setAlarmClock(AlarmManager.AlarmClockInfo(sc.nextDue, showIntent(c)), p) else am(c).cancel(p)
  }

  private fun scheduleRepeat(c: Context, occ: String, gen: Int, at: Long) {
    val p = pi(c, 2, ACTION_REPEAT) { putExtra(EXTRA_OCC, occ); putExtra("gen", gen) }
    if (canExact(c)) am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
    else am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p) // degraded: inexact
  }

  private fun scheduleTandem(c: Context, occ: String, gen: Int, stage: Int, at: Long) {
    val p = pi(c, 3, ACTION_TANDEM) { putExtra(EXTRA_OCC, occ); putExtra("gen", gen); putExtra("stage", stage) }
    if (canExact(c)) am(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p) else am(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
  }

  /** Scope: this occurrence's pending intents, notices and sound. The recurring daily intent (code 1) is never touched. */
  private fun cancelCampaign(c: Context, old: State) {
    am(c).cancel(pi(c, 2, ACTION_REPEAT) { })
    am(c).cancel(pi(c, 3, ACTION_TANDEM) { })
    old.ses.posted.forEach { nm(c).cancel(it) }
    nm(c).cancel(SUMMARY_ID)
    stopRing(c)
  }

  /** Confirmed draft -> schedule revision. Returns null when the draft was rejected (no confirmation / bad sound). */
  fun apply(c: Context, d: Draft, confirmedAt: Long?): Applied {
    val r = mutate<Applied>(c, { s -> Core.apply(s, d, confirmedAt, now(), zone()).let { a -> (if (a is Applied.Ok) a.state else s) to a } })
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

  /** [ring] is false for a restored campaign: boot / update never starts audio blindly. */
  fun onRepeat(c: Context, occId: String, gen: Int, ring: Boolean = true) {
    mutate<Post?>(c, { s -> Core.onRepeat(s, occId, gen, now(), ring).let { p -> (p?.state ?: s) to p } }) { _, _, p ->
      if (p == null) return@mutate
      if (!p.post) { scheduleRepeat(c, occId, gen, p.nextAt); return@mutate }
      val ok = post(c, occId, p)
      if (!ok) record(c, p.notifId, "BLOCKED") else record(c, p.notifId, "POSTED")
      if (p.nextAt > 0) scheduleRepeat(c, occId, gen, p.nextAt)
      if (p.tandemAt > 0) scheduleTandem(c, occId, gen, p.stage, p.tandemAt)
      if (p.ringMs > 0 && !startRing(c, occId, gen, p.ringMs)) mutate(c, { s -> Core.ringEnded(s, occId, gen) to Unit })
    }
  }

  fun onTandem(c: Context, occId: String, gen: Int, stage: Int) {
    mutate<Post?>(c, { s -> Core.onTandem(s, occId, gen, stage, now()).let { p -> (p?.state ?: s) to p } }) { _, _, p ->
      if (p != null) record(c, p.notifId, if (post(c, occId, p)) "POSTED" else "BLOCKED")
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

  private fun afterAck(c: Context, old: State, new: State) {
    if (old.ses.soundOn && !new.ses.soundOn) stopRing(c)
    if (new.active && new.ses.state == AlertState.ACKNOWLEDGED && old.ses.state != AlertState.ACKNOWLEDGED && new.occ!!.cfg.followUps) {
      scheduleRepeat(c, new.occ.id, new.gen, new.ses.ackAt + Cfg.ENGAGE_MS) // follow-ups resume after the quiet window
    }
  }

  fun solved(c: Context, occ: String, board: String, tier: Int): Solve =
    mutate<Solve>(c, { s -> Core.solve(s, occ, board, tier, now()).let { (r, n) -> n to r } }) { old, new, r ->
      if (r == Solve.OK) cancelCampaign(c, old) else if (r == Solve.PUZZLE) afterAck(c, old, new)
    }

  fun taskDone(c: Context, occ: String): Solve =
    mutate<Solve>(c, { s -> Core.taskDone(s, occ, now()).let { (r, n) -> n to r } }) { old, _, r -> if (r == Solve.OK) cancelCampaign(c, old) }

  /** The person's Stop: this campaign ends incomplete and is never restarted; future days stay scheduled. */
  fun stop(c: Context, occ: String) = mutate(c, { s -> Core.stop(s, occ) to Unit }) { old, new, _ -> if (old.active && !new.active) cancelCampaign(c, old) }

  fun lost(c: Context, occ: String, board: String) = mutate(c, { s -> Core.lose(s, occ, board) to Unit })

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
    n.createNotificationChannel(NotificationChannel(CH_NOTICE, "ADHD follow-ups", NotificationManager.IMPORTANCE_HIGH).apply {
      description = "Follow-up notices until you check in"
      enableVibration(false)
    })
    n.createNotificationChannel(NotificationChannel(CH_RING, "ADHD alarm ringing", NotificationManager.IMPORTANCE_HIGH).apply {
      description = "Shown while the alarm sound plays (the sound itself comes from the alarm session)"
      setSound(null, null)
      enableVibration(false)
    })
  }

  fun openIntent(c: Context, occId: String, code: Int, full: Boolean = false): PendingIntent = PendingIntent.getActivity(
    c, code, Intent(c, MainActivity::class.java).putExtra(EXTRA_OCC, occId).putExtra(EXTRA_FULL, full).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  fun stopIntent(c: Context, occId: String): PendingIntent = PendingIntent.getBroadcast(
    c, 4, Intent(c, AlarmReceiver::class.java).setAction(ACTION_STOP).putExtra(EXTRA_OCC, occId), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  private fun post(c: Context, occId: String, p: Post): Boolean {
    if (!canNotify(c)) return false // degraded: status screen already says so
    ensureChannels(c)
    val n = nm(c)
    val st = p.state
    val o = st.occ!!
    val open = openIntent(c, occId, p.notifId)
    val dismissed = PendingIntent.getBroadcast(
      c, p.notifId, Intent(c, AlarmReceiver::class.java).setAction(ACTION_DISMISSED).putExtra(EXTRA_OCC, occId).putExtra("nid", p.notifId),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val title = if (p.kind == Kind.TANDEM) "ADHD: second notice" else Copy.title(p.stage, o.puzzleSolved)
    val text = if (p.kind == Kind.TANDEM) Copy.companion(p.stage) else Copy.text(p.stage, o.cfg.task, o.puzzleSolved)
    n.notify(p.notifId, Notification.Builder(c, CH_NOTICE)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle(title).setContentText(text).setSubText(Cfg.LONG_NAME)
      .setCategory(Notification.CATEGORY_ALARM)
      .setGroup(GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setContentIntent(open).setDeleteIntent(dismissed).setAutoCancel(false) // tapping or dismissing never completes the occurrence
      .addAction(Notification.Action.Builder(null, "Stop alarm", stopIntent(c, occId)).build())
      .build())
    p.cancelIds.forEach { n.cancel(it) }
    n.notify(SUMMARY_ID, Notification.Builder(c, CH_NOTICE)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle("ADHD alarm is still unchecked")
      .setContentText("${st.ses.attempts} notices so far")
      .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setContentIntent(open)
      .build())
    return true
  }
}
