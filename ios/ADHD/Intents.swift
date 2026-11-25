import AppIntents

/// Run by AlarmKit when the system Stop button is pressed. Runs in our process (possibly freshly launched while the phone is locked):
/// records SILENCED, leaves the task incomplete, cancels this occurrence's follow-ups. It does NOT re-arm or restart anything.
struct StopAlarmIntent: LiveActivityIntent {
  static let title: LocalizedStringResource = "Stop alarm"
  @Parameter(title: "alarmID") var alarmID: String

  init() {}
  init(alarmID: String) { self.alarmID = alarmID }

  func perform() async throws -> some IntentResult {
    await Engine.shared.systemStop(alarmID: alarmID)
    return .result()
  }
}

/// The alarm's secondary "Open challenge" button. Stops this alert (the custom secondary button does not stop it by itself),
/// records ACKNOWLEDGED for the occurrence the alarm belongs to, and opens the app on that occurrence's board.
struct OpenChallengeIntent: LiveActivityIntent {
  static let title: LocalizedStringResource = "Open challenge"
  static let openAppWhenRun: Bool = true // VERIFY: AlarmKit sample uses `static var openAppWhenRun = true` on its OpenAlarmAppIntent
  @Parameter(title: "alarmID") var alarmID: String

  init() {}
  init(alarmID: String) { self.alarmID = alarmID }

  func perform() async throws -> some IntentResult {
    AlarmKitAdapter.stop(alarmID)
    await Engine.shared.openChallenge(alarmID: alarmID)
    return .result()
  }
}
