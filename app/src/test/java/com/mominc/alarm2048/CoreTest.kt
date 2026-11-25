package com.mominc.alarm2048

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CoreTest {
  private val utc = ZoneId.of("UTC")
  private fun ms(z: ZonedDateTime) = z.toInstant().toEpochMilli()
  private val t0 = ms(ZonedDateTime.of(2026, 11, 24, 6, 0, 0, 0, utc))
  private val horn = Config("adhd_air_horn", 3, true, false, false, false, null)

  private fun armedWith(cfg: Config = horn, h: Int = 7, m: Int = 0): State =
    (Core.apply(State.EMPTY, Draft(h, m, cfg), t0, t0, utc) as Applied.Ok).state
  private fun armed() = armedWith()
  private fun fire(s: State, now: Long = s.sched!!.nextDue): State = Core.onDaily(s, s.sched!!.rev, s.sched!!.nextDue, now, utc)!!
  private fun repeatAt(s: State, offsetMs: Long, ring: Boolean = true) = Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.activatedAt + offsetMs, ring)

  // ---- scheduling (carried over from 0.1.0) -------------------------------------------------------------------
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
    val changed = (Core.apply(s, Draft(8, 30, horn), t0, t0, utc) as Applied.Ok).state
    assertNull(Core.onDaily(changed, oldRev, oldDue, oldDue, utc))
  }

  @Test fun changingTimeNeverDismissesAnActiveOccurrence() {
    val a = fire(armed())
    val c = (Core.apply(a, Draft(9, 0, horn), a.occ!!.due + 1000, a.occ.due + 1000, utc) as Applied.Ok).state
    assertTrue(c.active); assertEquals(a.occ, c.occ); assertEquals(a.board, c.board)
  }

  @Test fun nextDailyWhileActiveCoalescesInsteadOfStacking() {
    val a = fire(armed())
    val again = Core.onDaily(a, a.sched!!.rev, a.sched!!.nextDue, a.sched!!.nextDue, utc)!!
    assertEquals(a.occ, again.occ); assertEquals(a.board, again.board); assertEquals(a.ses, again.ses)
    assertTrue(again.sched!!.nextDue > a.sched!!.nextDue)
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

  @Test fun losingGivesANewBoardForTheSameOccurrence() { // a no-moves board starts a new attempt on the same occurrence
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

  @Test fun resumeAfterBootFiresAMissedDueOnceAndRestartsActiveDelivery() {
    val s = armed()
    val late = s.sched!!.nextDue + 3_600_000L
    val r = Core.resume(s, late, utc)
    assertTrue(r.active); assertTrue(r.sched!!.nextDue > late)
    val r2 = Core.resume(r, late + 1, utc) // second boot while still active: no stacking, new generation
    assertEquals(r.occ, r2.occ); assertTrue(r2.gen > r.gen)
  }

  @Test fun reconcileKeepsActiveOccurrenceAndKillsOldAlarmIntent() {
    val a = fire(armed())
    val rev = a.sched!!.rev
    val c = Core.reconcile(a, a.occ!!.due + 5, ZoneId.of("Asia/Tokyo"))
    assertTrue(c.active); assertNotEquals(rev, c.sched!!.rev)
    assertEquals(a.sched!!.cfgRev, c.sched!!.cfgRev); assertEquals(a.sched!!.conf, c.sched!!.conf) // a clock change keeps the user's confirmation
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

  // ---- B3: state model -----------------------------------------------------------------------------------------
  @Test fun dismissingNeverCompletesAndIsRecorded() {
    var s = fire(armed())
    val p = repeatAt(s, 0)!!
    s = p.state
    val d = Core.onDismissed(s, s.occ!!.id, p.notifId, 5_000)
    assertEquals(OccState.ACTIVE, d.occ!!.state) // swiping a notice away is not a completion
    assertTrue(d.deliveries.single { it.id == p.notifId }.dismissedAt == 5_000L)
    assertFalse(p.notifId in d.ses.posted)
    assertNotNull(repeatAt(d, Cfg.offsetMs(1))) // and the campaign carries on
  }

  @Test fun aFreshBoardIsNotEngagementButARealMoveIs() {
    val s = repeatAt(fire(armed()), 0)!!.state
    val fresh = Core.persist(s, s.occ!!.id, s.board!!.id, "NEW", 0, 0, 5_000)
    assertEquals(AlertState.ALERTING, fresh.ses.state); assertTrue(fresh.ses.soundOn) // a full-screen launch must keep ringing
    val moved = Core.persist(s, s.occ!!.id, s.board!!.id, "M", 4, 1, 5_000)
    assertEquals(AlertState.ACKNOWLEDGED, moved.ses.state); assertFalse(moved.ses.soundOn)
  }

  @Test fun tappingOrOpeningAcknowledgesButNeverCompletes() {
    var s = repeatAt(fire(armed()), 0)!!.state
    s = Core.ack(s, s.occ!!.id, 10_000)
    assertEquals(AlertState.ACKNOWLEDGED, s.ses.state)
    assertEquals(OccState.ACTIVE, s.occ!!.state)
    assertFalse(s.ses.soundOn) // acknowledging silences the sound session
  }

  @Test fun stopCancelsTheCampaignWithNoRestart() {
    var s = repeatAt(fire(armed()), 0)!!.state
    val occ = s.occ!!.id; val gen = s.gen
    s = Core.stop(s, occ)
    assertEquals(OccState.CANCELLED, s.occ!!.state)
    assertEquals(AlertState.SILENCED, s.ses.state)
    assertTrue(s.ses.posted.isEmpty())
    assertNull(Core.onRepeat(s, occ, gen, s.occ!!.activatedAt + 40_000)) // old generation
    assertNull(Core.onRepeat(s, occ, s.gen, s.occ!!.activatedAt + 40_000)) // even the current one: occurrence is cancelled
    val boot = Core.resume(s, s.occ!!.activatedAt + 50_000, utc)
    assertEquals(OccState.CANCELLED, boot.occ!!.state); assertEquals(AlertState.SILENCED, boot.ses.state) // boot does not resurrect it
    assertNull(Core.onRepeat(boot, occ, boot.gen, s.occ!!.activatedAt + 60_000))
    assertEquals(Solve.REJECTED, Core.solve(s, occ, "b1-${s.occ!!.due}", Cfg.WIN_TIER, 9).first) // a stopped alarm cannot be "solved" later
    assertTrue(fire(s).active) // tomorrow's occurrence is untouched: stopping is per-episode
  }

  @Test fun freePlayWinNeverCompletesAnAlarm() {
    val a = fire(armed())
    val after = Core.persist(a, null, null, "FREE", 99999, 500)
    assertTrue(after.active)
    assertEquals(Solve.REJECTED, Core.solve(a, "free", "free", Cfg.WIN_TIER, 1).first) // free play has no occurrence to complete
    assertEquals(a, Core.solve(a, "free", "free", Cfg.WIN_TIER, 1).second)
  }

  @Test fun winCompletesAndStaleCallbacksPostNothing() {
    val s0 = fire(armed()); val occ = s0.occ!!.id; val gen = s0.gen
    val p = repeatAt(s0, 0)!!
    val (r, done) = Core.solve(p.state, occ, s0.board!!.id, Cfg.WIN_TIER, 5)
    assertEquals(Solve.OK, r)
    assertEquals(OccState.COMPLETED, done.occ!!.state)
    assertEquals("PUZZLE", done.occ!!.reason)
    assertTrue(done.ses.posted.isEmpty())
    assertNull(Core.onRepeat(done, occ, gen, s0.occ!!.activatedAt + 10)) // callback queued before the win
    assertNull(Core.onRepeat(done, occ, done.gen, s0.occ!!.activatedAt + 40_000)) // even the current generation: occurrence is completed
    assertNull(Core.onTandem(done, occ, done.gen, 0, 10))
    assertEquals(Solve.ALREADY, Core.solve(done, occ, s0.board.id, Cfg.WIN_TIER, 20).first) // duplicate solve is harmless
    assertEquals(done, Core.solve(done, occ, s0.board.id, Cfg.WIN_TIER, 20).second)
  }

  @Test fun taskLabelNeedsExplicitTaskDoneAfterTheMerge() {
    val s0 = fire(armedWith(horn.copy(task = "Eat breakfast")))
    val (r, puz) = Core.solve(s0, s0.occ!!.id, s0.board!!.id, Cfg.WIN_TIER, 100)
    assertEquals(Solve.PUZZLE, r) // merge alone does not complete a task-labelled alarm
    assertEquals(OccState.ACTIVE, puz.occ!!.state); assertTrue(puz.occ!!.puzzleSolved)
    assertEquals(Solve.REJECTED, Core.taskDone(s0, s0.occ!!.id, 50).first) // cannot skip the puzzle
    val (r2, done) = Core.taskDone(puz, puz.occ!!.id, 200)
    assertEquals(Solve.OK, r2); assertEquals("TASK_DONE", done.occ!!.reason); assertEquals(OccState.COMPLETED, done.occ!!.state)
    assertEquals(Solve.REJECTED, Core.taskDone(fire(armed()), "occ-x", 1).first)
    val plain = fire(armed()) // no label: task done has nothing to confirm
    assertEquals(Solve.REJECTED, Core.taskDone(plain, plain.occ!!.id, 1).first)
  }

  @Test fun deliveryRecordsAreSeparateAndCapped() {
    var s = fire(armed())
    repeat(40) { i -> s = Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.activatedAt + 400_000L + i * 30_000L)?.state ?: s }
    assertTrue(s.deliveries.size <= Cfg.MAX_DELIVERIES)
    assertEquals(s.deliveries.map { it.id }.distinct().size, s.deliveries.size) // unique attempt ids
    assertEquals(OccState.ACTIVE, s.occ!!.state)
  }

  // ---- B4: escalation -------------------------------------------------------------------------------------------
  @Test fun escalationStageTimesAre0_30_90_180_300ThenThirtySecondCadence() {
    assertEquals(listOf(0L, 30_000L, 90_000L, 180_000L, 300_000L, 330_000L, 360_000L), (0..6).map { Cfg.offsetMs(it) })
    var s = fire(armed()); val act = s.occ!!.activatedAt
    val seen = ArrayList<Pair<Int, Long>>() // stage, next offset
    var t = 0L
    repeat(7) {
      val p = Core.onRepeat(s, s.occ!!.id, s.gen, act + t)!!
      seen += p.stage to (p.nextAt - act); s = p.state; t = p.nextAt - act
    }
    assertEquals(listOf(0, 1, 2, 3, 4, 4, 4), seen.map { it.first })
    assertEquals(listOf(30_000L, 90_000L, 180_000L, 300_000L, 330_000L, 360_000L, 390_000L), seen.map { it.second })
    assertEquals(4, Cfg.slotAt(310_000)); assertEquals(5, Cfg.slotAt(331_000)) // late callbacks skip ahead, never replay stages
  }

  @Test fun escalationCopyIsTheSatiricalLines() {
    assertEquals("Still waiting for your check-off", Copy.title(1, false))
    assertEquals("That was quick. Confirm you're actually done", Copy.title(2, false))
    assertEquals("MOM has not received the paperwork", Copy.title(3, false))
    assertEquals("MOM has not received the paperwork", Copy.title(4, false))
  }

  @Test fun followUpsOffMeansOneNoticeOnly() {
    var s = fire(armedWith(horn.copy(followUps = false)))
    val p = Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.activatedAt)!!
    assertEquals(0L, p.nextAt) // nothing further scheduled
    s = p.state
    assertNull(Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.activatedAt + 30_000))
  }

  @Test fun intensityCapsHowFarEscalationGoes() {
    var s = fire(armedWith(horn.copy(intensity = 1))); val act = s.occ!!.activatedAt
    val last = Core.onRepeat(Core.onRepeat(Core.onRepeat(s, s.occ!!.id, s.gen, act)!!.state, s.occ!!.id, s.gen, act + 30_000)!!.state, s.occ!!.id, s.gen, act + 90_000)!!
    assertEquals(0L, last.nextAt)
    assertNull(Core.onRepeat(last.state, s.occ!!.id, s.gen, act + 180_000))
  }

  @Test fun tandemIsOneCompanionPerStageAndKeepsTheThreeVisibleCap() {
    var s = fire(armedWith(horn.copy(tandem = true))); val occ = s.occ!!.id; val gen = s.gen; val act = s.occ!!.activatedAt
    var pairs = 0; var t = 0L
    val visible = ArrayList<Int>()
    repeat(8) {
      val p = Core.onRepeat(s, occ, gen, act + t)!!
      s = p.state; visible += p.visibleCount
      if (p.tandemAt > 0) {
        assertEquals(p.tandemAt, act + t + Cfg.TANDEM_MS) // ~3 s later
        val q = Core.onTandem(s, occ, gen, p.stage, p.tandemAt)!!
        assertEquals(Kind.TANDEM, q.kind); s = q.state; visible += q.visibleCount; pairs++
        assertNull(Core.onTandem(s, occ, gen, p.stage, p.tandemAt + 1)) // a duplicate for the same stage posts nothing
      }
      t = p.nextAt - act
    }
    assertEquals(5, pairs) // stages 0..4 get one pair each; the 30 s cadence after the plateau gets none
    assertTrue(visible.all { it <= Cfg.MAX_VISIBLE })
    assertTrue(s.ses.posted.size <= Cfg.MAX_VISIBLE)
    assertNull(Core.onTandem(s, occ, gen, 0, 1)) // a stale stage never posts
  }

  @Test fun tandemOffMeansNoCompanion() {
    val s = fire(armed())
    val p = Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.activatedAt)!!
    assertEquals(0L, p.tandemAt)
    assertNull(Core.onTandem(p.state, s.occ!!.id, s.gen, 0, 3_000))
  }

  @Test fun rollingNoticesKeepThreeVisibleAndCancelOlder() {
    var s = fire(armed()); val occ = s.occ!!.id; val gen = s.gen; val act = s.occ!!.activatedAt
    val ids = ArrayList<Int>(); val cancelled = ArrayList<Int>(); var t = 0L
    repeat(6) {
      val p = Core.onRepeat(s, occ, gen, act + t)!!
      s = p.state; ids += p.notifId; cancelled += p.cancelIds; t = p.nextAt - act
      assertTrue(p.visibleCount <= Cfg.MAX_VISIBLE)
    }
    assertEquals(ids.take(3), cancelled)
    assertEquals(ids.takeLast(3), s.ses.posted)
  }

  @Test fun repeatFromOldGenerationOrOtherOccurrenceIsIgnored() {
    val s = fire(armed())
    assertNull(Core.onRepeat(s, s.occ!!.id, s.gen - 1, s.occ!!.activatedAt))
    assertNull(Core.onRepeat(s, "occ-other", s.gen, s.occ!!.activatedAt))
  }

  @Test fun acknowledgementOpensAnEngagementWindowThenFollowUpsResume() {
    var s = fire(armed()); val occ = s.occ!!.id; val act = s.occ!!.activatedAt
    s = Core.onRepeat(s, occ, s.gen, act)!!.state
    s = Core.ack(s, occ, act + 40_000)
    val early = Core.onRepeat(s, occ, s.gen, act + 90_000)!! // 50 s after ack: still inside the 60 s window
    assertFalse(early.post); assertEquals(act + 40_000 + Cfg.ENGAGE_MS, early.nextAt)
    val late = Core.onRepeat(s, occ, s.gen, act + 100_000)!! // 60 s after ack: unfinished, so follow-ups resume
    assertTrue(late.post); assertEquals(AlertState.ALERTING, late.state.ses.state)
    assertTrue(late.ringMs > 0) // and the one sound session may ring again, briefly
    val moves = Core.persist(s, occ, s.board!!.id, "S", 1, 1, act + 80_000) // playing the board is engagement
    assertFalse(Core.onRepeat(moves, occ, s.gen, act + 100_000)!!.post)
  }

  // ---- B2: confirmation ---------------------------------------------------------------------------------------
  @Test fun everyConfigChangeNeedsArmThisAlarm() {
    val s = armed()
    assertTrue(Core.apply(State.EMPTY, Draft(7, 0, horn), null, t0, utc) is Applied.NeedsConfirm) // new alarm
    val train = horn.copy(sound = "adhd_train_horn")
    for (d in listOf(Draft(8, 0, horn), Draft(7, 0, train), Draft(7, 0, horn.copy(intensity = 2)), Draft(7, 0, horn.copy(followUps = false)),
      Draft(7, 0, horn.copy(vibrate = true)), Draft(7, 0, horn.copy(tandem = true)), Draft(7, 0, horn.copy(fullScreen = true)), Draft(7, 0, horn.copy(task = "Eat")))) {
      assertTrue("$d", Core.apply(s, d, null, t0, utc) is Applied.NeedsConfirm)
    }
    val r = Core.apply(s, Draft(7, 0, train), t0 + 5, t0, utc) as Applied.Ok
    assertTrue(r.changed)
    assertEquals(s.sched!!.cfgRev + 1, r.state.sched!!.cfgRev)
    assertEquals(r.state.sched!!.cfgRev, r.state.sched!!.conf!!.cfgRev) // confirmation saved with the schedule revision
    assertTrue(r.state.sched!!.conf!!.summary.contains("Train Horn"))
    assertNotEquals(s.sched!!.rev, r.state.sched!!.rev)
    assertEquals(State.fromJson(r.state.toJson()).sched, r.state.sched) // persisted
    val same = Core.apply(s, Draft(7, 0, horn), null, t0, utc) as Applied.Ok // unchanged draft is a no-op, no prompt
    assertFalse(same.changed)
  }

  @Test fun soundMustBeOneOfTheFourAndNeverDefaulted() {
    assertTrue(Core.apply(State.EMPTY, Draft(7, 0, horn.copy(sound = null)), t0, t0, utc) is Applied.BadSound)
    assertTrue(Core.apply(State.EMPTY, Draft(7, 0, horn.copy(sound = "gentle_chime")), t0, t0, utc) is Applied.BadSound)
    assertEquals(listOf("Air Horn", "Train Horn", "Industrial Buzzer", "Crash Alarm"), Cfg.SOUNDS.values.toList())
  }

  @Test fun anActiveOccurrenceKeepsTheConfigItFiredWith() {
    val a = fire(armed())
    val c = (Core.apply(a, Draft(7, 0, horn.copy(sound = "adhd_crash_alarm")), 1, 1, utc) as Applied.Ok).state
    assertEquals("adhd_air_horn", c.occ!!.cfg.sound)
  }

  // ---- ringing / recovery -----------------------------------------------------------------------------------------
  @Test fun firstNoticeRingsOnceAndLaterStagesDoNotStartASecondSession() {
    var s = fire(armed())
    val p0 = repeatAt(s, 0)!!
    assertEquals(Cfg.RING_MAX_MS, p0.ringMs); assertTrue(p0.state.ses.soundOn)
    s = p0.state
    assertEquals(0L, repeatAt(s, 30_000)!!.ringMs) // sound already owned by the one session
  }

  @Test fun noSoundChosenMeansNeverRings() { // alarm migrated from 0.1.0
    val s = fire(armedWith(Config.LEGACY.copy(sound = "adhd_air_horn")).let { it.copy(sched = it.sched!!.copy(cfg = Config.LEGACY)) })
    assertEquals(0L, repeatAt(s, 0)!!.ringMs)
  }

  @Test fun bootRestoresNoticesButNeverStartsAudio() {
    var s = fire(armed())
    s = repeatAt(s, 0)!!.state
    val b = Core.resume(s, s.occ!!.activatedAt + 20_000, utc)
    assertTrue(b.active); assertFalse(b.ses.soundOn); assertEquals(AlertState.READY, b.ses.state)
    val p = Core.onRepeat(b, b.occ!!.id, b.gen, s.occ!!.activatedAt + 21_000, ring = false)!!
    assertEquals(0L, p.ringMs)
    assertEquals(0L, Core.onRepeat(b, b.occ.id, b.gen, s.occ!!.activatedAt + 21_000)!!.ringMs) // not even when a later callback asks to: only slot 0 or a post-ack follow-up rings
  }

  @Test fun aDueTimeMissedForHoursIsRecordedMissedNotRung() {
    val s = armed()
    val way = s.sched!!.nextDue + 3 * 3_600_000L
    val r = Core.resume(s, way, utc)
    assertFalse(r.active); assertEquals(OccState.MISSED, r.occ!!.state)
    assertTrue(r.sched!!.nextDue > way)
  }

  @Test fun v1StateMigratesAndKeepsItsAlarm() {
    val v1 = """{"v":1,"sched":{"id":"daily","h":7,"m":15,"rev":3,"due":5000,"armed":true},
      "occ":{"id":"occ-1","due":1,"rev":2,"state":"ACTIVE","act":1,"done":0},"board":{"id":"b1-1","snap":null,"score":0,"moves":0},
      "del":{"n":2,"last":9,"next":10,"gen":4,"posted":[1001,1002]},"free":{"snap":"F","score":5,"moves":2}}"""
    val s = State.fromJson(v1)
    assertEquals(7, s.sched!!.hour); assertEquals(15, s.sched!!.minute)
    assertNull(s.sched!!.cfg.sound); assertNull(s.sched!!.conf) // needs a review/arm before it gets a sound
    assertTrue(s.sched!!.cfg.followUps) // but keeps its 0.1.0 rolling notices
    assertTrue(s.active); assertEquals(4, s.gen); assertEquals(listOf(1001, 1002), s.ses.posted); assertEquals("F", s.free.snapshot)
    assertEquals(s, State.fromJson(s.toJson()))
    assertTrue(Core.apply(s, Draft(7, 15, Config.LEGACY), null, 0, utc).let { it is Applied.BadSound }) // legacy cfg cannot be "re-armed" without choosing a sound
  }
}
