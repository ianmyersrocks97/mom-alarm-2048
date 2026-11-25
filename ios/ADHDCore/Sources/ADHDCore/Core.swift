import Foundation

/// Pure transitions, same semantics as plan B3 / the Android Core: task state (Occurrence) is separate from alert state (AlertSession).
/// Rules that must never regress: dismissal never completes; System Stop => SILENCED, task stays incomplete, follow-ups cancelled,
/// future recurring occurrences stay; only a genuine board solve (tier >= winTier) completes.
public enum Core {
  // MARK: time (device-local calendar injected; DST gaps shift forward, overlaps pick the first)

  static func comps(_ sc: Schedule, _ weekday: Int) -> DateComponents {
    var c = DateComponents(); c.hour = sc.hour; c.minute = sc.minute; c.second = 0; c.weekday = weekday; return c
  }
  public static func ms(_ d: Date) -> Int64 { Int64((d.timeIntervalSince1970 * 1000).rounded()) }
  public static func date(_ ms: Int64) -> Date { Date(timeIntervalSince1970: Double(ms) / 1000) }

  /// Next due strictly after [t].
  public static func nextDue(after t: Int64, _ sc: Schedule, _ cal: Calendar) -> Int64? {
    sc.weekdays.compactMap {
      cal.nextDate(after: date(t), matching: comps(sc, $0), matchingPolicy: .nextTime, repeatedTimePolicy: .first, direction: .forward)
    }.map(ms).min()
  }

  /// Latest due at or before [t] (searches back from t + 1 ms because nextDate is strict).
  public static func lastDue(atOrBefore t: Int64, _ sc: Schedule, _ cal: Calendar) -> Int64? {
    sc.weekdays.compactMap {
      cal.nextDate(after: date(t + 1), matching: comps(sc, $0), matchingPolicy: .nextTime, repeatedTimePolicy: .first, direction: .backward)
    }.map(ms).max()
  }

  // MARK: helpers

  static func endCampaign(_ s: inout AppState, _ occId: String, _ fx: inout Effects) {
    guard var ses = s.sessions[occId] else { return }
    fx.cancel += ses.followUps.map(\.id)
    ses.followUps = []
    ses.campaignCancelled = true
    s.sessions[occId] = ses
  }

  static func trim(_ s: inout AppState) {
    guard s.occurrences.count > Cfg.keepOccurrences else { return }
    let drop = s.occurrences.sorted { $0.due < $1.due }.prefix(s.occurrences.count - Cfg.keepOccurrences).filter { $0.state != .active }
    let ids = Set(drop.map(\.id))
    s.occurrences.removeAll { ids.contains($0.id) }
    for id in ids { s.sessions[id] = nil }
  }

  // MARK: setup (every new alarm or change needs an explicit confirmation of THAT revision)

  /// New or changed configuration. Always lands UNARMED and unconfirmed; the old alarm intent is cancelled. An active occurrence is never touched.
  public static func setSchedule(_ s0: AppState, hour: Int, minute: Int, weekdays: [Int], sound: SoundChoice, followUps: Bool,
                                 newID: () -> String = { UUID().uuidString }) throws -> Out {
    guard (0...23).contains(hour), (0...59).contains(minute) else { throw CoreError.invalid("time") }
    let days = Array(Set(weekdays)).sorted()
    guard !days.isEmpty, days.allSatisfy({ (1...7).contains($0) }) else { throw CoreError.invalid("weekdays") }
    guard !sound.id.isEmpty else { throw CoreError.invalid("sound") }
    var s = s0; var fx = Effects()
    let old = s.schedule
    if let o = old { fx.cancel.append(o.id) }
    if let p = s.plan { fx.cancel += p.followUps.map(\.id); s.plan = nil }
    s.schedule = Schedule(id: old?.id ?? newID(), hour: hour, minute: minute, weekdays: days, rev: (old?.rev ?? 0) + 1,
                          sound: sound, followUps: followUps, confirmedRev: nil, armed: false, armedAt: 0, armError: nil)
    return (s, fx)
  }

