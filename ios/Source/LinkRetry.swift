// Retry deadlines include time asleep. Keep session stability on awake
// time so a sleeping phone cannot turn a short login into a stable one.
enum RetryClock {
  private static let origin = ContinuousClock.now
  static var now: Double { seconds(since: origin, until: .now) }
  static func seconds(since start: ContinuousClock.Instant, until end: ContinuousClock.Instant) -> Double {
    start.duration(to: end) / .seconds(1)
  }
}

// Count consecutive failed retries independently of how often a working
// connection changes path. Rapid successful handoffs still incur backoff.
struct LinkRetry {
  private static let delays = [1, 2, 4, 8, 16, 30]
  private var attempts = 0
  // A server may acknowledge every login, then drop the session a few
  // seconds later. Do not let each acknowledgment erase that history.
  private var losses = 0
  private var level = 0
  private var connectedAt: Double?
  private var deadline: Double?
  private var offlineSince: Double?

  // An outage cancels the work item, not the cooldown. Count time without
  // service toward that wait. Keep a one-second floor for a newly usable path.
  mutating func suspended(at now: Double) {
    if offlineSince == nil { offlineSince = now }
  }
  mutating func restored(at now: Double) {
    guard let start = offlineSince else { return }
    offlineSince = nil
    // A brief loss of signal is not a successful login. Replenishing
    // on each flap would let a silent server consume unlimited retries.
    if now - start >= 30 {
      attempts = 0
      losses = 0
      level = 0
      deadline = nil
    }
  }
  mutating func wait(at now: Double) -> Double? {
    guard offlineSince == nil, let delay else { return nil }
    let due = deadline ?? (now + Double(delay))
    deadline = due
    return max(1, due - now)
  }

  mutating func connected(uptime now: Double) {
    deadline = nil
    offlineSince = nil
    connectedAt = now
    attempts = 0
  }

  mutating func lost(at now: Double, uptime: Double, moving: Bool = false) {
    if let connectedAt {
      if uptime - connectedAt >= 30 {
        level = 0
        losses = 0
      }
      if !moving { losses += 1 }
    }
    connectedAt = nil
    deadline = now + Double(Self.delays[level])
  }

  var delay: Int? {
    attempts < Self.delays.count && losses <= Self.delays.count ? Self.delays[level] : nil
  }

  // Charge an attempt only when the scheduled retry actually runs.
  mutating func beganRetry() {
    deadline = nil
    attempts += 1
    level = min(level + 1, Self.delays.count - 1)
  }
}

// EchoLink must release a confirmed directory login before redialing.
// Rate-limit every move, but only charge unexplained transport failures
// against the rapid-loss budget. Explicit refusals never reach this policy.
struct EchoRetry {
  private var losses = 0
  private var delay = 0
  private var due: Double = 0

  // Start a deadline on a new recovery, never on a path callback.
  func remaining(at now: Double) -> Double { max(1, due - now) }

  mutating func next(onlineFor seconds: Double, pathChanged: Bool, at now: Double) -> Int? {
    if seconds >= 30 {
      losses = 0
      delay = 0
    }
    if !pathChanged {
      guard losses < 3 else { return nil }
      losses += 1
    }
    delay = min(30, max(1, delay * 2))
    due = now + Double(delay)
    return delay
  }
}
