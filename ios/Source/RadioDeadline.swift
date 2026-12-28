import Foundation

enum RadioDeadline {
  // DMR replies have no sequence number. Ignore replies to overlapping probes
  // for display, while leaving the existing network readiness checks intact.
  struct ServerPing {
    private var pending: UInt64?
    private var last: (received: UInt64, ms: UInt64)?
    private let maxAge = UInt64(RadioDeadline.freshness * 1_000_000_000)

    mutating func sent(_ timestamp: UInt64, replacing: Bool) {
      pending = replacing ? nil : timestamp
    }
    mutating func replied(_ timestamp: UInt64) {
      defer { pending = nil }
      guard let sent = pending, timestamp >= sent, timestamp - sent <= maxAge else { return }
      last = (timestamp, (timestamp - sent) / 1_000_000)
    }
    func text(at now: UInt64) -> String {
      guard let last, now >= last.received, now - last.received <= maxAge else {
        return "Waiting for reply"
      }
      return last.ms == 0 ? "<1 ms" : "\(last.ms) ms"
    }
  }

  // A press owns no airtime until its first packet. Once on air, only
  // modes with explicit collision handling yield to a carrier event.
  enum Incoming { case carrier, speech, gap }
  static func yieldPress(to incoming: Incoming, held: Bool, cue: Bool, sent: Int,
                         yieldsOnAir: Bool) -> Bool {
    if cue { return true }
    guard held, incoming != .gap else { return false }
    return sent == 0 || (incoming == .carrier && yieldsOnAir)
  }

  // A slow handshake on an awake phone is fine. A queued login after
  // device sleep can start listening, but cannot authorize a new press.
  struct SetupClock {
    let elapsed: ContinuousClock.Instant
    let awake: SuspendingClock.Instant

    init(elapsed: ContinuousClock.Instant = .now, awake: SuspendingClock.Instant = .now) {
      self.elapsed = elapsed
      self.awake = awake
    }

    func slept(until end: Self = .init()) -> Bool {
      elapsed.duration(to: end.elapsed) - awake.duration(to: end.awake) > .milliseconds(250)
    }
  }

  enum PathCheck: Equatable {
    case clear, waiting, sent
    case peerHeartbeat(after: UInt64)

    mutating func requireConfirmation(polling: Bool, now: UInt64) {
      self = polling ? .waiting : .peerHeartbeat(after: now)
    }

    mutating func sentProbe() {
      if self == .waiting { self = .sent }
    }

    func allowsControl(receivedAt: UInt64, probe: UInt64?) -> Bool {
      if case .peerHeartbeat(let boundary) = self, receivedAt <= boundary { return false }
      // Network.framework may omit the packet timestamp. Preserve the
      // existing outstanding-poll fallback for those sockets.
      if receivedAt == 0 { return true }
      return probe.map { receivedAt >= $0 } ?? true
    }

    mutating func confirmed(outstanding: Bool) {
      if case .peerHeartbeat = self { self = .clear }
      if self == .sent && outstanding { self = .clear }
    }
  }

  static let rewindIdle: TimeInterval = 1.5
  static let dplusIdle: TimeInterval = 1.2
  static let speechMoveLimit: TimeInterval = {
    #if targetEnvironment(simulator)
      let args = CommandLine.arguments
      if args.contains("-shortMoveLimit") {
        if args.contains("-echoSession") { return 1 }
        if args.contains("-voiceOnlyTest") { return 2 }
      }
    #endif
    return 180
  }()


