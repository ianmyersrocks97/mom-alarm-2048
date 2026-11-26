package com.mominc.alarm2048

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.security.SecureRandom

/** Result of validating an incoming reminder record. */
sealed class Norm {
  data class Ok(val def: JSONObject) : Norm()
  data class Bad(val field: String) : Norm()
}

/** The shared reminder record (CONTRACT) as a JSON object: unknown fields are preserved, derived `_x` fields never stored. */
object Rem {
  /** contract sound id -> bundled res/raw name */
  val SOUNDS = linkedMapOf("air-horn" to "adhd_air_horn", "train-horn" to "adhd_train_horn", "buzzer" to "adhd_industrial_buzzer", "crash" to "adhd_crash_alarm")
  val SOUND_NAMES = linkedMapOf("air-horn" to "Air Horn", "train-horn" to "Train Horn", "buzzer" to "Industrial Buzzer", "crash" to "Crash Alarm")
  val VIBES = setOf("off", "pulse", "heartbeat", "sos", "rapid", "wave")
  val TORCH = setOf("off", "steady", "pulse")
  val EXTRAS = setOf("qr", "nfc", "motion", "math", "pattern")
  val KINDS = setOf("once", "daily", "weekly", "dates", "interval")
  /** Fields whose change needs the review/confirm step (they change what the alarm does to the person). Everything else applies to a confirmed reminder at once. */
  val INTRUSIVE = listOf("escalate", "sound", "speak", "vibrate", "torch", "screen", "present", "challenge", "webhook")

  fun newId(): String = "r_" + ByteArray(5).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

  fun defaults(id: String): JSONObject = JSONObject(
    "{\"id\":\"$id\",\"rev\":1,\"enabled\":true,\"title\":\"\",\"time\":\"07:00\"," +
      "\"recur\":{\"kind\":\"daily\",\"days\":[],\"date\":null,\"dates\":[],\"every\":1,\"start\":null,\"skip\":[],\"skipNext\":false}," +
      "\"tz\":{\"mode\":\"device\",\"zone\":null},\"escalate\":true," +
      "\"sound\":{\"stage\":[\"\",\"\",\"\",\"\"],\"rotate\":false,\"pattern\":\"burst\",\"volume\":80,\"ramp\":null,\"streamBoost\":false}," +
      "\"speak\":\"off\",\"vibrate\":{\"pattern\":\"off\",\"strength\":100},\"torch\":\"off\"," +
      "\"screen\":{\"brightness\":100,\"border\":true,\"pulse\":false}," +
      "\"present\":{\"fullScreen\":true,\"lockScreen\":true,\"wake\":true,\"overlay\":false}," +
      "\"snooze\":0,\"challenge\":{\"extra\":null,\"code\":null,\"nfc\":null,\"steps\":0},\"webhook\":null,\"confirmed\":null}")

  private fun merge(base: JSONObject, over: JSONObject?): JSONObject {
    val out = JSONObject(base.toString())
    if (over != null) for (k in over.keys()) {
      if (k.startsWith("_")) continue
      val b = out.opt(k); val o = over.opt(k)
      if (b is JSONObject && o is JSONObject) out.put(k, merge(b, o)) else out.put(k, o)
    }
    return out
  }

  private fun num(o: JSONObject, k: String, lo: Int, hi: Int): Boolean =
    o.has(k) && !o.isNull(k) && o.opt(k) is Number && o.optDouble(k).let { it == Math.floor(it) && it >= lo && it <= hi }

