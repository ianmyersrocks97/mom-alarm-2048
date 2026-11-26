package com.mominc.alarm2048

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId

/** Build constants. D08: the win target is the literal 2048 tile; the board stores tier indices (tier 12 == 2048). */
object Cfg {
  const val WIN_TIER = 12
  const val WIN_VALUE = 2048
  const val MAX_VISIBLE = 3
  const val BOARD_SCHEMA = "goon-tier-v1"
  /** Escalation stages in seconds from the due time T0 (NOT from when the alarm happened to be delivered); after the last one the cadence is [FOLLOW_MS]. */
  val STAGES_S = longArrayOf(0, 300, 480, 540)
  const val FOLLOW_MS = 30_000L
  /** Settings -> Turn off alarm is refused while an escalating occurrence is younger than this (T0 + 540 s == the stage 4 deadline). */
  const val OFF_LOCK_MS = 540_000L
  const val EMERGENCY_HOLD_MS = 2_500L // the UI asks for ~3 s; native refuses anything clearly shorter
  const val RING_MAX_MS = 20_000L // safety bound for ONE play of the chosen sound (the clips are 5.6-7.4 s, played once, never looped)
  const val LATE_FIRE_MS = 2 * 3_600_000L // a due time missed by more than this (device off) is recorded MISSED, never rung
  const val MAX_DELIVERIES = 24
  const val LABEL_MAX = 500 // the saved reminder text; only the notification preview is shorter ([Copy.PREVIEW])
  /** Stable sound ids == res/raw names. No default: the picker never preselects. */
  val SOUNDS = linkedMapOf("adhd_air_horn" to "Air Horn", "adhd_train_horn" to "Train Horn", "adhd_industrial_buzzer" to "Industrial Buzzer", "adhd_crash_alarm" to "Crash Alarm")
  const val FALLBACK_SOUND = "adhd_air_horn"
  const val LONG_NAME = "MOM's: 2048 Reminder"

  /** Occurrence / board id for reminder [rem]. The migrated 0.3.0 reminder ("daily") keeps its old `occ-<due>` ids so a running occurrence survives the upgrade. */
  fun occId(rem: String, due: Long) = if (rem == "daily") "occ-$due" else "occ-$rem-$due"
  fun boardId(rem: String, due: Long) = if (rem == "daily") "b1-$due" else "b1-$rem-$due"

  /** Offset of escalation slot [n] from activation. */
  fun offsetMs(n: Int): Long = if (n < STAGES_S.size) STAGES_S[n] * 1000 else STAGES_S.last() * 1000 + (n - STAGES_S.size + 1) * FOLLOW_MS
  /** Last slot whose offset is <= [elapsed]. */
  fun slotAt(elapsed: Long): Int {
    var n = 0
    while (offsetMs(n + 1) <= elapsed) n++
    return n
  }
  fun stageOf(slot: Int) = minOf(slot, STAGES_S.size - 1)
}

enum class OccState { PENDING, ACTIVE, COMPLETED, CANCELLED, MISSED }
enum class AlertState { READY, ALERTING, ACKNOWLEDGED, SILENCED }

/**
 * What the user explicitly chose. [sound] == null only for a schedule migrated from 0.1.0 (notification-only, never rung).
 * [followUps] is the per-reminder escalation opt-in (see [Core.escalates]); [task] is the reminder text; [intensity] and [tandem] are
 * kept for stored-state compatibility only (0.3.0 always escalates to stage 4 and posts no companion notice).
 */
data class Config(
  val sound: String?, val intensity: Int, val followUps: Boolean, val vibrate: Boolean, val tandem: Boolean, val fullScreen: Boolean, val task: String?,
) {
  companion object {
    /** What a 0.1.0 alarm did: rolling notices, no audio, no vibration. Kept so the saved alarm keeps working until re-armed. */
    val LEGACY = Config(null, 3, true, false, false, false, null)
  }
}

data class Confirmation(val cfgRev: Int, val at: Long, val summary: String)
/**
 * One reminder. [rev] kills old alarm intents (bumped on clock changes and Settings-off too); [cfgRev] only moves when the user confirms a new
 * configuration; [enabled] is false after Settings -> Turn off alarm (text/history stay, nothing is scheduled).
 */
