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
 * late repeat callback can never post after a solve has cancelled the occurrence (the check and the post are atomic).
 */
object Engine {
  const val ACTION_DAILY = "com.mominc.alarm2048.DAILY"
  const val ACTION_REPEAT = "com.mominc.alarm2048.REPEAT"
  const val EXTRA_OCC = "occ"
  private const val PREFS = "alarm2048"
  private const val KEY = "state"
  private const val CHANNEL = "alarm"
  private const val GROUP = "mom-alarm-2048"
  private const val SUMMARY_ID = 999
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

  fun setAlarm(c: Context, hour: Int, minute: Int): State {
    mutate(c, { s -> Core.setAlarm(s, hour, minute, now(), zone()).let { it to it } })
    arm(c)
    return load(c)
  }

  // ---- callbacks ----------------------------------------------------------------------------------------------
  fun onDaily(c: Context, rev: Int, due: Long) {
    val first = mutate(c, { s ->
      val n = Core.onDaily(s, rev, due, now(), zone())
      (n ?: s) to (n != null && n.active && n.delivery.attempts == 0)
    })
    arm(c) // next day (or no-op for a stale callback: arm() always reflects the current revision)
    if (first) load(c).let { s -> onRepeat(c, s.occ!!.id, s.delivery.generation) }
  }

  fun onRepeat(c: Context, occId: String, gen: Int) {
    mutate<Post?>(c, { s -> Core.onRepeat(s, occId, gen, now()).let { p -> (p?.state ?: s) to p } }) { _, _, p ->
      if (p != null) {
        post(c, occId, p)
        scheduleRepeat(c, occId, gen, p.nextAt)
      }
    }
  }

  /** Boot, package update, clock or timezone change. [clockOnly] leaves a running notification chain alone. */
  fun resume(c: Context, clockOnly: Boolean) {
    var fresh = false
    mutate(c, { s ->
      val n = if (clockOnly) Core.reconcile(s, now(), zone()) else Core.resume(s, now(), zone())
      fresh = !clockOnly && n.active
      n to Unit
    })
    arm(c)
    if (fresh) load(c).let { s -> onRepeat(c, s.occ!!.id, s.delivery.generation) }
  }

  // ---- bridge-facing transitions -----------------------------------------------------------------------------
  fun solved(c: Context, occ: String, board: String, tier: Int): Solve =
    mutate<Solve>(c, { s -> Core.solve(s, occ, board, tier, now()).let { (r, n) -> n to r } }) { old, _, r ->
      if (r == Solve.OK) {
        am(c).cancel(pi(c, 2, ACTION_REPEAT) { putExtra(EXTRA_OCC, occ) })
        old.delivery.posted.forEach { nm(c).cancel(it) }
        nm(c).cancel(SUMMARY_ID)
      }
    }

  fun lost(c: Context, occ: String, board: String) = mutate(c, { s -> Core.lose(s, occ, board) to Unit })

  // ---- notifications ------------------------------------------------------------------------------------------
  private fun post(c: Context, occId: String, p: Post) {
    if (!canNotify(c)) return // degraded: status screen already says so
    val n = nm(c)
    n.createNotificationChannel(NotificationChannel(CHANNEL, "2048 alarm", NotificationManager.IMPORTANCE_HIGH).apply {
      description = "Repeated reminders until you merge a 2048 tile"
      enableVibration(true)
    })
    val open = PendingIntent.getActivity(
      c, p.notifId, Intent(c, MainActivity::class.java).putExtra(EXTRA_OCC, occId).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    n.notify(p.notifId, Notification.Builder(c, CHANNEL)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle("MOM Inc. needs you awake")
      .setContentText("Merge a 2048 tile to serve the capitalist empire.")
      .setCategory(Notification.CATEGORY_ALARM)
      .setGroup(GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setContentIntent(open).setAutoCancel(false) // tapping or dismissing never completes the occurrence
      .build())
    p.cancelIds.forEach { n.cancel(it) }
    n.notify(SUMMARY_ID, Notification.Builder(c, CHANNEL)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle("2048 alarm is still ringing")
      .setContentText("${p.state.delivery.attempts} reminders so far")
      .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
      .setContentIntent(open)
      .build())
  }
}
