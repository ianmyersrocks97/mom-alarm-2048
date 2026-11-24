package com.mominc.alarm2048

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Daily clock alarm and the rolling repeat. Both are idempotent: Core ignores stale revisions/generations. */
class AlarmReceiver : BroadcastReceiver() {
  override fun onReceive(c: Context, i: Intent) {
    when (i.action) {
      Engine.ACTION_DAILY -> Engine.onDaily(c, i.getIntExtra("rev", -1), i.getLongExtra("due", -1))
      Engine.ACTION_REPEAT -> Engine.onRepeat(c, i.getStringExtra(Engine.EXTRA_OCC) ?: return, i.getIntExtra("gen", -1))
    }
  }
}

/**
 * Reboot / update / clock changes. Uses credential-protected storage on purpose: BOOT_COMPLETED arrives after the first
 * unlock, so delivery after a reboot resumes at first unlock (no Direct Boot promise is made).
 */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(c: Context, i: Intent) {
    when (i.action) {
      Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Engine.resume(c, clockOnly = false)
      Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> Engine.resume(c, clockOnly = true)
    }
  }
}