data class Schedule(
  val id: String, val hour: Int, val minute: Int, val rev: Int, val nextDue: Long, val armed: Boolean,
  val recur: String, val cfg: Config, val cfgRev: Int, val conf: Confirmation?, val enabled: Boolean = true,
)
/** One due time. [cfg] is the configuration confirmed when it fired; later edits never change a running occurrence. */
data class Occurrence(
  val id: String, val due: Long, val rev: Int, val state: OccState, val activatedAt: Long, val completedAt: Long,
  val cfg: Config, val puzzleSolved: Boolean, val reason: String,
)
data class Board(val id: String, val snapshot: String?, val score: Long, val moves: Int)
/** The ringing/notifying episode of the ACTIVE occurrence. */
data class AlertSession(
  val occId: String, val state: AlertState, val slot: Int, val attempts: Int, val lastAt: Long, val nextAt: Long, val generation: Int,
  val posted: List<Int>, val ackAt: Long, val tandemStage: Int, val soundOn: Boolean,
)
/** One notification attempt. [result] is what the platform told us; [dismissedAt] only when the user swiped it away (deleteIntent). */
data class Delivery(val id: Int, val occId: String, val at: Long, val stage: Int, val kind: String, val result: String, val dismissedAt: Long)
data class Free(val snapshot: String?, val score: Long, val moves: Int)

data class State(
  val sched: Schedule?, val occ: Occurrence?, val board: Board?, val ses: AlertSession, val deliveries: List<Delivery>, val free: Free,
) {
  val active get() = occ?.state == OccState.ACTIVE
  val gen get() = ses.generation

  fun toJson(): String = JSONObject().apply {
    put("v", 2)
    sched?.let { put("sched", JSONObject().put("id", it.id).put("h", it.hour).put("m", it.minute).put("rev", it.rev).put("due", it.nextDue).put("armed", it.armed)
      .put("recur", it.recur).put("cfg", cfgJson(it.cfg)).put("cfgRev", it.cfgRev).put("en", it.enabled)
      .put("conf", it.conf?.let { c -> JSONObject().put("rev", c.cfgRev).put("at", c.at).put("sum", c.summary) } ?: JSONObject.NULL)) }
    occ?.let { put("occ", JSONObject().put("id", it.id).put("due", it.due).put("rev", it.rev).put("state", it.state.name).put("act", it.activatedAt).put("done", it.completedAt)
      .put("cfg", cfgJson(it.cfg)).put("puz", it.puzzleSolved).put("why", it.reason)) }
    board?.let { put("board", JSONObject().put("id", it.id).put("snap", it.snapshot ?: JSONObject.NULL).put("score", it.score).put("moves", it.moves)) }
    put("ses", JSONObject().put("occ", ses.occId).put("st", ses.state.name).put("slot", ses.slot).put("n", ses.attempts).put("last", ses.lastAt).put("next", ses.nextAt)
      .put("gen", ses.generation).put("posted", JSONArray(ses.posted)).put("ack", ses.ackAt).put("tandem", ses.tandemStage).put("sound", ses.soundOn))
    put("dels", JSONArray(deliveries.map { JSONObject().put("id", it.id).put("occ", it.occId).put("at", it.at).put("stage", it.stage).put("kind", it.kind).put("res", it.result).put("dis", it.dismissedAt) }))
    put("free", JSONObject().put("snap", free.snapshot ?: JSONObject.NULL).put("score", free.score).put("moves", free.moves))
  }.toString()

  companion object {
    val NO_SESSION = AlertSession("", AlertState.READY, 0, 0, 0, 0, 0, emptyList(), 0, -1, false)
    val EMPTY = State(null, null, null, NO_SESSION, emptyList(), Free(null, 0, 0))
    private fun JSONObject.str(k: String) = if (isNull(k)) null else getString(k)
    private fun cfgJson(c: Config) = JSONObject().put("sound", c.sound ?: JSONObject.NULL).put("int", c.intensity).put("fu", c.followUps).put("vib", c.vibrate)
      .put("tan", c.tandem).put("fs", c.fullScreen).put("task", c.task ?: JSONObject.NULL)
    private fun cfgOf(j: JSONObject?) = if (j == null) Config.LEGACY else Config(j.str("sound"), j.getInt("int"), j.getBoolean("fu"), j.getBoolean("vib"), j.getBoolean("tan"), j.getBoolean("fs"), j.str("task"))

    /** Reads v2 and migrates a 0.1.0 (v1) state: saved alarm and board survive; the alarm keeps its 0.1.0 behaviour until re-armed. */
    fun fromJson(text: String?): State {
      if (text.isNullOrBlank()) return EMPTY
      return try {
        val j = JSONObject(text)
        val s = j.optJSONObject("sched")?.let {
          Schedule(it.getString("id"), it.getInt("h"), it.getInt("m"), it.getInt("rev"), it.getLong("due"), it.getBoolean("armed"),
            it.optString("recur", "daily"), cfgOf(it.optJSONObject("cfg")), it.optInt("cfgRev", 0),
            it.optJSONObject("conf")?.let { c -> Confirmation(c.getInt("rev"), c.getLong("at"), c.getString("sum")) }, it.optBoolean("en", true))
        }
        val o = j.optJSONObject("occ")?.let {
          val st = it.getString("state").let { n -> if (n == "SCHEDULED") "PENDING" else n }
          Occurrence(it.getString("id"), it.getLong("due"), it.getInt("rev"), OccState.valueOf(st), it.getLong("act"), it.getLong("done"),
            cfgOf(it.optJSONObject("cfg")), it.optBoolean("puz", false), it.optString("why", ""))
        }
        val b = j.optJSONObject("board")?.let { Board(it.getString("id"), it.str("snap"), it.getLong("score"), it.getInt("moves")) }
        val f = j.getJSONObject("free")
        val free = Free(f.str("snap"), f.getLong("score"), f.getInt("moves"))
        val ses: AlertSession
        val dels: List<Delivery>
        if (j.has("ses")) {
          val e = j.getJSONObject("ses")
          val posted = e.getJSONArray("posted").let { a -> (0 until a.length()).map { a.getInt(it) } }
          ses = AlertSession(e.getString("occ"), AlertState.valueOf(e.getString("st")), e.getInt("slot"), e.getInt("n"), e.getLong("last"), e.getLong("next"),
            e.getInt("gen"), posted, e.getLong("ack"), e.getInt("tandem"), e.getBoolean("sound"))
          dels = j.getJSONArray("dels").let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { Delivery(it.getInt("id"), it.getString("occ"), it.getLong("at"), it.getInt("stage"), it.getString("kind"), it.getString("res"), it.getLong("dis")) } } }
        } else { // v1
          val d = j.getJSONObject("del")
          val posted = d.getJSONArray("posted").let { a -> (0 until a.length()).map { a.getInt(it) } }
          val active = o?.state == OccState.ACTIVE
          ses = AlertSession(o?.id ?: "", if (active) AlertState.ALERTING else AlertState.READY, 0, d.getInt("n"), d.getLong("last"), d.getLong("next"), d.getInt("gen"), posted, 0, -1, false)
          dels = emptyList()
        }
        State(s, o, b, ses, dels, free)
      } catch (e: Exception) {
        EMPTY
      }
    }
  }
}

