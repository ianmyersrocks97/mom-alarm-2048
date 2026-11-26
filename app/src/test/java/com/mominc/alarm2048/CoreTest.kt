package com.mominc.alarm2048

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONArray
import org.json.JSONObject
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

  @Test fun editingOtherSettingsNeverDismissesAnActiveOccurrence() {
    val a = fire(armed())
    val c = (Core.apply(a, Draft(7, 0, horn.copy(vibrate = true)), a.occ!!.due + 1000, a.occ.due + 1000, utc) as Applied.Ok).state
    assertTrue(c.active); assertEquals(a.occ, c.occ); assertEquals(a.board, c.board)
    assertTrue(Core.apply(a, Draft(9, 0, horn), a.occ.due + 1000, a.occ.due + 1000, utc) is Applied.Locked) // a time change waits for T0+540 s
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

  @Test fun persistedBoardSurvivesAndFreePlayIsIsolated() {
    val a = fire(armed())
    val saved = Core.persist(a, a.occ!!.id, a.board!!.id, "SNAP", 40, 3)
    assertEquals("SNAP", State.fromJson(saved.toJson()).board!!.snapshot) // process recreation round-trip
    val free = Core.persist(saved, null, null, "FREE", 9, 1)
    assertEquals("SNAP", free.board!!.snapshot); assertEquals("FREE", free.free.snapshot)
    assertEquals(saved.board, Core.persist(saved, a.occ.id, "stale", "X", 0, 0).board) // stale board id ignored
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

  @Test fun freePlayWinNeverCompletesAnAlarm() {
    val a = fire(armed())
    val after = Core.persist(a, null, null, "FREE", 99999, 500)
    assertTrue(after.active)
    assertEquals(Solve.REJECTED, Core.solve(a, "free", "free", Cfg.WIN_TIER, 1).first) // free play has no occurrence to complete
    assertEquals(a, Core.solve(a, "free", "free", Cfg.WIN_TIER, 1).second)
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

  @Test fun deliveryRecordsAreSeparateAndCapped() {
    var s = fire(armed())
    repeat(40) { i -> s = Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.activatedAt + 400_000L + i * 30_000L)?.state ?: s }
    assertTrue(s.deliveries.size <= Cfg.MAX_DELIVERIES)
    assertEquals(s.deliveries.map { it.id }.distinct().size, s.deliveries.size) // unique attempt ids
    assertEquals(OccState.ACTIVE, s.occ!!.state)
  }

  @Test fun aMoveNeverSilencesTheRing() {
    val s = repeatAt(fire(armed()), 0)!!.state
    val fresh = Core.persist(s, s.occ!!.id, s.board!!.id, "NEW", 0, 0, 5_000)
    assertEquals(AlertState.ALERTING, fresh.ses.state); assertTrue(fresh.ses.soundOn) // a full-screen launch must keep ringing
    val moved = Core.persist(s, s.occ!!.id, s.board!!.id, "M", 4, 1, 5_000)
    assertEquals(AlertState.ALERTING, moved.ses.state); assertTrue(moved.ses.soundOn) // a move saves the board only
    assertEquals(s.ses, moved.ses); assertEquals(1, moved.board!!.moves)
  }

  @Test fun tappingOrOpeningAcknowledgesButNeverCompletes() {
    var s = repeatAt(fire(armed()), 0)!!.state
    s = Core.ack(s, s.occ!!.id, 10_000)
    assertEquals(AlertState.ACKNOWLEDGED, s.ses.state)
    assertEquals(OccState.ACTIVE, s.occ!!.state)
    assertFalse(s.ses.soundOn) // acknowledging silences the sound session
  }

  @Test fun resumeAfterBootFiresAMissedDueOnceAndRestartsActiveDelivery() {
    val s = armed()
    val late = s.sched!!.nextDue + 3_600_000L
    val r = Core.resume(s, late, utc)
    assertTrue(r.active); assertTrue(r.sched!!.nextDue > late)
    val r2 = Core.resume(r, late + 1, utc) // second boot while still active: no stacking, new generation
    assertEquals(r.occ, r2.occ); assertTrue(r2.gen > r.gen)
  }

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

  // ---- 0.3.0: escalation from T0, stopping rules, per-occurrence state ---------------------------------------------
  private val FULL_WITH_ROW_MERGE = snap(intArrayOf(1, 1, 2, 3), intArrayOf(4, 5, 6, 7), intArrayOf(8, 9, 10, 11), intArrayOf(1, 2, 3, 4))
  private val FULL_WITH_COLUMN_MERGE = snap(intArrayOf(1, 2, 3, 4), intArrayOf(1, 5, 6, 7), intArrayOf(8, 9, 10, 11), intArrayOf(2, 3, 4, 5))
  private val DEAD_BOARD = snap(intArrayOf(1, 2, 1, 2), intArrayOf(2, 1, 2, 1), intArrayOf(1, 2, 1, 2), intArrayOf(2, 1, 2, 1)) // full, no merge anywhere, no 2048 tile
  private val ONE_GAP_BOARD = snap(intArrayOf(1, 2, 1, 2), intArrayOf(2, 1, 2, 1), intArrayOf(1, 2, 1, 2), intArrayOf(2, 1, 2, 0))
  private val WON_BOARD = snap(intArrayOf(12, 3, 1, 2), intArrayOf(2, 1, 2, 1), intArrayOf(1, 2, 1, 2), intArrayOf(2, 1, 2, 5))

  private fun snap(vararg rows: IntArray) = JSONObject().put("schema", Cfg.BOARD_SCHEMA).put("board", JSONArray(rows.map { JSONArray(it.toList()) })).put("score", 0).put("moves", 1).toString()
  private fun withBoard(s: State, snapshot: String) = Core.persist(s, s.occ!!.id, s.board!!.id, snapshot, 10, 1)

  /** Follows the chain exactly as the engine would: each callback fires at the previous deadline. Returns (offset from T0 in s, stage) per posted alert. */
  private fun chain(s0: State, untilS: Long): Pair<List<Pair<Long, Int>>, State> {
    var s = s0; val due = s.occ!!.due; val seen = ArrayList<Pair<Long, Int>>(); var t = due
    while (t - due <= untilS * 1000) {
      val p = Core.onRepeat(s, s.occ!!.id, s.gen, t) ?: break
      if (p.post) seen += (t - due) / 1000 to p.stage
      s = p.state
      if (p.nextAt == 0L) break
      t = p.nextAt
    }
    return seen to s
  }

  /** A state that has just posted the alert of [stage] (0-based), at that stage's deadline. */
  private fun atStage(stage: Int): State {
    var s = fire(armed())
    for (k in 0..stage) s = Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.due + Cfg.offsetMs(k))!!.state
    return s
  }
  private val dueMs get() = ms(ZonedDateTime.of(2026, 11, 24, 7, 0, 0, 0, utc))

  @Test fun alertsFollowTheDeadlinesFromT0() {
    val (seen, _) = chain(fire(armed()), 640)
    assertEquals(listOf(0L, 300L, 480L, 540L, 570L, 600L, 630L), seen.map { it.first })
    assertEquals(listOf(0, 1, 2, 3, 3, 3, 3), seen.map { it.second }) // stage 4 (index 3) from 540 s on
  }

  @Test fun theStagesAreSequentialDeadlinesNotRepeatingTimers() {
    val s = fire(armed()); val due = s.occ!!.due
    assertEquals(due + 300_000, Core.onRepeat(s, s.occ!!.id, s.gen, due)!!.nextAt)
    val p1 = Core.onRepeat(s, s.occ!!.id, s.gen, due + 300_000)!!
    assertEquals(due + 480_000, p1.nextAt)
    assertEquals(due + 540_000, Core.onRepeat(p1.state, s.occ!!.id, s.gen, due + 480_000)!!.nextAt)
  }

  @Test fun everyAlertPlaysTheChosenSoundOnceAndOnlyWhenOneIsChosen() {
    val s = fire(armed())
    val p = Core.onRepeat(s, s.occ!!.id, s.gen, s.occ!!.due)!!
    assertEquals(Cfg.RING_MAX_MS, p.ringMs); assertTrue(Cfg.RING_MAX_MS <= 30_000) // bounded well inside the 30 s cadence: plays never overlap
    assertEquals(Cfg.RING_MAX_MS, Core.onRepeat(p.state, s.occ.id, s.gen, s.occ.due + 300_000)!!.ringMs) // later stages ring again, once each
    assertEquals(0L, Core.onRepeat(s, s.occ.id, s.gen, s.occ.due, ring = false)!!.ringMs) // a restored chain is silent
  }

  @Test fun escalationIsOptInPerReminder() {
    val one = fire(armedWith(horn.copy(followUps = false)))
    val p = Core.onRepeat(one, one.occ!!.id, one.gen, one.occ!!.due)!!
    assertEquals(0L, p.nextAt) // one notice, no chain
    assertNull(Core.onRepeat(p.state, one.occ.id, one.gen, one.occ.due + 300_000))
    assertTrue(Core.turnOff(one, one.occ.due + 1) is Off.Ok) // and nothing to be locked out of
    val legacy = fire(armedWith(horn).let { it.copy(sched = it.sched!!.copy(cfg = Config.LEGACY)) }) // 0.1.0 migration: no sound chosen = no consent
    assertFalse(Core.escalates(legacy.occ!!.cfg))
    assertEquals(0L, Core.onRepeat(legacy, legacy.occ.id, legacy.gen, legacy.occ.due)!!.nextAt)
  }

  // ---- the loss rule --------------------------------------------------------------------------------------------
  @Test fun aFullBoardWithALegalMergeIsNotALoss() {
    for (b in listOf(FULL_WITH_ROW_MERGE, FULL_WITH_COLUMN_MERGE, ONE_GAP_BOARD)) {
      assertFalse(Board2048.isLoss(b))
      val s = withBoard(atStage(3), b)
      assertEquals(s, Core.lose(s, s.occ!!.id, s.board!!.id, 1)) // claiming a loss on a playable board changes nothing
    }
    assertTrue(Board2048.isLoss(DEAD_BOARD))
    assertFalse(Board2048.isLoss("{not json")); assertFalse(Board2048.isLoss(null)); assertFalse(Board2048.isLoss(snap(intArrayOf(1, 2), intArrayOf(2, 1)))) // malformed is never a loss
  }

  @Test fun aGenuineLossDismissesTheOccurrenceAtEveryStageWithoutA2048Tile() {
    for (stage in 0..3) {
      val s = withBoard(atStage(stage), DEAD_BOARD)
      val d = Core.lose(s, s.occ!!.id, s.board!!.id, s.occ.due + 1)
      assertEquals("stage ${stage + 1}", OccState.COMPLETED, d.occ!!.state); assertEquals("LOSS", d.occ.reason)
      assertNull(Core.onRepeat(d, s.occ.id, s.gen, s.occ.due + 600_000)) // stale callbacks are dead
      assertNull(Core.onRepeat(d, s.occ.id, d.gen, s.occ.due + 600_000))
      assertTrue(d.ses.posted.isEmpty()); assertFalse(d.ses.soundOn); assertEquals(0L, d.ses.nextAt)
      assertTrue(d.sched!!.enabled); assertTrue(fire(d).active) // tomorrow's recurrence stays
    }
  }

  @Test fun aLegitimateWinDismissesTheOccurrenceAtEveryStage() {
    for (stage in 0..3) {
      val s = withBoard(atStage(stage), WON_BOARD)
      val (r, d) = Core.solve(s, s.occ!!.id, s.board!!.id, Cfg.WIN_TIER, s.occ.due + 1)
      assertEquals("stage ${stage + 1}", Solve.OK, r); assertEquals("WIN", d.occ!!.reason); assertNull(Core.onRepeat(d, s.occ.id, d.gen, s.occ.due + 600_000))
      assertTrue(fire(d).active)
    }
    val lying = withBoard(atStage(3), DEAD_BOARD) // the web layer claims a win the persisted board does not hold
    assertEquals(Solve.REJECTED, Core.solve(lying, lying.occ!!.id, lying.board!!.id, Cfg.WIN_TIER, 1).first)
  }

  @Test fun anotherOccurrencesOrAnOldBoardCannotClearThisAlarm() {
    val s = withBoard(atStage(3), DEAD_BOARD)
    assertEquals(s, Core.lose(s, "occ-other", s.board!!.id, 1))
    assertEquals(s, Core.lose(s, s.occ!!.id, "b0-old", 1))
    val won = withBoard(s, WON_BOARD)
    assertEquals(Solve.REJECTED, Core.solve(won, "occ-other", won.board!!.id, Cfg.WIN_TIER, 1).first)
    assertEquals(Solve.REJECTED, Core.solve(won, won.occ!!.id, "b0-old", Cfg.WIN_TIER, 1).first)
  }

  @Test fun openingSwipingTappingAndRestartingNeverStopStage4() {
    var s = atStage(3); val occ = s.occ!!.id; val due = s.occ!!.due
    s = Core.ack(s, occ, due + 541_000) // app opened / notification tapped
    s = Core.onDismissed(s, occ, s.ses.posted.last(), due + 542_000) // notification swiped away
    s = Core.persist(s, occ, s.board!!.id, FULL_WITH_ROW_MERGE, 5, 9, due + 543_000) // an unfinished game, no moves lost
    s = Core.lose(s, occ, s.board!!.id, due + 544_000) // "abandon / restart" on a playable board: not a loss
    assertEquals(OccState.ACTIVE, s.occ!!.state)
    val p = Core.onRepeat(s, occ, s.gen, due + 570_000)!! // the 30 s cadence carries on, still stage 4
    assertTrue(p.post); assertEquals(3, p.stage)
    assertEquals(3, Core.appStage(listOf(p.state.occ), due + 571_000))
    val resumed = Core.resume(p.state, due + 580_000, utc) // reboot does not reset the latch either
    assertEquals(3, Core.appStage(listOf(resumed.occ), due + 580_000))
  }

  // ---- Settings -> Turn off alarm ---------------------------------------------------------------------------------
  @Test fun turnOffIsRefusedAt539sAndAcceptedAt540sMeasuredFromT0() {
    val s = atStage(2); val due = s.occ!!.due
    val locked = Core.turnOff(s, due + 539_000)
    assertEquals(Off.Locked(1_000), locked)
    assertEquals(Off.Locked(540_000), Core.turnOff(s, due)) // the countdown the UI shows
    assertEquals(due + 540_000, Core.offUnlockAt(s))
    val ok = Core.turnOff(s, due + 540_000) as Off.Ok
    assertFalse(ok.state.sched!!.enabled)
    assertEquals(OccState.CANCELLED, ok.state.occ!!.state); assertEquals("SETTINGS_OFF", ok.state.occ!!.reason)
    assertEquals(horn.copy(task = null), ok.state.sched!!.cfg) // text and history kept
    assertNull(Core.onRepeat(ok.state, s.occ!!.id, s.gen, due + 600_000)); assertNull(Core.onRepeat(ok.state, s.occ.id, ok.state.gen, due + 600_000))
    assertNull(Core.onDaily(ok.state, ok.state.sched!!.rev, ok.state.sched!!.nextDue, ok.state.sched!!.nextDue, utc)) // never fires again
    assertFalse(Core.missed(ok.state, ok.state.sched!!.nextDue + 1)); assertFalse(Core.resume(ok.state, ok.state.sched!!.nextDue + 1, utc).active)
  }

  @Test fun aLateDeliveryDoesNotExtendTheLock() {
    val s0 = armed()
    val lateBy = 400_000L // Doze delayed the first alert by 400 s: delivered at T0+400
    val s = Core.onDaily(s0, s0.sched!!.rev, s0.sched!!.nextDue, s0.sched!!.nextDue + lateBy, utc)!!
    assertEquals(s0.sched!!.nextDue, s.occ!!.due)
    assertTrue(Core.turnOff(s, s0.sched!!.nextDue + 539_999) is Off.Locked)
    assertTrue(Core.turnOff(s, s0.sched!!.nextDue + 540_000) is Off.Ok) // only 140 s after delivery, but 540 s after T0
  }

  @Test fun turnOffIsOrdinaryManagementOutsideAnActiveOccurrence() {
    val idle = armed()
    val off = Core.turnOff(idle, t0) as Off.Ok
    assertFalse(off.state.sched!!.enabled)
    assertEquals(Off.NoReminder, Core.turnOff(State.EMPTY, t0))
    val done = withBoard(atStage(3), WON_BOARD).let { Core.solve(it, it.occ!!.id, it.board!!.id, Cfg.WIN_TIER, 1).second }
    assertTrue(Core.turnOff(done, done.occ!!.due + 1) is Off.Ok) // after the occurrence is dismissed there is nothing to lock
    val back = Core.apply(off.state, Draft(7, 0, horn), t0 + 1, t0, utc) as Applied.Ok // arming again re-enables it even with an unchanged draft
    assertTrue(back.changed); assertTrue(back.state.sched!!.enabled)
    assertTrue(State.fromJson(off.state.toJson()).sched!!.enabled.not()) // the off state survives a restart
  }

  // ---- emergency stop ---------------------------------------------------------------------------------------------
  @Test fun emergencyStopEndsTheOccurrenceAtEveryStageButNeverDisablesTheReminder() {
    for (stage in 0..3) {
      val s = atStage(stage)
      val e = Core.emergency(s, s.occ!!.id)
      assertEquals("EMERGENCY", e.occ!!.reason); assertEquals(OccState.CANCELLED, e.occ.state); assertEquals(AlertState.SILENCED, e.ses.state)
      assertTrue(e.ses.posted.isEmpty()); assertFalse(e.ses.soundOn)
      assertTrue(e.sched!!.enabled)
      assertNull(Core.onRepeat(e, s.occ.id, s.gen, s.occ.due + 700_000)); assertNull(Core.onRepeat(e, s.occ.id, e.gen, s.occ.due + 700_000))
      assertEquals(OccState.CANCELLED, Core.resume(e, s.occ.due + 800_000, utc).occ!!.state) // boot does not resurrect it
      assertTrue(fire(e).active) // tomorrow's occurrence
    }
    val s = atStage(1)
    assertEquals(s, Core.emergency(s, "occ-other")) // bound to this occurrence
  }

  // ---- revisions, restore, delayed delivery -----------------------------------------------------------------------
  @Test fun aStaleCallbackAfterARevisionBumpIsIgnored() {
    val s = atStage(0); val occ = s.occ!!.id; val gen = s.gen; val due = s.occ!!.due
    val bumped = Core.resume(s, due + 10_000, utc) // new generation + new schedule revision
    assertNull(Core.onRepeat(bumped, occ, gen, due + 300_000)) // the callback queued before the bump
    assertNotNull(Core.onRepeat(bumped, occ, bumped.gen, due + 300_000))
    val oldRev = s.sched!!.rev; val oldDue = s.sched!!.nextDue
    assertNull(Core.onDaily(bumped, oldRev, oldDue, oldDue, utc))
    val s3 = atStage(3)
    val disabled = s3.copy(sched = s3.sched!!.copy(enabled = false)) // every post checks "enabled": even the current generation is dead
    assertNull(Core.onRepeat(disabled, s3.occ!!.id, s3.gen, s3.occ.due + 600_000))
  }

  @Test fun restoreAfterRebootKeepsOneChainAndPostsOneCurrentAlert() {
    val s = atStage(1) // stage 2 posted at 300 s
    val due = s.occ!!.due
    val stored = State.fromJson(s.toJson()) // process death
    assertEquals(s, stored)
    val boot = Core.resume(stored, due + 330_000, utc)
    assertTrue(boot.gen > s.gen); assertFalse(boot.ses.soundOn)
    val first = Core.onRepeat(boot, boot.occ!!.id, boot.gen, due + 330_000, ring = false)!!
    assertTrue(first.post); assertEquals(1, first.stage); assertEquals(0L, first.ringMs); assertEquals(due + 480_000, first.nextAt) // ONE alert, chain continues at the next deadline
    val again = Core.onRepeat(first.state, boot.occ.id, boot.gen, due + 330_500)!! // a retried / duplicate callback
    assertFalse(again.post); assertEquals(due + 480_000, again.nextAt)
    assertNull(Core.onRepeat(first.state, s.occ.id, s.gen, due + 331_000)) // the pre-reboot chain is dead: no duplicate chain
    assertEquals(listOf(480L, 540L, 570L, 600L), chain(first.state, 600).first.map { it.first }) // the chain carries on from the next deadline, no replay
  }

  @Test fun aDelayedDeliveryPostsExactlyOneAlertAtTheCurrentStage() {
    val s0 = armed(); val due = s0.sched!!.nextDue
    val s = Core.onDaily(s0, s0.sched!!.rev, due, due + 500_000, utc)!! // the OS delivered 500 s late: T0+500 is stage 3
    val p = Core.onRepeat(s, s.occ!!.id, s.gen, due + 500_000)!!
    assertTrue(p.post); assertEquals(2, p.stage); assertEquals(due + 540_000, p.nextAt) // no burst of stages 1 and 2
    assertFalse(Core.onRepeat(p.state, s.occ.id, s.gen, due + 500_001)!!.post)
    assertEquals(1, p.state.deliveries.count { it.occId == s.occ.id })
  }

  @Test fun aMissedDueWithinTwoHoursFiresOnceKeepingItsOwnT0() {
    val s = armed(); val due = s.sched!!.nextDue
    val r = Core.resume(s, due + 360_000, utc) // powered off through T0, back at T0+6 min
    assertTrue(r.active); assertEquals(due, r.occ!!.due)
    val p = Core.onRepeat(r, r.occ.id, r.gen, due + 360_000, ring = false)!!
    assertEquals(1, p.stage); assertEquals(1, p.state.deliveries.size)
  }

  // ---- reminders are independent; the app-wide logo --------------------------------------------------------------
  @Test fun twoRemindersStayIndependentAndTheLogoShowsTheHighestThenEarliest() {
    val a0 = armedWith(horn.copy(task = "Get up"), 7, 0)
    val b0 = armedWith(horn.copy(task = "Laundry"), 7, 3).let { it.copy(sched = it.sched!!.copy(id = "second")) }
    val a = fire(a0); val b = fire(b0)
    val now = a.occ!!.due + 600_000 // A is 600 s in (stage 4), B 420 s in (stage 2)
    assertEquals(3, Core.stageAt(a.occ, now)); assertEquals(1, Core.stageAt(b.occ!!, now))
    assertEquals(3, Core.appStage(listOf(a.occ, b.occ), now)); assertEquals(a.occ, Core.leader(listOf(b.occ, a.occ), now))
    val aEnded = Core.emergency(a, a.occ.id) // stopping A leaves B alone
    assertEquals(OccState.ACTIVE, b.occ.state); assertNotNull(Core.onRepeat(b, b.occ.id, b.gen, b.occ.due + 300_000))
    assertEquals(1, Core.appStage(listOf(aEnded.occ, b.occ), now)) // the logo falls to B's stage, not back to 1
    val tie = Core.appStage(listOf(a.occ, b.occ.copy(due = a.occ.due - 60_000)), a.occ.due + 700_000) // same stage 4: earliest due leads
    assertEquals(3, tie)
    assertEquals(b.occ.id, Core.leader(listOf(a.occ, b.occ.copy(due = a.occ.due - 60_000)), a.occ.due + 700_000)!!.id)
    assertEquals(0, Core.appStage(listOf(aEnded.occ, null), now)); assertEquals(0, Core.appStage(emptyList(), now)) // nothing active: stage 1
    val quiet = fire(armedWith(horn.copy(followUps = false)))
    assertEquals(0, Core.appStage(listOf(quiet.occ), quiet.occ!!.due + 900_000)) // no escalation consent: the logo never climbs
  }

  @Test fun theLauncherIconSwitchesOnlyWhenTheStageChanges() {
    assertEquals(emptyList<Pair<Int, Boolean>>(), StageIcons.plan(listOf(true, false, false, false), 0))
    assertEquals(emptyList<Pair<Int, Boolean>>(), StageIcons.plan(listOf(false, false, false, true), 3))
    assertEquals(listOf(2 to true, 0 to false), StageIcons.plan(listOf(true, false, false, false), 2)) // enable first: never zero launcher entries
    assertEquals(listOf(0 to true, 3 to false), StageIcons.plan(listOf(false, false, false, true), 0))
    assertEquals(listOf(1 to true, 0 to false, 2 to false), StageIcons.plan(listOf(true, false, true, false), 1)) // repairs a duplicate entry
  }

  // ---- wording ------------------------------------------------------------------------------------------------------
  @Test fun wordingForEachStageAndLabel() {
    val cases = mapOf(
      "Get up" to listOf("Reminder: “Get up”.", "Still waiting: “Get up”.", "Did you forget about “Get up”?", "Still pending: “Get up”. Finish the game or open Settings to turn this alarm off."),
      "Go to the store" to listOf("Reminder: “Go to the store”.", "Still waiting: “Go to the store”.", "Did you forget about “Go to the store”?", "Still pending: “Go to the store”. Finish the game or open Settings to turn this alarm off."),
      "Call Alex" to listOf("Reminder: “Call Alex”.", "Still waiting: “Call Alex”.", "Did you forget about “Call Alex”?", "Still pending: “Call Alex”. Finish the game or open Settings to turn this alarm off."),
      "Laundry" to listOf("Reminder: “Laundry”.", "Still waiting: “Laundry”.", "Did you forget about “Laundry”?", "Still pending: “Laundry”. Finish the game or open Settings to turn this alarm off."),
      "Leave at 4" to listOf("Reminder: “Leave at 4”.", "Still waiting: “Leave at 4”.", "Did you forget about “Leave at 4”?", "Still pending: “Leave at 4”. Finish the game or open Settings to turn this alarm off."),
    )
    for ((label, want) in cases) assertEquals(want, (0..3).map { Copy.text(it, label) })
    assertEquals("Reminder: “🚀🔥”.", Copy.text(0, "🚀🔥")) // emoji-only label
    assertEquals("Did you forget about “Your reminder”?", Copy.text(2, "")) // empty legacy label
    assertEquals("Still waiting: “Your reminder”.", Copy.text(1, null))
    assertEquals("Still waiting: “Your reminder”.", Copy.text(1, " \n\t "))
    assertEquals("Copy.TITLE", "MOM's: 2048 Reminder", Copy.TITLE)
  }

  @Test fun theLabelIsNormalizedAndOnlyThePreviewIsTruncated() {
    assertEquals("Call Alex tonight", Copy.label("  Call\n Alex\t tonight  "))
    val long = "word ".repeat(60).trim() + " 🚀" // 300 chars, surrogate pair at the end
    val prev = Copy.preview(long)
    assertTrue(prev.codePointCount(0, prev.length) <= Cfg.LABEL_MAX && prev.endsWith("…") && prev.codePointCount(0, prev.length) <= Copy.PREVIEW)
    val emoji = "🚀".repeat(200) // truncation must not split a surrogate pair
    val body = Copy.preview(emoji).dropLast(1)
    assertEquals(body.length, body.codePointCount(0, body.length) * 2)
    val saved = (Core.apply(State.EMPTY, Draft(7, 0, horn.copy(task = long)), t0, t0, utc) as Applied.Ok).state.sched!!.cfg.task
    assertEquals(long, saved) // the full original text is preserved in the app
    assertEquals("Reminder: “<b>bold</b> & \"quotes\"”.", Copy.text(0, "<b>bold</b> &  \"quotes\"")) // plain text: nothing is interpreted
  }

  @Test fun stateWithAnOffReminderAndAnOldSavedAlarmBothRoundTrip() {
    val off = (Core.turnOff(armed(), t0) as Off.Ok).state
    assertEquals(off, State.fromJson(off.toJson()))
    val v2 = JSONObject(armed().toJson()); v2.getJSONObject("sched").remove("en") // a 0.2.0 file has no enabled flag: it is enabled
    assertTrue(State.fromJson(v2.toString()).sched!!.enabled)
  }

  // ---- changing the reminder's time is a stop path, locked like Turn off -------------------------------------------
  @Test fun changingTheTimeIsRejectedAt539sAcceptedAt540sAndEndsTheOccurrence() {
    val s = atStage(2); val due = s.occ!!.due; val oldRev = s.sched!!.rev; val oldDue = s.sched!!.nextDue
    val d = Draft(9, 15, horn)
    assertEquals(Applied.Locked(1_000), Core.apply(s, d, null, due + 539_000, utc)) // even without a confirmation: no dialog for a locked change
    assertEquals(Applied.Locked(1_000), Core.apply(s, d, due + 539_000, due + 539_000, utc))
    assertEquals(OccState.ACTIVE, s.occ.state)
    assertTrue(Core.apply(s, Draft(7, 0, horn.copy(vibrate = true)), due + 100, due + 100, utc) is Applied.Ok) // other edits are not time changes
    val ok = Core.apply(s, d, due + 540_000, due + 540_000, utc) as Applied.Ok
    val n = ok.state
    assertEquals(OccState.CANCELLED, n.occ!!.state); assertEquals("TIME_CHANGED", n.occ.reason)
    assertTrue(n.sched!!.enabled); assertEquals(9, n.sched.hour); assertEquals(15, n.sched.minute)
    assertTrue(n.ses.posted.isEmpty()); assertFalse(n.ses.soundOn)
    assertNull(Core.onRepeat(n, s.occ.id, s.gen, due + 600_000)); assertNull(Core.onRepeat(n, s.occ.id, n.gen, due + 600_000)) // the old chain never fires again
    assertNull(Core.onDaily(n, oldRev, oldDue, oldDue, utc)) // old alarm intent is stale
    val newDue = n.sched.nextDue
    assertTrue(newDue > due + 540_000)
    val fresh = Core.onDaily(n, n.sched.rev, newDue, newDue, utc)!! // the new time starts exactly one chain
    assertNotEquals(s.occ.id, fresh.occ!!.id)
    val (alerts, _) = chain(fresh, 100)
    assertEquals(listOf(0L), alerts.map { it.first })
    assertNull(Core.onDaily(fresh, n.sched.rev, newDue, newDue, utc)) // a duplicate fire adds no second chain
  }

  @Test fun changingTheTimeIsOrdinaryOutsideAnActiveOccurrenceOrWithoutEscalation() {
    val idle = armed()
    assertTrue(Core.apply(idle, Draft(8, 0, horn), t0, t0, utc) is Applied.Ok)
    val one = fire(armedWith(horn.copy(followUps = false)))
    assertTrue(Core.apply(one, Draft(8, 0, horn.copy(followUps = false)), one.occ!!.due + 1, one.occ.due + 1, utc) is Applied.Ok)
  }
}
