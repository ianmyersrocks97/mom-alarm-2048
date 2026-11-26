package com.mominc.alarm2048

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Next-due clock alarms, escalation steps, dismissal records and the Direct Boot twin. Idempotent: Core ignores stale revisions/generations. directBootAware: only DIRECT touches device-protected data before unlock. */
/** Runs [f] off the main thread under goAsync, so a slow disk (first boot, cold storage) cannot ANR the broadcast; Engine's one lock keeps transitions ordered. */
private fun BroadcastReceiver.async(f: () -> Unit) {
  val pr = goAsync()
  Thread { try { f() } catch (e: Throwable) { android.util.Log.w("MomAlarm", "receiver failed: $e") } finally { pr.finish() } }.start()
}

class AlarmReceiver : BroadcastReceiver() {
  override fun onReceive(c: Context, i: Intent) = async { handle(c, i) }
  private fun handle(c: Context, i: Intent) {
    if (i.action == DirectBoot.ACTION) return DirectBoot.onFire(c, i)
    if (!DirectBoot.unlocked(c)) return // the credential-protected store is not readable yet
    val rem = i.getStringExtra(Engine.EXTRA_REM) ?: Engine.LEGACY_REM // alarms scheduled by 0.3.0 carry no reminder id
    val occ = i.getStringExtra(Engine.EXTRA_OCC)
    when (i.action) {
      Engine.ACTION_DAILY -> Engine.onDue(c, rem, i.getIntExtra("rev", -1), i.getLongExtra("due", -1))
      Engine.ACTION_REPEAT -> Engine.onRepeat(c, rem, occ ?: return, i.getIntExtra("gen", -1))
      Engine.ACTION_DISMISSED -> Engine.onDismissed(c, rem, occ ?: return, i.getIntExtra("nid", -1)) // observed only, never a completion
    }
  }
}

/**
 * Reboot / update / clock changes. LOCKED_BOOT_COMPLETED (Direct Boot) schedules the recorded next alarm from device-protected storage;
 * BOOT_COMPLETED arrives after the first unlock and resumes the real schedules. Boot restores schedules and notices; it never starts audio itself.
 */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(c: Context, i: Intent) = async { handle(c, i) }
  private fun handle(c: Context, i: Intent) {
    android.util.Log.i("MomAlarm", "boot receiver ${i.action} unlocked=${DirectBoot.unlocked(c)}")
    when (i.action) {
      Intent.ACTION_LOCKED_BOOT_COMPLETED -> DirectBoot.onLockedBoot(c)
      Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> if (DirectBoot.unlocked(c)) Engine.resume(c, clockOnly = false)
      Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> if (DirectBoot.unlocked(c)) Engine.resume(c, clockOnly = true)
    }
  }
}
