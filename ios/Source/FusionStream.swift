import Foundation

extension Fusion {
  func transmit(_ payload: Bytes, _ seq: Int) -> Bytes {
    precondition(payload.count == 45)
    var voice = Bytes()
    for pos in stride(from: 0, to: 45, by: 9) {
      var block = Bytes(repeating: 0, count: 49)
      _ = unpackVoiceWord(Array(payload[pos..<pos + 9]), &block)
      voice += block
    }
    return packet(.voice, seq, voice)
  }
}
struct FusionStream {
  typealias Speech = (String, Bytes, receivedAt: UInt64)
  private var call = ""
  private var next = 1
  private var stamp = -Double.infinity
  private var ended = false
  var turnClosed: Bool { ended }
  private var played = false
  private var deferredHeader = false
  func bufferedOpening(_ now: TimeInterval) -> TimeInterval {
    guard !ended, !played, !call.isEmpty else { return 0 }
    // Two packet periods for a header, or one after reordering.
    return max(0, (packetDue ?? (stamp + 0.1)) + 0.1 - now)
  }
  // YSF has no stream token. Keep only the two opening payloads which
  // could otherwise restart an ended turn without a fresh header.
  private var opening = [Int: Bytes]()
  private(set) var newTurnOffset: Int?
  private var queue = [Int: (Fusion.Frame, TimeInterval)]()
  // Keep a possible reply separate from the current decoder and gap timer.
  // Duplicates must never extend the first packet's deadline.
  private var reply = [Int: Fusion.Frame]()
  private var announced: String?
  private var replyUntil = -Double.infinity

  private var thirdUntil = -Double.infinity
  private var previous = ""
  private var previousOpening = [Int: Bytes]()
  private var retiredUntil = -Double.infinity
  private var confirmed: Bool {
    (reply[1] != nil && reply[2] != nil)
      || (reply[3] != nil && (reply[1] != nil || reply[2] != nil))
  }
  private var handoffDue: TimeInterval? {
    confirmed ? stamp + (ended ? 0 : 0.2) : nil
  }
  var due: TimeInterval? {
    [packetDue, handoffDue].compactMap { $0 }.min()
  }
  private mutating func handoff(_ now: TimeInterval, into out: inout [Speech]) {
    if let announced {
      guard ended else { return }
      begin(announced, at: now, offset: out.count)
      out += drainPackets(now)
      return
    }
    guard let deadline = handoffDue, now >= deadline, let caller = reply.values.first?.caller else {
      return
    }
    out += drainPackets(now, flush: true)
    begin(caller, at: now, offset: out.count)
    out += drainPackets(now)
  }
  mutating func drain(_ now: TimeInterval, flush: Bool = false) -> [Speech] {
    newTurnOffset = nil
    var out = drainPackets(now, flush: flush)
    handoff(now, into: &out)
    return out
  }

  private mutating func begin(_ caller: String, at now: TimeInterval, offset: Int, first: Int = 1) {
    var stream = FusionStream()
    if caller != call {
      stream.previous = call
      stream.previousOpening = opening
      stream.retiredUntil = now + 0.75
    }
    stream.call = caller
    stream.stamp = now
    stream.newTurnOffset = offset
    stream.next = first
    for (n, frame) in reply where frame.caller == caller && (announced != nil || confirmed || now < replyUntil) {
      stream.next = 1
      if n <= 2 && frame.kind == .voice { stream.opening[n] = frame.bits }
      // Burst three can overtake two. Give two its own reorder window
      // without extending the wait for a missing first burst.
      stream.queue[n] = (frame, n >= 3 ? thirdUntil : replyUntil)
    }
    self = stream
  }

  mutating func skipBufferedSpeech(_ now: TimeInterval) {
    announced = nil
    reply.removeAll()
    _ = drainPackets(now, flush: true)
  }

