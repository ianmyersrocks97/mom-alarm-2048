package com.mominc.alarm2048

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.SensorManager
import android.hardware.Sensor
import android.media.AudioManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import org.json.JSONObject

/**
 * Capability registry with honest states. `active` = enabled/granted right now (or observed working), `permission` = needs the person's grant,
 * `available` = hardware/OS present but not yet verified by a real run (never promoted by an API call alone), `unsupported` = absent in this
 * build/device, `error` = a recorded run failed, `foreground` = only while the app is visible. `reason` is machine-readable.
 */
object Caps {
  val IDS = listOf("notify", "push", "exactAlarm", "fullScreen", "lockScreen", "dnd", "overlay", "torch", "vibrate", "sound", "speak", "wakeLock", "badge",
    "qr", "nfc", "motion", "widget", "tile", "watch", "bluetooth", "webhook", "update", "storage")

  private fun cap(state: String, reason: String) = JSONObject().put("state", state).put("reason", reason)
  private fun declared(c: Context, perm: String) = try {
    @Suppress("DEPRECATION") c.packageManager.getPackageInfo(c.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.contains(perm) == true
  } catch (_: Exception) { false }

  /** A recorded diagnostic overrides "available": ok -> active, failed -> error. */
  private fun observed(s: Store, id: String, fallback: JSONObject): JSONObject {
    val d = s.diag.optJSONObject(id) ?: return fallback
    if (fallback.getString("state") != "available") return fallback
    return if (d.optBoolean("ok")) cap("active", "observed_ok:" + d.optString("detail")) else cap("error", "observed_failed:" + d.optString("detail"))
  }

  fun all(c: Context): JSONObject {
    val s = Engine.load(c)
    val r = JSONObject()
    val nm = c.getSystemService(NotificationManager::class.java)
    val pm = c.packageManager
    r.put("notify", if (Engine.canNotify(c)) cap("active", "granted") else cap("permission", if (nm.areNotificationsEnabled()) "post_notifications_denied" else "app_notifications_off"))
    r.put("push", cap("unsupported", "native_alarm_owns_delivery")) // web push is the web app's route; the APK schedules locally
    r.put("exactAlarm", if (Engine.canExact(c)) cap("active", if (Build.VERSION.SDK_INT >= 33) "use_exact_alarm" else "granted") else cap("permission", "schedule_exact_alarm_denied"))
    r.put("fullScreen", if (Engine.canFullScreen(c)) cap("active", if (Build.VERSION.SDK_INT >= 34) "granted" else "default_allowed") else cap("permission", "full_screen_intent_denied"))
    val seen = s.diag.optJSONObject("lockScreen")
    r.put("lockScreen", if (seen != null && seen.optBoolean("ok")) cap("active", "observed_over_keyguard") else cap("available", "window_flags_untested_until_an_alarm_shows"))
    val bypass = try { nm.getNotificationChannel(Engine.CH_RING)?.canBypassDnd() == true } catch (_: Exception) { false }
    r.put("dnd", if (nm.isNotificationPolicyAccessGranted) cap("active", "policy_access_granted;channel_bypass=$bypass") else cap("permission", "policy_access_not_granted;channel_bypass=$bypass"))
    r.put("overlay", if (Settings.canDrawOverlays(c)) cap("active", "granted") else cap("permission", "overlay_not_granted"))
    val flash = try { c.getSystemService(CameraManager::class.java).cameraIdList.any { c.getSystemService(CameraManager::class.java).getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } } catch (_: Exception) { false }
    r.put("torch", if (!flash) cap("unsupported", "no_flash_unit") else observed(s, "torch", cap("available", "flash_present_untested")))
    val vib = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(VibratorManager::class.java).defaultVibrator else @Suppress("DEPRECATION") c.getSystemService(Vibrator::class.java)
    r.put("vibrate", if (!vib.hasVibrator()) cap("unsupported", "no_vibrator") else observed(s, "vibrate", cap("available", if (vib.hasAmplitudeControl()) "amplitude_control_untested" else "no_amplitude_untested")))
    val au = c.getSystemService(AudioManager::class.java)
    r.put("sound", if (au.getStreamVolume(AudioManager.STREAM_ALARM) == 0) cap("error", "alarm_stream_muted") else observed(s, "sound", cap("available", "bundled_audio_untested")))
    val tts = pm.queryIntentServices(Intent("android.intent.action.TTS_SERVICE"), 0).isNotEmpty()
    r.put("speak", if (!tts) cap("unsupported", "no_tts_engine") else observed(s, "speak", cap("available", "engine_present_untested")))
    r.put("wakeLock", cap("active", "bounded_to_the_alarm_session"))
    r.put("badge", cap("unsupported", "launcher_notification_dot_is_system_managed"))
    r.put("qr", if (!pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) cap("unsupported", "no_camera") else if (!declared(c, Manifest.permission.CAMERA)) cap("unsupported", "not_in_this_build")
      else if (c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) cap("foreground", "camera_granted_foreground_scan_only") else cap("permission", "camera_not_granted"))
    val nfc = NfcAdapter.getDefaultAdapter(c)
    r.put("nfc", if (nfc == null) cap("unsupported", "no_nfc") else if (!declared(c, Manifest.permission.NFC)) cap("unsupported", "not_in_this_build") else if (!nfc.isEnabled) cap("permission", "nfc_switched_off") else cap("foreground", "reader_mode_foreground_only"))
    val sm = c.getSystemService(SensorManager::class.java)
    r.put("motion", if (sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) == null) cap("unsupported", "no_accelerometer") else if (!declared(c, "com.mominc.alarm2048.MOTION")) cap("unsupported", "not_in_this_build") else cap("available", "accelerometer_present"))
    for (k in listOf("widget", "tile", "watch", "bluetooth", "webhook")) r.put(k, cap("unsupported", "not_in_this_build"))
    r.put("update", if (Updates.phase == "error") cap("error", "last_check_or_download_failed") else cap("available", "phase=${Updates.phase}"))
    r.put("storage", cap("active", "app_private_and_saf"))
    // lane A2's adapters report their own states (qr, nfc, motion, widget, tile, overlay, webhook, watch): they replace the generic probes above
    try { com.mominc.alarm2048.extra.ExtrasCaps.states(c).forEach { (k, v) -> r.put(k, cap(v.first, v.second)) } } catch (_: Throwable) {}
    return r
  }

  /** Opens THAT capability's own grant only. Returns false when it has none (nothing is opened). */
  fun intentFor(c: Context, id: String): Intent? = when (id) {
    "notify" -> if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) null /* runtime dialog, handled by the Activity */
      else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
    "exactAlarm" -> if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${c.packageName}")) else null
    "fullScreen" -> if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${c.packageName}")) else null
    "dnd" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
    "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${c.packageName}"))
    "nfc" -> Intent(Settings.ACTION_NFC_SETTINGS)
    else -> null
  }
}

/** Update state surfaced to the registry and the adapter (set by the Activity's updater). phase: none | available | downloading | ready | error. */
object Updates {
  @Volatile var phase = "none"
  @Volatile var version: String? = null
}
