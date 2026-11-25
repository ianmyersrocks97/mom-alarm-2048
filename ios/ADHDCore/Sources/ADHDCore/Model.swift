import Foundation

/// Build constants. The board stores TIER indices: tier 12 is the 2048 tile. Never compare a raw tier with 2048.
public enum Cfg {
  public static let winTier = 12
  public static let boardSchema = "goon-tier-v1"
  /// Seconds after the due time for each pre-planned follow-up alarm (plan B4). Ladder ends at the 300 s plateau.
  public static let followUpOffsets: [Int] = [30, 90, 180, 300]
  /// After the person opens the challenge, remaining follow-ups resume no sooner than this (plan B4).
  public static let engageSeconds = 60
  /// A due time older than this when we first learn of it is recorded MISSED, not ACTIVE.
  public static let staleWindowSeconds = 6 * 3600
  public static let keepOccurrences = 8
}

public enum OccState: String, Codable, Equatable { case pending, active, completed, cancelled, missed }
public enum AlertState: String, Codable, Equatable { case ready, alerting, acknowledged, silenced }
public enum CompletionReason: String, Codable, Equatable { case boardSolved }

public struct SoundChoice: Codable, Equatable {
  public var id: String
  public var version: Int
  public init(id: String, version: Int) { self.id = id; self.version = version }
}

public struct Schedule: Codable, Equatable {
  /// UUID string; also the AlarmKit id of the main weekly alarm.
  public var id: String
  public var hour: Int
  public var minute: Int
  /// Calendar weekday numbers, 1 = Sunday ... 7 = Saturday. Never empty.
  public var weekdays: [Int]
  public var rev: Int
  public var sound: SoundChoice
  public var followUps: Bool
  /// The revision the person explicitly confirmed with "Arm this alarm".
  public var confirmedRev: Int?
  public var armed: Bool
  /// When it was armed (epoch ms). A due time before this never becomes an occurrence: AlarmKit will not fire for it.
  public var armedAt: Int64
  public var armError: String?
}

public struct FollowUp: Codable, Equatable {
  /// UUID string = AlarmKit id of this one-shot follow-up alarm.
  public var id: String
  public var due: Int64 // epoch ms
  public var stage: Int
  public init(id: String, due: Int64, stage: Int) { self.id = id; self.due = due; self.stage = stage }
}

/// Follow-ups already handed to AlarmKit for the NEXT due time, before any occurrence exists.
public struct Plan: Codable, Equatable {
  public var due: Int64
  public var rev: Int
  public var followUps: [FollowUp]
}

public struct Board: Codable, Equatable {
  public var id: String
  public var snapshot: String?
  public var score: Int64
  public var moves: Int
}

public struct Occurrence: Codable, Equatable {
  public var id: String
  public var due: Int64
  public var rev: Int
  public var state: OccState
  public var board: Board?
  public var completion: CompletionReason?
  public var completedAt: Int64
}

public struct AlertSession: Codable, Equatable {
  public var occId: String
  public var state: AlertState
  public var followUps: [FollowUp]
  /// Set by Stop / solve. A cancelled campaign is never re-planned for this occurrence.
  public var campaignCancelled: Bool
}

public struct Free: Codable, Equatable {
  public var snapshot: String?
  public var score: Int64 = 0
  public var moves: Int = 0
}

public struct AppState: Codable, Equatable {
  public var v = 1
  public var schedule: Schedule?
  public var plan: Plan?
  public var occurrences: [Occurrence] = []
  public var sessions: [String: AlertSession] = [:]
  public var free = Free()
  public init() {}

  public func occ(_ id: String) -> Occurrence? { occurrences.first { $0.id == id } }
  /// The one occurrence that can still be solved (newest ACTIVE).
  public var active: Occurrence? { occurrences.filter { $0.state == .active }.max { $0.due < $1.due } }
}

/// What the AlarmKit layer must do after a pure transition.
public struct Effects: Equatable {
  public var cancel: [String] = []
  public var schedule: [FollowUp] = []
  public init() {}
}

public typealias Out = (state: AppState, fx: Effects)

public enum Solve: String, Equatable { case ok, already, rejected }

public enum ArmResult: Equatable {
  case ok
  case soundInvalid(String)
  case authorizationDenied
  case limitReached
  case failed(String)

  public var message: String? {
    switch self {
    case .ok: return nil
    case .soundInvalid(let why): return "Sound check failed: \(why). The alarm is NOT armed."
    case .authorizationDenied: return "Alarm permission is off. Allow alarms for ADHD in Settings. The alarm is NOT armed."
    case .limitReached: return "iOS will not hold any more alarms right now. Remove one and try again. The alarm is NOT armed."
    case .failed(let why): return "Could not schedule: \(why). The alarm is NOT armed."
    }
  }
}

public enum CoreError: Error, Equatable { case invalid(String) }
