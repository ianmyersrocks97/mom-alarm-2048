package com.mominc.alarm2048

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.UserManager
import org.json.JSONObject

/**
 * Direct Boot: after a reboot, before the first unlock, credential-protected storage (the real store) is unreadable. The device-protected store holds
 * only the next due id/time/packaged sound id (NO title, nothing personal) so the first alarm still rings, with packaged audio and a title-free notice.
 * Once the person unlocks, the normal path (BOOT_COMPLETED -> Engine.resume) takes over; no Direct Boot alarm is left scheduled.
 */
object DirectBoot {
  private const val P = "dboot"

  /** The record. Deliberately has no title field. */
  fun record(rem: String, due: Long, soundRes: String): JSONObject = JSONObject().put("id", rem).put("due", due).put("sound", soundRes)

  private fun dp(c: Context) = c.createDeviceProtectedStorageContext().getSharedPreferences(P, Context.MODE_PRIVATE)

  /** Earliest next due among enabled, confirmed reminders -> device-protected store. */
  fun write(c: Context, s: Store) {
    val best = s.entries.mapNotNull { e -> e.st.sched?.takeIf { it.enabled && it.nextDue > 0 && e.live != null }?.let { sc -> e to sc } }.minByOrNull { it.second.nextDue }
    val ed = dp(c).edit()
    if (best == null) ed.remove("rec") else {
      val d = best.first.live!!
      ed.putString("rec", record(best.first.id, best.second.nextDue, Rem.pickSound(Rem.stageSounds(d), 0, false, 0)).toString())
    }
    ed.commit()
  }

  fun pi(c: Context, rem: String, due: Long, slot: Int): PendingIntent = PendingIntent.getBroadcast(c, 0,
    Intent(c, AlarmReceiver::class.java).setAction(ACTION).setData(Uri.parse(PIds.direct(rem))).putExtra("due", due).putExtra("slot", slot).putExtra(Engine.EXTRA_REM, rem),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

  const val ACTION = "com.mominc.alarm2048.DIRECT"
  fun unlocked(c: Context) = c.getSystemService(UserManager::class.java).isUserUnlocked

  /** LOCKED_BOOT_COMPLETED: schedule the recorded next due (alarm clock, so Doze/exact rules match the normal path). */
  fun onLockedBoot(c: Context) {
    if (unlocked(c)) return
    val r = dp(c).getString("rec", null)?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: return
    val am = c.getSystemService(AlarmManager::class.java)
    val at = maxOf(r.getLong("due"), System.currentTimeMillis() + 1000) // a due that passed while powered off rings now, once
    if (Build_canExact(c)) am.setAlarmClock(AlarmManager.AlarmClockInfo(at, null), pi(c, r.getString("id"), r.getLong("due"), 0))
  }

  private fun Build_canExact(c: Context) = android.os.Build.VERSION.SDK_INT < 31 || c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

  /** The Direct Boot alarm fired. If the person already unlocked, the normal path owns it. Otherwise ring packaged audio and keep the ladder going until unlock. */
  fun onFire(c: Context, i: Intent) {
    if (unlocked(c)) return
    val r = dp(c).getString("rec", null)?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: return
    val due = i.getLongExtra("due", r.getLong("due")); val slot = i.getIntExtra("slot", 0)
    try { c.startForegroundService(Intent(c, RingService::class.java).putExtra("direct", true).putExtra("sound", r.getString("sound")).putExtra("ms", Cfg.RING_MAX_MS)) }
    catch (e: Exception) { android.util.Log.w("MomAlarm", "direct ring not started: $e") }
    val next = due + Cfg.offsetMs(slot + 1)
    if (Build_canExact(c)) c.getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, maxOf(next, System.currentTimeMillis() + 5000), pi(c, r.getString("id"), due, slot + 1))
  }
}
