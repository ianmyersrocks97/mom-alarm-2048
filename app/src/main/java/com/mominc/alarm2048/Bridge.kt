package com.mominc.alarm2048

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** What the bridge needs from the Activity: system screens, SAF file pickers, the updater. */
interface Host {
  fun request(cap: String)
  fun exportFile(text: String, done: (Boolean) -> Unit)
  fun importFile(done: (String?) -> Unit)
  fun checkUpdate()
  fun applyUpdate()
  fun emit(evt: String)
}

/**
 * Small versioned bridge, reachable only from our bundled origin (main frame). Every op is narrow and validated against native state; nothing here can
 * complete an occurrence except a validated solve / loss / emergency hold. Board ops keep their session tokens; the settings ops back the contract adapter.
 */
object Bridge {
  const val MAX_TEXT = 1_000_000
  private val ID = Regex("[A-Za-z0-9_-]{1,64}")

  fun handle(c: Context, raw: String, host: Host, reply: (String) -> Unit) {
    val id = try { JSONObject(raw).opt("id") } catch (e: Exception) { null }
    try {
      if (raw.length > MAX_TEXT + 4096) return reply(err(id, "too_big"))
      val m = JSONObject(raw)
      if (m.optInt("v") != 1) return reply(err(id, "version"))
      val occ = if (m.isNull("occId")) null else m.optString("occId")
      val board = if (m.isNull("boardId")) null else m.optString("boardId")
      val token = m.optString("token", null)
      val alarmOk = occ != null && Engine.tokens.valid(token, occ, board)
      fun rid(): String? = m.optString("rid").takeIf { it.matches(ID) }
      val type = m.optString("type")
      if (type.startsWith("extras.")) return reply(data(id, com.mominc.alarm2048.extra.ExtrasBridge.call(c, type, m.optJSONObject("args") ?: JSONObject()))) // lane A2's narrow ops (it validates; unknown -> unknown_op)
      reply(when (type) {
        // ---- board (token-bound) ----
        "context" -> ok(id, context(c, occ))
        "persist" -> if (!Engine.tokens.valid(token, occ, board)) err(id, "stale") else {
          Engine.persist(c, occ, board, m.getString("snapshot"), m.optLong("score"), m.optInt("moves")); ok(id, null)
        }
        "ack" -> if (!alarmOk) err(id, "stale") else { Engine.ack(c, occ!!); ok(id, null) } // no context: re-issuing tokens would stale the live session
        "solved" -> if (!alarmOk || board == null) err(id, "stale")
        else if (m.optInt("value") != Cfg.WIN_VALUE || m.optInt("tier") < Cfg.WIN_TIER) err(id, "not2048")
        else Engine.solved(c, occ!!, board, m.getInt("tier")).let { if (it == Solve.REJECTED) err(id, "rejected") else ok(id, context(c, null)) }
        "lost" -> if (!alarmOk || board == null) err(id, "stale") else if (Engine.lost(c, occ!!, board)) ok(id, context(c, null)) else err(id, "playable")
        // extra games (brick, ...): {occId, boardId, token, roundId:"<boardId>:<n>", gameId, rulesVersion, outcome:"won"|"lost", finalState:{...}}; native re-judges from finalState (Games.judge)
        "gameDone" -> if (!alarmOk || board == null) err(id, "stale") else {
          val gid = m.optString("gameId")
          if (gid !in Games.IDS) err(id, "unknown_game")
          else if (Engine.gameDone(c, occ!!, board, m.optString("roundId"), gid, m.optInt("rulesVersion", -1), m.optString("outcome"), m.optJSONObject("finalState"))) ok(id, context(c, null)) else err(id, "rejected")
        }
        // the hold itself is the UI's; native refuses a claim that is clearly shorter than the ~3 s hold
        "emergency" -> if (occ == null || Engine.remOf(c, occ) == null) err(id, "stale") else if (m.optLong("heldMs") < Cfg.EMERGENCY_HOLD_MS) err(id, "hold") else { Engine.emergency(c, occ); ok(id, context(c, null)) }
        "snooze" -> if (occ == null) err(id, "stale") else data(id, JSONObject().put("until", Engine.snooze(c, occ)))
        "stage" -> Engine.load(c).let { s -> ok(id, JSONObject().put("stage", Engine.stage(s) + 1).put("unlockAt", s.entries.maxOfOrNull { Core.offUnlockAt(it.st) } ?: 0L).put("active", s.entries.count { it.st.active })) }
        // ---- contract adapter ----
        "list" -> data(id, Engine.list(c))
        "save" -> when (val r = Engine.save(c, m.getJSONObject("reminder"))) {
          is SaveRes.Ok -> data(id, JSONObject().put("reminder", Engine.list(c).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.first { it.getString("id") == r.def.getString("id") } }))
          is SaveRes.Bad -> JSONObject().put("id", id).put("ok", false).put("err", "invalid").put("field", r.field).toString()
          is SaveRes.Locked -> locked(id, r.remainingMs)
        }
        "remove" -> rid()?.let { fin(id, Engine.remove(c, it)) } ?: err(id, "invalid")
        "setEnabled" -> rid()?.let { fin(id, Engine.setEnabled(c, it, m.getBoolean("on"))) } ?: err(id, "invalid")
        "caps" -> data(id, Caps.all(c))
        "request" -> m.optString("cap").takeIf { it in Caps.IDS }?.let { host.request(it); data(id, Caps.all(c).getJSONObject(it)) } ?: err(id, "invalid")
        "audition" -> m.optString("kind").takeIf { it in setOf("sound", "vibrate", "torch", "speak", "screen") }?.let { k ->
          val r = Audition.start(c, k, m.optJSONObject("value"))
          if (r !in setOf("busy", "bad", "screen_is_ui", "off")) Engine.recordDiag(c, k, r.startsWith("ok"), r)
          data(id, JSONObject().put("result", r))
        } ?: err(id, "invalid")
        "auditionStop" -> { Audition.stop(); ok(id, null) }
        "diagnose" -> data(id, JSONObject().put("started", Diagnose.run(c, rid())))
        "snapshot" -> data(id, Snap.build(Engine.load(c), Engine.now(), Caps.all(c)))
        "history" -> data(id, Engine.load(c).history.takeLast(200).reversed().let { JSONArray(it) })
        "export" -> data(id, JSONObject().put("text", Backup.export(Engine.load(c))))
        "exportFile" -> { host.exportFile(Backup.export(Engine.load(c))) { yes -> reply(data(id, JSONObject().put("saved", yes))) }; return }
        "importFile" -> { host.importFile { text -> reply(if (text == null) err(id, "cancelled") else data(id, Backup.import(c, text))) }; return }
        "import" -> data(id, Backup.import(c, m.getString("text")))
        "checkUpdate" -> { host.checkUpdate(); data(id, updateJson()) }
        "applyUpdate" -> { host.applyUpdate(); data(id, updateJson()) }
        "getPrefs" -> data(id, Engine.load(c).prefs)
        "setPrefs" -> { Engine.txn(c, { s -> s.copy(prefs = JSONObject().put("reducedMotion", m.optBoolean("reducedMotion")).put("highContrast", m.optBoolean("highContrast"))) to Unit }); data(id, Engine.load(c).prefs) }
        else -> err(id, "unknown")
      })
    } catch (e: Exception) { reply(err(id, "bad:" + e.javaClass.simpleName)) }
  }

  private fun updateJson() = JSONObject().put("state", Updates.phase).put("version", Updates.version ?: JSONObject.NULL)

  private fun fin(id: Any?, r: Any): String = when (r) {
    "ok" -> ok(id, null)
    is SaveRes.Locked -> locked(id, r.remainingMs)
    else -> err(id, "invalid")
  }

  private fun ok(id: Any?, ctx: JSONObject?) = JSONObject().put("id", id).put("ok", true).put("ctx", ctx ?: JSONObject.NULL).toString()
  private fun data(id: Any?, d: Any) = JSONObject().put("id", id).put("ok", true).put("data", d).toString()
  private fun locked(id: Any?, ms: Long) = JSONObject().put("id", id).put("ok", false).put("err", "locked").put("remainingMs", ms).toString()
  private fun err(id: Any?, why: String) = JSONObject().put("id", id).put("ok", false).put("err", why).toString()

  /** Board context for the web layer. A token is issued only for the ONE alarm shown (the requested occurrence, else the leader) so other sessions are not staled. */
  private fun context(c: Context, want: String?): JSONObject {
    val s = Engine.load(c)
    val now = Engine.now()
    val j = JSONObject().put("tier", Cfg.WIN_TIER).put("value", Cfg.WIN_VALUE).put("schema", Cfg.BOARD_SCHEMA)
    val lead = Core.leader(s.occs(), now)
    val target = s.byOcc(want)?.takeIf { it.st.active } ?: s.byOcc(lead?.id)
    j.put("alarms", JSONArray(s.entries.filter { it.st.active }.map { e ->
      val o = e.st.occ!!
      JSONObject().put("occId", o.id).put("reminderId", e.id).put("title", o.cfg.task ?: JSONObject.NULL).put("due", o.due)
        .put("stage", if (Core.escalates(o.cfg)) Core.stageAt(o, now) + 1 else 1).put("snooze", (e.occDef ?: e.live ?: e.def).optInt("snooze", 0))
    }))
    val o = target?.st?.occ
    if (target != null && o != null && target.st.active && target.st.board != null) {
      val b = target.st.board
      j.put("alarm", JSONObject().put("occId", o.id).put("reminderId", target.id).put("boardId", b.id).put("token", Engine.tokens.issue(o.id, b.id))
        .put("snapshot", b.snapshot ?: JSONObject.NULL).put("score", b.score).put("moves", b.moves).put("task", o.cfg.task ?: JSONObject.NULL))
    }
    j.put("stage", Engine.stage(s) + 1).put("unlockAt", target?.let { Core.offUnlockAt(it.st) } ?: 0L).put("settings", Engine.wantSettings.also { Engine.wantSettings = false })
    j.put("free", JSONObject().put("token", Engine.tokens.issue(null, null)).put("snapshot", s.free.snapshot ?: JSONObject.NULL).put("score", s.free.score).put("moves", s.free.moves))
    return j
  }
}

