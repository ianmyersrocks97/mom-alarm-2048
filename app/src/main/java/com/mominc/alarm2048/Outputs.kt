package com.mominc.alarm2048

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** What one alarm session (or an audition) drives. Built from the occurrence's snapshot of the reminder record. */
data class OutSpec(
  val soundRes: String?, val loop: Boolean, val volume: Int, val ramp: Triple<Int, Int, Int>?, val streamBoost: Boolean,
  val vibe: String, val vibeStrength: Int, val torch: String, val speak: String?,
)

/** Pure helpers (unit-tested). */
object OutMath {
  /** Vibration timings (leading 0 = start delay; odd entries are "on"). null = off. */
  fun vibeTimings(p: String): LongArray? = when (p) {
    "pulse" -> longArrayOf(0, 700, 400)
    "heartbeat" -> longArrayOf(0, 120, 100, 120, 700)
    "sos" -> longArrayOf(0, 200, 100, 200, 100, 200, 300, 600, 100, 600, 100, 600, 300, 200, 100, 200, 100, 200, 1000)
    "rapid" -> longArrayOf(0, 150, 100)
    "wave" -> longArrayOf(0, 200, 150, 400, 150, 600, 150, 400, 150, 200, 500)
    else -> null
  }
  /** Amplitude per timing entry: "on" segments get [strength]% of 255 (min 1), pauses 0. */
  fun amplitudes(t: LongArray, strength: Int): IntArray = IntArray(t.size) { if (it % 2 == 1) (strength.coerceIn(1, 100) * 255 / 100).coerceAtLeast(1) else 0 }
  /** Player gain 0..1 at [elapsedMs]: linear ramp from..to over secs, scaled by the volume cap. Without a ramp = the cap. */
  fun gain(volume: Int, ramp: Triple<Int, Int, Int>?, elapsedMs: Long): Float {
    val cap = volume.coerceIn(0, 100) / 100f
    if (ramp == null) return cap
    val f = (elapsedMs / (ramp.third * 1000f)).coerceIn(0f, 1f)
    return cap * (ramp.first + (ramp.second - ramp.first) * f).coerceIn(0f, 100f) / 100f
  }
  /** Restore the alarm stream only when it is still at the level WE set (the person may have changed it meanwhile). */
  fun shouldRestore(current: Int, set: Int) = current == set
}

/** The device outputs of ONE alarm session or audition. Always [stop]ped on every terminal path. */
class Outputs(private val c: Context) {
  private val h = Handler(Looper.getMainLooper())
  private var player: MediaPlayer? = null
  private var focus: AudioFocusRequest? = null
  private var tts: TextToSpeech? = null
  private var torchId: String? = null
  private var torchOn = false
  private var torchCb: CameraManager.TorchCallback? = null
  private var started = 0L
  @Volatile var stopped = false

  private val audio get() = c.getSystemService(AudioManager::class.java)
  private val vib: Vibrator get() = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(VibratorManager::class.java).defaultVibrator else @Suppress("DEPRECATION") c.getSystemService(Vibrator::class.java)

  /** Result of starting each output, for the diagnostics log: "ok" or a short reason. */
  fun start(s: OutSpec, onSoundDone: () -> Unit): Map<String, String> {
    stopped = false; started = System.currentTimeMillis()
    val r = LinkedHashMap<String, String>()
    if (s.streamBoost) r["streamBoost"] = boost()
    r["vibrate"] = vibrate(s.vibe, s.vibeStrength)
    r["torch"] = torch(s.torch)
    if (s.speak != null) {
      r["speak"] = speak(s.speak) { if (!stopped) sound(s, onSoundDone) } // a missing/failed voice calls back at once, so the bundled sound still plays
    } else r["sound"] = sound(s, onSoundDone)
    return r
  }

  fun stop() {
    stopped = true
    h.removeCallbacksAndMessages(null)
    player?.let { try { it.stop() } catch (_: Exception) {}; it.release() }; player = null
    focus?.let { try { audio.abandonAudioFocusRequest(it) } catch (_: Exception) {} }; focus = null
    try { vib.cancel() } catch (_: Exception) {}
    torchOff()
    tts?.let { try { it.stop(); it.shutdown() } catch (_: Exception) {} }; tts = null
    restoreBoost()
  }

