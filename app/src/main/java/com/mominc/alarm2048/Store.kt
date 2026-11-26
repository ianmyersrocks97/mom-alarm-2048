package com.mominc.alarm2048

import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

/**
 * One reminder: [def] = the latest saved record (what the editor shows); [live] = the last CONFIRMED record (what is scheduled and rung; null until the
 * first confirmation); [occDef] = [live] as it was when the running occurrence fired (later edits never touch it); [st] = the per-reminder [Core] state
 * (schedule, occurrence, board, alert session). [slot] is a small stable int that namespaces notification ids. [snoozeUntil] pauses outputs only.
 */
data class Entry(val slot: Int, val def: JSONObject, val live: JSONObject?, val occDef: JSONObject?, val st: State, val snoozeUntil: Long = 0) {
  val id: String get() = def.getString("id")
  fun toJson(): JSONObject = JSONObject().put("slot", slot).put("def", def).put("live", live ?: JSONObject.NULL).put("occ", occDef ?: JSONObject.NULL)
    .put("snz", snoozeUntil).put("st", st.toJson())

  companion object {
    fun fromJson(j: JSONObject) = Entry(j.getInt("slot"), j.getJSONObject("def"), j.optJSONObject("live"), j.optJSONObject("occ"), State.fromJson(j.getString("st")), j.optLong("snz"))
  }
}

/** Everything durable: reminders, the shared free-play board, history, prefs, observed capability diagnostics. */
data class Store(
  val entries: List<Entry>, val nextSlot: Int, val free: Free, val history: List<JSONObject>, val prefs: JSONObject, val diag: JSONObject,
) {
  fun find(id: String?) = entries.firstOrNull { it.id == id }
  fun byOcc(occ: String?) = if (occ == null) null else entries.firstOrNull { it.st.occ?.id == occ }
  fun replace(e: Entry) = copy(entries = entries.map { if (it.id == e.id) e else it })
  fun occs() = entries.map { it.st.occ }

  fun toJson(): String = JSONObject().put("v", 4).put("slot", nextSlot).put("rem", JSONArray(entries.map { it.toJson() }))
    .put("free", JSONObject().put("snap", free.snapshot ?: JSONObject.NULL).put("score", free.score).put("moves", free.moves))
    .put("hist", JSONArray(history)).put("prefs", prefs).put("diag", diag).toString()

  companion object {
    const val MAX_HISTORY = 500
    val EMPTY = Store(emptyList(), 1, Free(null, 0, 0), emptyList(), JSONObject("{\"reducedMotion\":false,\"highContrast\":false}"), JSONObject())

    fun fromJson(text: String?): Store? = try {
      val j = JSONObject(text ?: return null)
      val f = j.getJSONObject("free")
      Store((0 until j.getJSONArray("rem").length()).map { Entry.fromJson(j.getJSONArray("rem").getJSONObject(it)) }, j.getInt("slot"),
        Free(if (f.isNull("snap")) null else f.getString("snap"), f.getLong("score"), f.getInt("moves")),
        j.getJSONArray("hist").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }, j.getJSONObject("prefs"), j.optJSONObject("diag") ?: JSONObject())
    } catch (_: Exception) { null }

    /** First run of 0.4.0: the 0.3.0 single schedule + board + occurrence + free board become reminder "daily" (state kept verbatim). */
    fun migrate(old: State): Store {
      val sc = old.sched ?: return EMPTY.copy(free = old.free)
      val cfg = sc.cfg.copy(intensity = 3, tandem = false)
      val st = old.copy(sched = sc.copy(cfg = cfg), free = Free(null, 0, 0))
      val def = Rem.fromLegacy(sc.copy(cfg = cfg))
      val live = Rem.copy(def)
      val occDef = if (old.active) live else null
      return EMPTY.copy(entries = listOf(Entry(1, def, live, occDef, st)), nextSlot = 2, free = old.free)
    }
  }

  fun addHistory(h: JSONObject) = copy(history = (history + h).takeLast(MAX_HISTORY))
}

/** After a transition: refresh the derived pieces. */
object Settle {
  fun outcome(reason: String) = when (reason) {
    "WIN" -> "win"; "LOSS" -> "loss"; "EMERGENCY" -> "emergency"; "SETTINGS_OFF" -> "off"; "MISSED_WHILE_OFF" -> "missed"; "CHECKIN" -> "checkin"
    else -> "interrupted" // TIME_CHANGED and anything the system ended
  }

