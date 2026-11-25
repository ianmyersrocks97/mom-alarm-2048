import Foundation

/// Native-issued session tokens bound to (occurrence, board). Free play uses occurrence nil. One live token per kind (alarm / free).
public final class Tokens {
  private var live: [String: String] = [:]
  private let lock = NSLock()
  private let mint: () -> String

  public init(mint: @escaping () -> String = { UUID().uuidString + UUID().uuidString }) { self.mint = mint }

  private static func key(_ occId: String?, _ boardId: String?) -> String { "\(occId ?? "free")|\(boardId ?? "free")" }

  public func issue(occId: String?, boardId: String?) -> String {
    lock.lock(); defer { lock.unlock() }
    let free = occId == nil
    live = live.filter { $0.value.hasPrefix("free|") != free }
    let t = mint()
    live[t] = Tokens.key(occId, boardId)
    return t
  }

  public func valid(_ token: String?, occId: String?, boardId: String?) -> Bool {
    lock.lock(); defer { lock.unlock() }
    guard let token else { return false }
    return live[token] == Tokens.key(occId, boardId)
  }
}
