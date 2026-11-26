package com.mominc.alarm2048

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Mirrors tools/alarm_game_rules.test.mjs + alarm_game_finish.test.mjs on the web side. */
class GamesTest {
  private val utc = ZoneId.of("UTC")
  private val t0 = ZonedDateTime.of(2026, 11, 24, 6, 0, 0, 0, utc).toInstant().toEpochMilli()
  private val horn = Config("adhd_air_horn", 3, true, false, false, false, null)
  private fun armed() = (Core.apply(State.EMPTY, Draft(7, 0, horn), t0, t0, utc) as Applied.Ok).state
  private fun ringing(): State { val s = armed(); return Core.onDaily(s, s.sched!!.rev, s.sched!!.nextDue, s.sched!!.nextDue, utc)!! }
  private fun j(s: String) = JSONObject(s)
  private fun brick(left: Int, lives: Int) = j("""{"bricksTotal":24,"bricksLeft":$left,"lives":$lives}""")

  @Test fun ruleTableMatchesTheWebOne() {
    assertEquals("won", Games.judge("brick", 1, brick(0, 1))); assertEquals("won", Games.judge("brick", 1, brick(0, 0)))
    assertEquals("lost", Games.judge("brick", 1, brick(5, 0))); assertNull(Games.judge("brick", 1, brick(5, 1))); assertNull(Games.judge("brick", 1, brick(5, 5))); assertNull(Games.judge("brick", 1, brick(30, 0)))
    assertEquals("won", Games.judge("pong", 1, j("""{"player":5,"cpu":2}"""))); assertEquals("lost", Games.judge("pong", 1, j("""{"player":3,"cpu":5}"""))); assertNull(Games.judge("pong", 1, j("""{"player":4,"cpu":4}"""))); assertNull(Games.judge("pong", 1, j("""{"player":5,"cpu":5}""")))
    assertEquals("won", Games.judge("match3", 1, j("""{"target":10,"progress":10,"swaps":20}"""))); assertEquals("lost", Games.judge("match3", 1, j("""{"target":10,"progress":9,"swaps":20}"""))); assertNull(Games.judge("match3", 1, j("""{"target":10,"progress":9,"swaps":19}""")))
    assertEquals("won", Games.judge("blocks", 1, j("""{"lines":3,"pieces":30,"toppedOut":true}"""))); assertEquals("lost", Games.judge("blocks", 1, j("""{"lines":2,"pieces":12,"toppedOut":true}"""))); assertEquals("lost", Games.judge("blocks", 1, j("""{"lines":2,"pieces":30,"toppedOut":false}"""))); assertNull(Games.judge("blocks", 1, j("""{"lines":2,"pieces":29,"toppedOut":false}""")))
    assertEquals("won", Games.judge("memory", 1, j("""{"pairs":6,"attempts":18}"""))); assertEquals("lost", Games.judge("memory", 1, j("""{"pairs":5,"attempts":18}"""))); assertNull(Games.judge("memory", 1, j("""{"pairs":5,"attempts":17}""")))
    assertEquals("won", Games.judge("odd", 1, j("""{"answered":12,"correct":8}"""))); assertEquals("lost", Games.judge("odd", 1, j("""{"answered":12,"correct":7}"""))); assertNull(Games.judge("odd", 1, j("""{"answered":11,"correct":11}""")))
    assertNull(Games.judge("nope", 1, j("{}"))); assertNull(Games.judge("brick", 2, brick(0, 1))); assertNull(Games.judge("brick", 1, null)); assertNull(Games.judge("brick", 1, j("""{"bricksTotal":"24","bricksLeft":0,"lives":1}""")))
  }

  @Test fun genuineWinAndLossCompleteAtAnyStage() {
    val s = ringing(); val occ = s.occ!!.id; val b = s.board!!.id
    for (off in listOf(0L, 301_000L, 481_000L, 541_000L)) {
      val w = Core.finishGame(s, occ, b, "$b:1", "brick", 1, "won", brick(0, 2), s.occ!!.due + off)
      assertEquals(OccState.COMPLETED, w.occ!!.state); assertEquals("WIN", w.occ!!.reason); assertTrue(!w.ses.soundOn); assertTrue(w.sched!!.enabled)
      val l = Core.finishGame(s, occ, b, "$b:1", "brick", 1, "lost", brick(9, 0), s.occ!!.due + off)
      assertEquals(OccState.COMPLETED, l.occ!!.state); assertEquals("LOSS", l.occ!!.reason); assertTrue(l.sched!!.enabled)
    }
  }

  @Test fun rejectsStaleDuplicateWrongOutcomeUnknownAndInactive() {
    val s = ringing(); val occ = s.occ!!.id; val b = s.board!!.id; val now = s.occ!!.due
    fun fin(st: State = s, o: String = occ, bd: String = b, r: String = "$b:1", g: String = "brick", v: Int = 1, out: String = "won", f: JSONObject? = brick(0, 2)) = Core.finishGame(st, o, bd, r, g, v, out, f, now)
    assertEquals(s, fin(bd = "b9-0")); assertEquals(s, fin(r = "b9-0:1")); assertEquals(s, fin(o = "occ-x"))
    assertEquals(s, fin(out = "lost")); assertEquals(s, fin(f = brick(9, 2))); assertEquals(s, fin(out = "lost", f = brick(9, 2)))
    assertEquals(s, fin(g = "nope")); assertEquals(s, fin(v = 9)); assertEquals(s, fin(f = null))
    val done = fin(); assertEquals(OccState.COMPLETED, done.occ!!.state)
    assertEquals(done, fin(st = done))                                  // duplicate
    assertEquals(State.EMPTY, Core.finishGame(State.EMPTY, occ, b, "$b:1", "brick", 1, "won", brick(0, 2), now))
  }
}