/** Export / import: schema-validated, no credentials. Imported reminders arrive UNARMED (no confirmation): the person reviews and picks sounds again. */
object Backup {
  const val SCHEMA = "mom-2048-reminders"
  const val MAX = 1000

  fun export(s: Store): String = JSONObject().put("schema", SCHEMA).put("v", 1).put("exportedAt", System.currentTimeMillis())
    .put("reminders", JSONArray(s.entries.map { Rem.forExport(it.def) })).put("history", JSONArray(s.history.takeLast(200))).toString()

  /** Pure validation: the reminders that pass, or null when the document is not ours. */
  fun parse(text: String): List<JSONObject>? = try {
    if (text.length > Bridge.MAX_TEXT) null else {
      val j = JSONObject(text)
      val a = j.getJSONArray("reminders")
      if (j.optString("schema") != SCHEMA || j.optInt("v") != 1 || a.length() > MAX) null
      else (0 until a.length()).map { i -> (Rem.normalize(a.getJSONObject(i)) as? Norm.Ok)?.def ?: return null }
    }
  } catch (_: Exception) { null }

  fun import(c: Context, text: String): JSONObject {
    val list = parse(text) ?: return JSONObject().put("ok", false).put("error", "invalid")
    var added = 0
    for (d in list) {
      if (Engine.load(c).find(d.getString("id")) != null) continue // already present: never overwrite a live reminder
      d.put("confirmed", JSONObject.NULL).put("rev", 1)
      d.optJSONObject("webhook")?.put("token", JSONObject.NULL)
      if (Engine.save(c, d) is SaveRes.Ok) added++
    }
    return JSONObject().put("ok", true).put("count", added)
  }
}

