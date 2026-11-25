import ADHDCore
import SwiftUI
import WebKit

@main
struct ADHDApp: App {
  @Environment(\.scenePhase) private var phase
  @StateObject private var model = AppModel.shared

  var body: some Scene {
    WindowGroup {
      RootView().environmentObject(model)
        .task { await Engine.shared.reconcile() }
    }
    .onChange(of: phase) { _, p in if p == .active { Task { await Engine.shared.reconcile() } } }
  }
}

struct RootView: View {
  @EnvironmentObject var model: AppModel

  var body: some View {
    ZStack(alignment: .top) {
      WebHost().ignoresSafeArea()
      Button { model.openSetup(hour: nil, minute: nil) } label: {
        Text(model.status ?? "No alarm yet. Tap to set one.").font(.footnote).lineLimit(2).multilineTextAlignment(.leading)
          .padding(8).background(.ultraThinMaterial, in: Capsule())
      }
      .padding(.top, 4).padding(.horizontal, 12)
    }
    .sheet(isPresented: $model.showSetup) {
      SetupView(existing: model.existing, seed: model.seed)
    }
    .task { await model.refresh() }
  }
}

struct WebHost: UIViewRepresentable {
  func makeUIView(context: Context) -> WKWebView {
    let cfg = WKWebViewConfiguration()
    cfg.websiteDataStore = .nonPersistent() // all durable state is native
    cfg.setURLSchemeHandler(BundleSchemeHandler(), forURLScheme: BundleOrigin.scheme)
    cfg.userContentController.addUserScript(WKUserScript(source: bridgeShim, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    cfg.userContentController.addScriptMessageHandler(BridgeHandler(), contentWorld: .page, name: "adhd")
    let web = WKWebView(frame: .zero, configuration: cfg)
    web.navigationDelegate = context.coordinator
    web.isOpaque = false
    web.backgroundColor = UIColor(red: 0.11, green: 0.04, blue: 0.24, alpha: 1)
    web.scrollView.bounces = false
    #if DEBUG
    web.isInspectable = true
    #endif
    AppModel.shared.web = web
    web.load(URLRequest(url: BundleOrigin.start))
    return web
  }

  func updateUIView(_ web: WKWebView, context: Context) {}
  func makeCoordinator() -> NavGuard { NavGuard() }
}