  private mutating func bufferAnnounced(_ f: Fusion.Frame, _ now: TimeInterval) {
    guard f.kind != .header, (1...4).contains(f.sequence),
      reply[f.sequence] == nil else { return }
    if reply.isEmpty { replyUntil = now + 0.125 }
    if f.sequence >= 3 && reply[3] == nil && reply[4] == nil { thirdUntil = now + 0.125 }
    reply[f.sequence] = f
  }

  private var packetDue: TimeInterval? { queue.values.map { $0.1 }.min() }
  mutating func accept(_ f: Fusion.Frame, _ now: TimeInterval) -> [Speech] {
    newTurnOffset = nil
    // When both the timer and the missing voice are ready, process the
    // current caller's missing burst first, even if an earlier one is lost.
    let offset = (f.sequence - next) & 127
    let insideGap = !queue.isEmpty && !ended && f.kind == .voice && f.caller == call
      && offset < 3 && queue[f.sequence] == nil
      && (offset == 0 || queue.keys.contains { ((offset + 1)...3).contains(($0 - next) & 127) })
      && !queue.values.contains { $0.0.kind == .end && (($0.0.sequence - next) & 127) < offset }
    let fillsGap = insideGap && packetDue.map { now >= $0 && now < $0 + 0.125 } == true
    var out: [Speech] = fillsGap ? [] : drainPackets(now)
    // An expired burst near rollover can look like the first packet
    // of another call. Never reopen a turn just closed by this drain.
    if ended, let announced {
      // The missing opening burst can win the race with both deadlines.
      if f.caller == announced && f.kind == .voice && now < replyUntil + 0.125 {
        bufferAnnounced(f, now)
      }
      handoff(now, into: &out)
      if insideGap { return out }
    }
    if insideGap && ended { return out }
    // Keep the previous speaker's original END deadline. A new header
    // identifies the only station allowed to queue speech behind it.
    if f.kind == .header && call != f.caller && announced == nil
      && queue.values.contains(where: { $0.0.kind == .end })
    {
      announced = f.caller
      if reply.values.first?.caller != f.caller { reply.removeAll(keepingCapacity: true) }
    }
    if let announced, f.kind == .header || f.caller != call {
      if f.caller == announced { bufferAnnounced(f, now) }
      return out
    }
    let stale = now - stamp > 0.75
    // A lost second burst leaves 200 ms between one and three. Allow
    // only a matching third burst to bridge that gap. No extra timer.
    let thirdMatches =
      f.sequence == 3 && f.kind == .voice
      && reply.values.first?.caller == f.caller && now < replyUntil + 0.1
    // A delayed end from the current station is independent of the next
    // caller's opening. It neither cancels nor extends the third-burst wait.
    let priorEnd = f.kind == .end && f.caller == call && now < replyUntil + 0.1
    if announced == nil && !confirmed && now >= replyUntil && !thirdMatches && !priorEnd {
      reply.removeAll(keepingCapacity: true)
    }
    if f.caller == previous && now < retiredUntil && f.kind == .voice
      && previousOpening[f.sequence] == f.bits
    {
      return out
    }
    if ended && thirdMatches && !confirmed {
      // Confirm before begin() so it retains the earlier packet even
      // when the ordinary two-burst reorder deadline has passed.
      thirdUntil = now + 0.125
      reply[3] = f
      handoff(now, into: &out)
      return out
    }
    if !stale && !ended && call != f.caller && f.kind != .header {
      // A single stray burst never steals the turn. Keep the pair through
      // the quiet guard, even if the original reorder window has elapsed.
      switch f.sequence {
      case 1: guard f.kind == .voice else { return out }
      case 2: guard f.kind == .voice || reply[1] != nil else { return out }
      case 3: guard confirmed || thirdMatches else { return out }
      case 4: guard confirmed && reply[3] != nil else { return out }
      default: return out
      }
      if reply.isEmpty { replyUntil = now + 0.125 }
      if (reply.isEmpty || reply.values.first?.caller == f.caller) && reply[f.sequence] == nil {
        if f.sequence == 3 { thirdUntil = now + 0.125 }
        reply[f.sequence] = f
      }
      handoff(now, into: &out)
      return out
    }
    if f.kind == .header {
      // The first few bursts and END can overtake their own header.
      // Preserve the missing tail on its original timer. If later speech
      // already brackets an interior loss, keep the explicit header reset.
      if !ended && call == f.caller && (1...3).contains(next) && now - stamp < 0.125
        && (!played || queue.count == 1)
        && queue.values.contains(where: { $0.0.kind == .end && (2...4).contains($0.0.sequence) })
      {
        deferredHeader = true
        return out
      }
      // A delayed header from the retired station must not reset the
      // new decoder during active speech. An END or quiet gap allows rekey.
      let retired = f.caller == previous && now < retiredUntil
      if !ended && (call == f.caller || retired) && now - stamp < 0.2
        && !queue.values.contains(where: { $0.0.kind == .end })
      {
        return out
      }
      // A new header can overtake a queued end. Deliver any already
      // received tail before resetting sequence numbers and decoder state.
      out += drainPackets(now, flush: true)
      begin(f.caller, at: now, offset: out.count)
      out += drainPackets(now)
      return out
    }
    // YSF has no stream ID. A different first burst after that header
    // distinguishes an immediate rekey from a duplicated opening.
    if deferredHeader && !ended && f.caller == call && f.kind == .voice && f.sequence == 1,
      let first = opening[1], first != f.bits
    {
      out += drainPackets(now, flush: true)
      begin(f.caller, at: now, offset: out.count)
    }
    if stale || (ended && (call != f.caller || f.sequence <= 2)) {
      guard f.kind == .voice else { return out }
      if !stale && ended && call == f.caller && opening[f.sequence] == f.bits { return out }
      begin(f.caller, at: now, offset: out.count, first: f.sequence <= 2 ? 1 : f.sequence)
      out += drainPackets(now)
    }
    guard !ended, call == f.caller, queue[f.sequence] == nil else { return out }
    let ahead = (f.sequence - next + 128) % 128
    guard ahead < 64 else { return out }
    if f.kind == .voice && !queue.values.contains(where: { $0.0.kind == .end }) {
      reply.removeAll(keepingCapacity: true)
    }
    stamp = now
    if f.kind == .voice && f.sequence <= 2 { opening[f.sequence] = f.bits }
    queue[f.sequence] = (f, now + 0.125)
    out += drainPackets(now)
    handoff(now, into: &out)
    return out
  }
  private mutating func drainPackets(_ now: TimeInterval, flush: Bool = false) -> [Speech]
  {
    var out = [Speech]()
    while !queue.isEmpty {
      if queue[next] == nil {
        guard let due = packetDue, flush || due <= now,
          let closest = queue.keys.min(by: { ($0 - next + 128) % 128 < ($1 - next + 128) % 128 })
        else { break }
        // A missing YSF DN burst represents five 20 ms frames. Skip larger
        // jumps and never pad a missing header or the end marker.
        if played && closest == (next + 1) % 128, let anchor = queue[closest]?.0, anchor.kind == .voice {
          for _ in 0..<5 { out.append((call, [], anchor.receivedAt)) }
        }
        next = closest
      }
      guard let (f, _) = queue.removeValue(forKey: next) else { break }
      next = (next + 1) % 128
      if f.kind == .end {
        ended = true
        deferredHeader = false
        queue.removeAll()
        break
      }
      var audio = Bytes()
      for i in stride(from: 0, to: 245, by: 49) {
        var b = Bytes(repeating: 0, count: 9)
        packVoiceWord(Array(f.bits[i..<i + 49]), &b)
        audio += b
      }
      played = true
      out.append((call, audio, f.receivedAt))
    }
    return out
  }
}