  // ---- sound with a player-gain ramp ---------------------------------------------------------------------------
  private fun sound(s: OutSpec, done: () -> Unit): String {
    val p = Sounds.open(c, s.soundRes, s.loop) ?: return "no_audio"
    val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(Sounds.attrs).setOnAudioFocusChangeListener { }.build()
    val got = audio.requestAudioFocus(f) // alarm keeps playing even if focus is later taken
    focus = f
    p.setOnCompletionListener { if (!stopped) done() }
    val t0 = System.currentTimeMillis()
    fun g() = OutMath.gain(s.volume, s.ramp, System.currentTimeMillis() - t0).also { p.setVolume(it, it) }
    g(); p.start(); player = p
    if (s.ramp != null) h.post(object : Runnable { override fun run() { if (player === p && !stopped) { try { g() } catch (_: Exception) { return }; h.postDelayed(this, 250) } } })
    return if (got == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "ok" else "ok_no_focus" // Android 17 returns FAILED when the lifecycle is invalid; still plays/queued as the OS decides
  }

  // ---- alarm stream level (opt-in) ------------------------------------------------------------------------------
  private fun boost(): String = try {
    val a = audio; val max = a.getStreamMaxVolume(AudioManager.STREAM_ALARM); val prior = a.getStreamVolume(AudioManager.STREAM_ALARM)
    if (prior < max) {
      c.getSharedPreferences("alarm2048boost", Context.MODE_PRIVATE).edit().putInt("prior", prior).putInt("set", max).commit()
      a.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
      if (a.getStreamVolume(AudioManager.STREAM_ALARM) == max) "ok" else "ignored"
    } else "already_max"
  } catch (e: Exception) { "error:${e.javaClass.simpleName}" }

  /** Also called at process start so a killed session cannot leave the alarm stream raised. */
  fun restoreBoost() = restoreStreamBoost(c)

  // ---- vibration ---------------------------------------------------------------------------------------------------
  private fun vibrate(p: String, strength: Int): String {
    val t = OutMath.vibeTimings(p) ?: return "off"
    val v = vib
    if (!v.hasVibrator()) return "unsupported"
    return try {
      val e = if (v.hasAmplitudeControl()) VibrationEffect.createWaveform(t, OutMath.amplitudes(t, strength), 0) else VibrationEffect.createWaveform(t, 0)
      if (Build.VERSION.SDK_INT >= 33) v.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)) else @Suppress("DEPRECATION") v.vibrate(e, Sounds.attrs)
      if (v.hasAmplitudeControl()) "ok" else "ok_no_amplitude"
    } catch (e: Exception) { "error:${e.javaClass.simpleName}" }
  }

  // ---- torch (steady / pulse, strength on API 33+) -----------------------------------------------------------------
  private fun torch(mode: String): String {
    if (mode == "off") return "off"
    val cm = c.getSystemService(CameraManager::class.java)
    val id = try { cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } } catch (_: Exception) { null }
      ?: return "unsupported"
    torchId = id
    val cb = object : CameraManager.TorchCallback() {
      override fun onTorchModeUnavailable(cameraId: String) { if (cameraId == id) android.util.Log.i("MomAlarm", "torch unavailable (camera in use)") }
    }
    torchCb = cb; cm.registerTorchCallback(cb, h)
    val ok = setTorch(true)
    if (!ok) return "contention"
    if (mode == "pulse") h.postDelayed(object : Runnable { override fun run() { if (stopped || torchId == null) return; setTorch(!torchOn); h.postDelayed(this, 1000) } }, 1000)
    return "ok"
  }

  private fun setTorch(on: Boolean): Boolean {
    val id = torchId ?: return false
    val cm = c.getSystemService(CameraManager::class.java)
    return try {
      if (on && Build.VERSION.SDK_INT >= 33) {
        val max = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
        if (max > 1) cm.turnOnTorchWithStrengthLevel(id, max) else cm.setTorchMode(id, true)
      } else cm.setTorchMode(id, on)
      torchOn = on; true
    } catch (e: CameraAccessException) { android.util.Log.i("MomAlarm", "torch degraded: ${e.reason}"); false }
    catch (e: Exception) { android.util.Log.i("MomAlarm", "torch degraded: $e"); false }
  }

  private fun torchOff() {
    val id = torchId ?: return
    torchId = null
    val cm = c.getSystemService(CameraManager::class.java)
    try { cm.setTorchMode(id, false) } catch (_: Exception) {}
    torchCb?.let { try { cm.unregisterTorchCallback(it) } catch (_: Exception) {} }; torchCb = null
    torchOn = false
  }

  // ---- spoken title ---------------------------------------------------------------------------------------------------
  private fun speak(text: String, done: () -> Unit): String {
    var finished = false
    fun fin() { if (!finished) { finished = true; h.post { if (!stopped) done() } } }
    var ready = false
    val t = TextToSpeech(c.applicationContext) { st ->
      if (stopped) return@TextToSpeech
      if (st != TextToSpeech.SUCCESS) { fin(); return@TextToSpeech }
      val e = tts ?: return@TextToSpeech
      e.setAudioAttributes(Sounds.attrs)
      e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
        override fun onStart(id: String?) {}
        override fun onDone(id: String?) { fin() }
        @Deprecated("") override fun onError(id: String?) { fin() }
      })
      ready = true
      if (e.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mom") != TextToSpeech.SUCCESS) fin()
    }
    tts = t
    h.postDelayed({ if (!ready || !finished) fin() }, 6000) // never hold the alarm hostage to a slow/absent voice
    return "ok"
  }
}

