import Foundation
import ADHDCore

/// One JSON file in Application Support. Readable while the phone is locked after first unlock (an alarm intent can run then).
struct StateStore {
  private let url: URL = {
    let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir.appendingPathComponent("adhd-state.json")
  }()

  func load() -> AppState {
    guard let data = try? Data(contentsOf: url) else { return AppState() }
    if let s = try? JSONDecoder().decode(AppState.self, from: data) { return s }
    // Unreadable: keep the evidence instead of silently wiping a person's alarm, then start clean.
    try? FileManager.default.moveItem(at: url, to: url.appendingPathExtension("corrupt-\(Int(Date().timeIntervalSince1970))"))
    return AppState()
  }

  func save(_ s: AppState) {
    guard let data = try? JSONEncoder().encode(s) else { return }
    try? data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
  }
}
