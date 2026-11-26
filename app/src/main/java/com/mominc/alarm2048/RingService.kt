package com.mominc.alarm2048

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Plays the chosen sound as an alarm. Preview and ring both go through [open]. */
object Sounds {
  val attrs: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
  private var preview: MediaPlayer? = null

  /** Looks the raw resource up by its stable id. A missing/corrupt chosen file falls back to the bundled [Cfg.FALLBACK_SOUND]. */
  fun open(c: Context, id: String?, loop: Boolean): MediaPlayer? {
    for (name in listOfNotNull(id, Cfg.FALLBACK_SOUND).distinct()) {
      val res = c.resources.getIdentifier(name, "raw", c.packageName)
      if (res == 0) continue
      try {
        return MediaPlayer().apply {
          setAudioAttributes(attrs)
          c.resources.openRawResourceFd(res).use { setDataSource(it.fileDescriptor, it.startOffset, it.length) }
          isLooping = loop
          prepare()
        }
      } catch (e: Exception) {
        android.util.Log.w("MomAlarm", "sound $name unusable: $e")
      }
    }
    return null
  }

  /** Tap-to-preview from the picker; plays once, stopped by [stopPreview]. Refused while a real alarm session is ringing. */
  @Synchronized
  fun startPreview(c: Context, id: String): Boolean {
    stopPreview()
    if (id !in Cfg.SOUNDS || Engine.load(c).ses.soundOn) return false
    val p = open(c, id, false) ?: return false
    p.setOnCompletionListener { stopPreview() }
    p.start()
    preview = p
    return true
  }

  @Synchronized
  fun stopPreview() {
    preview?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
    preview = null
  }
}

/**
 * The single alarm sound session: a foreground service of type systemExempted (API 34+ needs exact-alarm access, rechecked by [Engine]).
 * It re-reads the persisted state + generation before it plays, so a stale start (completed / stopped / superseded) makes no sound.
 * Vibration only when the person chose it. One play, bounded by a safety stop; it never forces the device volume.
 */
class RingService : Service() {
  private var player: MediaPlayer? = null
  private var focus: AudioFocusRequest? = null
  private val handler = Handler(Looper.getMainLooper())

  override fun onBind(i: Intent?): IBinder? = null

  override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
    val o = i?.getStringExtra(Engine.EXTRA_OCC) ?: ""
    val g = i?.getIntExtra("gen", -1) ?: -1
    val ms = i?.getLongExtra("ms", Cfg.RING_MAX_MS) ?: Cfg.RING_MAX_MS
    val cfg = Engine.ringConfig(this, o, g)
    startForegroundCompat(o, cfg?.fullScreen == true) // must call startForeground even when we are about to bail
    if (cfg == null) { stopSelf(); return START_NOT_STICKY } // stale start: play nothing
    release()
    Sounds.stopPreview()
    val p = Sounds.open(this, cfg.sound, false)
    if (p == null) { Engine.ringEnded(this, o, g); stopSelf(); return START_NOT_STICKY }
    val am = getSystemService(AudioManager::class.java)
    val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(Sounds.attrs).setOnAudioFocusChangeListener { }.build()
    am.requestAudioFocus(f) // the alarm keeps playing even if focus is later taken; others duck/pause while we hold it
    focus = f
    p.setOnCompletionListener { Engine.ringEnded(this, o, g); stopSelf() } // ONE play of the chosen sound, then the session ends
    p.start()
    player = p
    if (cfg.vibrate) vibrate()
    handler.postDelayed({ Engine.ringEnded(this, o, g); stopSelf() }, ms)
    return START_NOT_STICKY
  }

  private fun startForegroundCompat(occId: String, full: Boolean) {
    Engine.ensureChannels(this)
    val b = Notification.Builder(this, Engine.CH_RING)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle(Copy.TITLE).setContentText("Playing your reminder sound.").setVisibility(Notification.VISIBILITY_PRIVATE)
      .setCategory(Notification.CATEGORY_ALARM).setOngoing(true)
      .setContentIntent(Engine.openIntent(this, occId, Engine.RING_ID))
    // Optional, separately opted-in. Only when the platform says the app may use it (API 34+: canUseFullScreenIntent).
    if (full && Engine.canFullScreen(this)) b.setFullScreenIntent(Engine.openIntent(this, occId, Engine.RING_ID + 1, full = true), true)
    // The type constant exists from API 34; before that the manifest-declared type applies on its own.
    if (Build.VERSION.SDK_INT >= 34) startForeground(Engine.RING_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED) else startForeground(Engine.RING_ID, b.build())
  }

  private fun vibrator(): Vibrator =
    if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
    else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)

  private fun vibrate() {
    val effect = VibrationEffect.createWaveform(longArrayOf(0, 700, 400), 0)
    if (Build.VERSION.SDK_INT >= 33) vibrator().vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
    else @Suppress("DEPRECATION") vibrator().vibrate(effect, Sounds.attrs)
  }

  private fun release() {
    handler.removeCallbacksAndMessages(null)
    player?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
    player = null
    focus?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
    focus = null
    try { vibrator().cancel() } catch (_: Exception) {}
  }

  override fun onDestroy() { release(); super.onDestroy() }
}
