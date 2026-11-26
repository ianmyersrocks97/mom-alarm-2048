package com.mominc.alarm2048.extra

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** Invisible trampoline for widget / tile / shortcuts: runs one host call and finishes. */
class ExtraOpenActivity : Activity() {
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    try { run(this, intent.getStringExtra("mode") ?: OPEN, intent.getIntExtra("minutes", 0)) } catch (_: Throwable) {}
    finish()
  }

  companion object {
    const val OPEN = "open"; const val BOARD = "board"; const val QUICK = "quick"
    fun intent(c: Context, mode: String, minutes: Int = 0) = Intent(c, ExtraOpenActivity::class.java).setAction("com.mominc.alarm2048.extra.$mode$minutes")
      .putExtra("mode", mode).putExtra("minutes", minutes).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun run(c: Context, mode: String, minutes: Int) {
      val h = Extras.host
      if (h == null) { Toast.makeText(c, "MOM's 2048 Reminder isn't ready", Toast.LENGTH_SHORT).show(); return }
      if (mode == QUICK) {
        if (h.createQuick(c, minutes) == null) ExtraShortcuts.hideQuick(c) else ExtrasOutputs.refresh(c)
        h.openApp(c, null)
      } else h.openApp(c, h.active(c)?.occId)
    }
  }
}
