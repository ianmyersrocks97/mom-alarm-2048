import XCTest
@testable import ADHDCore

// Mac only: `cd ios/ADHDCore && swift test`. Not run on the PC that wrote it (no Swift toolchain there).

private var utc: Calendar { var c = Calendar(identifier: .gregorian); c.timeZone = TimeZone(identifier: "UTC")!; return c }
private func ms(_ y: Int, _ mo: Int, _ d: Int, _ h: Int, _ mi: Int, cal: Calendar = utc) -> Int64 {
  Core.ms(cal.date(from: DateComponents(year: y, month: mo, day: d, hour: h, minute: mi))!)
}
private let sound = SoundChoice(id: "air_horn", version: 1)

/// Counter ids so effects are deterministic.
private final class Ids { var n = 0; func next() -> String { n += 1; return "id\(n)" } }

private func armed(days: [Int] = [1, 2, 3, 4, 5, 6, 7], followUps: Bool = true, ids: Ids = Ids()) throws -> AppState {
  var s = try Core.setSchedule(AppState(), hour: 7, minute: 0, weekdays: days, sound: sound, followUps: followUps, newID: ids.next).state
  s = Core.confirm(s, rev: 1)!
  s = Core.armResult(s, rev: 1, .ok).state
  return s
}

final class CoreTests: XCTestCase {
  // 2026-11-25 is a Wednesday (weekday 4).
  let t6 = ms(2026, 11, 25, 6, 0)
  let t7 = ms(2026, 11, 25, 7, 0)

  func testNextAndLastDue() throws {
    let s = try armed()
    XCTAssertEqual(Core.nextDue(after: t6, s.schedule!, utc), t7)
    XCTAssertEqual(Core.nextDue(after: t7, s.schedule!, utc), ms(2026, 11, 26, 7, 0)) // exactly due -> next one
    XCTAssertEqual(Core.lastDue(atOrBefore: t7, s.schedule!, utc), t7)               // at due -> that due
    XCTAssertEqual(Core.lastDue(atOrBefore: t7 - 1, s.schedule!, utc), ms(2026, 11, 24, 7, 0))
  }

  func testWeeklyDaysAreHonoured() throws {
    let s = try armed(days: [2]) // Mondays only
    XCTAssertEqual(Core.nextDue(after: t6, s.schedule!, utc), ms(2026, 11, 30, 7, 0))
  }

  func testDstGapShiftsForward() throws {
    var ny = Calendar(identifier: .gregorian); ny.timeZone = TimeZone(identifier: "America/New_York")!
    var s = try Core.setSchedule(AppState(), hour: 2, minute: 30, weekdays: [1], sound: sound, followUps: false).state // Sunday 2026-03-08 gap
    s = Core.armResult(Core.confirm(s, rev: 1)!, rev: 1, .ok).state
    let due = Core.nextDue(after: ms(2026, 3, 7, 12, 0, cal: ny), s.schedule!, ny)!
    let c = ny.dateComponents([.day, .hour], from: Core.date(due))
    XCTAssertEqual(c.day, 8); XCTAssertEqual(c.hour, 3)
  }

  func testSetupAlwaysLandsUnarmedAndNeedsConfirmation() throws {
    var s = try Core.setSchedule(AppState(), hour: 7, minute: 0, weekdays: [2], sound: sound, followUps: false).state
    XCTAssertFalse(s.schedule!.armed)
    // ok without confirmation must NOT arm
    s = Core.armResult(s, rev: 1, .ok).state
    XCTAssertFalse(s.schedule!.armed); XCTAssertNotNil(s.schedule!.armError)
    s = Core.armResult(Core.confirm(s, rev: 1)!, rev: 1, .ok).state
    XCTAssertTrue(s.schedule!.armed)
    // any change drops back to unarmed, new revision, and cancels the old alarm id
    let out = try Core.setSchedule(s, hour: 8, minute: 0, weekdays: [2], sound: sound, followUps: false)
    XCTAssertFalse(out.state.schedule!.armed); XCTAssertEqual(out.state.schedule!.rev, 2)
    XCTAssertEqual(out.fx.cancel, [s.schedule!.id])
    XCTAssertNil(Core.confirm(out.state, rev: 1)) // stale confirmation rejected
  }

  func testArmFailuresNeverArmAndKeepTheReason() throws {
    for r in [ArmResult.soundInvalid("bad hash"), .authorizationDenied, .limitReached, .failed("x")] {
      var s = try Core.setSchedule(AppState(), hour: 7, minute: 0, weekdays: [2], sound: sound, followUps: true).state
      s = Core.confirm(s, rev: 1)!
      let out = Core.armResult(s, rev: 1, r)
      XCTAssertFalse(out.state.schedule!.armed)
      XCTAssertEqual(out.state.schedule!.armError, r.message)
    }
  }

