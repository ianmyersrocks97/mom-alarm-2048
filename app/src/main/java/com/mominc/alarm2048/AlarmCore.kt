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
  /** Escalation stages, seconds after the occurrence goes ACTIVE; after the last one the cadence is [FOLLOW_MS]. */
  val STAGES_S = longArrayOf(0, 30, 90, 180, 300)
  const val FOLLOW_MS = 30_000L
  const val TANDEM_MS = 3_000L // companion notice after the main notice of a stage
  const val ENGAGE_MS = 60_000L // after acknowledgement (or board activity) follow-ups wait this long
  const val RING_MAX_MS = 300_000L // first ring session safety stop; the notices keep going
  const val RING_FOLLOW_MS = 60_000L // ring session length when a follow-up re-rings after an acknowledgement
  const val LATE_FIRE_MS = 2 * 3_600_000L // a due time missed by more than this (device off) is recorded MISSED, never rung
  const val MAX_DELIVERIES = 24
  /** Intensity caps how far escalation goes: 1 = through the 90 s stage, 2 = through the 300 s plateau, 3 = keeps the ~30 s cadence. */
  val INTENSITY_LAST_SLOT = mapOf(1 to 2, 2 to 4, 3 to Int.MAX_VALUE)
  /** Stable sound ids == res/raw names. No default: the picker never preselects. */
  val SOUNDS = linkedMapOf("adhd_air_horn" to "Air Horn", "adhd_train_horn" to "Train Horn", "adhd_industrial_buzzer" to "Industrial Buzzer", "adhd_crash_alarm" to "Crash Alarm")
  const val FALLBACK_SOUND = "adhd_air_horn"
  const val LONG_NAME = "ADHD — Alarm for the Distracted, Hungry & Disorganized"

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

/** What the user explicitly chose. [sound] == null only for a schedule migrated from 0.1.0 (notification-only, never rung). */
data class Config(
  val sound: String?, val intensity: Int, val followUps: Boolean, val vibrate: Boolean, val tandem: Boolean, val fullScreen: Boolean, val task: String?,
) {
  companion object {
    /** What a 0.1.0 alarm did: rolling notices, no audio, no vibration. Kept so the saved alarm keeps working until re-armed. */
    val LEGACY = Config(null, 3, true, false, false, false, null)
  }
}

data class Confirmation(val cfgRev: Int, val at: Long, val summary: String)
/** [rev] kills old alarm intents (bumped on clock changes too); [cfgRev] only moves when the user confirms a new configuration. */
data class Schedule(
  val id: String, val hour: Int, val minute: Int, val rev: Int, val nextDue: Long, val armed: Boolean,
  val recur: String, val cfg: Config, val cfgRev: Int, val conf: Confirmation?,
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
      .put("recur", it.recur).put("cfg", cfgJson(it.cfg)).put("cfgRev", it.cfgRev)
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
            it.optJSONObject("conf")?.let { c -> Confirmation(c.getInt("rev"), c.getLong("at"), c.getString("sum")) })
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
}

enum class Kind { MAIN, TANDEM }

/** What the Android layer must do after a pure transition. [post] == null means "defer": nothing to show, look again at [nextAt]. */
data class Post(
  val state: State, val notifId: Int, val cancelIds: List<Int>, val visibleCount: Int, val nextAt: Long, val stage: Int, val kind: Kind,
  val ringMs: Long, val tandemAt: Long, val post: Boolean = true,
)

/** PUZZLE = real 2048 merge on a task-labelled alarm: occurrence stays ACTIVE until an explicit "Task done". */
enum class Solve { OK, PUZZLE, ALREADY, REJECTED }

