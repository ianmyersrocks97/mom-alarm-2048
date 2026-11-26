package com.mominc.alarm2048.extra

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.json.JSONObject

/**
 * Narrow ops for the web adapter (A1 routes `extras.*` messages from the trusted frame here; see docs/ADAPTERS.md).
 * Returns {ok:true,...} or {ok:false,error}. Never throws.
 */
object ExtrasBridge {
  fun call(c: Context, op: String, a: JSONObject = JSONObject()): JSONObject = try { run(c, op, a) } catch (e: Throwable) { err(e.javaClass.simpleName) }

  private fun ok(vararg kv: Pair<String, Any?>) = JSONObject().put("ok", true).also { j -> kv.forEach { j.put(it.first, it.second ?: JSONObject.NULL) } }
  private fun err(why: String) = JSONObject().put("ok", false).put("error", why)
  private fun start(c: Context, i: Intent): JSONObject { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return ok() }

  private fun run(c: Context, op: String, a: JSONObject): JSONObject = when (op) {
    "extras.caps" -> ok("caps" to JSONObject().also { j -> ExtrasCaps.states(c).forEach { (k, v) -> j.put(k, JSONObject().put("state", v.first).put("reason", v.second)) } })
    // enroll: opens the foreground screen; afterwards call extras.enrolled to take the hash (store it as challenge.nfc / challenge.code)
    "extras.enroll" -> when (a.optString("kind")) {
      "nfc" -> start(c, ExtraProof.intent(c, ExtraNfcActivity::class.java, null))
      "qr" -> start(c, ExtraProof.intent(c, ExtraScanActivity::class.java, null))
      "motion" -> start(c, ExtraProof.intent(c, ExtraMotionActivity::class.java, null, a.optInt("steps", 0).coerceIn(0, 100000)))
      else -> err("invalid")
    }
    "extras.enrolled" -> ok("hash" to ExtraProof.takeEnrolled(c, a.optString("kind")))
    // verify during an occurrence: the screen calls host.checkIn itself
    "extras.verify" -> {
      val occ = a.optString("occId").ifEmpty { return err("invalid") }
      when (a.optString("kind")) {
        "nfc" -> start(c, ExtraProof.intent(c, ExtraNfcActivity::class.java, occ))
        "qr" -> start(c, ExtraProof.intent(c, ExtraScanActivity::class.java, occ))
        "motion" -> start(c, ExtraProof.intent(c, ExtraMotionActivity::class.java, occ, a.optInt("steps", 0).coerceIn(0, 100000)))
        else -> err("invalid")
      }
    }
    "extras.overlay.request" -> start(c, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${c.packageName}")))
    "extras.overlay.set" -> if (a.optBoolean("on") && !ExtraOverlay.granted(c)) err("permission") else { ExtrasStore.setFlag(c, "overlay.on", a.optBoolean("on")); if (!a.optBoolean("on")) ExtraOverlay.hide(c); ok() }
    "extras.webhook.get" -> ok("url" to ExtraWebhook.config(c)?.first, "hasToken" to (ExtraWebhook.config(c)?.second != null), "last" to ExtraWebhook.last(c))
    "extras.webhook.set" -> ExtraWebhook.set(c, a.optString("url"), a.optString("token").ifEmpty { null })?.let { err(it) } ?: ok()
    "extras.webhook.test" -> ExtraWebhook.config(c)?.let { (u, t) -> Thread { ExtrasStore.put(c, "webhook.last", ExtraWebhook.post(u, t, "test", 0, 0L)) }.start(); ok() } ?: err("no_url")
    "extras.refresh" -> { ExtrasOutputs.refresh(c); ok() }
    else -> err("unknown_op")
  }
}