  func testSetScheduleRejectsBadInput() {
    XCTAssertThrowsError(try Core.setSchedule(AppState(), hour: 24, minute: 0, weekdays: [1], sound: sound, followUps: false))
    XCTAssertThrowsError(try Core.setSchedule(AppState(), hour: 7, minute: 0, weekdays: [], sound: sound, followUps: false))
    XCTAssertThrowsError(try Core.setSchedule(AppState(), hour: 7, minute: 0, weekdays: [8], sound: sound, followUps: false))
  }

  func testPlanThenSyncHandsFollowUpsToTheOccurrence() throws {
    let ids = Ids()
    var s = try armed(ids: ids)
    let p = Core.planNext(s, now: t6, cal: utc, newID: ids.next)
    s = p.state
    XCTAssertEqual(p.fx.schedule.map { ($0.due - t7) / 1000 }, [30, 90, 180, 300])
    XCTAssertEqual(Core.planNext(s, now: t6 + 1000, cal: utc, newID: ids.next).fx.schedule.count, 0) // one plan at a time
    s = Core.sync(s, now: t7, cal: utc).state
    let o = s.active!
    XCTAssertEqual(o.id, "occ-\(t7)")
    XCTAssertEqual(s.sessions[o.id]!.state, .alerting)
    XCTAssertEqual(s.sessions[o.id]!.followUps.count, 4)
    XCTAssertNil(s.plan)
    XCTAssertEqual(Core.sync(s, now: t7 + 5000, cal: utc).state, s) // idempotent
  }

  func testArmingAfterTodaysDueDoesNotActivateIt() throws {
    var s = try Core.setSchedule(AppState(), hour: 7, minute: 0, weekdays: [1, 2, 3, 4, 5, 6, 7], sound: sound, followUps: false).state
    s = Core.confirm(s, rev: 1)!
    s = Core.armResult(s, rev: 1, .ok, now: t7 + 30 * 60 * 1000).state // armed at 07:30
    s = Core.sync(s, now: t7 + 31 * 60 * 1000, cal: utc).state
    XCTAssertNil(s.active); XCTAssertTrue(s.occurrences.isEmpty) // 07:00 today is before armedAt: AlarmKit will not fire it
    s = Core.sync(s, now: ms(2026, 11, 26, 7, 0), cal: utc).state
    XCTAssertNotNil(s.active) // tomorrow's is real
  }

  func testStaleDueIsRecordedMissedNotActive() throws {
    let s = Core.sync(try armed(), now: t7 + 7 * 3600 * 1000, cal: utc).state
    XCTAssertEqual(s.occurrences.last?.state, .missed); XCTAssertNil(s.active)
  }

  func testNewerDueSupersedesOldUnfinishedOccurrence() throws {
    let ids = Ids()
    var s = try armed(ids: ids)
    s = Core.planNext(s, now: t6, cal: utc, newID: ids.next).state
    s = Core.sync(s, now: t7, cal: utc).state
    let day2 = ms(2026, 11, 26, 7, 0)
    let out = Core.sync(s, now: day2, cal: utc)
    XCTAssertEqual(out.state.occ("occ-\(t7)")?.state, .missed)
    XCTAssertEqual(out.fx.cancel.count, 4)
    XCTAssertEqual(out.state.active?.id, "occ-\(day2)")
  }

  func testAlarmIdResolvesToItsOccurrence() throws {
    let ids = Ids()
    var s = try armed(ids: ids)
    s = Core.planNext(s, now: t6, cal: utc, newID: ids.next).state
    s = Core.sync(s, now: t7, cal: utc).state
    let fu = s.sessions[s.active!.id]!.followUps[1].id
    XCTAssertEqual(Core.occurrence(for: fu, s), s.active!.id)
    XCTAssertEqual(Core.occurrence(for: s.schedule!.id, s), s.active!.id)
    XCTAssertNil(Core.occurrence(for: "nope", s))
  }

  func testRevokedAuthorizationUnarmsAndCancelsEverything() throws {
    let ids = Ids()
    var s = try armed(ids: ids)
    s = Core.planNext(s, now: t6, cal: utc, newID: ids.next).state
    let out = Core.armResult(s, rev: 1, .authorizationDenied)
    XCTAssertFalse(out.state.schedule!.armed); XCTAssertNil(out.state.plan)
    XCTAssertEqual(out.fx.cancel.count, 5) // main + 4 planned follow-ups
  }

