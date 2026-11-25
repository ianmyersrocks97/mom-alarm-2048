import ADHDCore
import SwiftUI
import WebKit

@MainActor
final class AppModel: ObservableObject {
  static let shared = AppModel()

  @Published var showSetup = false
  @Published private(set) var status: String?
  private(set) var seed: (hour: Int, minute: Int)?
  private(set) var existing: Schedule?
  weak var web: WKWebView?
  private var token: NSObjectProtocol?

  init() {
    token = NotificationCenter.default.addObserver(forName: .adhdChanged, object: nil, queue: .main) { [weak self] _ in
      Task { @MainActor in await self?.refresh() }
    }
  }

  /// Status line for the native banner + tell the web app to re-read its context (an active alarm always wins over free play).
  func refresh() async {
    status = await Engine.shared.statusLine()
    web?.evaluateJavaScript("window.momRefresh&&momRefresh()", completionHandler: nil)
  }

  func openSetup(hour: Int?, minute: Int?) {
    seed = hour.flatMap { h in minute.map { (h, $0) } }
    Task { existing = await Engine.shared.schedule; showSetup = true }
  }

  /// Authorization is requested from the setup action only. If it was denied, only Settings can change that.
  func askPermissions() async {
    if AlarmKitAdapter.isDenied {
      if let u = URL(string: UIApplication.openSettingsURLString) { await UIApplication.shared.open(u) }
    } else {
      _ = await AlarmKitAdapter.requestAuthorization()
    }
    await Engine.shared.reconcile()
  }
}
