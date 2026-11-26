package com.mominc.alarm2048

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

data class RingOwner(val rem: String, val occ: String, val gen: Int)

/**
 * The single alarm session: a foreground service of type systemExempted (API 34+ needs exact-alarm access, rechecked by [Engine]; Android 17's
 * background-audio hardening waives while-in-use for an exact-alarm app playing USAGE_ALARM audio, so no mediaPlayback type is needed).
 * It re-reads persisted state + generation before it plays, so a stale start (completed / stopped / superseded) makes no sound. It owns the
 * [Outputs] (sound, vibration, torch, speech, optional alarm-stream level) and a bounded wake lock, and releases all of them on every end path.
 * `direct` = Direct Boot mode: packaged audio only, no stored data touched.
 */
class RingService : Service() {
  private var out: Outputs? = null
  private var wake: PowerManager.WakeLock? = null
  private val handler = Handler(Looper.getMainLooper())

  companion object {
    /** In-process owner of the sound session (the Arbiter's winner), null when silent. */
    @Volatile var owner: RingOwner? = null
  }

  override fun onBind(i: Intent?): IBinder? = null

  override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
    if (i?.getBooleanExtra("direct", false) == true) return direct(i)
    val rem = i?.getStringExtra(Engine.EXTRA_REM) ?: Engine.LEGACY_REM
    val o = i?.getStringExtra(Engine.EXTRA_OCC) ?: ""
    val g = i?.getIntExtra("gen", -1) ?: -1
    val ms = i?.getLongExtra("ms", Cfg.RING_MAX_MS) ?: Cfg.RING_MAX_MS
    val plan = Engine.ringPlan(this, rem, o, g, ms)
    startForegroundCompat(rem, o, plan?.full == true) // must call startForeground even when we are about to bail
    if (plan == null) { stopSelf(); return START_NOT_STICKY } // stale start: play nothing
    release()
    owner = RingOwner(rem, o, g)
    val end = { release(); Engine.ringEnded(this, rem, o, g); stopSelf() }
    wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mom2048:ring").apply { setReferenceCounted(false); acquire(plan.maxMs + 5_000) }
    val outs = Outputs(this).also { out = it }
    val r = outs.start(plan.spec) { if (!plan.spec.loop) end() } // burst: ONE play of the chosen sound, then the session ends
    r.forEach { (k, v) -> if (k != "vibrate" || v != "off") Engine.recordDiag(this, k, v.startsWith("ok"), v) }
    if (r["sound"] == "no_audio") { end(); return START_NOT_STICKY }
    handler.postDelayed({ end() }, plan.maxMs)
    return START_NOT_STICKY
  }

  private fun direct(i: Intent): Int {
    startForegroundCompat(null, "", false)
    release()
    owner = RingOwner("direct", "direct", 0)
    val outs = Outputs(this).also { out = it }
    val end = { release(); stopSelf() }
    outs.start(OutSpec(i.getStringExtra("sound"), false, 100, null, false, "pulse", 100, "off", null)) { end() }
    handler.postDelayed({ end() }, Cfg.RING_MAX_MS)
    return START_NOT_STICKY
  }

  private fun startForegroundCompat(rem: String?, occId: String, full: Boolean) {
    Engine.ensureChannels(this)
    val b = Notification.Builder(this, Engine.CH_RING)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle(Copy.TITLE).setContentText(if (rem == null) Copy.PUBLIC else "Playing your reminder sound.").setVisibility(Notification.VISIBILITY_PRIVATE)
      .setCategory(Notification.CATEGORY_ALARM).setOngoing(true)
    if (rem != null) {
      b.setContentIntent(Engine.openIntent(this, rem, occId, Engine.RING_ID))
      // Optional, separately opted-in. Only when the platform says the app may use it (API 34+: canUseFullScreenIntent).
      if (full && Engine.canFullScreen(this)) b.setFullScreenIntent(Engine.openIntent(this, rem, occId, Engine.RING_ID + 1, full = true), true)
    }
    // The type constant exists from API 34; before that the manifest-declared type applies on its own.
    if (Build.VERSION.SDK_INT >= 34) startForeground(Engine.RING_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED) else startForeground(Engine.RING_ID, b.build())
  }

  private fun release() {
    handler.removeCallbacksAndMessages(null)
    out?.stop(); out = null
    wake?.let { if (it.isHeld) it.release() }; wake = null
    owner = null
  }

  override fun onDestroy() { release(); super.onDestroy() }
}
