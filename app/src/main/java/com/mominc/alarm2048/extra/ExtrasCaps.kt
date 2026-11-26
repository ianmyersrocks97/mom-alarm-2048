package com.mominc.alarm2048.extra

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.nfc.NfcAdapter

/** capId -> (state, reason). States: available permission active unsupported foreground disconnected error. Never "available" on an API call alone. */
object ExtrasCaps {
  fun states(c: Context): Map<String, Pair<String, String>> = linkedMapOf(
    "qr" to safe { qr(c) }, "nfc" to safe { nfc(c) }, "motion" to safe { motion(c) }, "widget" to safe { widget(c) },
    "tile" to safe { if (ExtrasStore.flag(c, "tile.added")) "active" to "tile_added" else "disconnected" to "tile_not_added" },
    "overlay" to safe { overlay(c) }, "webhook" to safe { webhook(c) }, "watch" to safe { watch(c) })

  private fun safe(f: () -> Pair<String, String>) = try { f() } catch (e: Throwable) { "error" to (e.javaClass.simpleName) }
  private fun has(c: Context, f: String) = c.packageManager.hasSystemFeature(f)

  fun qr(c: Context): Pair<String, String> = when {
    !has(c, PackageManager.FEATURE_CAMERA_ANY) -> "unsupported" to "no_camera"
    c.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED -> "permission" to "camera_not_granted"
    else -> "foreground" to "scan_screen_only"
  }
  fun nfc(c: Context): Pair<String, String> {
    val a = if (has(c, PackageManager.FEATURE_NFC)) NfcAdapter.getDefaultAdapter(c) else null
    return when { a == null -> "unsupported" to "no_nfc"; !a.isEnabled -> "disconnected" to "nfc_off"; else -> "foreground" to "reader_screen_only" }
  }
  fun motion(c: Context): Pair<String, String> =
    if (c.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) == null) "unsupported" to "no_accelerometer" else "foreground" to "motion_screen_only"
  fun widget(c: Context) =
    if (AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c, ExtraWidget::class.java)).isNotEmpty()) "active" to "widget_added" else "disconnected" to "widget_not_added"
  fun overlay(c: Context) = when {
    !ExtraOverlay.granted(c) -> "permission" to "overlay_not_granted"
    ExtraOverlay.enabled(c) -> "active" to "overlay_enabled"
    else -> "available" to "overlay_granted_off"
  }
  fun webhook(c: Context): Pair<String, String> {
    if (ExtraWebhook.config(c) == null) return "disconnected" to "no_url"
    val l = ExtraWebhook.last(c) ?: return "available" to "configured_unsent"
    return if (l.startsWith("ok")) "active" to l else "error" to l
  }
  fun watch(c: Context): Pair<String, String> {
    val has = try { c.packageManager.getPackageInfo("com.google.android.wearable.app", 0); true } catch (_: Exception) { false }
    return if (has) "available" to "wear_app_present_pairing_unverified" else "disconnected" to "no_wear_app"
  }
}