object Copy {
  fun title(stage: Int, puzzleSolved: Boolean) = when {
    puzzleSolved -> "MOM has not received the paperwork"
    stage <= 0 -> "MOM Inc. needs you awake"
    stage == 1 -> "Still waiting for your check-off"
    stage == 2 -> "That was quick. Confirm you're actually done"
    else -> "MOM has not received the paperwork"
  }
  fun text(stage: Int, task: String?, puzzleSolved: Boolean) = when {
    puzzleSolved -> "Puzzle done. Open ADHD and tap Task done${task?.let { ": $it" } ?: ""}."
    task != null -> "$task. Merge a 2048 tile, then check it off."
    else -> "Merge a 2048 tile to serve the capitalist empire."
  }
  fun companion(stage: Int) = "Second notice for stage ${stage + 1}: still ringing in ADHD."
}

object Core {
  /** Next daily wall-clock occurrence strictly after [now] in [zone] (DST gaps shift forward, overlaps pick the first). */
  fun nextDue(now: Long, hour: Int, minute: Int, zone: ZoneId): Long {
    val day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val today = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    return if (today > now) today else day.plusDays(1).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
  }

  fun summary(d: Draft): String {
    val c = d.cfg
    fun onOff(b: Boolean) = if (b) "ON" else "off"
    val reach = when (c.intensity) { 1 -> "through the 90 s stage"; 2 -> "through the 300 s plateau"; else -> "keeps going every ~30 s" }
    return buildString {
      append("Time: %02d:%02d, repeats daily (device time)\n".format(d.hour, d.minute))
      append("Sound: ${Cfg.SOUNDS[c.sound] ?: "none"}\n")
      append("Task: ${c.task ?: "none (a 2048 merge completes it)"}\n")
      append("Repeated follow-ups: ${onOff(c.followUps)}${if (c.followUps) " (intensity ${c.intensity}: $reach)" else ""}\n")
      append("Companion notice: ${onOff(c.tandem)}\n")
      append("Vibration: ${onOff(c.vibrate)}\n")
      append("Full-screen alarm: ${onOff(c.fullScreen)}")
    }
  }

  /**
   * Commit a draft. An unchanged draft is a no-op. Any change to time, sound, intensity, follow-ups, vibration, tandem, full-screen or task
   * needs [confirmedAt] (the "Arm this alarm" tap); the confirmation is saved with the new config revision. Changing the time/config only
   * affects FUTURE scheduling; an active occurrence is never touched. Bumping rev kills the old alarm intent.
   */
  fun apply(s: State, d: Draft, confirmedAt: Long?, now: Long, zone: ZoneId): Applied {
    require(d.hour in 0..23 && d.minute in 0..59)
    val old = s.sched
    if (old != null && old.hour == d.hour && old.minute == d.minute && old.cfg == d.cfg && old.conf != null) return Applied.Ok(s, false)
    if (d.cfg.sound !in Cfg.SOUNDS || d.cfg.intensity !in 1..3) return Applied.BadSound
    if (confirmedAt == null) return Applied.NeedsConfirm
    val c = d.cfg.copy(task = d.cfg.task?.trim()?.take(60)?.ifEmpty { null })
    val cfgRev = (old?.cfgRev ?: 0) + 1
    val sched = Schedule(old?.id ?: "daily", d.hour, d.minute, (old?.rev ?: 0) + 1, nextDue(now, d.hour, d.minute, zone), old?.armed ?: false,
      "daily", c, cfgRev, Confirmation(cfgRev, confirmedAt, summary(d.copy(cfg = c))))
    return Applied.Ok(s.copy(sched = sched), true)
  }

  fun setArmed(s: State, armed: Boolean) = s.copy(sched = s.sched?.copy(armed = armed))

  /** Boot / clock / timezone change / app update: recompute the next due coherently. Never completes or restarts an occurrence. */
  fun reconcile(s: State, now: Long, zone: ZoneId): State {
    val sc = s.sched ?: return s
    return s.copy(sched = sc.copy(rev = sc.rev + 1, nextDue = nextDue(now, sc.hour, sc.minute, zone)))
  }

