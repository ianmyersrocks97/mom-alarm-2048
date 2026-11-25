import ADHDCore
import UIKit
import WebKit

enum BundleOrigin {
  static let scheme = "adhd-app"
  static let host = "bundle"
  static let start = URL(string: "\(scheme)://\(host)/index.html")!
}

/// Serves ios/Web (a folder reference in the app bundle) under adhd-app://bundle/. No file:// access, no network.
/// VERIFY: ES modules + importmap + fetch(console.glb) all load from a WKURLSchemeHandler origin on a device.
final class BundleSchemeHandler: NSObject, WKURLSchemeHandler {
  private let root = Bundle.main.resourceURL!.appendingPathComponent("Web", isDirectory: true).standardizedFileURL
  private static let mime = ["html": "text/html", "js": "text/javascript", "mjs": "text/javascript", "css": "text/css", "json": "application/json",
                             "glb": "model/gltf-binary", "png": "image/png", "jpg": "image/jpeg", "svg": "image/svg+xml", "wasm": "application/wasm"]

  func webView(_ webView: WKWebView, start task: any WKURLSchemeTask) {
    guard let url = task.request.url, url.scheme == BundleOrigin.scheme, url.host == BundleOrigin.host else {
      task.didFailWithError(URLError(.badURL)); return
    }
    let rel = url.path == "/" || url.path.isEmpty ? "index.html" : String(url.path.dropFirst())
    let file = root.appendingPathComponent(rel).standardizedFileURL
    guard file.path.hasPrefix(root.path + "/"), let data = try? Data(contentsOf: file) else { // also blocks ../ traversal
      task.didReceive(HTTPURLResponse(url: url, statusCode: 404, httpVersion: "HTTP/1.1", headerFields: nil)!)
      task.didFinish(); return
    }
    let type = Self.mime[file.pathExtension.lowercased()] ?? "application/octet-stream"
    task.didReceive(HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1",
                                    headerFields: ["Content-Type": type, "Content-Length": "\(data.count)", "Cache-Control": "no-store"])!)
    task.didReceive(data)
    task.didFinish()
  }

  func webView(_ webView: WKWebView, stop task: any WKURLSchemeTask) {}
}

/// Gives the unchanged Android web app its `window.MomAlarmNative` {postMessage(string), onmessage({data})} contract on top of WKWebView.
let bridgeShim = """
(() => {
  const n = { onmessage: null, postMessage(s) {
    let id = null; try { id = JSON.parse(s).id; } catch (e) {}
    window.webkit.messageHandlers.adhd.postMessage(s)
      .then(r => n.onmessage && n.onmessage({data: r}))
      .catch(() => n.onmessage && n.onmessage({data: JSON.stringify({id, ok: false, err: 'native'})}));
  } };
  Object.defineProperty(window, 'MomAlarmNative', {value: n});
})();
"""

/// Accepts messages ONLY from the bundled origin's main frame, then validates occurrence id + board id + native-issued token (plan B-Apple).
@MainActor
final class BridgeHandler: NSObject, WKScriptMessageHandlerWithReply {
  // VERIFY: async reply-handler signature `userContentController(_:didReceive:) async -> (Any?, String?)` under @MainActor
  func userContentController(_ c: WKUserContentController, didReceive message: WKScriptMessage) async -> (Any?, String?) {
    let o = message.frameInfo.securityOrigin
    guard message.frameInfo.isMainFrame, o.protocol == BundleOrigin.scheme, o.host == BundleOrigin.host, let raw = message.body as? String else {
      return (nil, "origin") // VERIFY: securityOrigin.protocol/host for a custom scheme
    }
    return (await Bridge.handle(raw), nil)
  }
}

/// Small versioned bridge, same message set as Android: context / persist / solved / lost / setAlarm / permissions.
enum Bridge {
  static func handle(_ raw: String) async -> String {
    let m = (try? JSONSerialization.jsonObject(with: Data(raw.utf8))) as? [String: Any] ?? [:]
    let id = m["id"] ?? NSNull()
    guard m["v"] as? Int == 1 else { return err(id, "version") }
    let occ = m["occId"] as? String, board = m["boardId"] as? String, token = m["token"] as? String
    let e = Engine.shared
    switch m["type"] as? String {
    case "context":
      return ok(id, await e.context())
    case "persist":
      guard e.tokens.valid(token, occId: occ, boardId: board) else { return err(id, "stale") }
      guard let snap = m["snapshot"] as? String else { return err(id, "bad") }
      await e.persist(occId: occ, boardId: board, snapshot: snap, score: (m["score"] as? NSNumber)?.int64Value ?? 0, moves: (m["moves"] as? NSNumber)?.intValue ?? 0)
      return ok(id, nil)
    case "solved":
      guard let occ, let board, e.tokens.valid(token, occId: occ, boardId: board) else { return err(id, "stale") }
      // Tier index, never the 2048 face value: tier >= winTier is the 2048 tile (or beyond).
      guard let tier = (m["tier"] as? NSNumber)?.intValue, tier >= Cfg.winTier else { return err(id, "notWinTier") }
      return await e.solved(occId: occ, boardId: board, tier: tier) == .rejected ? err(id, "rejected") : ok(id, nil)
    case "lost":
      guard let occ, let board, e.tokens.valid(token, occId: occ, boardId: board) else { return err(id, "stale") }
      await e.lost(occId: occ, boardId: board)
      return ok(id, await e.context())
    case "setAlarm":
      // Setup is native on iPhone (intense-only picker + Arm confirmation): open it, seeded with the web time field.
      let h = (m["hour"] as? NSNumber)?.intValue, mi = (m["minute"] as? NSNumber)?.intValue
      await MainActor.run { AppModel.shared.openSetup(hour: h, minute: mi) }
      return ok(id, await e.context())
    case "permissions":
      await AppModel.shared.askPermissions()
      return ok(id, await e.context())
    default:
      return err(id, "unknown")
    }
  }

  private static func json(_ d: [String: Any]) -> String {
    String(data: (try? JSONSerialization.data(withJSONObject: d)) ?? Data("{}".utf8), encoding: .utf8)!
  }
  private static func ok(_ id: Any, _ ctx: [String: Any]?) -> String { json(["id": id, "ok": true, "ctx": ctx ?? NSNull()]) }
  private static func err(_ id: Any, _ why: String) -> String { json(["id": id, "ok": false, "err": why]) }
}

/// Never navigate away from the bundled origin.
final class NavGuard: NSObject, WKNavigationDelegate {
  func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
    let u = a.request.url
    decisionHandler(u?.scheme == BundleOrigin.scheme && u?.host == BundleOrigin.host ? .allow : .cancel)
  }
}
