package com.mominc.alarm2048

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Daily clock alarm, escalation steps, Stop and dismissal records. Idempotent: Core ignores stale revisions/generations. */
class AlarmReceiver : BroadcastReceiver() {
  override fun onReceive(c: Context, i: Intent) {
    val occ = i.getStringExtra(Engine.EXTRA_OCC)
    when (i.action) {
      Engine.ACTION_DAILY -> Engine.onDaily(c, i.getIntExtra("rev", -1), i.getLongExtra("due", -1))
      Engine.ACTION_REPEAT -> Engine.onRepeat(c, occ ?: return, i.getIntExtra("gen", -1))
      Engine.ACTION_TANDEM -> Engine.onTandem(c, occ ?: return, i.getIntExtra("gen", -1), i.getIntExtra("stage", -1))
      Engine.ACTION_STOP -> Engine.stop(c, occ ?: return)
      Engine.ACTION_DISMISSED -> Engine.onDismissed(c, occ ?: return, i.getIntExtra("nid", -1)) // observed only, never a completion
    }
  }
}

/**
 * Reboot / update / clock changes. Uses credential-protected storage on purpose: BOOT_COMPLETED arrives after the first
 * unlock, so delivery after a reboot resumes at first unlock (no Direct Boot promise is made). Boot restores schedules
 * and notices; it never starts audio.
 */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(c: Context, i: Intent) {
    when (i.action) {
      Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Engine.resume(c, clockOnly = false)
      Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> Engine.resume(c, clockOnly = true)
    }
  }
}
