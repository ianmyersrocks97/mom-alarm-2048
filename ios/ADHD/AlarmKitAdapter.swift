import ActivityKit // AlertConfiguration.AlertSound // VERIFY: AlertSound lives in ActivityKit; some SDKs re-export it from AlarmKit (then this import is harmless)
import AlarmKit
import ADHDCore
import SwiftUI

/// Metadata is required by AlarmAttributes; we only tag the kind. AlarmMetadata = Codable + Hashable + Sendable (confirmed in Apple docs).
struct ADHDAlarmMetadata: AlarmMetadata {
  var kind: String // "main" | "followup"
}

/// Thin wrapper over AlarmKit. NO countdown / snooze presentation is used, so no Live Activity widget extension is needed.
/// Apple: "AlarmKit expects a widget extension if an app supports a countdown presentation." We never present one.
enum AlarmKitAdapter {
  private static var manager: AlarmManager { AlarmManager.shared }

  enum Failure: Error, Equatable { case unauthorized, limitReached, other(String) }

  // MARK: authorization

  static var isDenied: Bool { manager.authorizationState == .denied } // VERIFY: authorizationState is a sync property on AlarmManager

  /// Called from the setup action only (never at launch). Shows the system prompt the first time; later calls return the stored state.
  static func requestAuthorization() async -> Bool {
    do { return try await manager.requestAuthorization() == .authorized } catch { return false }
  }

  // MARK: scheduling

  private static let weekdays: [Int: Locale.Weekday] = [1: .sunday, 2: .monday, 3: .tuesday, 4: .wednesday, 5: .thursday, 6: .friday, 7: .saturday]

  static func scheduleMain(_ sc: Schedule, soundFile: String) async throws {
    let days = sc.weekdays.compactMap { weekdays[$0] }
    let schedule = Alarm.Schedule.relative(.init(time: .init(hour: sc.hour, minute: sc.minute), repeats: .weekly(days)))
    try await submit(id: sc.id, schedule: schedule, title: "ADHD: do the thing. Then confirm it.", soundFile: soundFile, kind: "main")
  }

  static func scheduleFollowUp(_ f: FollowUp, soundFile: String) async throws {
    let words = ["Still waiting for your check-off.", "That was quick. Confirm you're actually done.", "MOM has not received the paperwork.", "MOM has not received the paperwork."]
    try await submit(id: f.id, schedule: .fixed(Core.date(f.due)), title: words[min(max(f.stage - 1, 0), words.count - 1)], soundFile: soundFile, kind: "followup")
  }

  private static func submit(id: String, schedule: Alarm.Schedule, title text: String, soundFile: String, kind: String) async throws {
    guard let uuid = UUID(uuidString: id) else { throw Failure.other("bad alarm id") }
    let open = AlarmButton(text: "Open challenge", textColor: .white, systemImageName: "square.grid.2x2") // VERIFY: init(text:textColor:systemImageName:)
    let title = LocalizedStringResource(stringLiteral: text)
    let alert: AlarmPresentation.Alert
    if #available(iOS 26.1, *) {
      alert = AlarmPresentation.Alert(title: title, secondaryButton: open, secondaryButtonBehavior: .custom)
    } else {
      // 26.0 requires a stop button; 26.1+ ignores it (deprecated). VERIFY: stop button text on 26.0.
      alert = AlarmPresentation.Alert(title: title, stopButton: AlarmButton(text: "Stop", textColor: .white, systemImageName: "stop.circle"),
                                      secondaryButton: open, secondaryButtonBehavior: .custom)
    }
    let attributes = AlarmAttributes<ADHDAlarmMetadata>(presentation: AlarmPresentation(alert: alert), metadata: ADHDAlarmMetadata(kind: kind), tintColor: .red)
    // stopIntent runs when the system Stop button is pressed (records SILENCED); secondaryIntent = "Open challenge" carrying the alarm id.
    let config = AlarmManager.AlarmConfiguration<ADHDAlarmMetadata>.alarm(
      schedule: schedule, attributes: attributes,
      stopIntent: StopAlarmIntent(alarmID: id), secondaryIntent: OpenChallengeIntent(alarmID: id),
      sound: .named(soundFile)) // VERIFY: AlertConfiguration.AlertSound.named(_:) resolves a file in the main bundle (or Library/Sounds)
    do {
      _ = try await manager.schedule(id: uuid, configuration: config)
    } catch let e as AlarmManager.AlarmError {
      // VERIFY: only `maximumLimitReached` is documented; keep the default branch for anything new.
      if case .maximumLimitReached = e { throw Failure.limitReached }
      throw Failure.other("\(e)")
    } catch {
      throw Failure.other(error.localizedDescription)
    }
  }

  /// Is this alarm still known to AlarmKit? Nil = could not tell (do not act on it).
  static func exists(_ id: String) -> Bool? {
    guard let u = UUID(uuidString: id), let all = try? manager.alarms else { return nil } // VERIFY: `alarms` is a throwing property returning [Alarm]
    return all.contains { $0.id == u }
  }

  /// Cancel never throws for an id AlarmKit no longer knows.
  static func cancel(_ ids: [String]) {
    for id in ids {
      guard let u = UUID(uuidString: id) else { continue }
      try? manager.cancel(id: u) // VERIFY: cancel(id:) is `throws` and synchronous
    }
  }

  static func stop(_ id: String) {
    guard let u = UUID(uuidString: id) else { return }
    try? manager.stop(id: u) // VERIFY: stop(id:) is `throws` and synchronous
  }
}