  /**
   * Boot / package update / restart: a due time missed while we could not run fires once if it is recent, otherwise it is only recorded MISSED
   * (never rung hours late). A running campaign restarts its notices under a NEW generation and with NO audio: boot never starts sound blindly.
   */
  fun resume(s0: State, now: Long, zone: ZoneId): State {
    var s = reconcile(s0, now, zone)
    val sc = s.sched ?: return s
    if (missed(s0, now)) {
      val due = s0.sched!!.nextDue
      s = if (now - due > Cfg.LATE_FIRE_MS) {
        if (s.active) s else s.copy(occ = Occurrence("occ-$due", due, sc.rev, OccState.MISSED, now, 0, sc.cfg, false, "MISSED_WHILE_OFF"))
      } else onDaily(s.copy(sched = sc.copy(nextDue = now)), sc.rev, now, now, zone) ?: s
    }
    if (!s.active || s.ses.state == AlertState.SILENCED) return s
    return s.copy(ses = s.ses.copy(generation = s.ses.generation + 1, state = AlertState.READY, nextAt = now, soundOn = false, ackAt = 0))
  }

  /** True when the stored due time passed while we could not run (powered off / force stopped); the engine fires it once. */
  fun missed(s: State, now: Long) = s.sched?.let { it.nextDue <= now } == true

  /** Daily alarm fired. Null = stale callback, ignore. Coalesces into an already-active occurrence. */
  fun onDaily(s: State, rev: Int, due: Long, now: Long, zone: ZoneId): State? {
    val sc = s.sched ?: return null
    if (rev != sc.rev || due != sc.nextDue) return null
    val next = nextDue(maxOf(now, due), sc.hour, sc.minute, zone)
    val moved = s.copy(sched = sc.copy(nextDue = next))
    if (s.active) return moved
    val n = s.ses.generation + 1
    return moved.copy(
      occ = Occurrence("occ-$due", due, rev, OccState.ACTIVE, now, 0, sc.cfg, false, ""),
      board = Board("b1-$due", null, 0, 0),
      ses = AlertSession("occ-$due", AlertState.READY, 0, 0, 0, now, n, emptyList(), 0, -1, false),
      deliveries = s.deliveries.takeLast(Cfg.MAX_DELIVERIES - 1),
    )
  }

  /** A stale-proof gate every delayed callback goes through: current occurrence, active, current generation, not silenced. */
  private fun live(s: State, occId: String, gen: Int): Occurrence? {
    val o = s.occ ?: return null
    if (o.state != OccState.ACTIVE || o.id != occId || s.ses.occId != occId || gen != s.ses.generation || s.ses.state == AlertState.SILENCED) return null
    return o
  }

  private fun trimmed(s: AlertSession, id: Int): Pair<List<Int>, List<Int>> {
    val all = s.posted + id
    return all.takeLast(Cfg.MAX_VISIBLE) to all.dropLast(Cfg.MAX_VISIBLE)
  }

  /**
   * One escalation step. Null = stale / finished / capped. A Post with post=false means "inside the engagement window, look again at nextAt".
   * Slot and stage come from the time since activation, so a late callback never replays missed stages.
   */
  fun onRepeat(s: State, occId: String, gen: Int, now: Long, ring: Boolean = true): Post? {
    val o = live(s, occId, gen) ?: return null
    val ses = s.ses
    val slot = Cfg.slotAt(maxOf(0, now - o.activatedAt))
    if (!o.cfg.followUps && ses.attempts > 0) return null
    if (slot > (Cfg.INTENSITY_LAST_SLOT[o.cfg.intensity] ?: Int.MAX_VALUE)) return null
    if (ses.state == AlertState.ACKNOWLEDGED && now < ses.ackAt + Cfg.ENGAGE_MS) {
      return Post(s, 0, emptyList(), ses.posted.size, ses.ackAt + Cfg.ENGAGE_MS, Cfg.stageOf(slot), Kind.MAIN, 0, 0, post = false)
    }
    val stage = Cfg.stageOf(slot)
    val n = ses.attempts + 1
    val id = 1000 + n
    val (keep, drop) = trimmed(ses, id)
    val more = o.cfg.followUps && slot + 1 <= (Cfg.INTENSITY_LAST_SLOT[o.cfg.intensity] ?: Int.MAX_VALUE)
    val next = if (more) o.activatedAt + Cfg.offsetMs(slot + 1) else 0L
    val reRing = ring && o.cfg.sound != null && !ses.soundOn && (ses.attempts == 0 || ses.ackAt > 0)
    val ringMs = if (!reRing) 0 else if (ses.ackAt > 0) Cfg.RING_FOLLOW_MS else Cfg.RING_MAX_MS
    val tandem = o.cfg.tandem && stage > ses.tandemStage
    val ns = ses.copy(state = AlertState.ALERTING, slot = slot, attempts = n, lastAt = now, nextAt = next, posted = keep, soundOn = ses.soundOn || reRing,
      tandemStage = if (tandem) stage else ses.tandemStage)
    val d = Delivery(id, occId, now, stage, "MAIN", "PENDING", 0)
    return Post(s.copy(ses = ns, deliveries = (s.deliveries + d).takeLast(Cfg.MAX_DELIVERIES)), id, drop, keep.size, next, stage, Kind.MAIN, ringMs, if (tandem) now + Cfg.TANDEM_MS else 0)
  }