  func testBoardPersistenceIsScopedToItsOccurrenceAndBoard() throws {
    let ids = Ids()
    var s = try armed(ids: ids)
    s = Core.sync(s, now: t7, cal: utc).state
    let o = s.active!
    s = Core.persist(s, occId: o.id, boardId: o.board!.id, snapshot: "S", score: 4, moves: 2)
    XCTAssertEqual(s.active!.board!.snapshot, "S")
    let same = Core.persist(s, occId: o.id, boardId: "wrong", snapshot: "X", score: 0, moves: 0)
    XCTAssertEqual(same, s)
    s = Core.persist(s, occId: nil, boardId: nil, snapshot: "F", score: 1, moves: 1) // free play never touches the alarm
    XCTAssertEqual(s.free.snapshot, "F"); XCTAssertEqual(s.active!.board!.snapshot, "S")
  }

  func testTokensBindToOccurrenceAndBoard() {
    var n = 0
    let t = Tokens(mint: { n += 1; return "t\(n)" })
    let a = t.issue(occId: "o", boardId: "b")
    XCTAssertTrue(t.valid(a, occId: "o", boardId: "b"))
    XCTAssertFalse(t.valid(a, occId: "o", boardId: "other"))
    XCTAssertFalse(t.valid(a, occId: nil, boardId: nil))
    XCTAssertFalse(t.valid(nil, occId: "o", boardId: "b"))
    let f = t.issue(occId: nil, boardId: nil)
    XCTAssertTrue(t.valid(a, occId: "o", boardId: "b"), "free play must not kill the alarm token")
    _ = t.issue(occId: "o", boardId: "b2")
    XCTAssertFalse(t.valid(a, occId: "o", boardId: "b"), "re-issue replaces the live alarm token")
    XCTAssertTrue(t.valid(f, occId: nil, boardId: nil))
  }

  // MARK: shared fixture (ios/state-fixtures.json)

  func testSharedFixtures() throws {
    let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
      .deletingLastPathComponent().appendingPathComponent("state-fixtures.json")
    let root = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: Any]
    for c in root["cases"] as! [[String: Any]] {
      let name = c["name"] as! String
      let ids = Ids()
      var s = try armed(ids: ids)
      s = Core.planNext(s, now: t6, cal: utc, newID: ids.next).state
      s = Core.sync(s, now: t7, cal: utc).state // = "fire"
      let occId = s.active!.id
      for (i, st) in (c["steps"] as! [[String: Any]]).enumerated() {
        var fx = Effects(); var result: String?
        let op = st["op"] as! String
        switch op {
        case "fire": break
        case "dismiss": (s, fx) = Core.dismissed(s, occId: occId)
        case "systemStop": (s, fx) = Core.systemStop(s, occId: occId)
        case "openChallenge":
          let at = t7 + Int64(st["atSec"] as! Int) * 1000
          (s, fx) = Core.openChallenge(s, occId: occId, now: at, newID: ids.next)
        case "solve":
          let board = (st["board"] as? String).map { "\($0)-\(t7)" } ?? s.occ(occId)?.board?.id ?? "b1-\(t7)"
          let target = (st["occ"] as? String) ?? occId
          let (r, out) = Core.solve(s, occId: target, boardId: board, tier: st["tier"] as! Int, now: t7)
          result = r.rawValue; (s, fx) = out
        case "lose":
          if let b = s.occ(occId)?.board { s = Core.lose(s, occId: occId, boardId: b.id) }
        default: XCTFail("unknown op \(op)")
        }
        guard let e = st["expect"] as? [String: Any] else { continue }
        let ses = s.sessions[occId]!
        let tag = "\(name) step \(i) \(op)"
        if let v = e["occ"] as? String { XCTAssertEqual(s.occ(occId)!.state.rawValue, v, tag) }
        if let v = e["alert"] as? String { XCTAssertEqual(ses.state.rawValue, v, tag) }
        if let v = e["followUps"] as? Int { XCTAssertEqual(ses.followUps.count, v, tag) }
        if let v = e["followUpDueSec"] as? [Int] { XCTAssertEqual(ses.followUps.map { Int(($0.due - t7) / 1000) }, v, tag) }
        if let v = e["cancelled"] as? Int { XCTAssertEqual(fx.cancel.count, v, tag) }
        if let v = e["scheduled"] as? Int { XCTAssertEqual(fx.schedule.count, v, tag) }
        if let v = e["result"] as? String { XCTAssertEqual(result, v, tag) }
        if let v = e["board"] as? String {
          let id = s.occ(occId)!.board?.id ?? ""
          XCTAssertEqual(String(id.split(separator: "-").first ?? ""), v, tag)
        }
        if let v = e["scheduleArmed"] as? Bool { XCTAssertEqual(s.schedule!.armed, v, tag) }
      }
    }
  }
}
