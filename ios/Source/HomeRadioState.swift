// Shared Home and PTT timing. Console also checks the live transport.
struct HomeRadioState {
  // Match the live press check even if the run loop wakes a little early.
  static func receiveWait(last: Double, now: Double) -> Double? {
    let elapsed = now - last
    guard elapsed <= 0.45 else { return nil }
    return max(0.001, 0.45 - elapsed)
  }

  // A queued press must not acquire the channel just because the caller
  // finished while input delivery or audio checks were in progress.
  static func pressBlock(last: Double, pressed: Double, now: Double) -> String? {
    guard pressed.isFinite, pressed >= 0, now >= pressed, now - pressed <= 1 else {
      return "PTT delayed. Release and press again."
    }
    if receiveWait(last: last, now: now) != nil { return "Receiving a call. Wait for a gap." }
    if receiveWait(last: last, now: pressed) != nil { return "Channel was busy. Release and press again." }
    return nil
  }

  var connected = false
  var pending = false
  var progress: String?
  var ready = false
  var paused = false
  var checking = false
  var muted = false
  var skipping = false
  var hasCaller = false
  var held = false
  var voiceStarted = false
  var cue = false
  var draining = false
  var channelBusy = false
  var writable = false

  var transmitting: Bool { connected && held && voiceStarted && !cue && !draining }
  var meterLabel: String { transmitting ? "TX" : held ? "MIC" : "RX" }
  var pressActivity: String? {
    if cue { return "Preparing" }
    if draining { return "Finishing" }
    guard connected && held else { return nil }
    return transmitting ? "Talking" : "Mic ready"
  }

  // Only these short descriptions can leave the app. In particular,
  // never send an audio exception or the name of a paired device.
  enum AudioPause: String {
    case paused = "Paused"
    case interrupted = "Audio interrupted"
    case busy = "Audio busy"
    case headset = "Waiting for headset"
    case restoring = "Restoring audio"
    case unlock = "Unlock to resume"
    case services = "Audio unavailable"
    case resume = "Open to resume"
  }

  var showsLiveCaller: Bool {
    connected && ready && !pending && !paused && !skipping && pressActivity == nil
      && hasCaller
  }

  func activityStatus(reconnecting: Bool, audio: AudioPause) -> String {
    if pending { return progress ?? (reconnecting ? "Reconnecting" : "Linking") }
    if let press = pressActivity { return press }
    guard connected else { return "Offline" }
    if paused { return audio.rawValue }
    if !ready { return "Starting audio" }
    if muted { return "Muted" }
    if skipping && hasCaller { return "Skipping" }
    if checking { return hasCaller ? "Receiving · Checking" : "Checking" }
    return hasCaller ? "Receiving" : "Listening"
  }

  // Keep link progress independent of audio recovery so an accessory
  // change cannot turn a reconnect into an apparently online session.
  func activityDetail(audio: AudioPause) -> String? {
    if pending { return paused ? audio.rawValue : nil }
    guard connected, checking, pressActivity == nil else { return nil }
    if paused || !ready || muted || (skipping && hasCaller) { return "Checking connection" }
    return nil
  }

  var badge: String {
    if cue { return "WAIT" }
    if draining { return "FINISHING" }
    if held { return connected ? meterLabel : "TEST" }
    if pending {
      switch progress {
      case "Waiting for network": return "WAITING"
      case "Joining": return "JOINING"
      case "Reconnecting": return "RETRYING"
      default: return "LINKING"
      }
    }
    guard connected else { return "OFFLINE" }
    if paused { return "PAUSED" }
    if !ready { return "STARTING" }
    if checking { return "CHECKING" }
    if muted { return "MUTED" }
    if hasCaller { return skipping ? "SKIPPING" : "RECEIVING" }
    return "ONLINE"
  }
  var playbackLocked: Bool { held || cue || draining || pending || !connected }
  var canSkip: Bool {
    !playbackLocked && ready && !paused && !muted && !skipping && hasCaller
  }
  var talkBlock: String? {
    guard connected, !held, !draining, !cue else { return nil }
    if paused { return "Audio paused" }
    if checking { return "Checking connection" }
    if muted { return "Unmute to talk" }
    if !writable { return "Listen only" }
    if channelBusy { return "Channel busy · Wait for a gap" }
    return nil
  }
}

// The link's diagnostic remains intact for connection history and checks.
// Only known DMR handshake outcomes get an action on Home.
enum DMRJoinIssue {
  case declined, timeout, unconfirmed, destination, interrupted, settings, ended

  init?(reason: String, homebrew: String?) {
    switch reason {
    case "Authentication timed out. Tap Connect to try again.",
         "DMR login reply expired. Tap Connect to try again.": self = .timeout
    case "DMR login interrupted. Tap Connect to try again.": self = .interrupted
    case "Check DMR network settings.": self = .settings
    case "DMR connection not confirmed. Tap Connect to try again." where homebrew != nil:
      self = .unconfirmed
    case "BrandMeister didn’t confirm the talkgroup. Tap Connect to try again." where homebrew == nil:
      self = .destination
    case "Master declined or ended this session." where homebrew == nil: self = .ended
    default:
      guard let homebrew, reason == homebrew + " declined login. Check the ID, suffix and network key."
      else { return nil }
      self = .declined
    }
  }

  var title: String {
    switch self {
    case .declined: return "Login declined"
    case .timeout: return "Login timed out"
    case .unconfirmed: return "Connection unconfirmed"
    case .destination: return "Destination unconfirmed"
    case .interrupted: return "Login interrupted"
    case .settings: return "Check network settings"
    case .ended: return "Session ended"
    }
  }

  var advice: String {
    switch self {
    case .declined: return "Check your DMR ID, two-digit suffix and network key before reconnecting."
    case .destination: return "Check the destination number or choose another destination in Direct Tune."
    case .settings: return "Check the master address and your login for this network."
    case .ended: return "The master declined or closed the session. Try connecting again."
    case .timeout, .interrupted, .unconfirmed:
      return "Check your internet connection and tap Connect again before changing your saved login."
    }
  }
}