  /** The companion notice about [Cfg.TANDEM_MS] after a stage's main notice. At most one per stage; never starts a second sound. */
  fun onTandem(s: State, occId: String, gen: Int, stage: Int, now: Long): Post? {
    val o = live(s, occId, gen) ?: return null
    val ses = s.ses
    if (!o.cfg.tandem || stage != ses.tandemStage || ses.state == AlertState.ACKNOWLEDGED && now < ses.ackAt + Cfg.ENGAGE_MS) return null
    if (s.deliveries.any { it.kind == "TANDEM" && it.occId == occId && it.stage == stage }) return null // one companion per stage
    val n = ses.attempts + 1
    val id = 1000 + n
    val (keep, drop) = trimmed(ses, id)
    val d = Delivery(id, occId, now, stage, "TANDEM", "PENDING", 0)
    return Post(s.copy(ses = ses.copy(attempts = n, posted = keep), deliveries = (s.deliveries + d).takeLast(Cfg.MAX_DELIVERIES)), id, drop, keep.size, ses.nextAt, stage, Kind.TANDEM, 0, 0)
  }

  /** The user's own eyes on the challenge (notification tap / board opened). Silences the sound and opens the engagement window. NEVER completes. */
  fun ack(s: State, occId: String, now: Long): State {
    val o = s.occ ?: return s
    if (o.state != OccState.ACTIVE || o.id != occId || s.ses.occId != occId || s.ses.state == AlertState.SILENCED) return s
    if (s.ses.state == AlertState.ACKNOWLEDGED) return s
    return s.copy(ses = s.ses.copy(state = AlertState.ACKNOWLEDGED, ackAt = now, soundOn = false, nextAt = maxOf(s.ses.nextAt, now + Cfg.ENGAGE_MS)))
  }

  /** The user's own Stop. Ends the campaign for good: CANCELLED / SILENCED, incomplete, never restarted. Future recurring occurrences are kept. */
  fun stop(s: State, occId: String): State {
    val o = s.occ ?: return s
    if (o.state != OccState.ACTIVE || o.id != occId) return s
    return s.copy(occ = o.copy(state = OccState.CANCELLED, reason = "STOPPED"), board = null,
      ses = s.ses.copy(state = AlertState.SILENCED, generation = s.ses.generation + 1, posted = emptyList(), soundOn = false, nextAt = 0))
  }

  /** The ring session ended on its own (safety stop / playback failure). Notices continue. */
  fun ringEnded(s: State, occId: String, gen: Int) = if (s.ses.occId == occId && s.ses.generation == gen) s.copy(ses = s.ses.copy(soundOn = false)) else s

  /** `deleteIntent`: the user swiped a notice away. Recorded only; the occurrence stays ACTIVE and incomplete. */
  fun onDismissed(s: State, occId: String, notifId: Int, now: Long): State {
    if (s.occ?.id != occId) return s
    return s.copy(ses = s.ses.copy(posted = s.ses.posted - notifId),
      deliveries = s.deliveries.map { if (it.id == notifId && it.occId == occId && it.dismissedAt == 0L) it.copy(dismissedAt = now) else it })
  }