  /// The person pressed "Arm this alarm" for [rev]. Nil = stale revision.
  public static func confirm(_ s0: AppState, rev: Int) -> AppState? {
    guard var sc = s0.schedule, sc.rev == rev else { return nil }
    var s = s0; sc.confirmedRev = rev; s.schedule = sc; return s
  }

  /// Result of validating the sound + asking AlarmKit. Armed only on .ok AND only for a confirmed revision; any failure leaves it unarmed with the reason.
  public static func armResult(_ s0: AppState, rev: Int, _ r: ArmResult, now: Int64 = 0) -> Out {
    var s = s0; var fx = Effects()
    guard var sc = s.schedule, sc.rev == rev else { return (s, fx) }
    if r == .ok, sc.confirmedRev == rev {
      sc.armed = true; sc.armedAt = now; sc.armError = nil
    } else {
      sc.armed = false; sc.armError = r == .ok ? "Not confirmed. The alarm is NOT armed." : r.message
      fx.cancel.append(sc.id)
      if let p = s.plan { fx.cancel += p.followUps.map(\.id); s.plan = nil }
    }
    s.schedule = sc
    return (s, fx)
  }

  // MARK: planning + activation

  /// Pre-plan follow-up alarms for the next due time (they must already be in AlarmKit before the app can run). One plan at a time.
  public static func planNext(_ s0: AppState, now: Int64, cal: Calendar, newID: () -> String = { UUID().uuidString }) -> Out {
    var s = s0; var fx = Effects()
    if let p = s.plan, p.due <= now || s.schedule?.armed != true || s.schedule?.rev != p.rev || s.schedule?.followUps != true {
      fx.cancel += p.followUps.map(\.id); s.plan = nil
    }
    guard let sc = s.schedule, sc.armed, sc.followUps, s.plan == nil, let due = nextDue(after: now, sc, cal) else { return (s, fx) }
    let fus = Cfg.followUpOffsets.enumerated().map { FollowUp(id: newID(), due: due + Int64($0.element) * 1000, stage: $0.offset + 1) }
    s.plan = Plan(due: due, rev: sc.rev, followUps: fus)
    fx.schedule += fus
    return (s, fx)
  }

  /// Learn about a due time that has passed (AlarmKit fired without us running, or we are running now). Idempotent per due time.
  /// A newer due supersedes any older unfinished occurrence (MISSED, its follow-ups cancelled). Call before planNext.
  public static func sync(_ s0: AppState, now: Int64, cal: Calendar) -> Out {
    var s = s0; var fx = Effects()
    guard let sc = s.schedule, sc.armed, let due = lastDue(atOrBefore: now, sc, cal), due >= sc.armedAt else { return (s, fx) }
    let id = "occ-\(due)"
    guard s.occ(id) == nil else { return (s, fx) }
    for i in s.occurrences.indices where s.occurrences[i].state == .active {
      s.occurrences[i].state = .missed
      let oid = s.occurrences[i].id
      endCampaign(&s, oid, &fx)
    }
    let stale = now - due > Int64(Cfg.staleWindowSeconds) * 1000
    s.occurrences.append(Occurrence(id: id, due: due, rev: sc.rev, state: stale ? .missed : .active,
                                    board: stale ? nil : Board(id: "b1-\(due)", snapshot: nil, score: 0, moves: 0), completion: nil, completedAt: 0))
    if !stale {
      var ses = AlertSession(occId: id, state: .alerting, followUps: [], campaignCancelled: false)
      if let p = s.plan, p.due == due, p.rev == sc.rev { ses.followUps = p.followUps; s.plan = nil }
      s.sessions[id] = ses
    }
    trim(&s)
    return (s, fx)
  }

  /// Which occurrence an AlarmKit alarm id belongs to: a follow-up id maps to its session; the main alarm id maps to the newest ACTIVE occurrence.
  public static func occurrence(for alarmID: String, _ s: AppState) -> String? {
    if let hit = s.sessions.first(where: { $0.value.followUps.contains { $0.id == alarmID } }) { return hit.key }
    if alarmID == s.schedule?.id { return s.active?.id }
    return nil
  }

