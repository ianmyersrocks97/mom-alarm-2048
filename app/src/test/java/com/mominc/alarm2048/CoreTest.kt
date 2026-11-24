package com.mominc.alarm2048

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CoreTest {
  private val utc = ZoneId.of("UTC")
  private fun ms(z: ZonedDateTime) = z.toInstant().toEpochMilli()
  private val t0 = ms(ZonedDateTime.of(2026, 11, 24, 6, 0, 0, 0, utc))

  private fun armed(): State = Core.setAlarm(State.EMPTY, 7, 0, t0, utc)
  private fun fire(s: State, now: Long = s.sched!!.nextDue): State =
    Core.onDaily(s, s.sched!!.rev, s.sched!!.nextDue, now, utc)!!

  @Test fun nextDueIsStrictlyInTheFutureAndDaily() {
    assertEquals(ms(ZonedDateTime.of(2026, 11, 24, 7, 0, 0, 0, utc)), Core.nextDue(t0, 7, 0, utc))
    val atSeven = ms(ZonedDateTime.of(2026, 11, 24, 7, 0, 0, 0, utc))
    assertEquals(atSeven + 86_400_000L, Core.nextDue(atSeven, 7, 0, utc)) // exactly now -> tomorrow
  }

  @Test fun dstGapAndOverlapStayCoherent() {
    val ny = ZoneId.of("America/New_York")
    val before = ms(ZonedDateTime.of(2026, 3, 7, 12, 0, 0, 0, ny))
    val due = Core.nextDue(before, 2, 30, ny) // 2026-03-08 02:30 does not exist
    val z = java.time.Instant.ofEpochMilli(due).atZone(ny)
    assertEquals(3, z.hour) // shifted forward, still on the 8th
    assertEquals(8, z.dayOfMonth)
    val next = Core.nextDue(due, 2, 30, ny)
    assertEquals(9, java.time.Instant.ofEpochMilli(next).atZone(ny).dayOfMonth)
  }

  @Test fun dueActivatesOnceAndIsIdempotent() {
    val s = armed()
    val a = fire(s)
    assertTrue(a.active)
    assertEquals("occ-${s.sched!!.nextDue}", a.occ!!.id)
    assertNull(Core.onDaily(a, s.sched!!.rev, s.sched!!.nextDue, s.sched!!.nextDue, utc)) // same callback again = stale (nextDue moved)
    assertTrue(a.sched!!.nextDue > s.sched!!.nextDue)
  }

  @Test fun staleRevisionAfterTimeChangeIsIgnored() {
    val s = armed()
    val oldRev = s.sched!!.rev; val oldDue = s.sched!!.nextDue
    val changed = Core.setAlarm(s, 8, 30, t0, utc)
    assertNull(Core.onDaily(changed, oldRev, oldDue, oldDue, utc))
  }

  @Test fun changingTimeNeverDismissesAnActiveOccurrence() {
    val a = fire(armed())
    val c = Core.setAlarm(a, 9, 0, a.occ!!.due + 1000, utc)
    assertTrue(c.active); assertEquals(a.occ, c.occ); assertEquals(a.board, c.board)
  }

  @Test fun nextDailyWhileActiveCoalescesInsteadOfStacking() {
    val a = fire(armed())
    val again = Core.onDaily(a, a.sched!!.rev, a.sched!!.nextDue, a.sched!!.nextDue, utc)!!
    assertEquals(a.occ, again.occ); assertEquals(a.board, again.board); assertEquals(a.delivery, again.delivery)
    assertTrue(again.sched!!.nextDue > a.sched!!.nextDue)
  }

  @Test fun rollingNoticesKeepThreeVisibleAndCancelOlder() {
    var s = fire(armed()); val occ = s.occ!!.id; val gen = s.delivery.generation
    val ids = ArrayList<Int>(); val cancelled = ArrayList<Int>()
    repeat(6) { i ->
      val p = Core.onRepeat(s, occ, gen, 1000L * i)!!
      s = p.state; ids += p.notifId; cancelled += p.cancelIds
      assertTrue(p.visibleCount <= Cfg.MAX_VISIBLE)
      assertEquals(1000L * i + Cfg.REPEAT_MS, p.nextAt)
    }
    assertEquals(ids.take(3), cancelled)
    assertEquals(ids.takeLast(3), s.delivery.posted)
  }

  @Test fun repeatFromOldGenerationOrOtherOccurrenceIsIgnored() {
    val s = fire(armed())
    assertNull(Core.onRepeat(s, s.occ!!.id, s.delivery.generation - 1, 0))
    assertNull(Core.onRepeat(s, "occ-other", s.delivery.generation, 0))
  }

  @Test fun winStopsTheOccurrenceAndLateCallbacksAreDropped() {
    val s = fire(armed()); val occ = s.occ!!.id; val gen = s.delivery.generation
    val p = Core.onRepeat(s, occ, gen, 0)!!
    val (r, done) = Core.solve(p.state, occ, s.board!!.id, Cfg.WIN_TIER, 5)
    assertEquals(Solve.OK, r)
    assertEquals(OccState.COMPLETED, done.occ!!.state)
    assertTrue(done.delivery.posted.isEmpty())
    assertNull(Core.onRepeat(done, occ, gen, 10)) // queued callback from before the win
    assertNull(Core.onRepeat(done, occ, done.delivery.generation, 10)) // even a current-generation one: occurrence is completed
    assertEquals(Solve.ALREADY, Core.solve(done, occ, s.board.id, Cfg.WIN_TIER, 20).first) // duplicate solve is harmless
    assertEquals(done, Core.solve(done, occ, s.board.id, Cfg.WIN_TIER, 20).second)
  }

  @Test fun solveRejectsWrongBoardOccurrenceOrLowTier() {
    val s = fire(armed()); val occ = s.occ!!.id; val b = s.board!!.id
    assertEquals(Solve.REJECTED, Core.solve(s, occ, b, Cfg.WIN_TIER - 1, 0).first)
    assertEquals(Solve.REJECTED, Core.solve(s, occ, "b9-0", Cfg.WIN_TIER, 0).first)
    assertEquals(Solve.REJECTED, Core.solve(s, "occ-x", b, Cfg.WIN_TIER, 0).first)
    assertEquals(Solve.REJECTED, Core.solve(State.EMPTY, occ, b, Cfg.WIN_TIER, 0).first)
  }

  @Test fun nextDayStartsFreshAfterAWin() {
    val a = fire(armed())
    val done = Core.solve(a, a.occ!!.id, a.board!!.id, Cfg.WIN_TIER, 5).second
    val tomorrow = fire(done)
    assertTrue(tomorrow.active); assertNotEquals(a.occ.id, tomorrow.occ!!.id)
  }

  @Test fun losingGivesANewBoardForTheSameOccurrence() {
    val a = fire(armed())
    val l = Core.lose(a, a.occ!!.id, a.board!!.id)
    assertTrue(l.active); assertEquals(a.occ, l.occ); assertNotEquals(a.board!!.id, l.board!!.id); assertNull(l.board!!.snapshot)
    assertEquals(l, Core.lose(l, a.occ.id, a.board.id)) // replaying the old board id does nothing
  }

  @Test fun persistedBoardSurvivesAndFreePlayIsIsolated() {
    val a = fire(armed())
    val saved = Core.persist(a, a.occ!!.id, a.board!!.id, "SNAP", 40, 3)
    assertEquals("SNAP", State.fromJson(saved.toJson()).board!!.snapshot) // process recreation round-trip
    val free = Core.persist(saved, null, null, "FREE", 9, 1)
    assertEquals("SNAP", free.board!!.snapshot); assertEquals("FREE", free.free.snapshot)
    assertEquals(saved.board, Core.persist(saved, a.occ.id, "stale", "X", 0, 0).board) // stale board id ignored
  }

  @Test fun freePlayNeverCompletesAnAlarm() {
    val a = fire(armed())
    val after = Core.persist(a, null, null, "FREE", 99999, 500)
    assertTrue(after.active)
  }

  @Test fun resumeAfterBootFiresAMissedDueOnceAndRestartsActiveDelivery() {
    val s = armed()
    val late = s.sched!!.nextDue + 3_600_000L
    val r = Core.resume(s, late, utc)
    assertTrue(r.active); assertTrue(r.sched!!.nextDue > late)
    val r2 = Core.resume(r, late + 1, utc) // second boot while still active: no stacking, new generation
    assertEquals(r.occ, r2.occ); assertTrue(r2.delivery.generation > r.delivery.generation)
  }

  @Test fun reconcileKeepsActiveOccurrenceAndKillsOldAlarmIntent() {
    val a = fire(armed())
    val rev = a.sched!!.rev
    val c = Core.reconcile(a, a.occ!!.due + 5, ZoneId.of("Asia/Tokyo"))
    assertTrue(c.active); assertNotEquals(rev, c.sched!!.rev)
  }

  @Test fun tokensBindToOccurrenceAndBoardAndStaleOnNewSession() {
    val t = Tokens()
    val tok = t.issue("occ-1", "b1-1")
    assertTrue(t.valid(tok, "occ-1", "b1-1"))
    assertFalse(t.valid(tok, "occ-1", "b2-1"))
    assertFalse(t.valid(tok, "occ-2", "b1-1"))
    assertFalse(t.valid(tok, null, null))
    assertFalse(t.valid(null, "occ-1", "b1-1"))
    val free = t.issue(null, null)
    assertTrue(t.valid(tok, "occ-1", "b1-1")) // alarm token survives a free-play token
    assertTrue(t.valid(free, null, null))
    val tok2 = t.issue("occ-1", "b2-1")
    assertFalse(t.valid(tok, "occ-1", "b1-1")) // old alarm token went stale
    assertTrue(t.valid(tok2, "occ-1", "b2-1"))
  }

  @Test fun corruptStateFallsBackToEmpty() {
    assertEquals(State.EMPTY, State.fromJson("{not json"))
    assertEquals(State.EMPTY, State.fromJson(null))
  }
}