  fun deliveryResult(s: State, id: Int, result: String) = s.copy(deliveries = s.deliveries.map { if (it.id == id) it.copy(result = result) else it })

  /**
   * A genuine 2048 merge on this occurrence's current board. Without a task label it completes the occurrence. With one it only records
   * the puzzle (PUZZLE): the separate real-world claim needs [taskDone]. Free-play wins never get here (no occurrence).
   */
  fun solve(s: State, occId: String, boardId: String, tier: Int, now: Long): Pair<Solve, State> {
    val o = s.occ ?: return Solve.REJECTED to s
    if (o.id != occId) return Solve.REJECTED to s
    if (o.state == OccState.COMPLETED) return Solve.ALREADY to s
    if (o.state != OccState.ACTIVE || tier < Cfg.WIN_TIER) return Solve.REJECTED to s
    if (o.puzzleSolved) return Solve.PUZZLE to s
    if (s.board?.id != boardId) return Solve.REJECTED to s
    if (o.cfg.task != null) {
      val a = ack(s, occId, now)
      return Solve.PUZZLE to a.copy(occ = o.copy(puzzleSolved = true), ses = a.ses.copy(ackAt = now))
    }
    return Solve.OK to finish(s, o.copy(state = OccState.COMPLETED, completedAt = now, puzzleSolved = true, reason = "PUZZLE"))
  }

  /** Explicit "Task done": only after the puzzle, only when the alarm has a task label. */
  fun taskDone(s: State, occId: String, now: Long): Pair<Solve, State> {
    val o = s.occ ?: return Solve.REJECTED to s
    if (o.id != occId) return Solve.REJECTED to s
    if (o.state == OccState.COMPLETED) return Solve.ALREADY to s
    if (o.state != OccState.ACTIVE || o.cfg.task == null || !o.puzzleSolved) return Solve.REJECTED to s
    return Solve.OK to finish(s, o.copy(state = OccState.COMPLETED, completedAt = now, reason = "TASK_DONE"))
  }

  private fun finish(s: State, o: Occurrence) = s.copy(occ = o, board = null,
    ses = s.ses.copy(state = AlertState.ACKNOWLEDGED, generation = s.ses.generation + 1, posted = emptyList(), soundOn = false, nextAt = 0))

  /** Losing starts a fresh board for the SAME occurrence; the alarm stays active. */
  fun lose(s: State, occId: String, boardId: String): State {
    val o = s.occ
    val b = s.board
    if (o == null || o.state != OccState.ACTIVE || o.id != occId || b?.id != boardId || o.puzzleSolved) return s
    val k = (b.id.substringBefore('-').removePrefix("b").toIntOrNull() ?: 1) + 1
    return s.copy(board = Board("b$k-${o.due}", null, 0, 0))
  }

  /** A real move on the alarm board is the user's own engagement: it acknowledges (sound off) and restarts the quiet window. Creating a fresh board (moves 0) is not. */
  fun persist(s: State, occId: String?, boardId: String?, snap: String, score: Long, moves: Int, now: Long = 0): State {
    if (occId == null) return s.copy(free = Free(snap, score, moves))
    val o = s.occ
    if (o == null || !s.active || o.id != occId || s.board?.id != boardId) return s
    val engaged = if (now > 0 && moves > 0 && s.ses.state != AlertState.SILENCED) s.ses.copy(state = AlertState.ACKNOWLEDGED, ackAt = now, soundOn = false) else s.ses
    return s.copy(board = Board(boardId!!, snap, score, moves), ses = engaged)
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
    live.values.removeAll { it.startsWith("free|") == (occId == null) } // one live token per kind (alarm / free play)
    live[t] = "${occId ?: "free"}|${boardId ?: "free"}"
    return t
  }

  @Synchronized
  fun valid(token: String?, occId: String?, boardId: String?) =
    token != null && live[token] == "${occId ?: "free"}|${boardId ?: "free"}"
}
