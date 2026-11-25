import Foundation
import ADHDCore

extension Notification.Name { static let adhdChanged = Notification.Name("adhd.changed") }

/// Serialises every state change: reread -> pure transition -> persist -> mirror effects into AlarmKit. All callers (web bridge, intents, app
/// lifecycle) go through here, so a stale callback can never act on state it has not re-read (plan B3).
actor Engine {
  static let shared = Engine()
  nonisolated let tokens = Tokens()
  private let store = StateStore()
  private var state: AppState
  private let cal = Calendar.autoupdatingCurrent
  /// Non-fatal problem the person should see (e.g. follow-ups could not be scheduled). Not persisted.
  private(set) var warning: String?

  init() { state = StateStore().load() }

  private func now() -> Int64 { Core.ms(Date()) }
  private func post() { NotificationCenter.default.post(name: .adhdChanged, object: nil) }
  private func soundFile() -> String? { state.schedule.flatMap { SoundCatalog.info($0.sound)?.file } }

  /// Persist first (a crash must not lose a Stop), then mirror effects. Returns a failure if follow-ups could not be scheduled.
  @discardableResult
  private func commit(_ out: Out) async -> AlarmKitAdapter.Failure? {
    state = out.state
    store.save(state)
    AlarmKitAdapter.cancel(out.fx.cancel)
    guard !out.fx.schedule.isEmpty else { return nil }
    guard let file = soundFile() else { return .other("sound missing") }
    for f in out.fx.schedule {
      do { try await AlarmKitAdapter.scheduleFollowUp(f, soundFile: file) } catch {
        // Roll this batch back so no half-planned campaign is left behind; the person is told.
        let ids = Set(out.fx.schedule.map(\.id))
        AlarmKitAdapter.cancel(Array(ids))
        if state.plan.map({ $0.followUps.contains { ids.contains($0.id) } }) == true { state.plan = nil }
        for (k, var ses) in state.sessions { ses.followUps.removeAll { ids.contains($0.id) }; state.sessions[k] = ses }
        store.save(state)
        return (error as? AlarmKitAdapter.Failure) ?? .other("\(error)")
      }
    }
    return nil
  }

  private static func armFailure(_ e: Error) -> ArmResult { (e as? AlarmKitAdapter.Failure) == .limitReached ? .limitReached : .failed("\(e)") }
  private func orNull(_ s: String?) -> Any { s.map { $0 as Any } ?? NSNull() }

  private func note(_ f: AlarmKitAdapter.Failure?) {
    switch f {
    case nil: warning = nil
    case .limitReached?: warning = "iOS would not hold the follow-up alarms (limit reached). The main alarm is still armed."
    case .unauthorized?: warning = "Alarm permission is off."
    case .other(let why)?: warning = "Follow-up alarms were not scheduled: \(why)"
    }
  }

  // MARK: lifecycle

  /// Launch / foreground / after any intent. Notices revoked permission, learns about due times that passed while we were not running,
  /// re-plans the next follow-ups, and re-creates the main alarm if AlarmKit lost it.
  func reconcile() async {
    if let sc = state.schedule, sc.armed {
      if AlarmKitAdapter.isDenied {
        await commit(Core.armResult(state, rev: sc.rev, .authorizationDenied)); post(); return
      }
      if AlarmKitAdapter.exists(sc.id) == false, let file = soundFile() {
        do { try await AlarmKitAdapter.scheduleMain(sc, soundFile: file) }
        catch { await commit(Core.armResult(state, rev: sc.rev, Engine.armFailure(error))); post(); return }
      }
    }
    await commit(Core.sync(state, now: now(), cal: cal))
    note(await commit(Core.planNext(state, now: now(), cal: cal)))
    post()
  }

  // MARK: setup

  /// Stores a NEW revision (unarmed, unconfirmed). Returns the revision to confirm.
  func saveDraft(hour: Int, minute: Int, weekdays: [Int], sound: SoundChoice, followUps: Bool) async throws -> Int {
    let out = try Core.setSchedule(state, hour: hour, minute: minute, weekdays: weekdays, sound: sound, followUps: followUps)
    await commit(out)
    post()
    return state.schedule!.rev
  }

  /// "Arm this alarm" pressed for [rev]. Order: confirm -> validate the FULL sound file -> authorization -> main alarm -> follow-ups.
  /// Any failure leaves it unarmed and returns the reason. Never substitutes a different sound.
  func arm(rev: Int) async -> String? {
    guard let confirmed = Core.confirm(state, rev: rev), let sc = confirmed.schedule else { return "This setup was replaced. Review it again." }
    state = confirmed; store.save(state)

    func fail(_ r: ArmResult) async -> String? { await commit(Core.armResult(state, rev: rev, r)); post(); return r.message }

    let info: SoundInfo
    do { info = try SoundCatalog.validate(sc.sound) } catch { return await fail(.soundInvalid(error.localizedDescription)) }
    guard await AlarmKitAdapter.requestAuthorization() else { return await fail(.authorizationDenied) }
    do { try await AlarmKitAdapter.scheduleMain(sc, soundFile: info.file) } catch AlarmKitAdapter.Failure.limitReached {
      return await fail(.limitReached)
    } catch { return await fail(Engine.armFailure(error)) }

    await commit(Core.armResult(state, rev: rev, .ok, now: now()))
    await commit(Core.sync(state, now: now(), cal: cal))
    if let f = await commit(Core.planNext(state, now: now(), cal: cal)) {
      // The configuration promises follow-ups; do not arm a weaker one silently.
      return await fail(f == .limitReached ? .limitReached : .failed("follow-up alarms: \(f)"))
    }
    warning = nil
    post()
    return nil
  }

  // MARK: alert-side events (called from AppIntents, possibly in a freshly launched background process)

  /// System Stop pressed on [alarmID] (main or follow-up).
  func systemStop(alarmID: String) async {
    await commit(Core.sync(state, now: now(), cal: cal))
    if let occ = Core.occurrence(for: alarmID, state) { await commit(Core.systemStop(state, occId: occ)) }
    note(await commit(Core.planNext(state, now: now(), cal: cal)))
    post()
  }

  /// "Open challenge" pressed on [alarmID].
  func openChallenge(alarmID: String) async {
    await commit(Core.sync(state, now: now(), cal: cal))
    if let occ = Core.occurrence(for: alarmID, state) { note(await commit(Core.openChallenge(state, occId: occ, now: now()))) }
    note(await commit(Core.planNext(state, now: now(), cal: cal)))
    post()
  }

  // MARK: board-side events (validated by the bridge against native tokens first)

  func solved(occId: String, boardId: String, tier: Int) async -> Solve {
    let (r, out) = Core.solve(state, occId: occId, boardId: boardId, tier: tier, now: now())
    await commit(out)
    post()
    return r
  }

  func lost(occId: String, boardId: String) { state = Core.lose(state, occId: occId, boardId: boardId); store.save(state) }

  func persist(occId: String?, boardId: String?, snapshot: String, score: Int64, moves: Int) {
    state = Core.persist(state, occId: occId, boardId: boardId, snapshot: snapshot, score: score, moves: moves); store.save(state)
  }

  // MARK: read side

  var schedule: Schedule? { state.schedule }

  func statusLine() -> String? {
    guard let sc = state.schedule else { return nil }
    if let e = sc.armError { return e }
    if !sc.armed { return "Not armed yet. Open setup and press Arm this alarm." }
    let name = SoundCatalog.info(sc.sound)?.title ?? sc.sound.id
    return "Armed \(String(format: "%02d:%02d", sc.hour, sc.minute)), \(name)\(sc.followUps ? ", follow-ups on" : "")" + (warning.map { ". \($0)" } ?? "")
  }

  /// The bridge `context` payload (same shape the Android app returns).
  func context() -> [String: Any] {
    var j: [String: Any] = ["tier": Cfg.winTier, "value": 2048, "schema": Cfg.boardSchema, "notify": !AlarmKitAdapter.isDenied, "exact": true]
    if let sc = state.schedule {
      j["sched"] = ["hour": sc.hour, "minute": sc.minute, "armed": sc.armed && !AlarmKitAdapter.isDenied,
                    "nextDue": Core.nextDue(after: now(), sc, cal) ?? 0] as [String: Any]
    }
    if let o = state.active, let b = o.board {
      j["alarm"] = ["occId": o.id, "boardId": b.id, "token": tokens.issue(occId: o.id, boardId: b.id),
                    "snapshot": orNull(b.snapshot), "score": b.score, "moves": b.moves] as [String: Any]
    }
    j["free"] = ["token": tokens.issue(occId: nil, boardId: nil), "snapshot": orNull(state.free.snapshot),
                 "score": state.free.score, "moves": state.free.moves] as [String: Any]
    return j
  }
}