  // MARK: alert-side events

  /// System Stop (alarm UI or a follow-up's Stop). Records SILENCED; the task stays ACTIVE and incomplete; follow-ups cancelled; recurrence untouched.
  public static func systemStop(_ s0: AppState, occId: String) -> Out {
    var s = s0; var fx = Effects()
    guard let o = s.occ(occId), o.state == .active, var ses = s.sessions[occId] else { return (s, fx) }
    ses.state = .silenced
    s.sessions[occId] = ses
    endCampaign(&s, occId, &fx)
    return (s, fx)
  }

  /// "Open challenge" tapped. ACKNOWLEDGED (a SILENCED campaign is never revived). Remaining follow-ups slide so none fires within engageSeconds.
  public static func openChallenge(_ s0: AppState, occId: String, now: Int64, newID: () -> String = { UUID().uuidString }) -> Out {
    var s = s0; var fx = Effects()
    guard let o = s.occ(occId), o.state == .active, var ses = s.sessions[occId] else { return (s, fx) }
    guard ses.state != .silenced, !ses.campaignCancelled else { return (s, fx) }
    ses.state = .acknowledged
    let remaining = ses.followUps.filter { $0.due > now }
    if let first = remaining.first {
      let shift = max(0, now + Int64(Cfg.engageSeconds) * 1000 - first.due)
      if shift > 0 {
        fx.cancel += remaining.map(\.id)
        let moved = remaining.map { FollowUp(id: newID(), due: $0.due + shift, stage: $0.stage) }
        fx.schedule += moved
        ses.followUps = moved
      } else { ses.followUps = remaining }
    } else { ses.followUps = [] }
    s.sessions[occId] = ses
    return (s, fx)
  }

  /// Closing, swiping away, tapping or opening the app never completes anything.
  public static func dismissed(_ s: AppState, occId: String) -> Out { (s, Effects()) }

  // MARK: board-side events

  /// A genuine board solve. Tier-based: [tier] >= winTier. The only path to COMPLETED.
  public static func solve(_ s0: AppState, occId: String, boardId: String, tier: Int, now: Int64) -> (Solve, Out) {
    var s = s0; var fx = Effects()
    guard let i = s.occurrences.firstIndex(where: { $0.id == occId }) else { return (.rejected, (s, fx)) }
    if s.occurrences[i].state == .completed { return (.already, (s, fx)) }
    guard s.occurrences[i].state == .active, s.occurrences[i].board?.id == boardId, tier >= Cfg.winTier else { return (.rejected, (s, fx)) }
    s.occurrences[i].state = .completed
    s.occurrences[i].completion = .boardSolved
    s.occurrences[i].completedAt = now
    s.occurrences[i].board = nil
    endCampaign(&s, occId, &fx)
    return (.ok, (s, fx))
  }

  /// A lost board starts a fresh board for the SAME occurrence; the alert state is untouched.
  public static func lose(_ s0: AppState, occId: String, boardId: String) -> AppState {
    var s = s0
    guard let i = s.occurrences.firstIndex(where: { $0.id == occId }), s.occurrences[i].state == .active,
          let b = s.occurrences[i].board, b.id == boardId else { return s }
    let k = (Int(b.id.split(separator: "-").first?.dropFirst() ?? "1") ?? 1) + 1
    s.occurrences[i].board = Board(id: "b\(k)-\(s.occurrences[i].due)", snapshot: nil, score: 0, moves: 0)
    return s
  }

  /// Save board progress. occId nil = free play (never touches an alarm).
  public static func persist(_ s0: AppState, occId: String?, boardId: String?, snapshot: String, score: Int64, moves: Int) -> AppState {
    var s = s0
    guard let occId else { s.free = Free(snapshot: snapshot, score: score, moves: moves); return s }
    guard let i = s.occurrences.firstIndex(where: { $0.id == occId }), s.occurrences[i].state == .active,
          let boardId, s.occurrences[i].board?.id == boardId else { return s }
    s.occurrences[i].board = Board(id: boardId, snapshot: snapshot, score: score, moves: moves)
    return s
  }
}
