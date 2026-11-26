package com.mominc.alarm2048

import android.app.Application
import android.content.Context
import android.content.Intent
import com.mominc.alarm2048.extra.ActiveInfo
import com.mominc.alarm2048.extra.Challenge
import com.mominc.alarm2048.extra.Extras
import com.mominc.alarm2048.extra.ExtrasHost
import com.mominc.alarm2048.extra.NextInfo
import org.json.JSONObject

/** Process start: publish the host the adapters consume, and put right any alarm-stream raise a killed session left behind. */
class App : Application() {
  override fun onCreate() {
    super.onCreate()
    Extras.host = HostImpl
    if (DirectBoot.unlocked(this)) restoreStreamBoost(this) else Unit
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

  /** qr/nfc/motion are verifiable natively (payload / step count); math and pattern are web-UI challenges with no native proof, so they are refused here. */
  override fun checkIn(ctx: Context, occId: String, kind: String, proof: String): Boolean {
    val ch = challengeFor(ctx, occId) ?: return false
    if (ch.kind != kind || proof.isEmpty()) return false
    val ok = when (kind) {
      "qr" -> ch.code != null && proof == ch.code
      "nfc" -> ch.nfc != null && proof == ch.nfc
      "motion" -> (proof.toIntOrNull() ?: -1) >= maxOf(1, ch.steps)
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

/**
 * ROUND 2 CALL SITE. Lane A2's `extra.ExtrasOutputs.onStage(ctx, occId, stage)` / `onIdle(ctx)` (widget, tile, overlay, webhook refresh) are looked up by
 * reflection so this build compiles and runs without them: a missing class or method is a silent no-op, and a failing one can never touch the alarm.
 */
object ExtrasHook {
  private const val CLS = "com.mominc.alarm2048.extra.ExtrasOutputs"
  private fun call(name: String, types: Array<Class<*>>, vararg args: Any?) {
    try {
      val k = Class.forName(CLS)
      val m = k.getMethod(name, *types)
      m.invoke(if (java.lang.reflect.Modifier.isStatic(m.modifiers)) null else k.getField("INSTANCE").get(null), *args)
    } catch (_: ClassNotFoundException) { /* lane A2 not merged yet */ } catch (_: NoSuchMethodException) { } catch (e: Throwable) { android.util.Log.w("MomAlarm", "extras hook $name failed: $e") }
  }
  fun onStage(c: Context, occId: String, stage: Int) = call("onStage", arrayOf(Context::class.java, String::class.java, Int::class.javaPrimitiveType!!), c, occId, stage)
  fun onIdle(c: Context) = call("onIdle", arrayOf(Context::class.java), c)
}