  /** Validate + fill defaults. Returns the first bad field name (dotted). */
  fun normalize(raw: JSONObject): Norm {
    val id = raw.optString("id").ifEmpty { newId() }
    val d = merge(defaults(id), raw).put("id", id)
    fun bad(f: String) = Norm.Bad(f)
    if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return bad("id")
    if (!num(d, "rev", 1, Int.MAX_VALUE)) return bad("rev")
    if (d.opt("enabled") !is Boolean) return bad("enabled")
    if (d.opt("title") !is String || d.getString("title").length > 200) return bad("title")
    if (!d.optString("time").matches(Regex("([01]\\d|2[0-3]):[0-5]\\d"))) return bad("time")
    val r = d.optJSONObject("recur") ?: return bad("recur")
    val kind = r.optString("kind")
    if (kind !in KINDS) return bad("recur.kind")
    fun date(s: Any?) = s is String && try { LocalDate.parse(s); true } catch (_: Exception) { false }
    when (kind) {
      "weekly" -> { val a = r.optJSONArray("days"); if (a == null || a.length() == 0 || (0 until a.length()).any { a.optInt(it, -1) !in 0..6 }) return bad("recur.days") }
      "dates" -> { val a = r.optJSONArray("dates"); if (a == null || a.length() == 0 || (0 until a.length()).any { !date(a.opt(it)) }) return bad("recur.dates") }
      "interval" -> { if (!num(r, "every", 1, 3650)) return bad("recur.every"); if (!date(r.opt("start"))) return bad("recur.start") }
      "once" -> if (!r.isNull("date") && !date(r.opt("date"))) return bad("recur.date")
    }
    val sk = r.optJSONArray("skip"); if (sk != null && (0 until sk.length()).any { !date(sk.opt(it)) }) return bad("recur.skip")
    val tz = d.optJSONObject("tz") ?: return bad("tz")
    if (tz.optString("mode") !in setOf("device", "fixed")) return bad("tz.mode")
    if (tz.optString("mode") == "fixed") try { ZoneId.of(tz.optString("zone")) } catch (_: Exception) { return bad("tz.zone") }
    if (d.opt("escalate") !is Boolean) return bad("escalate")
    val s = d.optJSONObject("sound") ?: return bad("sound")
    val st = s.optJSONArray("stage")
    if (st == null || st.length() != 4 || (0 until 4).any { st.opt(it) !is String || (st.getString(it).isNotEmpty() && st.getString(it) !in SOUNDS) }) return bad("sound.stage")
    if (s.optString("pattern") !in setOf("burst", "continuous")) return bad("sound.pattern")
    if (!num(s, "volume", 0, 100)) return bad("sound.volume")
    s.optJSONObject("ramp")?.let { if (!num(it, "from", 0, 100) || !num(it, "to", 0, 100) || !num(it, "secs", 1, 300)) return bad("sound.ramp") }
    if (d.optString("speak") !in setOf("off", "title")) return bad("speak")
    val v = d.optJSONObject("vibrate") ?: return bad("vibrate")
    if (v.optString("pattern") !in VIBES || !num(v, "strength", 1, 100)) return bad("vibrate")
    if (d.optString("torch") !in TORCH) return bad("torch")
    val sc = d.optJSONObject("screen") ?: return bad("screen")
    if (!num(sc, "brightness", 0, 100)) return bad("screen.brightness")
    val p = d.optJSONObject("present") ?: return bad("present")
    if (listOf("fullScreen", "lockScreen", "wake", "overlay").any { p.opt(it) !is Boolean }) return bad("present")
    if (!num(d, "snooze", 0, 3600)) return bad("snooze")
    val ch = d.optJSONObject("challenge") ?: return bad("challenge")
    if (!ch.isNull("extra") && ch.optString("extra") !in EXTRAS) return bad("challenge.extra")
    if (!num(ch, "steps", 0, 100000)) return bad("challenge.steps")
    if (!d.isNull("webhook")) { val w = d.optJSONObject("webhook"); if (w == null || !w.optString("url").startsWith("https://")) return bad("webhook") }
    if (!d.isNull("confirmed")) { val c = d.optJSONObject("confirmed"); if (c == null || !num(c, "rev", 0, Int.MAX_VALUE) || c.opt("at") !is Number) return bad("confirmed") }
    return Norm.Ok(d)
  }

  fun time(d: JSONObject): Pair<Int, Int> = d.getString("time").split(":").let { it[0].toInt() to it[1].toInt() }
  fun stageSounds(d: JSONObject): List<String> = d.getJSONObject("sound").getJSONArray("stage").let { a -> (0 until 4).map { a.getString(it) } }
  fun soundChosen(d: JSONObject) = stageSounds(d).all { it in SOUNDS }
  /** Armed only when the review step confirmed THIS revision and every stage has a sound (a new alarm never starts with a preselected sound). */
  fun confirmed(d: JSONObject) = d.optJSONObject("confirmed")?.let { it.optInt("rev", -1) == d.optInt("rev") } == true && soundChosen(d)
  fun confirmedAt(d: JSONObject): Long = d.optJSONObject("confirmed")?.optLong("at") ?: 0L