/** The user's draft from the setup screen. [Core.apply] only commits it with a confirmation. */
data class Draft(val hour: Int, val minute: Int, val cfg: Config)

sealed class Applied {
  data class Ok(val state: State, val changed: Boolean) : Applied()
  /** The draft differs from the armed alarm and no "Arm this alarm" confirmation came with it. */
  object NeedsConfirm : Applied()
  object BadSound : Applied()
  /** Changing the reminder's time is refused (same lock as Turn off) while an escalating occurrence is younger than T0+540 s. */
  data class Locked(val remainingMs: Long) : Applied()
}

/** What the Android layer must do after a pure transition. [post] == false means "defer": nothing to show, look again at [nextAt]. */
data class Post(
  val state: State, val notifId: Int, val cancelIds: List<Int>, val visibleCount: Int, val nextAt: Long, val stage: Int,
  val ringMs: Long, val post: Boolean = true,
)

enum class Solve { OK, ALREADY, REJECTED }

/** Settings -> Turn off alarm: refused inside the state transition while an escalating occurrence is younger than [Cfg.OFF_LOCK_MS]. */
sealed class Off {
  data class Ok(val state: State) : Off()
  data class Locked(val remainingMs: Long) : Off()
  object NoReminder : Off()
}

/** Reminder wording. Plain text only (never HTML); the label is normalized, and only the notification preview is truncated. */
object Copy {
  const val TITLE = "MOM's: 2048 Reminder"
  const val FALLBACK = "Your reminder"
  const val PREVIEW = 80 // code points
  const val PUBLIC = "A reminder is waiting." // lock-screen version when the person hides sensitive content
  private val WS = Regex("[\\s\\p{Z}\\p{Cc}]+")

  fun label(raw: String?): String = raw.orEmpty().replace(WS, " ").trim().ifEmpty { FALLBACK }
  fun preview(raw: String?): String {
    val l = label(raw)
    return if (l.codePointCount(0, l.length) <= PREVIEW) l else l.substring(0, l.offsetByCodePoints(0, PREVIEW - 1)).trimEnd() + "…"
  }
  /** [stage] is 0-based: 0..3 == the four faces. */
  fun text(stage: Int, raw: String?): String = preview(raw).let { l ->
    when (stage) {
      0 -> "Reminder: “$l”."
      1 -> "Still waiting: “$l”."
      2 -> "Did you forget about “$l”?"
      else -> "Still pending: “$l”. Finish the game or open Settings to turn this alarm off."
    }
  }
}

