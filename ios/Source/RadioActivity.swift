import ActivityKit
import AppIntents
import Foundation

struct RadioActivity: ActivityAttributes {
  struct ContentState: Codable, Hashable {
    var destination: String
    var status: String
    var transmitting: Bool
    var started: Date
    var action: String?
    var muted: Bool
    var detail: String?
    var spokenStatus: String { detail.map { status + ", " + $0 } ?? status }
    var speakerSymbol: String { muted ? "speaker.slash.fill" : "speaker.wave.2.fill" }
    var pendingLink: Bool {
      ["Linking", "Reconnecting", "Joining", "Waiting for network"].contains(status)
    }
    // Keep multiword recovery instructions on the Lock Screen and in
    // the expanded island. The compact island only fits a short cue.
    var compactStatus: String {
      if transmitting { return "TX" }
      switch status {
      case "Receiving", "Receiving · Checking": return "RX"
      case "Waiting for headset": return "Headset"
      case "Unlock to resume": return "Unlock"
      case "Open to resume": return "Open"
      case "Audio busy": return "Busy"
      case "Audio interrupted", "Audio unavailable": return "Paused"
      case "Starting audio", "Restoring audio": return "Audio"
      case "Waiting for network": return "Waiting"
      case "Reconnecting": return "Retry"
      default: return status
      }
    }
    var showTimer: Bool {
      // Make room for an explanation when controls are unavailable.
      !pendingLink && (transmitting || action != nil || status == "Receiving · Checking"
        || ["Preparing", "Mic ready", "Finishing"].contains(status))
    }
    var refreshDeadline: Date? {
      pendingLink ? Date().addingTimeInterval(status == "Joining" ? 20 : 45) : nil
    }
  }
}
enum RadioShortcut: Int, CaseIterable {
  case radio, favorites, logbook, settings
  var title: String { ["Radio", "Favorites", "Logbook", "Settings"][rawValue] }
  var symbol: String {
    ["antenna.radiowaves.left.and.right", "star.fill", "book.fill", "gearshape.fill"][rawValue]
  }
  var url: URL { URL(string: "conduitradio://" + title.lowercased())! }
  init?(url: URL) {
    guard let value = Self.allCases.first(where: { $0.url.absoluteString == url.absoluteString })
    else { return nil }
    self = value
  }
}

struct SetListeningMute: LiveActivityIntent {
  static var title: LocalizedStringResource = "Change Conduit listening volume"
  static var isDiscoverable: Bool { false }
  @Parameter(title: "Listening session") var action: String
  @Parameter(title: "Muted") var muted: Bool
  init() {}
  init(_ action: String, muted: Bool) {
    self.action = action
    self.muted = muted
  }
  func perform() async throws -> some IntentResult {
    #if !WIDGET_EXTENSION
      await LiveSession.setMute(action, muted: muted)
    #endif
    return .result()
  }
}