  /** What [Core] needs: sound (stage 1's, null while unchosen), escalation opt-in, vibration, full-screen, text. */
  fun config(d: JSONObject): Config {
    val first = stageSounds(d).firstOrNull()?.let { SOUNDS[it] }
    return Config(if (soundChosen(d)) first else null, 3, d.optBoolean("escalate", true), d.getJSONObject("vibrate").optString("pattern") != "off", false,
      d.getJSONObject("present").optBoolean("fullScreen"), d.optString("title").trim().take(Cfg.LABEL_MAX).ifEmpty { null })
  }

  /** Which bundled sound plays for [st] (0-based stage) at alert number [attempt]; rotation walks the distinct chosen sounds deterministically. Falls back to the packaged horn. */
  fun pickSound(stage: List<String>, st: Int, rotate: Boolean, attempt: Int): String {
    val pool = stage.filter { it in SOUNDS }.distinct()
    val id = if (rotate && pool.isNotEmpty()) pool[Math.floorMod(attempt, pool.size)] else stage.getOrNull(st.coerceIn(0, 3))
    return SOUNDS[id] ?: Cfg.FALLBACK_SOUND
  }

  fun copy(d: JSONObject) = JSONObject(d.toString())

  /** The record minus what a revision bump / confirmation / derived data must not count as an edit. */
  fun comparable(d: JSONObject) = copy(d).apply { remove("rev"); remove("confirmed"); keys().asSequence().filter { it.startsWith("_") }.toList().forEach { remove(it) } }.toString()

  /**
   * Final rev + confirmation for an incoming record against the stored one. The settings UI sends `rev: old+1` with `confirmed: {rev: old+1}`: that rev is
   * kept (never bumped twice) and `confirmed` is re-pointed at the final rev, so the reminder arms. An unchanged record never bumps.
   */
  fun rebase(old: JSONObject?, def: JSONObject, now: Long): JSONObject {
    val inRev = def.getInt("rev"); val cf = def.optJSONObject("confirmed")
    val review = cf != null && cf.optInt("rev", -1) == inRev
    val rev = if (old == null) inRev else if (comparable(def) != comparable(old)) maxOf(old.getInt("rev") + 1, inRev) else old.getInt("rev")
    def.put("rev", rev)
    if (review) def.put("confirmed", JSONObject().put("rev", rev).put("at", cf!!.optLong("at").takeIf { it > 0 } ?: now))
    return def
  }

  /** Ordinary export: everything but credentials (webhook token) and derived fields. */
  fun forExport(d: JSONObject): JSONObject {
    val o = copy(d)
    o.keys().asSequence().filter { it.startsWith("_") }.toList().forEach { o.remove(it) }
    o.optJSONObject("webhook")?.put("token", JSONObject.NULL)
    return o
  }

  private fun idOf(res: String?) = SOUNDS.entries.firstOrNull { it.value == res }?.key ?: ""

  /** 0.3.0 single schedule -> contract record (id "daily" kept so occurrence ids and the saved board stay valid). */
  fun fromLegacy(sc: Schedule): JSONObject {
    val d = defaults(sc.id)
    val sid = idOf(sc.cfg.sound)
    d.put("rev", maxOf(1, sc.cfgRev)).put("enabled", sc.enabled).put("title", sc.cfg.task ?: "")
      .put("time", "%02d:%02d".format(sc.hour, sc.minute)).put("escalate", sc.cfg.followUps)
    d.getJSONObject("sound").put("stage", JSONArray(listOf(sid, sid, sid, sid)))
    d.getJSONObject("vibrate").put("pattern", if (sc.cfg.vibrate) "pulse" else "off")
    d.getJSONObject("present").put("fullScreen", sc.cfg.fullScreen)
    sc.conf?.takeIf { it.cfgRev == sc.cfgRev && sc.cfg.sound != null }?.let { d.put("confirmed", JSONObject().put("rev", d.getInt("rev")).put("at", it.at)) }
    return d
  }
}
