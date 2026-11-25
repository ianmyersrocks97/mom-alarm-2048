import AVFoundation
import ADHDCore
import CryptoKit

/// The four intense sounds, pinned by id + asset version. No gentle options, no default, no silent fallback (plan B2).
struct SoundInfo: Decodable, Identifiable, Equatable {
  let id: String
  let title: String
  let blurb: String
  let file: String
  let version: Int
  let sha256: String
  let durationMs: Int
  var choice: SoundChoice { SoundChoice(id: id, version: version) }
}

struct SoundError: LocalizedError {
  let errorDescription: String?
  init(_ s: String) { errorDescription = s }
}

enum SoundCatalog {
  private struct Manifest: Decodable { let sounds: [SoundInfo] }

  static let all: [SoundInfo] = {
    guard let url = Bundle.main.url(forResource: "sounds-manifest", withExtension: "json"),
          let data = try? Data(contentsOf: url), let m = try? JSONDecoder().decode(Manifest.self, from: data) else { return [] }
    return m.sounds
  }()

  static func info(_ c: SoundChoice) -> SoundInfo? { all.first { $0.id == c.id && $0.version == c.version } }

  /// Fully reads the chosen file and checks it against the manifest. Throws with a human reason; the caller keeps the alarm UNARMED and shows it.
  static func validate(_ c: SoundChoice) throws -> SoundInfo {
    guard let s = info(c) else { throw SoundError("sound \(c.id) v\(c.version) is not in this build") }
    let name = (s.file as NSString).deletingPathExtension
    guard let url = Bundle.main.url(forResource: name, withExtension: (s.file as NSString).pathExtension) else { throw SoundError("\(s.file) is missing from the app") }
    let data: Data
    do { data = try Data(contentsOf: url, options: .mappedIfSafe) } catch { throw SoundError("\(s.file) cannot be read") }
    guard SHA256.hash(data: data).map({ String(format: "%02x", $0) }).joined() == s.sha256 else { throw SoundError("\(s.file) is damaged (checksum mismatch)") }
    do {
      let f = try AVAudioFile(forReading: url)
      let ms = Int(1000 * Double(f.length) / f.processingFormat.sampleRate)
      guard abs(ms - s.durationMs) <= 50, ms <= 30_000 else { throw SoundError("\(s.file) has the wrong length") }
    } catch let e as SoundError { throw e } catch { throw SoundError("\(s.file) is not playable audio") }
    return s
  }
}

/// Preview only on tap, stoppable. Never auto-plays.
@MainActor
final class SoundPreview: ObservableObject {
  @Published private(set) var playing: String?
  private var player: AVAudioPlayer?

  func toggle(_ s: SoundInfo) {
    if playing == s.id { stop(); return }
    stop()
    guard let url = Bundle.main.url(forResource: (s.file as NSString).deletingPathExtension, withExtension: "wav") else { return }
    try? AVAudioSession.sharedInstance().setCategory(.playback)
    try? AVAudioSession.sharedInstance().setActive(true)
    player = try? AVAudioPlayer(contentsOf: url)
    player?.play()
    playing = s.id
    Task { [weak self] in
      try? await Task.sleep(for: .milliseconds(s.durationMs + 100))
      if self?.playing == s.id { self?.stop() }
    }
  }

  func stop() { player?.stop(); player = nil; playing = nil }
}