/** Restore only what we raised and only if the person has not touched it since. */
fun restoreStreamBoost(c: Context) {
  val p = c.getSharedPreferences("alarm2048boost", Context.MODE_PRIVATE)
  if (!p.contains("set")) return
  try {
    val a = c.getSystemService(AudioManager::class.java)
    if (OutMath.shouldRestore(a.getStreamVolume(AudioManager.STREAM_ALARM), p.getInt("set", -1))) a.setStreamVolume(AudioManager.STREAM_ALARM, p.getInt("prior", 0), 0)
  } catch (_: Exception) {}
  p.edit().clear().commit()
}

/** Sound lookup + the single preview/audition slot (a new audition stops the previous one). */
object Sounds {
  val attrs: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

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
}

object Audition {
  private var cur: Outputs? = null
  private val h = Handler(Looper.getMainLooper())

  /** Plays/vibrates/flashes/speaks ONE kind, briefly. Refused while a real alarm session owns the audio. Returns the observed result. */
  @Synchronized
  fun start(c: Context, kind: String, value: org.json.JSONObject?): String {
    stop()
    if (RingService.owner != null) return "busy"
    val o = Outputs(c); cur = o
    val s = when (kind) {
      "sound" -> OutSpec(Rem.SOUNDS[value?.optString("id")] ?: return "bad", false, value?.optInt("volume", 80) ?: 80, null, false, "off", 100, "off", null)
      "vibrate" -> OutSpec(null, false, 0, null, false, value?.optString("pattern", "pulse") ?: "pulse", value?.optInt("strength", 100) ?: 100, "off", null)
      "torch" -> OutSpec(null, false, 0, null, false, "off", 100, value?.optString("mode", "steady") ?: "steady", null)
      "speak" -> OutSpec(Cfg.FALLBACK_SOUND, false, 80, null, false, "off", 100, "off", value?.optString("text")?.take(200)?.ifBlank { "Reminder" } ?: "Reminder")
      else -> return "screen_is_ui"
    }
    val r = o.start(s) { stop() }
    h.postDelayed({ if (cur === o) stop() }, if (kind == "sound") 9000 else 3000)
    return r[kind] ?: r.values.firstOrNull() ?: "ok"
  }

  @Synchronized fun stop() { cur?.stop(); cur = null; h.removeCallbacksAndMessages(null) }
}