/** The 2048 board as persisted by the web layer (`{"schema":"goon-tier-v1","board":[[tier..]x4]x4}`; tier 12 == 2048). Native re-derives win/loss from it. */
object Board2048 {
  fun parse(snapshot: String?): List<List<Int>>? = try {
    val b = JSONObject(snapshot ?: return null).getJSONArray("board")
    if (b.length() != 4) null else (0 until 4).map { r -> b.getJSONArray(r).let { row -> if (row.length() != 4) return null else (0 until 4).map { row.getInt(it) } } }
  } catch (e: Exception) { null }

  /** A move exists iff some cell is empty or two equal tiles touch horizontally OR vertically. */
  fun hasLegalMove(g: List<List<Int>>) =
    g.any { r -> r.any { it == 0 } } || (0 until 4).any { r -> (0 until 4).any { c -> (c < 3 && g[r][c] == g[r][c + 1]) || (r < 3 && g[r][c] == g[r + 1][c]) } }

  /** A genuine loss: the board is full AND no legal move remains in any direction. A malformed/missing snapshot is never a loss. */
  fun isLoss(snapshot: String?) = parse(snapshot)?.let { g -> g.all { r -> r.none { it == 0 } } && !hasLegalMove(g) } == true
  fun hasWin(snapshot: String?) = parse(snapshot)?.any { r -> r.any { it >= Cfg.WIN_TIER } } == true
}

/** Extra alarm games' completion rules: the Kotlin twin of apps/alarm/games/rules.js (same table, same rulesVersion). judge reads the final STATE, never a UI flag; null = not finished/invalid. */
object Games {
  const val RULES_VERSION = 1
  val IDS = setOf("brick", "pong", "match3", "blocks", "memory", "odd")
  private fun JSONObject.i(k: String, lo: Int, hi: Int): Int? { val v = opt(k); return if (v is Int || v is Long) (v as Number).toLong().let { if (it in lo..hi) it.toInt() else null } else null }
  fun judge(gameId: String, rulesVersion: Int, s: JSONObject?): String? {
    if (rulesVersion != RULES_VERSION || s == null) return null
    return when (gameId) {
      "brick" -> { val tot = s.i("bricksTotal", 1, 100) ?: return null; val left = s.i("bricksLeft", 0, tot) ?: return null; val lives = s.i("lives", 0, 4) ?: return null
        if (left == 0) "won" else if (lives == 0) "lost" else null }
      "pong" -> { val p = s.i("player", 0, 5) ?: return null; val c = s.i("cpu", 0, 5) ?: return null
        if (p == 5 && c == 5) null else if (p == 5) "won" else if (c == 5) "lost" else null }
      "match3" -> { val t = s.i("target", 1, 1000) ?: return null; val pr = s.i("progress", 0, 100000) ?: return null; val sw = s.i("swaps", 0, 20) ?: return null
        if (pr >= t) "won" else if (sw >= 20) "lost" else null }
      "blocks" -> { val l = s.i("lines", 0, 1000) ?: return null; val pc = s.i("pieces", 0, 30) ?: return null; val top = s.opt("toppedOut") as? Boolean ?: return null
        if (l >= 3) "won" else if (top || pc >= 30) "lost" else null }
      "memory" -> { val pr = s.i("pairs", 0, 6) ?: return null; val at = s.i("attempts", 0, 18) ?: return null
        if (pr == 6) "won" else if (at >= 18) "lost" else null }
      "odd" -> { val a = s.i("answered", 0, 12) ?: return null; val c = s.i("correct", 0, a) ?: return null
        if (a != 12) null else if (c >= 8) "won" else "lost" }
      else -> null
    }
  }
}

object Core {
  /** Escalation is opt-in per reminder: the "Repeated follow-ups" choice in the Arm-this-alarm flow, with a chosen sound (0.1.0 migrations have none). */
  fun escalates(c: Config) = c.followUps && c.sound != null

  /** Next daily wall-clock occurrence strictly after [now] in [zone] (DST gaps shift forward, overlaps pick the first). */
  fun nextDue(now: Long, hour: Int, minute: Int, zone: ZoneId): Long {
    val day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val today = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    return if (today > now) today else day.plusDays(1).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
  }

