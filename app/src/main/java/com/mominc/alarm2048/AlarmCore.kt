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
  const val REPEAT_MS = 30_000L // initial target; real delivery is up to Android (Doze, cooldown), see docs/MEASUREMENTS.md
  const val MAX_VISIBLE = 3
  const val BOARD_SCHEMA = "goon-tier-v1"
}

enum class OccState { SCHEDULED, ACTIVE, COMPLETED }

data class Schedule(val id: String, val hour: Int, val minute: Int, val rev: Int, val nextDue: Long, val armed: Boolean)
data class Occurrence(val id: String, val due: Long, val rev: Int, val state: OccState, val activatedAt: Long, val completedAt: Long)
data class Board(val id: String, val snapshot: String?, val score: Long, val moves: Int)
data class Delivery(val attempts: Int, val lastAt: Long, val nextAt: Long, val generation: Int, val posted: List<Int>)
data class Free(val snapshot: String?, val score: Long, val moves: Int)

data class State(
  val sched: Schedule?, val occ: Occurrence?, val board: Board?, val delivery: Delivery, val free: Free,
) {
  val active get() = occ?.state == OccState.ACTIVE

  fun toJson(): String = JSONObject().apply {
    put("v", 1)
    sched?.let { put("sched", JSONObject().put("id", it.id).put("h", it.hour).put("m", it.minute).put("rev", it.rev).put("due", it.nextDue).put("armed", it.armed)) }
    occ?.let { put("occ", JSONObject().put("id", it.id).put("due", it.due).put("rev", it.rev).put("state", it.state.name).put("act", it.activatedAt).put("done", it.completedAt)) }
    board?.let { put("board", JSONObject().put("id", it.id).put("snap", it.snapshot ?: JSONObject.NULL).put("score", it.score).put("moves", it.moves)) }
    put("del", JSONObject().put("n", delivery.attempts).put("last", delivery.lastAt).put("next", delivery.nextAt).put("gen", delivery.generation).put("posted", JSONArray(delivery.posted)))
    put("free", JSONObject().put("snap", free.snapshot ?: JSONObject.NULL).put("score", free.score).put("moves", free.moves))
  }.toString()

  companion object {
    val EMPTY = State(null, null, null, Delivery(0, 0, 0, 0, emptyList()), Free(null, 0, 0))
    private fun JSONObject.str(k: String) = if (isNull(k)) null else getString(k)
    fun fromJson(text: String?): State {
      if (text.isNullOrBlank()) return EMPTY
      return try {
        val j = JSONObject(text)
        val s = j.optJSONObject("sched")?.let { Schedule(it.getString("id"), it.getInt("h"), it.getInt("m"), it.getInt("rev"), it.getLong("due"), it.getBoolean("armed")) }
        val o = j.optJSONObject("occ")?.let { Occurrence(it.getString("id"), it.getLong("due"), it.getInt("rev"), OccState.valueOf(it.getString("state")), it.getLong("act"), it.getLong("done")) }
        val b = j.optJSONObject("board")?.let { Board(it.getString("id"), it.str("snap"), it.getLong("score"), it.getInt("moves")) }
        val d = j.getJSONObject("del")
        val posted = d.getJSONArray("posted").let { a -> (0 until a.length()).map { a.getInt(it) } }
        val f = j.getJSONObject("free")
        State(s, o, b, Delivery(d.getInt("n"), d.getLong("last"), d.getLong("next"), d.getInt("gen"), posted), Free(f.str("snap"), f.getLong("score"), f.getInt("moves")))
      } catch (e: Exception) {
        EMPTY
      }
    }
  }
}

/** What the Android layer must do after a pure transition. */
data class Post(val state: State, val notifId: Int, val cancelIds: List<Int>, val visibleCount: Int, val nextAt: Long)

enum class Solve { OK, ALREADY, REJECTED }

object Core {
  /** Next daily wall-clock occurrence strictly after [now] in [zone] (DST gaps shift forward, overlaps pick the first). */
  fun nextDue(now: Long, hour: Int, minute: Int, zone: ZoneId): Long {
    val day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val today = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    return if (today > now) today else day.plusDays(1).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
  }