/** Diagnostics: runs each output the reminder selected, one after another, and records what was observed (Engine.recordDiag via Audition callers). */
object Diagnose {
  private val h = android.os.Handler(android.os.Looper.getMainLooper())

  fun run(c: Context, rem: String?): JSONArray {
    val d = (rem?.let { Engine.load(c).find(it)?.def } ?: Rem.defaults("diag")).let { Rem.copy(it) }
    val steps = ArrayList<Pair<String, JSONObject>>()
    val snd = d.getJSONObject("sound")
    steps.add("sound" to JSONObject().put("id", Rem.stageSounds(d).firstOrNull { it.isNotEmpty() } ?: "air-horn").put("volume", snd.optInt("volume", 80)))
    d.getJSONObject("vibrate").let { if (it.optString("pattern") != "off") steps.add("vibrate" to JSONObject().put("pattern", it.optString("pattern")).put("strength", it.optInt("strength", 100))) }
    if (d.optString("torch") != "off") steps.add("torch" to JSONObject().put("mode", d.optString("torch")))
    if (d.optString("speak") == "title") steps.add("speak" to JSONObject().put("text", d.optString("title").ifBlank { "Reminder" }))
    steps.forEachIndexed { i, (k, v) ->
      h.postDelayed({
        val r = Audition.start(c, k, v)
        if (r !in setOf("busy", "bad", "off")) Engine.recordDiag(c, k, r.startsWith("ok"), r)
      }, i * 3500L)
    }
    return JSONArray(steps.map { it.first })
  }
}