  /** History row when [old] -> [new] ended an occurrence (or recorded a missed one). */
  fun ended(rem: String, old: State, new: State, now: Long): JSONObject? {
    val o = new.occ ?: return null
    val before = old.occ
    val wasActive = before?.id == o.id && before.state == OccState.ACTIVE
    val freshMissed = o.state == OccState.MISSED && before?.id != o.id
    if (!(wasActive && o.state != OccState.ACTIVE) && !freshMissed) return null
    val stage = if (Core.escalates(o.cfg)) Core.stageAt(o, now) + 1 else 1
    return JSONObject().put("occId", o.id).put("reminderId", rem).put("dueAt", o.due).put("endedAt", now).put("outcome", outcome(o.reason)).put("stage", stage)
  }

  /** Recompute the schedule's next due from the confirmed record (after a fire / save / enable / boot). [after] is the instant it must be strictly after. */
  fun reschedule(e: Entry, after: Long, device: ZoneId): Entry {
    val live = e.live ?: return e
    val sc = e.st.sched ?: return e
    val act = e.st.occ?.takeIf { it.state == OccState.ACTIVE }
    val from = if (act != null) maxOf(after, act.due) else after
    val n = Recurrence.next(live.getJSONObject("recur"), live.getString("time"), Recurrence.zoneOf(live.optJSONObject("tz"), device), from)
    val nl = Rem.copy(live); val nd = Rem.copy(e.def)
    if (n != null) { nl.put("recur", JSONObject(n.recur.toString())); nd.put("recur", JSONObject(n.recur.toString())) } // skipNext consumed into `skip`
    return e.copy(live = nl, def = nd, st = e.st.copy(sched = sc.copy(nextDue = n?.at ?: 0L, recur = live.getJSONObject("recur").optString("kind"))))
  }
}

/** One audio owner: the highest unresolved stage across reminders, ties to the earliest due (the same order as the app-wide icon). */
object Arbiter {
  fun owner(entries: List<Entry>, now: Long): String? = Core.leader(entries.map { it.st.occ }, now)?.id
  /** Only the owner may start the sound session, and only when not snoozed. */
  fun mayRing(ownerOcc: String?, occ: String, snoozeUntil: Long, now: Long) = ownerOcc == occ && now >= snoozeUntil
}

/** PendingIntent identity strings: explicit component + unique data URI per reminder due slot / per occurrence; recreated identically to cancel. */
object PIds {
  fun due(rem: String) = "mom2048://due/$rem"
  fun repeat(rem: String, occ: String) = "mom2048://repeat/$rem/$occ"
  fun dismissed(rem: String, occ: String, nid: Int) = "mom2048://dismissed/$rem/$occ/$nid"
  fun open(rem: String, occ: String, code: Int) = "mom2048://open/$rem/$occ/$code"
  fun direct(rem: String) = "mom2048://direct/$rem"
  /** Notification id: slot namespace + the per-reminder alert id (1001..). */
  fun nid(slot: Int, local: Int) = slot * 100_000 + local
}

/** Visual snapshot (CONTRACT): stage -> emotion/intensity, icon id, unlock. */
object Snap {
  fun emotion(stage: Int?) = when (stage) { null, 1 -> "happy"; 2 -> "upset"; else -> "furious" }
  fun intensity(stage: Int?) = when (stage) { null -> 0.3; 1 -> 0.5; 2, 3 -> 0.7; else -> 1.0 }

  fun build(store: Store, now: Long, caps: JSONObject, saveState: String = "idle"): JSONObject {
    val lead = Core.leader(store.occs(), now)
    val e = store.byOcc(lead?.id)
    val stage = lead?.let { if (Core.escalates(it.cfg)) Core.stageAt(it, now) + 1 else 1 }
    val next = store.entries.mapNotNull { it.st.sched?.takeIf { s -> s.enabled && s.nextDue > 0 }?.nextDue }.minOrNull()
    return JSONObject().put("occId", lead?.id ?: JSONObject.NULL).put("reminderId", e?.id ?: JSONObject.NULL).put("dueAt", lead?.due ?: JSONObject.NULL).put("rev", e?.def?.optInt("rev") ?: 0).put("stage", stage ?: JSONObject.NULL)
      .put("emotion", emotion(stage)).put("intensity", intensity(stage)).put("iconId", "stage${stage ?: 1}")
      .put("offAllowed", store.entries.none { Core.offUnlockAt(it.st) > now }).put("unlockAt", lead?.let { Core.offUnlockAt(e!!.st) }?.takeIf { it > 0 } ?: JSONObject.NULL)
      .put("nextDue", next ?: JSONObject.NULL).put("capabilities", caps).put("saveState", saveState)
      .put("reducedMotion", store.prefs.optBoolean("reducedMotion")).put("highContrast", store.prefs.optBoolean("highContrast")).put("pendingSync", false)
  }
}
