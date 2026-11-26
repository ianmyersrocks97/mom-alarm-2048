package com.mominc.alarm2048

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class MultiTest {
  private val la = ZoneId.of("America/Los_Angeles")
  private val utc = ZoneId.of("UTC")
  private fun at(s: String) = ZonedDateTime.parse(s).toInstant().toEpochMilli()
  private fun rec(json: String) = JSONObject(json)
  private fun daily(skipNext: Boolean = false) = rec("{\"kind\":\"daily\",\"skip\":[],\"skipNext\":$skipNext}")
  private fun zdt(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(la).toString()

  // ---- the 8 contract recurrence vectors (zone America/Los_Angeles) ----
  @Test fun v1DailyAfterTodaysTimeIsTomorrow() =
    assertEquals(at("2026-11-27T07:30:00-08:00"), Recurrence.next(daily(), "07:30", la, at("2026-11-26T08:00:00-08:00"))!!.at)
  @Test fun v2WeeklyMonWedFri() =
    assertEquals(at("2026-11-27T07:30:00-08:00"), Recurrence.next(rec("{\"kind\":\"weekly\",\"days\":[1,3,5]}"), "07:30", la, at("2026-11-26T08:00:00-08:00"))!!.at)
  @Test fun v3WeeklySkipsExcludedDate() =
    assertEquals(at("2026-12-07T07:30:00-08:00"), Recurrence.next(rec("{\"kind\":\"weekly\",\"days\":[1],\"skip\":[\"2026-11-30\"]}"), "07:30", la, at("2026-11-26T00:00:00-08:00"))!!.at)
  @Test fun v4IntervalEveryThreeDays() =
    assertEquals(at("2026-11-29T09:00:00-08:00"), Recurrence.next(rec("{\"kind\":\"interval\",\"every\":3,\"start\":\"2026-11-26\"}"), "09:00", la, at("2026-11-26T10:00:00-08:00"))!!.at)
  @Test fun v5SpringForwardGapShiftsToThreeThirty() {
    val n = Recurrence.next(daily(), "02:30", la, at("2027-03-13T12:00:00-08:00"))!!.at
    assertEquals(at("2027-03-14T03:30:00-07:00"), n)
  }
  @Test fun v6FallBackFiresOnceAtTheEarlierInstant() {
    val n = Recurrence.next(daily(), "01:30", la, at("2026-10-31T12:00:00-07:00"))!!.at
    assertEquals(at("2026-11-01T01:30:00-07:00"), n)
    // and not a second time one hour later (the repeated 01:30 -08:00)
    assertEquals(at("2026-11-02T01:30:00-08:00"), Recurrence.next(daily(), "01:30", la, n)!!.at)
  }
  @Test fun v7DatesListThenNull() {
    val r = rec("{\"kind\":\"dates\",\"dates\":[\"2026-12-01\",\"2026-11-28\"]}")
    val a = Recurrence.next(r, "08:00", la, at("2026-11-26T00:00:00-08:00"))!!.at
    assertEquals(at("2026-11-28T08:00:00-08:00"), a)
    val b = Recurrence.next(r, "08:00", la, a)!!.at
    assertEquals(at("2026-12-01T08:00:00-08:00"), b)
    assertNull(Recurrence.next(r, "08:00", la, b))
  }
  @Test fun v8SkipNextConsumesExactlyOneAndClears() {
    val n = Recurrence.next(daily(skipNext = true), "07:30", la, at("2026-11-26T08:00:00-08:00"))!!
    assertEquals(at("2026-11-28T07:30:00-08:00"), n.at)
    assertFalse(n.recur.getBoolean("skipNext"))
    // recomputing from the stored result is stable (does not resurrect the skipped day)
    assertEquals(n.at, Recurrence.next(n.recur, "07:30", la, at("2026-11-26T08:00:00-08:00"))!!.at)
  }
  @Test fun fixedZoneIgnoresDeviceZone() {
    val tz = rec("{\"mode\":\"fixed\",\"zone\":\"Asia/Tokyo\"}")
    assertEquals(ZoneId.of("Asia/Tokyo"), Recurrence.zoneOf(tz, la))
    assertEquals(la, Recurrence.zoneOf(rec("{\"mode\":\"device\"}"), la))
  }
  @Test fun onceFiresOnItsDateOnly() {
    val r = rec("{\"kind\":\"once\",\"date\":\"2026-12-24\"}")
    assertEquals(at("2026-12-24T06:00:00-08:00"), Recurrence.next(r, "06:00", la, at("2026-11-26T00:00:00-08:00"))!!.at)
    assertNull(Recurrence.next(r, "06:00", la, at("2026-12-24T06:00:00-08:00")))
  }

  // ---- reminder record ----
  private fun def(title: String = "Laundry", time: String = "07:30", sound: String = "air-horn"): JSONObject {
    val d = (Rem.normalize(JSONObject().put("id", "r_test").put("title", title).put("time", time)) as Norm.Ok).def
    d.getJSONObject("sound").put("stage", JSONArray(listOf(sound, sound, "train-horn", "crash")))
    d.put("confirmed", JSONObject().put("rev", d.getInt("rev")).put("at", 1000))
    return d
  }

  @Test fun normalizeFillsDefaultsKeepsUnknownFieldsAndDropsDerived() {
    val n = Rem.normalize(JSONObject().put("title", "x").put("futureField", 7).put("_next", 5)) as Norm.Ok
    assertEquals(7, n.def.getInt("futureField")); assertFalse(n.def.has("_next"))
    assertTrue(n.def.getString("id").startsWith("r_"))
    assertFalse(Rem.confirmed(n.def)) // a new reminder has no sound and no confirmation: never armed
  }
  @Test fun normalizeRejectsBadFieldsByName() {
    fun bad(f: (JSONObject) -> Unit): String = (Rem.normalize(JSONObject().put("id", "a").also(f)) as Norm.Bad).field
    assertEquals("time", bad { it.put("time", "25:00") })
    assertEquals("title", bad { it.put("title", "x".repeat(201)) })
    assertEquals("recur.days", bad { it.put("recur", JSONObject().put("kind", "weekly").put("days", JSONArray())) })
    assertEquals("tz.zone", bad { it.put("tz", JSONObject().put("mode", "fixed").put("zone", "Mars/Base")) })
    assertEquals("sound.stage", bad { it.put("sound", JSONObject().put("stage", JSONArray(listOf("gentle", "", "", "")))) })
    assertEquals("vibrate", bad { it.put("vibrate", JSONObject().put("pattern", "earthquake")) })
    assertEquals("webhook", bad { it.put("webhook", JSONObject().put("url", "http://x")) })
  }
  @Test fun armedOnlyWhenConfirmedRevEqualsRevAndEveryStageHasASound() {
    val d = def()
    assertTrue(Rem.confirmed(d))
    d.put("rev", 2); assertFalse(Rem.confirmed(d))
    val e = def(); e.getJSONObject("sound").put("stage", JSONArray(listOf("air-horn", "", "", ""))); assertFalse(Rem.confirmed(e))
  }
  @Test fun soundPickPerStageRotationAndFallback() {
    val st = listOf("air-horn", "train-horn", "buzzer", "crash")
    assertEquals("adhd_train_horn", Rem.pickSound(st, 1, false, 9))
    assertEquals("adhd_air_horn", Rem.pickSound(st, 3 + 1, true, 0)) // rotate: attempt 0 -> first distinct
    assertEquals(setOf("adhd_air_horn", "adhd_train_horn", "adhd_industrial_buzzer", "adhd_crash_alarm"), (0..3).map { Rem.pickSound(st, 0, true, it) }.toSet())
    assertEquals(Cfg.FALLBACK_SOUND, Rem.pickSound(listOf("", "", "", ""), 0, false, 0))
  }
  @Test fun exportHasNoCredentialsOrDerivedFields() {
    val d = def().put("webhook", JSONObject().put("url", "https://example.test/h").put("token", "SECRET")).put("_next", 1)
    val x = Rem.forExport(d)
    assertTrue(x.getJSONObject("webhook").isNull("token")); assertFalse(x.has("_next"))
    assertFalse(x.toString().contains("SECRET"))
  }
  @Test fun backupParseValidatesSchemaAndEveryReminder() {
    val s = Store.EMPTY.copy(entries = listOf(Entry(1, def(), null, null, State.EMPTY)))
    val text = Backup.export(s)
    assertEquals(1, Backup.parse(text)!!.size)
    assertNull(Backup.parse(text.replace("mom-2048-reminders", "other")))
    assertNull(Backup.parse("{not json"))
    assertNull(Backup.parse(JSONObject(text).also { it.getJSONArray("reminders").getJSONObject(0).put("time", "99:99") }.toString()))
    assertNull(Backup.parse("x".repeat(Bridge.MAX_TEXT + 1)))
  }

  // ---- store: migration from 0.3.0 ----
  private val horn = Config("adhd_air_horn", 3, true, true, false, true, "Call Alex")
  private val t0 = at("2026-11-24T06:00:00Z")

  private fun oldArmed(): State = (Core.apply(State.EMPTY, Draft(7, 0, horn), t0, t0, utc) as Applied.Ok).state

  @Test fun migrationKeepsScheduleOccurrenceBoardAndFreeBoard() {
    var s = oldArmed()
    s = Core.onDaily(s, s.sched!!.rev, s.sched!!.nextDue, s.sched!!.nextDue + 5, utc)!!
    s = Core.persist(s, s.occ!!.id, s.board!!.id, "SNAP", 40, 3)
    s = Core.persist(s, null, null, "FREE", 9, 1)
    val m = Store.migrate(s)
    val e = m.entries.single()
    assertEquals("daily", e.id)
    assertEquals(s.occ, e.st.occ); assertEquals("SNAP", e.st.board!!.snapshot); assertEquals(s.ses, e.st.ses)
    assertEquals("FREE", m.free.snapshot)
    assertEquals("Call Alex", e.def.getString("title")); assertEquals("07:00", e.def.getString("time"))
    assertEquals(listOf("air-horn", "air-horn", "air-horn", "air-horn"), Rem.stageSounds(e.def))
    assertTrue(Rem.confirmed(e.def)); assertNotNull(e.live); assertNotNull(e.occDef)
    assertEquals(Rem.config(e.live!!), e.st.sched!!.cfg) // Core and the record agree: no spurious change on the first save
    assertEquals("occ-${s.occ!!.due}", e.st.occ!!.id) // ids unchanged, so a running occurrence survives the upgrade
    val back = Store.fromJson(m.toJson())!!
    assertEquals(m.toJson(), back.toJson())
  }
  @Test fun legacyMigrationWithoutSoundStaysUnconfirmedAndSilent() {
    val legacy = oldArmed().let { it.copy(sched = it.sched!!.copy(cfg = Config.LEGACY, conf = null)) }
    val e = Store.migrate(legacy).entries.single()
    assertFalse(Rem.confirmed(e.def)); assertNull(e.st.sched!!.cfg.sound)
    assertFalse(Core.escalates(e.st.sched!!.cfg))
  }
  @Test fun emptyOldStateMigratesToEmptyStore() = assertTrue(Store.migrate(State.EMPTY).entries.isEmpty())

  // ---- two reminders ----
  private fun entry(id: String, slot: Int, time: Pair<Int, Int>, now: Long): Entry {
    val d = def(time = "%02d:%02d".format(time.first, time.second)).put("id", id)
    val st = (Core.apply(State.EMPTY, Draft(time.first, time.second, Rem.config(d)), 1000, now, utc, id) as Applied.Ok).state
    return Entry(slot, d, Rem.copy(d), null, st)
  }
  private fun fired(e: Entry): Entry = e.copy(st = Core.onDaily(e.st, e.st.sched!!.rev, e.st.sched!!.nextDue, e.st.sched!!.nextDue, utc)!!)

  @Test fun sameDueTimeStillGivesDistinctOccurrenceAndBoardIds() {
    val a = fired(entry("r_a", 1, 7 to 0, t0)); val b = fired(entry("r_b", 2, 7 to 0, t0))
    assertNotEquals(a.st.occ!!.id, b.st.occ!!.id); assertNotEquals(a.st.board!!.id, b.st.board!!.id)
  }
  @Test fun completingOneReminderLeavesTheOtherActiveAndScheduled() {
    val a = fired(entry("r_a", 1, 7 to 0, t0)); val b = fired(entry("r_b", 2, 7 to 30, t0))
    val ended = a.st.let { Core.emergency(it, it.occ!!.id) }
    val store = Store.EMPTY.copy(entries = listOf(a.copy(st = ended), b))
    assertEquals(OccState.CANCELLED, store.find("r_a")!!.st.occ!!.state)
    assertTrue(store.find("r_b")!!.st.active)
    assertEquals(b.st.occ!!.id, store.byOcc(b.st.occ!!.id)!!.st.occ!!.id)
    assertTrue(store.find("r_a")!!.st.sched!!.nextDue > 0) // the next occurrence of the ended reminder stays scheduled
  }
  @Test fun offLockIsPerReminder() {
    val a = fired(entry("r_a", 1, 7 to 0, t0)); val b = entry("r_b", 2, 8 to 0, t0)
    val now = a.st.occ!!.due + 100_000
    assertTrue(Core.turnOff(a.st, now) is Off.Locked)
    assertTrue(Core.turnOff(b.st, now) is Off.Ok) // B has no active occurrence: ordinary management
    assertTrue(Core.turnOff(a.st, a.st.occ!!.due + 540_000) is Off.Ok)
  }

  // ---- arbiter / snooze ----
  @Test fun oneAudioOwnerHighestStageThenEarliestDue() {
    val a = fired(entry("r_a", 1, 7 to 0, t0)); val b = fired(entry("r_b", 2, 7 to 30, t0))
    val early = a.st.occ!!.due + 10_000
    assertEquals(a.st.occ!!.id, Arbiter.owner(listOf(a, b), early)) // both stage 1: earliest due
    val late = b.st.occ!!.due + 600_000 // b is now at stage 4, a too (a due 30 min earlier) -> earliest due again
    assertEquals(a.st.occ!!.id, Arbiter.owner(listOf(a, b), late))
    val bOnly = b.st.occ!!.due + 100
    assertEquals(b.st.occ!!.id, Arbiter.owner(listOf(a.copy(st = Core.emergency(a.st, a.st.occ!!.id)), b), bOnly))
    assertNull(Arbiter.owner(emptyList(), 0))
    assertTrue(Arbiter.mayRing("x", "x", 0, 5)); assertFalse(Arbiter.mayRing("x", "y", 0, 5))
  }
  @Test fun onlyTheOwnerRingsAcrossTwoReminders() {
    val a = fired(entry("r_a", 1, 7 to 0, t0)); val b = fired(entry("r_b", 2, 7 to 30, t0))
    val owner = Arbiter.owner(listOf(a, b), b.st.occ!!.due + 1000)
    val ringA = Core.onRepeat(a.st, a.st.occ!!.id, a.st.gen, b.st.occ!!.due + 1000, Arbiter.mayRing(owner, a.st.occ!!.id, 0, 5))!!
    val ringB = Core.onRepeat(b.st, b.st.occ!!.id, b.st.gen, b.st.occ!!.due + 1000, Arbiter.mayRing(owner, b.st.occ!!.id, 0, 5))!!
    assertTrue(ringA.ringMs > 0); assertEquals(0L, ringB.ringMs) // B still posts its notice, silently
    assertTrue(ringB.post)
  }
  @Test fun snoozePausesOutputsOnlyNeverMovingT0StageOrUnlock() {
    val a = fired(entry("r_a", 1, 7 to 0, t0))
    val now = a.st.occ!!.due + 100_000
    assertFalse(Arbiter.mayRing(a.st.occ!!.id, a.st.occ!!.id, now + 60_000, now)) // snoozed: no sound
    val loud = Core.onRepeat(a.st, a.st.occ!!.id, a.st.gen, now, true)!!
    val quiet = Core.onRepeat(a.st, a.st.occ!!.id, a.st.gen, now, false)!!
    assertEquals(0L, quiet.ringMs)
    assertEquals(loud.stage, quiet.stage); assertEquals(loud.nextAt, quiet.nextAt) // same stage, same next deadline
    assertEquals(a.st.occ!!.due, quiet.state.occ!!.due) // T0 untouched
    assertEquals(Core.offUnlockAt(a.st), Core.offUnlockAt(quiet.state)) // unlock untouched
    assertEquals(a.st.board, quiet.state.board)
  }

  // ---- pending intent identity ----
  @Test fun pendingIntentIdentitiesAreUniqueStableAndRecreatable() {
    assertEquals(PIds.due("r_a"), PIds.due("r_a")); assertNotEquals(PIds.due("r_a"), PIds.due("r_b"))
    assertNotEquals(PIds.repeat("r_a", "occ-r_a-1"), PIds.repeat("r_a", "occ-r_a-2"))
    assertNotEquals(PIds.repeat("r_a", "occ-1"), PIds.repeat("r_b", "occ-1"))
    assertNotEquals(PIds.due("r_a"), PIds.repeat("r_a", "occ-1"))
    assertNotEquals(PIds.dismissed("r_a", "o", 1001), PIds.dismissed("r_a", "o", 1002))
    assertNotEquals(PIds.nid(1, 1001), PIds.nid(2, 1001)) // notification ids never collide across reminders
    assertTrue(PIds.due("r_a").startsWith("mom2048://"))
  }

  // ---- history / check-in / snapshot ----
  @Test fun historyRecordsEveryOutcome() {
    val a = fired(entry("r_a", 1, 7 to 0, t0)); val now = a.st.occ!!.due + 600_000
    fun out(n: State) = Settle.ended("r_a", a.st, n, now)!!.getString("outcome")
    assertEquals("emergency", out(Core.emergency(a.st, a.st.occ!!.id)))
    assertEquals("checkin", out(Core.checkIn(a.st, a.st.occ!!.id, now)))
    assertEquals("off", out((Core.turnOff(a.st, now) as Off.Ok).state))
    val snap = Core.persist(a.st, a.st.occ!!.id, a.st.board!!.id, "{\"schema\":\"goon-tier-v1\",\"board\":[[12,0,0,0],[0,0,0,0],[0,0,0,0],[0,0,0,0]]}", 1, 1)
    assertEquals("win", out(Core.solve(snap, snap.occ!!.id, snap.board!!.id, 12, now).second))
    val h = Settle.ended("r_a", a.st, Core.emergency(a.st, a.st.occ!!.id), now)!!
    assertEquals(4, h.getInt("stage")); assertEquals(a.st.occ!!.id, h.getString("occId")); assertEquals("r_a", h.getString("reminderId"))
    assertNull(Settle.ended("r_a", a.st, a.st, now)) // nothing ended, no row
    assertEquals(Store.MAX_HISTORY, (1..Store.MAX_HISTORY + 20).fold(Store.EMPTY) { s, i -> s.addHistory(JSONObject().put("i", i)) }.history.size)
  }
  @Test fun checkInOnlyEndsTheNamedActiveOccurrence() {
    val a = fired(entry("r_a", 1, 7 to 0, t0))
    assertEquals(a.st, Core.checkIn(a.st, "occ-other", 5))
    assertEquals("CHECKIN", Core.checkIn(a.st, a.st.occ!!.id, 5).occ!!.reason)
  }
  @Test fun snapshotFollowsHighestStageAndFallsBackHappy() {
    val a = fired(entry("r_a", 1, 7 to 0, t0))
    val s = Store.EMPTY.copy(entries = listOf(a))
    val idle = Snap.build(Store.EMPTY, 0, JSONObject())
    assertEquals("happy", idle.getString("emotion")); assertEquals("stage1", idle.getString("iconId")); assertEquals(0.3, idle.getDouble("intensity"), 0.0)
    val s4 = Snap.build(s, a.st.occ!!.due + 600_000, JSONObject())
    assertEquals("furious", s4.getString("emotion")); assertEquals("stage4", s4.getString("iconId")); assertEquals(1.0, s4.getDouble("intensity"), 0.0)
    assertEquals(4, s4.getInt("stage"))
    val s2 = Snap.build(s, a.st.occ!!.due + 310_000, JSONObject())
    assertEquals("upset", s2.getString("emotion")); assertEquals(0.7, s2.getDouble("intensity"), 0.0)
    assertFalse(Snap.build(s, a.st.occ!!.due + 100_000, JSONObject()).getBoolean("offAllowed"))
    assertTrue(s4.getBoolean("offAllowed"))
  }

  // ---- reschedule (the next due comes from the contract recurrence, not "daily") ----
  @Test fun rescheduleUsesTheReminderRecurrence() {
    val e0 = entry("r_a", 1, 7 to 30, at("2026-11-26T08:00:00-08:00"))
    val d = Rem.copy(e0.live!!).put("recur", rec("{\"kind\":\"weekly\",\"days\":[1],\"skip\":[],\"skipNext\":false}")).put("tz", rec("{\"mode\":\"fixed\",\"zone\":\"America/Los_Angeles\"}"))
    val e = Settle.reschedule(e0.copy(live = d, def = d), at("2026-11-26T08:00:00-08:00"), utc)
    assertEquals(at("2026-11-30T07:30:00-08:00"), e.st.sched!!.nextDue) // Monday, in the fixed zone, not UTC
  }
  @Test fun rescheduleConsumesSkipNextIntoTheRecordForGood() {
    val e0 = entry("r_a", 1, 7 to 30, at("2026-11-26T08:00:00-08:00"))
    val d = Rem.copy(e0.live!!).put("tz", rec("{\"mode\":\"fixed\",\"zone\":\"America/Los_Angeles\"}")).also { it.getJSONObject("recur").put("skipNext", true) }
    val e = Settle.reschedule(e0.copy(live = d, def = d), at("2026-11-26T08:00:00-08:00"), utc)
    assertEquals(at("2026-11-28T07:30:00-08:00"), e.st.sched!!.nextDue)
    assertFalse(e.live!!.getJSONObject("recur").getBoolean("skipNext")); assertFalse(e.def.getJSONObject("recur").getBoolean("skipNext"))
  }

  // ---- direct boot ----
  @Test fun directBootRecordHasNoTitleOrPersonalData() {
    val r = DirectBoot.record("r_a", 12345L, "adhd_air_horn")
    assertEquals(setOf("id", "due", "sound"), r.keys().asSequence().toSet())
    assertFalse(r.toString().contains("Laundry"))
  }

  // ---- outputs math ----
  @Test fun vibrationPresetsAndAmplitude() {
    for (p in listOf("pulse", "heartbeat", "sos", "rapid", "wave")) { val t = OutMath.vibeTimings(p)!!; assertEquals(0L, t[0]); assertTrue(t.size % 2 == 1) }
    assertNull(OutMath.vibeTimings("off"))
    val a = OutMath.amplitudes(longArrayOf(0, 100, 50), 50)
    assertEquals(listOf(0, 127, 0), a.toList()); assertEquals(255, OutMath.amplitudes(longArrayOf(0, 1), 100)[1]); assertEquals(2, OutMath.amplitudes(longArrayOf(0, 1), 1)[1])
  }
  @Test fun gainRampLinearAndCappedByVolume() {
    val ramp = Triple(40, 100, 20)
    assertEquals(0.32f, OutMath.gain(80, ramp, 0), 0.001f)
    assertEquals(0.56f, OutMath.gain(80, ramp, 10_000), 0.001f)
    assertEquals(0.80f, OutMath.gain(80, ramp, 60_000), 0.001f)
    assertEquals(0.5f, OutMath.gain(50, null, 0), 0.001f)
  }
  @Test fun streamLevelRestoredOnlyIfTheUserDidNotChangeIt() {
    assertTrue(OutMath.shouldRestore(7, 7)); assertFalse(OutMath.shouldRestore(4, 7))
  }

  // ---- tokens per occurrence ----
  @Test fun twoAlarmTokensCoexist() {
    val t = Tokens()
    val a = t.issue("occ-a", "b-a"); val b = t.issue("occ-b", "b-b")
    assertTrue(t.valid(a, "occ-a", "b-a")); assertTrue(t.valid(b, "occ-b", "b-b"))
    val a2 = t.issue("occ-a", "b-a")
    assertFalse(t.valid(a, "occ-a", "b-a")); assertTrue(t.valid(a2, "occ-a", "b-a")); assertTrue(t.valid(b, "occ-b", "b-b"))
  }

  // ---- settings UI save protocol: rev old+1 with confirmed.rev == rev must arm, never double-bump ----
  @Test fun uiSaveWithOldPlusOneRevAndConfirmationArmsWithoutDoubleBump() {
    val old = def().also { it.put("confirmed", JSONObject().put("rev", 1).put("at", 5)) } // stored rev 1, armed
    val edit = Rem.copy(old).put("title", "Dishes").put("rev", 2).put("confirmed", JSONObject().put("rev", 2).put("at", 99))
    val out = Rem.rebase(old, edit, 1000)
    assertEquals(2, out.getInt("rev")); assertEquals(2, out.getJSONObject("confirmed").getInt("rev")); assertTrue(Rem.confirmed(out))
    assertEquals(99L, out.getJSONObject("confirmed").getLong("at"))
  }
  @Test fun uiSaveWithoutConfirmationLeavesTheEditUnarmed() {
    val old = def()
    val edit = Rem.copy(old).put("torch", "pulse").put("rev", 2).put("confirmed", old.get("confirmed"))
    val out = Rem.rebase(old, edit, 1000)
    assertEquals(2, out.getInt("rev")); assertFalse(Rem.confirmed(out)) // confirmed.rev 1 != rev 2: the intrusive change is not armed
  }
  @Test fun confirmingAnUnchangedDraftKeepsTheStoredRevAndArms() {
    val draft = def().also { it.put("rev", 3); it.put("confirmed", JSONObject().put("rev", 2).put("at", 1)) } // stored: rev 3, confirmation stale
    val confirm = Rem.copy(draft).put("rev", 4).put("confirmed", JSONObject().put("rev", 4).put("at", 7)) // UI re-confirms with old+1, same content
    val out = Rem.rebase(draft, confirm, 1000)
    assertEquals(3, out.getInt("rev")); assertEquals(3, out.getJSONObject("confirmed").getInt("rev")); assertTrue(Rem.confirmed(out))
  }
  @Test fun newReminderKeepsTheEditorsRevAndStampsMissingTime() {
    val d = def().put("rev", 1).put("confirmed", JSONObject().put("rev", 1).put("at", 0))
    val out = Rem.rebase(null, d, 4242)
    assertEquals(1, out.getInt("rev")); assertEquals(4242L, out.getJSONObject("confirmed").getLong("at"))
  }
}
