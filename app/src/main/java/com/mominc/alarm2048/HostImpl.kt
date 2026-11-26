package com.mominc.alarm2048

import android.app.Application
import android.content.Context
import android.content.Intent
import com.mominc.alarm2048.extra.ActiveInfo
import com.mominc.alarm2048.extra.Challenge
import com.mominc.alarm2048.extra.Extras
import com.mominc.alarm2048.extra.ExtrasHost
import com.mominc.alarm2048.extra.NextInfo
import android.provider.Settings
import com.mominc.alarm2048.extra.Enroll
import com.mominc.alarm2048.extra.ExtrasBridge
import com.mominc.alarm2048.extra.ExtrasOutputs
import org.json.JSONObject

/** Process start: publish the host the adapters consume, and put right any alarm-stream raise a killed session left behind. */
class App : Application() {
  override fun onCreate() {
    super.onCreate()
    Extras.host = HostImpl // adapters (widget, tile, shortcuts, NFC/QR/motion, overlay, webhook) read the alarm through this seam
    if (DirectBoot.unlocked(this)) { restoreStreamBoost(this); ExtrasHook.refresh(this) }
  }
}

/** The seam A2's widget/tile/shortcut/NFC/QR/motion code uses. Never exposes a title. */
object HostImpl : ExtrasHost {
  override fun next(ctx: Context): NextInfo? =
    Engine.load(ctx).entries.mapNotNull { e -> e.st.sched?.takeIf { it.enabled && it.nextDue > 0 }?.let { NextInfo(e.id, it.nextDue) } }.minByOrNull { it.dueAt }

  override fun active(ctx: Context): ActiveInfo? {
    val s = Engine.load(ctx)
    val o = Core.leader(s.occs(), Engine.now()) ?: return null
    val e = s.byOcc(o.id) ?: return null
    return ActiveInfo(o.id, e.id, if (Core.escalates(o.cfg)) Core.stageAt(o, Engine.now()) + 1 else 1, o.due)
  }

  override fun challengeFor(ctx: Context, occId: String): Challenge? {
    val e = Engine.load(ctx).byOcc(occId) ?: return null
    val ch = (e.occDef ?: e.live ?: e.def).optJSONObject("challenge") ?: return null
    val k = ch.optString("extra").takeIf { it.isNotEmpty() && !ch.isNull("extra") } ?: return null
    return Challenge(k, ch.optString("code").takeIf { !ch.isNull("code") && it.isNotEmpty() }, ch.optString("nfc").takeIf { !ch.isNull("nfc") && it.isNotEmpty() }, ch.optInt("steps"))
  }

  /** qr/nfc: the proof is the enrolled hash (constant-time compare); motion: `shake:N` (N >= 10) or `steps:N` (N >= the reminder's target). math/pattern are web-UI challenges with no native proof. */
  override fun checkIn(ctx: Context, occId: String, kind: String, proof: String): Boolean {
    val ch = challengeFor(ctx, occId) ?: return false
    if (ch.kind != kind || proof.isEmpty()) return false
    val ok = when (kind) {
      "qr" -> Enroll.same(ch.code, proof)
      "nfc" -> Enroll.same(ch.nfc, proof)
      "motion" -> proof.substringAfter(':', "").toIntOrNull()?.let { n -> if (proof.startsWith("shake:")) n >= 10 else proof.startsWith("steps:") && n >= maxOf(1, ch.steps) } == true
      else -> false
    }
    return ok && Engine.checkedIn(ctx, occId)
  }

  override fun openApp(ctx: Context, occId: String?) {
    val rem = occId?.let { Engine.remOf(ctx, it) }
    ctx.startActivity(Intent(ctx, AlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      .apply { if (occId != null && rem != null) putExtra(Engine.EXTRA_OCC, occId).putExtra(Engine.EXTRA_REM, rem) })
  }

  /** From the most recently saved reminder that has a confirmed record (its sound/outputs), time = now + minutes, once, new id. Null when nothing was ever confirmed. */
  override fun createQuick(ctx: Context, minutesFromNow: Int): String? {
    if (minutesFromNow !in 1..1440) return null
    val base = Engine.load(ctx).entries.mapNotNull { it.live }.filter { Rem.confirmed(it) }.maxByOrNull { Rem.confirmedAt(it) } ?: return null
    val t = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault()).plusMinutes(minutesFromNow.toLong())
    val id = Rem.newId()
    val d = Rem.copy(base).put("id", id).put("rev", 1).put("title", "").put("time", "%02d:%02d".format(t.hour, t.minute))
      .put("recur", JSONObject().put("kind", "once").put("date", t.toLocalDate().toString()).put("days", org.json.JSONArray()).put("dates", org.json.JSONArray()).put("every", 1).put("start", JSONObject.NULL).put("skip", org.json.JSONArray()).put("skipNext", false))
      .put("confirmed", JSONObject().put("rev", 1).put("at", Engine.now())) // re-uses an already-confirmed sound/outputs profile
    return if (Engine.save(ctx, d) is SaveRes.Ok) id else null
  }
}

/** The session's calls into lane A2's adapters. Best effort: nothing here can throw into, delay or replace ringing. */
object ExtrasHook {
  private fun safe(f: () -> Unit) { try { f() } catch (e: Throwable) { android.util.Log.w("MomAlarm", "extras hook failed: $e") } }
  fun onStage(c: Context, occId: String, stage: Int) = safe { ExtrasOutputs.onStage(c, occId, stage) }
  fun onIdle(c: Context) = safe { ExtrasOutputs.onIdle(c) }
  fun refresh(c: Context) = safe { ExtrasOutputs.refresh(c) }

  /** After reminders change: surfaces refresh, and the global overlay / webhook adapters follow the reminders' own `present.overlay` / `webhook` fields. */
  fun sync(c: Context, s: Store) = safe {
    val live = s.entries.filter { it.st.sched?.enabled == true }.mapNotNull { it.live }
    ExtrasBridge.call(c, "extras.overlay.set", JSONObject().put("on", live.any { it.getJSONObject("present").optBoolean("overlay") && Settings.canDrawOverlays(c) }))
    val w = live.firstNotNullOfOrNull { it.optJSONObject("webhook") }
    ExtrasBridge.call(c, "extras.webhook.set", JSONObject().put("url", w?.optString("url") ?: "").put("token", w?.takeIf { !it.isNull("token") }?.optString("token") ?: ""))
    ExtrasOutputs.refresh(c)
  }
}
