// A verified route belongs to one radio session. Keep identifiers in memory
// only, and allow one automatic attempt per loss without polling.
struct HeadsetReturn {
  struct Route: Equatable {
    let output: String
    let mic: String?
  }

  // An interruption can leave another accessory active. A verified mic
  // wins even in a list of several inputs. Never infer its replacement.
  static func preferredInput(available: [String], active: String?, required: String?) -> String? {
    if let required {
      return !required.isEmpty && available.contains(required) ? required : nil
    }
    if let active, !active.isEmpty, available.contains(active) { return active }
    guard available.count == 1, let only = available.first, !only.isEmpty else { return nil }
    return only
  }

  private var verified: Route?
  // A phone call or network recovery can move audio to another headset.
  // The identity guard applies even with automatic headset return disabled.
  private var protectedRoute: Route?
  var required: Route? { restoring ?? protectedRoute }
  // iOS can switch to another hands-free system while a call or a
  // network reconnect rebuilds audio. A different headset is still a loss.
  func shouldWaitForReturn(enabled: Bool, eligibleOutput: String?) -> Bool {
    guard enabled, restoring == nil, let required else { return false }
    return eligibleOutput != required.output
  }

  mutating func protectResume() {
    protectedRoute = required ?? verified
  }
  private var waiting: Route?
  private(set) var restoring: Route?
  var pending: Bool { waiting != nil || restoring != nil }

  mutating func remember(_ route: Route?) {
    let prior = required
    self = HeadsetReturn()
    guard let route, !route.output.isEmpty else { return }
    verified = route
    // Background playback can resume before the microphone is reopened.
    // Keep the original mic constraint until duplex audio is verified too.
    if let prior, prior.output == route.output, prior.mic != nil, route.mic == nil {
      protectedRoute = prior
      verified = prior
    }
  }

  mutating func lost(enabled: Bool) {
    let previous = verified
    self = HeadsetReturn()
    if enabled { waiting = previous }
  }

  mutating func begin(output: String, eligible: Bool) -> Bool {
    guard eligible, let waiting, waiting.output == output else { return false }
    restoring = waiting
    self.waiting = nil
    return true
  }

  // Unlike a playback-only rebuild, keeping an existing duplex engine
  // requires an exact match for both ports, including the microphone.
  func canKeepDuplex(_ route: Route?) -> Bool {
    guard !pending else { return false }
    guard let route else { return verified == nil && required == nil }
    guard !route.output.isEmpty, let mic = route.mic, !mic.isEmpty else { return false }
    return verified == route && (required == nil || required == route)
  }

  func matches(_ route: Route) -> Bool {
    guard let required else { return true }
    guard required.output == route.output else { return false }
    if let old = required.mic, let next = route.mic { return old == next }
    return true
  }
}