  fun summary(d: Draft): String {
    val c = d.cfg
    fun onOff(b: Boolean) = if (b) "ON" else "off"
    return buildString {
      append("Time: %02d:%02d, repeats daily (device time)\n".format(d.hour, d.minute))
      append("Reminder text: ${c.task ?: "none (shows as \"${Copy.FALLBACK}\")"}\n")
      append("Sound: ${Cfg.SOUNDS[c.sound] ?: "none"}\n")
      append(if (c.followUps) "Escalating alerts: ON. First alert at the due time, then after gaps of 5 min, 3 min and 1 min, then every 30 s until you finish a game of 2048 (win or lose). Turn off alarm and changing the time stay locked for the first 9 min; Emergency stop (hold ~3 s) always works.\n"
        else "Escalating alerts: off (one notice only)\n")
      append("Vibration: ${onOff(c.vibrate)}\n")
      append("Full-screen alarm: ${onOff(c.fullScreen)}")
    }
  }

  /**
   * Commit a draft. An unchanged draft of an enabled reminder is a no-op. Any change to time, sound, follow-ups, vibration, full-screen or the
   * text needs [confirmedAt] (the "Arm this alarm" tap); it is saved with the new config revision and re-enables a reminder turned off in
   * Settings. Changing the time/config only affects FUTURE scheduling; an active occurrence is never touched. Bumping rev kills the old alarm intent.
   */
  fun apply(s: State, d: Draft, confirmedAt: Long?, now: Long, zone: ZoneId, id: String = "daily", allowNoSound: Boolean = false): Applied {
    require(d.hour in 0..23 && d.minute in 0..59)
    val old = s.sched
    if (old != null && old.enabled && old.hour == d.hour && old.minute == d.minute && old.cfg == d.cfg && old.conf != null) return Applied.Ok(s, false)
    if ((d.cfg.sound == null && !allowNoSound) || (d.cfg.sound != null && d.cfg.sound !in Cfg.SOUNDS) || d.cfg.intensity !in 1..3) return Applied.BadSound // allowNoSound: an unconfirmed (0.3.0-migrated) reminder keeps its silent notices
    val act = s.occ?.takeIf { it.state == OccState.ACTIVE && escalates(it.cfg) }
    val timeChanged = old != null && (old.hour != d.hour || old.minute != d.minute)
    if (act != null && timeChanged) {
      val left = act.due + Cfg.OFF_LOCK_MS - now
      if (left > 0) return Applied.Locked(left) // enforced here, in the transition, before any confirmation dialog
    }
    if (confirmedAt == null) return Applied.NeedsConfirm
    val c = d.cfg.copy(task = d.cfg.task?.trim()?.take(Cfg.LABEL_MAX)?.ifEmpty { null })
    val cfgRev = (old?.cfgRev ?: 0) + 1
    val sched = Schedule(old?.id ?: id, d.hour, d.minute, (old?.rev ?: 0) + 1, nextDue(now, d.hour, d.minute, zone), old?.armed ?: false,
      "daily", c, cfgRev, Confirmation(cfgRev, confirmedAt, summary(d.copy(cfg = c))), true)
    val next = s.copy(sched = sched)
    // From T0+540 s a saved NEW time ends the current occurrence (queued callbacks die with the generation bump); the reminder stays enabled at the new time.
    val ended = s.occ?.takeIf { it.state == OccState.ACTIVE && timeChanged }
    return Applied.Ok(if (ended != null) close(next, ended.copy(state = OccState.CANCELLED, reason = "TIME_CHANGED"), AlertState.SILENCED) else next, true)
  }

  fun setArmed(s: State, armed: Boolean) = s.copy(sched = s.sched?.copy(armed = armed))

  /** Boot / clock / timezone change / app update: recompute the next due coherently. Never completes or restarts an occurrence. */
  fun reconcile(s: State, now: Long, zone: ZoneId): State {
    val sc = s.sched ?: return s
    return s.copy(sched = sc.copy(rev = sc.rev + 1, nextDue = nextDue(now, sc.hour, sc.minute, zone)))
  }

  /**
   * Boot / package update / restart: a due time missed while we could not run fires once if it is recent (keeping ITS due time, so the first
   * alert is the CURRENT stage, not a replay), otherwise it is only recorded MISSED. A running campaign restarts its chain under a NEW
   * generation with NO audio (boot never starts sound blindly) and may post ONE alert for the current stage (reboot clears the tray).
   */
  fun resume(s0: State, now: Long, zone: ZoneId): State {
    var s = reconcile(s0, now, zone)
    val sc = s.sched ?: return s
    if (!sc.enabled) return s
    if (missed(s0, now)) {
      val due = s0.sched!!.nextDue
      s = if (now - due > Cfg.LATE_FIRE_MS) {
        if (s.active) s else s.copy(occ = Occurrence(Cfg.occId(sc.id, due), due, sc.rev, OccState.MISSED, now, 0, sc.cfg, false, "MISSED_WHILE_OFF"))
      } else onDaily(s.copy(sched = sc.copy(nextDue = due)), sc.rev, due, now, zone) ?: s
    }
    if (!s.active || s.ses.state == AlertState.SILENCED) return s
    return s.copy(ses = s.ses.copy(generation = s.ses.generation + 1, state = AlertState.READY, nextAt = now, soundOn = false, ackAt = 0, slot = -1))
  }

  /** True when the stored due time passed while we could not run (powered off / force stopped); the engine fires it once. */
  fun missed(s: State, now: Long) = s.sched?.let { it.enabled && it.nextDue in 1..now } == true

  /** Daily alarm fired. Null = stale callback or reminder turned off, ignore. Coalesces into an already-active occurrence. */
  fun onDaily(s: State, rev: Int, due: Long, now: Long, zone: ZoneId): State? {
    val sc = s.sched ?: return null
    if (!sc.enabled || rev != sc.rev || due != sc.nextDue) return null
    val next = nextDue(maxOf(now, due), sc.hour, sc.minute, zone)
    val moved = s.copy(sched = sc.copy(nextDue = next))
    if (s.active) return moved
    val n = s.ses.generation + 1
    return moved.copy(
      occ = Occurrence(Cfg.occId(sc.id, due), due, rev, OccState.ACTIVE, now, 0, sc.cfg, false, ""),
      board = Board(Cfg.boardId(sc.id, due), null, 0, 0),
      ses = AlertSession(Cfg.occId(sc.id, due), AlertState.READY, 0, 0, 0, now, n, emptyList(), 0, -1, false),
      deliveries = s.deliveries.takeLast(Cfg.MAX_DELIVERIES - 1),
    )
  }

  /** A stale-proof gate every delayed callback goes through: reminder enabled, current occurrence, active, current generation, not silenced. */
  private fun live(s: State, occId: String, gen: Int): Occurrence? {
    val o = s.occ ?: return null
    if (s.sched?.enabled == false || o.state != OccState.ACTIVE || o.id != occId || s.ses.occId != occId || gen != s.ses.generation || s.ses.state == AlertState.SILENCED) return null
    return o
  }

  private fun trimmed(s: AlertSession, id: Int): Pair<List<Int>, List<Int>> {
    val all = s.posted + id
    return all.takeLast(Cfg.MAX_VISIBLE) to all.dropLast(Cfg.MAX_VISIBLE)
  }

  /** 0-based stage (0..3 == the four faces) of an occurrence at [now]. Measured from T0 = its due time, so a late delivery never extends or resets it. */
  fun stageAt(o: Occurrence, now: Long) = Cfg.stageOf(Cfg.slotAt(maxOf(0, now - o.due)))

  /** The occurrence that drives the app-wide logo: highest unresolved stage; ties go to the earliest due. A non-escalating reminder stays on stage 1. */
  fun leader(occs: List<Occurrence?>, now: Long): Occurrence? =
    occs.filterNotNull().filter { it.state == OccState.ACTIVE }.minWithOrNull(compareBy({ -shownStage(it, now) }, { it.due }))
  private fun shownStage(o: Occurrence, now: Long) = if (escalates(o.cfg)) stageAt(o, now) else 0
  /** App-wide logo stage (0-based); stage 1 (0) when nothing is active. The stage resets only when the occurrence is dismissed or a new one starts. */
  fun appStage(occs: List<Occurrence?>, now: Long): Int = leader(occs, now)?.let { shownStage(it, now) } ?: 0

  /**
   * One escalation step. Null = stale / finished. A Post with post=false means "this slot was already alerted, look again at nextAt".
   * Slot and stage come from the time since T0, so a late callback skips ahead and posts ONE alert at the current stage (no catch-up burst),
   * and a duplicate callback for the same slot posts nothing.
   */
  fun onRepeat(s: State, occId: String, gen: Int, now: Long, ring: Boolean = true): Post? {
    val o = live(s, occId, gen) ?: return null
    val ses = s.ses
    val slot = Cfg.slotAt(maxOf(0, now - o.due))
    val esc = escalates(o.cfg)
    if (!esc && ses.attempts > 0) return null
    val stage = Cfg.stageOf(slot)
    val next = if (esc) o.due + Cfg.offsetMs(slot + 1) else 0L
    if (ses.attempts > 0 && slot <= ses.slot) return Post(s, 0, emptyList(), ses.posted.size, next, stage, 0, post = false)
    val n = ses.attempts + 1
    val id = 1000 + n
    val (keep, drop) = trimmed(ses, id)
    val reRing = ring && o.cfg.sound != null // every alert plays the chosen sound ONCE; the service replaces (never overlaps) a previous play
    val ns = ses.copy(state = AlertState.ALERTING, slot = slot, attempts = n, lastAt = now, nextAt = next, posted = keep, soundOn = reRing)
    val d = Delivery(id, occId, now, stage, "MAIN", "PENDING", 0)
    return Post(s.copy(ses = ns, deliveries = (s.deliveries + d).takeLast(Cfg.MAX_DELIVERIES)), id, drop, keep.size, next, stage, if (reRing) Cfg.RING_MAX_MS else 0)
  }

  /** The user's own eyes on the app (notification tap / board opened). Silences the current sound only: the escalation clock and deadlines are untouched. NEVER completes. */
  fun ack(s: State, occId: String, now: Long): State {
    val o = s.occ ?: return s
    if (o.state != OccState.ACTIVE || o.id != occId || s.ses.occId != occId || s.ses.state == AlertState.SILENCED) return s
    if (s.ses.state == AlertState.ACKNOWLEDGED) return s
    return s.copy(ses = s.ses.copy(state = AlertState.ACKNOWLEDGED, ackAt = now, soundOn = false))
  }

  /** Emergency stop (the UI asks for a ~3 s hold). Ends THIS occurrence as "emergency" at any stage; the reminder stays enabled and tomorrow is kept. */
  fun emergency(s: State, occId: String): State {
    val o = s.occ ?: return s
    if (o.state != OccState.ACTIVE || o.id != occId) return s
    return close(s, o.copy(state = OccState.CANCELLED, reason = "EMERGENCY"), AlertState.SILENCED)
  }

  /**
   * Settings -> Turn off alarm. While an escalating occurrence is active and younger than 540 s from ITS due time (not from delivery) this is
   * [Off.Locked]. Otherwise the reminder is disabled (revision bumped so queued alarms die), any active occurrence ends as SETTINGS_OFF, and the
   * text/history stay. With no active occurrence this is ordinary management.
   */
  fun turnOff(s: State, now: Long): Off {
    val sc = s.sched ?: return Off.NoReminder
    val o = s.occ?.takeIf { it.state == OccState.ACTIVE }
    if (o != null && escalates(o.cfg)) {
      val left = o.due + Cfg.OFF_LOCK_MS - now
      if (left > 0) return Off.Locked(left)
    }
    val off = s.copy(sched = sc.copy(enabled = false, rev = sc.rev + 1))
    return Off.Ok(if (o != null) close(off, o.copy(state = OccState.CANCELLED, reason = "SETTINGS_OFF"), AlertState.SILENCED) else off)
  }

  /** When Turn off unlocks for the active occurrence (epoch ms), or 0 when nothing is locked. */
  fun offUnlockAt(s: State): Long = s.occ?.takeIf { it.state == OccState.ACTIVE && escalates(it.cfg) }?.let { it.due + Cfg.OFF_LOCK_MS } ?: 0L

  /** Re-enable a reminder turned off (revision bumped so stale alarm intents die). Caller recomputes nextDue. */
  fun enable(s: State): State = s.sched?.let { s.copy(sched = it.copy(enabled = true, rev = it.rev + 1)) } ?: s

  /** An optional alternative exit (QR/NFC/motion proof, validated by the caller) ends THIS occurrence as "checkin". The 2048 win/loss and emergency exits are untouched. */
  fun checkIn(s: State, occId: String, now: Long): State {
    val o = s.occ ?: return s
    if (o.state != OccState.ACTIVE || o.id != occId) return s
    return close(s, o.copy(state = OccState.COMPLETED, completedAt = now, reason = "CHECKIN"))
  }

  /** The ring session ended on its own (finished / safety stop / playback failure). */
  fun ringEnded(s: State, occId: String, gen: Int) = if (s.ses.occId == occId && s.ses.generation == gen) s.copy(ses = s.ses.copy(soundOn = false)) else s

  /** `deleteIntent`: the user swiped a notice away. Recorded only; the occurrence stays ACTIVE and incomplete. */
  fun onDismissed(s: State, occId: String, notifId: Int, now: Long): State {
    if (s.occ?.id != occId) return s
    return s.copy(ses = s.ses.copy(posted = s.ses.posted - notifId),
      deliveries = s.deliveries.map { if (it.id == notifId && it.occId == occId && it.dismissedAt == 0L) it.copy(dismissedAt = now) else it })
  }

  fun deliveryResult(s: State, id: Int, result: String) = s.copy(deliveries = s.deliveries.map { if (it.id == id) it.copy(result = result) else it })

  /**
   * A legitimate win on this occurrence's current board (token + occurrence + board id, and the persisted snapshot really holds a 2048 tile)
   * dismisses the occurrence at any stage. Free-play wins never get here (no occurrence). Nothing else needs a 2048 tile.
   */
  fun solve(s: State, occId: String, boardId: String, tier: Int, now: Long): Pair<Solve, State> {
    val o = s.occ ?: return Solve.REJECTED to s
    if (o.id != occId) return Solve.REJECTED to s
    if (o.state == OccState.COMPLETED) return Solve.ALREADY to s
    if (o.state != OccState.ACTIVE || tier < Cfg.WIN_TIER) return Solve.REJECTED to s
    if (s.board?.id != boardId || !Board2048.hasWin(s.board.snapshot)) return Solve.REJECTED to s
    return Solve.OK to close(s, o.copy(state = OccState.COMPLETED, completedAt = now, reason = "WIN"))
  }

  /**
   * A genuine loss on this occurrence's current board (full AND no legal move horizontally or vertically, re-derived from the persisted
   * snapshot) dismisses the occurrence at any stage. Anything else (a board that can still move, a stale board id) changes nothing.
   */
  fun lose(s: State, occId: String, boardId: String, now: Long): State {
    val o = s.occ
    val b = s.board
    if (o == null || o.state != OccState.ACTIVE || o.id != occId || b?.id != boardId || !Board2048.isLoss(b.snapshot)) return s
    return close(s, o.copy(state = OccState.COMPLETED, completedAt = now, reason = "LOSS"))
  }

  /**
   * An extra game's terminal result, same effect as the 2048 win/loss: accepted only for the ACTIVE occurrence's CURRENT board (boardId = this attempt), a roundId of that attempt (`<boardId>:<n>`),
   * a known game and the claimed outcome re-derived by [Games.judge] from the final state. Duplicates/stale attempts find no active occurrence or a different board and change nothing.
   */
  fun finishGame(s: State, occId: String, boardId: String, roundId: String, gameId: String, rulesVersion: Int, outcome: String, finalState: JSONObject?, now: Long): State {
    val o = s.occ
    if (o == null || o.state != OccState.ACTIVE || o.id != occId || s.board?.id != boardId || !roundId.startsWith("$boardId:")) return s
    val v = Games.judge(gameId, rulesVersion, finalState)
    if (v == null || v != outcome) return s
    return close(s, o.copy(state = OccState.COMPLETED, completedAt = now, reason = if (v == "won") "WIN" else "LOSS"))
  }

  /** The one place an occurrence ends: bumps the generation (queued callbacks die), clears notices, sound and the next deadline. */
  private fun close(s: State, o: Occurrence, st: AlertState = AlertState.ACKNOWLEDGED) = s.copy(occ = o, board = null,
    ses = s.ses.copy(state = st, generation = s.ses.generation + 1, posted = emptyList(), soundOn = false, nextAt = 0))

  /** Saves the board only. Playing never touches the alert session: the ring keeps sounding until win/loss, emergency stop, settings-off or its natural end. */
  fun persist(s: State, occId: String?, boardId: String?, snap: String, score: Long, moves: Int, now: Long = 0): State {
    if (occId == null) return s.copy(free = Free(snap, score, moves))
    val o = s.occ
    if (o == null || !s.active || o.id != occId || s.board?.id != boardId) return s
    return s.copy(board = Board(boardId!!, snap, score, moves))
  }
}

/** Native-issued session tokens, bound to (occurrence, board). Free play uses occurrence "free". */
class Tokens(private val rnd: SecureRandom = SecureRandom()) {
  private val live = HashMap<String, String>()

  @Synchronized
  fun issue(occId: String?, boardId: String?): String {
    val b = ByteArray(16)
    rnd.nextBytes(b)
    val t = b.joinToString("") { "%02x".format(it) }
    live.values.removeAll { it.startsWith("${occId ?: "free"}|") } // one live token per occurrence (and one for free play)
    live[t] = "${occId ?: "free"}|${boardId ?: "free"}"
    return t
  }

  @Synchronized
  fun valid(token: String?, occId: String?, boardId: String?) =
    token != null && live[token] == "${occId ?: "free"}|${boardId ?: "free"}"
}
