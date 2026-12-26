// AINA PTT Smart Button v2. Bit 7 alternates while PTT1 is held.
// A repeated notification with the same bit cannot extend the hold.
struct AinaMask {
  // TID-MIC FF01 only reports edges. Duplicate presses cannot renew
  // the local safety limit and a fresh release is required after loss.
  let tid: Bool
  init(tid: Bool = false) { self.tid = tid }
  static let tidLimit = 180.0
  static let heartbeatInterval = 1.5
  // Snapshots taken while subscribing describe state, never an input edge.
  // A held key must return to neutral before any heartbeat can key PTT.
  mutating func snapshot(_ bytes: [UInt8]) {
    self = AinaMask(tid: tid)
    armed = bytes.count == 1 && (tid ? bytes[0] == 0 : bytes[0] & 127 == 0)
  }

  enum Edge { case none, press, release, lost }
  private(set) var armed = false
  private(set) var deadline: Double?
  var held: Bool { deadline != nil }
  private var heartbeat: UInt8 = 0

  mutating func reset() -> Edge {
    let edge: Edge = held ? .lost : .none
    self = AinaMask(tid: tid)
    return edge
  }

  mutating func report(_ bytes: [UInt8], at now: Double) -> Edge {
    if let deadline, now >= deadline {
      // Discard the expired hold even if this report is a release. Preserve
      // a valid all-up observation exactly as if the watchdog had run first.
      let edge = reset()
      snapshot(bytes)
      return edge
    }
    guard bytes.count == 1 else { return reset() }
    let raw = bytes[0]
    if tid && raw > 1 { return reset() }
    switch raw & 127 {
    case 0:
      let edge: Edge = held ? .release : .none
      armed = true
      deadline = nil
      return edge
    case 1:
      guard armed else { return .none }
      let edge: Edge = held ? .none : .press
      if !held || heartbeat != raw & 128 {
        heartbeat = raw & 128
        deadline = now + (tid ? Self.tidLimit : Self.heartbeatInterval)
      }
      return edge
    default: return reset()
    }
  }
}

// Idle stability excludes sleep. A retry delay or a cooldown after repeated
// failures is wall duration on the continuous clock, independent of time zones.
struct AinaRetry {
  private var attempts = 0
  private var subscribed: SuspendingClock.Instant?
  private var exhaustedAt: Double?
  private var due: Double?

  mutating func listening(at awake: SuspendingClock.Instant = .now) {
    subscribed = awake
  }

  mutating func stopped(at awake: SuspendingClock.Instant = .now) {
    if let subscribed, subscribed.duration(to: awake) >= .seconds(30) { attempts = 0 }
    subscribed = nil
  }

  mutating func next(tid: Bool, now: Double) -> Int? {
    guard attempts < (tid ? 5 : 3) else {
      due = nil
      if exhaustedAt == nil { exhaustedAt = now }
      return nil
    }
    let delay = 1 << attempts
    due = now + Double(delay)
    attempts += 1
    return delay
  }

  // No polling after exhaustion. A later foreground or adapter event can
  // recover a saved remote. Manual reconnect and actual power cycles reset it.
  enum Decision: Equatable { case connect, wait(Double), exhausted }
  mutating func automatic(now: Double) -> Decision {
    if let exhaustedAt {
      guard now - exhaustedAt >= 60 else { return .exhausted }
      // Admit one attempt without replenishing the burst. A failed
      // attempt starts a new cooldown when it actually fails. The caller
      // owns the pending peripheral until connection or cancellation.
      self.exhaustedAt = nil
    }
    if let due, due > now { return .wait(due - now) }
    due = nil
    return .connect
  }
}