  // Sleep counts against both the quiet interval and the maximum wait.
  // Never move the hard stop when a new speaker takes over.
  struct SpeechMove {
    let end: ContinuousClock.Instant
    private var openingEnd: ContinuousClock.Instant
    // An explicit end can retire a silent opening, never the playback tail.
    mutating func finishOpening(now: ContinuousClock.Instant = .now) -> Bool {
      guard openingEnd > now else { return false }
      openingEnd = now
      return true
    }
    private var openingVoice: ContinuousClock.Instant?
    init(start: ContinuousClock.Instant = .now, opening: TimeInterval = 0,
         voice: ContinuousClock.Instant? = nil) {
      end = start.advanced(by: .seconds(speechMoveLimit))
      if opening > 0 { openingVoice = voice }
      openingEnd = min(end, start.advanced(by: .seconds(opening)))
    }
    // A new header can arrive just before the previous caller expires.
    // Only fresh speech earns another opening. Sleep and repeated headers
    // never refresh an opening already counted for that voice window.
    mutating func check(voice: ContinuousClock.Instant?, grace: TimeInterval, opening: TimeInterval,
                        now: ContinuousClock.Instant = .now) -> ContinuousClock.Instant? {
      if let due = next(voice: voice, grace: grace, now: now) { return due }
      guard now < end, opening > 0, let voice, voice != openingVoice else { return nil }
      openingVoice = voice
      openingEnd = min(end, now.advanced(by: .seconds(opening)))
      return openingEnd
    }
    func next(voice: ContinuousClock.Instant?, grace: TimeInterval = 1, now: ContinuousClock.Instant = .now) -> ContinuousClock.Instant? {
      if openingEnd > now { return openingEnd }
      guard let voice else { return nil }
      // A normal end can arrive after the move was requested. Recheck
      // after one second before giving an open stream its remaining time.
      let first = voice.advanced(by: .seconds(1))
      let due = min(end, first > now ? first : voice.advanced(by: .seconds(grace)))
      return due > now ? due : nil
    }
  }

  // Recheck after the playback buffer has had time to drain. More voice
  // can move the deadline, so the callback must check again before switching.
  static func quietDelay(lastVoice: TimeInterval, now: TimeInterval) -> TimeInterval? {
    let remaining = lastVoice + 0.65 - now
    return remaining > 0 ? max(0.001, remaining) : nil
  }

  // BrandMeister, P25 and Fusion use Android's five-second cadence after a reply.
  // Until the peer answers, keep the three-second retry interval.
  // Anchor to send time so repeated replies cannot postpone a poll.
  struct SessionPoll {
    var sent: TimeInterval
    var answered = true
    enum Policy { case adaptive, homebrew, nxdn }
    var policy: Policy = .adaptive
    var timeout: TimeInterval { policy == .nxdn ? 30 : 18 }
    // Homebrew and NXDN keep their five-second interval even on loss.
    var due: TimeInterval { sent + (answered || policy != .adaptive ? 5 : 3) }
    func expires(last: TimeInterval, speech: TimeInterval, grace: TimeInterval) -> TimeInterval {
      max(last + timeout, speech + grace)
    }
    func schedule(last: TimeInterval, speech: TimeInterval, stale: Bool, grace: TimeInterval = 1)
      -> (deadline: TimeInterval, tolerance: TimeInterval)
    {
      let limit = stale ? expires(last: last, speech: speech, grace: grace) : last + freshness
      // Only allow coalescing a healthy poll within the remaining control window.
      return (min(due, limit), answered ? min(0.15, max(0, limit - due)) : 0)
    }
  }

  // M17 reflectors initiate PING. After login no outbound polling is needed.
  // A missing control channel locks new PTT first, then a quiet path rejoins.
  static let freshness: TimeInterval = 11
  static func m17Delay(
    last: TimeInterval, speech: TimeInterval, stale: Bool,
    now: TimeInterval
  ) -> TimeInterval? {
    if !stale { return max(0.001, last + freshness - now) }
    let expiry = max(last + 30, speech + 1)
    return expiry > now ? expiry - now : nil
  }

  // Move a pending one-shot in either direction. Its owner must clear the
  // reference on entry to its callback, before scheduling the next event.
  static func move(_ timer: Timer?, after delay: TimeInterval) -> Bool {
    guard let timer, timer.isValid else { return false }
    timer.fireDate = Date(timeIntervalSinceNow: max(0, delay))
    return true
  }

  // Scrolling switches the main loop out of its default mode.
  static func after(_ delay: TimeInterval, _ action: @escaping () -> Void) -> Timer {
    let timer = Timer(timeInterval: delay, repeats: false) { _ in action() }
    RunLoop.main.add(timer, forMode: .common)
    return timer
  }
}