  /** Changing the time only affects FUTURE scheduling; an active occurrence is never touched. Bumping rev kills the old alarm intent. */
  fun setAlarm(s: State, hour: Int, minute: Int, now: Long, zone: ZoneId): State {
    require(hour in 0..23 && minute in 0..59)
    val old = s.sched
    return s.copy(sched = Schedule(old?.id ?: "daily", hour, minute, (old?.rev ?: 0) + 1, nextDue(now, hour, minute, zone), old?.armed ?: false))
  }

  fun setArmed(s: State, armed: Boolean) = s.copy(sched = s.sched?.copy(armed = armed))

  /** Boot / clock / timezone change / app update: recompute the next due coherently. Never completes or restarts an occurrence. */
  fun reconcile(s: State, now: Long, zone: ZoneId): State {
    val sc = s.sched ?: return s
    return s.copy(sched = sc.copy(rev = sc.rev + 1, nextDue = nextDue(now, sc.hour, sc.minute, zone)))
  }

  /** Boot / package update / restart: fire a due time missed while we could not run, re-arm, and restart delivery of an active occurrence under a NEW generation. */
  fun resume(s0: State, now: Long, zone: ZoneId): State {
    var s = reconcile(s0, now, zone)
    val sc = s.sched ?: return s
    if (missed(s0, now)) s = onDaily(s.copy(sched = sc.copy(nextDue = now)), sc.rev, now, now, zone) ?: s
    return if (s.active) s.copy(delivery = s.delivery.copy(generation = s.delivery.generation + 1, nextAt = now)) else s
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
    val n = s.delivery.generation + 1
    return moved.copy(
      occ = Occurrence("occ-$due", due, rev, OccState.ACTIVE, now, 0),
      board = Board("b1-$due", null, 0, 0),
      delivery = Delivery(0, 0, now, n, emptyList()),
    )
  }

  /** One rolling notification. Null = stale (completed occurrence, other occurrence, or superseded generation). */
  fun onRepeat(s: State, occId: String, gen: Int, now: Long): Post? {
    val o = s.occ ?: return null
    if (o.state != OccState.ACTIVE || o.id != occId || gen != s.delivery.generation) return null
    val n = s.delivery.attempts + 1
    val id = 1000 + n
    val all = s.delivery.posted + id
    val keep = all.takeLast(Cfg.MAX_VISIBLE)
    val next = now + Cfg.REPEAT_MS
    return Post(s.copy(delivery = s.delivery.copy(attempts = n, lastAt = now, nextAt = next, posted = keep)), id, all.dropLast(Cfg.MAX_VISIBLE), keep.size, next)
  }

  fun solve(s: State, occId: String, boardId: String, tier: Int, now: Long): Pair<Solve, State> {
    val o = s.occ ?: return Solve.REJECTED to s
    if (o.id != occId) return Solve.REJECTED to s
    if (o.state == OccState.COMPLETED) return Solve.ALREADY to s
    if (o.state != OccState.ACTIVE || s.board?.id != boardId || tier < Cfg.WIN_TIER) return Solve.REJECTED to s
    return Solve.OK to s.copy(
      occ = o.copy(state = OccState.COMPLETED, completedAt = now), board = null,
      delivery = Delivery(s.delivery.attempts, s.delivery.lastAt, 0, s.delivery.generation + 1, emptyList()),
    )
  }

  /** Losing starts a fresh board for the SAME occurrence; the alarm stays active. */
  fun lose(s: State, occId: String, boardId: String): State {
    val o = s.occ
    val b = s.board
    if (o == null || o.state != OccState.ACTIVE || o.id != occId || b?.id != boardId) return s
    val k = (b.id.substringBefore('-').removePrefix("b").toIntOrNull() ?: 1) + 1
    return s.copy(board = Board("b$k-${o.due}", null, 0, 0))
  }

  fun persist(s: State, occId: String?, boardId: String?, snap: String, score: Long, moves: Int): State {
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
    live.values.removeAll { it.startsWith("free|") == (occId == null) } // one live token per kind (alarm / free play)
    live[t] = "${occId ?: "free"}|${boardId ?: "free"}"
    return t
  }

  @Synchronized
  fun valid(token: String?, occId: String?, boardId: String?) =
    token != null && live[token] == "${occId ?: "free"}|${boardId ?: "free"}"
}
