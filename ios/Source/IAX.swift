import CryptoKit
import Foundation

private func be(_ x: Int, _ size: Int = 2) -> [UInt8] {
  (0..<size).reversed().map { UInt8(truncatingIfNeeded: x >> ($0 * 8)) }
}
private func ie(_ tag: UInt8, _ value: [UInt8]) -> [UInt8] {
  [tag, UInt8(value.count)] + value
}
private struct IAXFrame {
  let src, dst, ts, out, input, kind, code: Int
  let data: [UInt8]
  let mini: Bool
  init?(_ b: [UInt8]) {
    guard (5...4096).contains(b.count) else { return nil }
    func number(_ i: Int, _ end: Int) -> Int { b[i..<end].reduce(0) { $0 * 256 + Int($1) } }
    src = number(0, 2) & 32767
    guard src != 0 else { return nil }
    mini = b[0] < 128
    if mini {
      dst = 0
      ts = number(2, 4)
      out = 0
      input = 0
      kind = 2
      code = 0
      data = Array(b.dropFirst(4))
    } else {
      guard b.count >= 12, b[10] != 0 else { return nil }
      dst = number(2, 4) & 32767
      ts = number(4, 8)
      out = Int(b[8])
      input = Int(b[9])
      kind = Int(b[10])
      let c = Int(b[11])
      if c < 128 {
        code = c
      } else if kind == 4 && c == 255 {
        code = -1
      } else if c <= 158 {
        code = 1 << (c - 128)
      } else {
        return nil
      }
      data = Array(b.dropFirst(12))
    }
  }
  var nodeDisconnect: Bool {
    guard kind == 7, code == 0 else { return false }
    let bytes = data.last == 0 ? data.dropLast() : data[...]
    return bytes.elementsEqual("!!DISCONNECT!!".utf8)
  }
  var terminal: Bool {
    kind == 6 && [5, 6].contains(code) || kind == 4 && [1, 5, 8].contains(code)
  }
  func fields() -> [UInt8: [UInt8]]? {
    var result = [UInt8: [UInt8]]()
    var i = 0
    while i < data.count {
      guard i + 2 <= data.count else { return nil }
      let key = data[i]
      let end = i + 2 + Int(data[i + 1])
      guard end <= data.count, result[key] == nil else { return nil }
      result[key] = Array(data[i + 2..<end])
      i = end
    }
    return result
  }
  func negotiated() -> IAXFormat? {
    guard let fields = fields() else { return nil }
    var mask = 0
    if let v = fields[9] {
      guard v.count == 4 else { return nil }
      mask = v.reduce(0) { $0 * 256 + Int($1) }
    }
    if let v = fields[56] {
      guard v.count == 9, v.prefix(8).allSatisfy({ $0 == 0 }), mask == 0 || mask == Int(v[8]) else {
        return nil
      }
      mask = Int(v[8])
    }
    return IAXFormat(rawValue: mask)
  }
}

// Single call, serialized by Link. Monotonic timestamps are in milliseconds.
final class IAXCall {
  private struct Pending {
    let sentAt: Int
    var wire: [UInt8], due: Int, retries = 0, requested = false
  }
  private enum Phase { case idle, dialing, auth, accepted, online, closed }
  private var phase = Phase.idle
  private var portalToken: String?
  private let portal: Bool
  private let registered: String?
  private var announceAt: Int?
  // Retain the WT gate for minis still waiting for an earlier packet at admission.
  private var admissionFloor = 0
  private var setupClock: RadioDeadline.SetupClock?

  // WT can send speech during its refusal window. Empty blocks mark turn ends.
  private struct Opening {
    let samples: [Int16]
    let repairs: [Range<Int>]
    let eligibleAt: Int
  }
  private var opening = [Opening]()
  private var openingSamples = 0
  var mediaClock: (() -> Int)?

  private func clearOpening() {
    opening.removeAll()
    openingSamples = 0
  }

  private func publishSpeech(_ samples: [Int16], _ repairs: [Range<Int>], _ eligible: Int, _ now: Int) {
    let age = max(now, mediaClock?() ?? now) - eligible
    guard (0..<LiveQueue.maxBacklogMS).contains(age) else { return }
    receive(samples, repairs, age)
  }

  private func deliver(_ samples: [Int16], _ repairs: [Range<Int>], _ now: Int, arrived: Int) {
    guard let gate = announceAt else {
      if samples.isEmpty { burstEnded() } else { publishSpeech(samples, repairs, max(admissionFloor, arrived), now) }
      return
    }
    // 1.6 s acceptance plus two 120 ms jitter windows at 8 kHz.
    let limit = 1840 * 8
    guard samples.count <= limit else { return }
    while opening.count >= 160 || openingSamples + samples.count > limit {
      openingSamples -= opening.removeFirst().samples.count
    }
    opening.append(Opening(samples: samples, repairs: repairs, eligibleAt: max(gate, arrived)))
    openingSamples += samples.count
  }

  private func publishOnline(_ now: Int) {
    // Web Transceiver can sleep during the rejection grace period after
    // ANSWER. Check at publication and exclude ACKs for pre-wake traffic.
    if setupClock?.slept() == true { requireRouteAck(after: now) }
    setupClock = nil
    online()
    // A callback can stall or cancel the remainder of the opening.
    while phase == .online, !opening.isEmpty {
      let entry = opening.removeFirst()
      openingSamples -= entry.samples.count
      if entry.samples.isEmpty {
        burstEnded()
      } else {
        publishSpeech(entry.samples, entry.repairs, entry.eligibleAt, now)
      }
    }
  }
  private(set) var responded = false
  private let node: IAXNode, call: String, local: Int
  private var remote = 0, out = 0, input = 0, start = 0, confirmedAt = 0, nextPing = 0,
    requestAt = 0
  private static let maxPending = 32
  private var pending = [Pending]()
  private var decodedAt: Int?
  private var speechUntil = 0
  private var token = false, muted = false, carrier = false, explicit = false, repeated = false,
    driven = false, negotiatedKey = false
  var transmitting: Bool { txTime != nil }
  private var txTime: Int?, repeatAt = 0
  // A batch of 20 ms frames can run ahead of the local clock. Keep
  // UNKEY ordered before a quick re-key or a separate handoff close.
  private var afterRelease = 0
  private var format: IAXFormat?
  private var audio = InternetVoice()
  var send: ([UInt8]) -> Void = { _ in }
  var receive: ([Int16], [Range<Int>], Int) -> Void = { _, _, _ in }
  var burstEnded: () -> Void = {}
  var online: () -> Void = {}
  var ended: (String) -> Void = { _ in }
  var lost: () -> Void = {}
  var activity: () -> Void = {}
  init(
    _ node: IAXNode, _ call: String, local: Int = Int.random(in: 1...32767),
    portalToken: String? = nil, registered: String? = nil
  ) {
    self.registered = registered
    self.portalToken = portalToken
    self.portal = portalToken != nil
    self.node = node
    self.call = call
    self.local = local
  }
  private var silentUntil: Int?
  func begin(_ now: Int, alternate: Bool = false) {
    guard phase == .idle else { return }
    if let registered {
      guard !portal, registered.wholeMatch(of: /[1-9][0-9]{3,6}/) != nil, node.user == "radio",
        node.ext != registered, node.password.isEmpty, node.context == "radio-secure"
      else {
        fail("Invalid registered node.")
        return
      }
    }
    guard registered == nil ? node.valid : node.validEndpoint,
      call.wholeMatch(of: /[A-Z0-9\/]{3,15}/) != nil
    else {
      fail("Check IAX Direct settings.")
      return
    }
    phase = .dialing
    setupClock = .init()
    start = now
    silentUntil = alternate ? now + 5000 : nil
    confirmedAt = now
    dial([], now)
  }
  private func dial(_ challenge: [UInt8], _ now: Int) {
    var data = ie(11, [0, 2]) + ie(1, Array(node.ext.utf8))
    data += ie(45, Array("DEC".utf8))
    if let registered {
      data += ie(2, Array(registered.utf8)) + ie(4, Array(call.utf8))
    } else if let portalToken {
      data += ie(2, Array(node.number.utf8)) + ie(4, Array((portalToken + "/" + call).utf8))
    } else {
      data += ie(2, [48]) + ie(4, Array(("0" + call).utf8))
    }
    data += ie(38, [0]) + ie(39, [0]) + ie(40, [0, 0]) + ie(6, Array(node.user.utf8))
    if !node.context.isEmpty { data += ie(5, Array(node.context.utf8)) }
    data += ie(9, be(4, 4)) + ie(8, be(14, 4)) + ie(54, challenge)
    reliable(6, 1, now - start, data, now)
  }
  private func frame(_ kind: UInt8, _ code: UInt8, _ ts: Int, _ seq: Int, _ data: [UInt8] = [])
    -> [UInt8]
  {
    var b = be(local | 32768) + be(remote) + be(ts, 4)
    b += [UInt8(seq), UInt8(input), kind, code]
    return b + data
  }
  private func reliable(_ kind: UInt8, _ code: UInt8, _ ts: Int, _ data: [UInt8], _ now: Int) {
    guard phase != .closed else { return }
    guard pending.count < Self.maxPending else {
      retireUnresponsivePeer(now)
      return
    }
    let b = frame(kind, code, ts, out, data)
    pending.append(Pending(sentAt: now, wire: b, due: now + 500))
    out = (out + 1) & 255
    send(b)
  }
  private func retransmit(_ i: Int) {
    var wire = pending[i].wire
    wire[2] |= 128
    wire[9] = UInt8(input)
    send(wire)
  }
  private func localFailure(_ reason: String, _ now: Int) {
    close(now)
    ended(reason)
  }
  private func fail(_ reason: String) {
    clearOpening()
    phase = .closed
    txTime = nil
    pending = []
    ended(reason)
  }
  private func timeout() {
    clearOpening()
    phase = .closed
    pending = []
    lost()
  }
  private func missing(_ now: Int) {
    guard now >= requestAt else { return }
    requestAt = now + 100
    send(frame(6, 18, now - start, input))
  }
  func accept(_ b: [UInt8], _ now: Int, queuedMS: Int = 0, beforeResume: Bool = false) {
    guard phase != .closed, phase != .idle, let f = IAXFrame(b) else { return }
    // Leave expiry to the scheduled timer so a queued hangup can still
    // end the call. Never renew, play voice or send VNAK after expiry.
    if controlExpired(now) {
      guard !f.mini, f.dst == local, f.src == remote,
        (f.kind == 6 && f.code == 10) || (f.out == input && (f.terminal || f.nodeDisconnect))
      else { return }
    }
    let arrival = max(start, now - queuedMS)
    let expiredMedia = beforeResume || queuedMS >= LiveQueue.maxBacklogMS
    // At the quiet edge only the exact next media timestamp may
    // complete the pending block. Rejected frames still expire normally.
    let atEdge = quietDue(now) && continuesTurn(f, now)
    if !atEdge { finishQuietTurn(now) }
    defer { if atEdge { finishQuietTurn(now) } }
    if f.mini {
      guard phase == .online, remote == f.src, f.data.count <= 960 else { return }
      if rxFormat == nil {
        early.removeAll { now - $0.1 > 100 }
        guard !expiredMedia && queuedMS <= 100 else { return }
        if early.count < 6 { early.append((f, arrival)) }
        missing(now)
      } else {
        voice(f, now, arrival: arrival, expired: expiredMedia)
      }
      return
    }
    guard f.dst == local, remote == 0 || remote == f.src else { return }
    // The timer owns setup expiry. An ACK at the deadline must not close
    // the call ahead of a queued refusal. Only an in-order terminal reply
    // can advance setup once the deadline has passed.
    if phase != .online && now - start >= 20000 && (!f.terminal || f.out != input) { return }
    if f.kind == 6 && f.code == 40 {
      guard !token, phase == .dialing, remote == 0, let v = f.fields()?[54], !v.isEmpty else {
        return
      }
      responded = true
      token = true
      pending = []
      out = 0
      input = 0
      dial(v, now)
      return
    }
    if remote == 0 {
      guard f.out == 0, (f.kind == 6 && [7, 8].contains(f.code)) || f.terminal else { return }
      remote = f.src
      responded = true
      portalToken = nil
    }
    if f.kind == 6 && f.code == 10 {
      fail("IAX call no longer exists.")
      return
    }
    // Only credit the time the reply actually reached the socket. Keep
    // retry deadlines, media and terminal handling on the current clock.
    if let first = pending.first {
      let count = (f.input - Int(first.wire[8])) & 255
      if count > 0 && count <= pending.count {
        // Retries share the original sequence number. Only the newest
        // covered frame can prove the ACK belongs to a recent exchange.
        let sentAt = pending[count - 1].sentAt
        let recent = arrival >= sentAt && now - sentAt < Self.controlWindow
        pending.removeFirst(count)
        if recent, let boundary = pathReturn, sentAt > boundary { pathReturn = nil }
        if recent || phase != .online {
          confirmedAt = max(confirmedAt, arrival)
        } else {
          nextPing = min(nextPing, now)
        }
      }
    }
    if f.kind == 6 && f.code == 4 { return }
    if f.kind == 6 && f.code == 18 {
      guard pending.first?.wire[8] == UInt8(f.input) else { return }
      for i in pending.indices where !pending[i].requested && now < pending[i].due {
        pending[i].requested = true
        retransmit(i)
      }
      return
    }
    let delta = (f.out - input) & 255
    if delta > 0 && delta < 128 {
      missing(now)
      return
    }
    if delta == 0 {
      input = (input + 1) & 255
      requestAt = 0
    }
    send(frame(6, 4, f.ts, f.input))
    guard delta == 0 else { return }
    if f.terminal {
      fail(
        phase == .online && announceAt == nil ? "IAX call ended." : "IAX node declined the call.")
      return
    }
    if f.kind == 6 {
      switch f.code {
      case 2, 11: reliable(6, f.code == 2 ? 3 : 12, f.ts, [], now)
      case 8:
        guard registered == nil else {
          localFailure("This node requires another access method.", now)
          return
        }
        guard phase == .dialing, let fields = f.fields(), let modes = fields[14], modes.count == 2,
          modes[1] & 2 != 0, let salt = fields[15], !salt.isEmpty
        else {
          localFailure("IAX requires MD5 challenge authentication.", now)
          return
        }
        let hash = Insecure.MD5.hash(data: Data(salt + Array(node.password.utf8)))
        let hex = hash.map { String(format: "%02x", $0) }.joined()
        phase = .auth
        reliable(6, 9, now - start, ie(16, Array(hex.utf8)), now)
      case 7:
        guard phase == .dialing || phase == .auth, let codec = f.negotiated() else {
          localFailure("Unsupported IAX voice format.", now)
          return
        }
        format = codec
        phase = .accepted
      case 28, 29:
        muted = f.code == 28
        if muted { release(now) }
      default: break
      }
      return
    }
    if f.kind == 4 && f.code == 4 && phase == .accepted {
      phase = .online
      // ANSWER establishes the initial window. From here, only an advancing
      // cumulative ACK proves that the node still receives our packets.
      // Incoming key, text and audio continue to work on a one-way path.
      confirmedAt = arrival
      nextPing = arrival + 10000
      if registered != nil {
        driven = true
        reliable(7, 0, now - start, Array("!NEWKEY1!".utf8) + [0], now)
        guard phase == .online else { return }
      }
      if portal {
        admissionFloor = now + 1600
        announceAt = admissionFloor
      } else { publishOnline(now) }
      return
    }
    guard phase == .online else { return }
    if f.kind == 4 && [12, 13].contains(f.code) {
      if f.code == 12 {
        if closing { drain(now, force: true) }
        let opening = !carrier
        if opening {
          if quietUntil != nil {
            drain(now, force: true)
            endBurst(now)
          }
          quietFloor = nil
          expected = nil
          keyedActivity = .now
          carrierUntil = now + 10000
          carrierCheck = carrierUntil
        }
        carrier = true
        explicit = true
        release(now)
        guard phase == .online else { return }
        activity()
        // A KEY refresh can overtake earlier speech in the same burst.
        // Keep the opening timestamp while playout is active.
        if opening {
          keyTime = f.ts
          beginReply(f.ts, now)
        } else if audioFinished {
          // After keyed silence, old overlapping tails must not restart
          // playback or extend the stalled-carrier deadline.
          keyTime = max(keyTime ?? 0, f.ts)
        }
      } else {
        if carrier && !waiting.isEmpty {
          closing = true
          drain(now)
        } else {
          endBurst(now)
        }
      }
    } else if f.kind == 7 && f.code == 0 {
      var msg = String(decoding: f.data, as: UTF8.self)
      if msg.last == "\0" { msg.removeLast() }
      if f.nodeDisconnect {
        fail("AllStarLink node disconnected.")
        return
      }
      switch msg {
      case "!IAXKEY!" where !negotiatedKey:
        negotiatedKey = true
        msg += " 1 1 0 0"
      case "!NEWKEY1!" where !repeated && !driven && txTime == nil: driven = true
      case "!NEWKEY!" where !repeated && !driven && txTime == nil: repeated = true
      default: return
      }
      reliable(7, 0, now - start, Array(msg.utf8) + [0], now)
    } else if f.kind == 2 {
      voice(f, now, arrival: arrival, expired: expiredMedia)
      if rxFormat != nil {
        for (mini, t) in early where now - t <= 100 { voice(mini, now, arrival: t) }
        early = []
      }
    }
  }
  func skipBufferedSpeech(_ now: Int) {
    clearOpening()
    // Minis without an identified codec cannot safely cross a pause.
    // Advance confirmed timestamps and formats through the jitter queue,
    // then clear partial PCM, loss repair samples and GSM prediction.
    decodedAt = nil
    speechUntil = 0
    early.removeAll()
    idle.removeAll()
    pcm.removeAll()
    drain(now, force: true, discard: true)
    previousVoice = []
    repairRanges = []
    audio = InternetVoice()
  }
  // A node can ACK every PING while leaving KEY asserted forever.
  // Only decoded audio extends the guard. Keep the scheduled check
  // stable between ticks instead of moving a timer on every packet.
  private var carrierCheck: Int?
  // A KEY may precede decoded PCM. Track only a new key or genuine
  // decoded speech, independently of the ten-second carrier watchdog.
  private(set) var keyedActivity: ContinuousClock.Instant?
  static let keyedIdleMS = 1500
  private var carrierUntil = 0
  var stalled: () -> Void = {}
  // Voice-driven nodes may never send KEY or UNKEY. Finish their partial
  // audio on the same quiet interval used on Android. Preserve a timestamp
  // floor so late minis cannot reopen a turn after its jitter queue resets.
  private var quietUntil: Int?
  private var quietFloor: Int?
  private func controlExpired(_ now: Int) -> Bool {
    phase == .online && now - confirmedAt >= 30000
  }
  func yieldToQueuedReply(_ now: Int) -> Bool {
    switch phase {
    case .idle, .closed: return false
    case .dialing, .auth, .accepted: return true
    case .online: return announceAt != nil || quietDue(now) || controlExpired(now)
    }
  }
  private func quietDue(_ now: Int) -> Bool {
    guard let due = quietUntil else { return false }
    return now >= due && waiting.isEmpty
  }
  private func continuesTurn(_ frame: IAXFrame, _ now: Int) -> Bool {
    guard let due = quietUntil, now - due <= 20, let expected,
      phase == .online, frame.src == remote, frame.kind == 2 else { return false }
    return frame.mini ? frame.ts == (expected & 0xffff) : frame.dst == local && frame.ts == expected
  }
  private func finishQuietTurn(_ now: Int) {
    guard let due = quietUntil, now >= due, waiting.isEmpty else { return }
    if carrier {
      // Finish the audio only. Keep KEY, the media clock and the hard
      // stall deadline intact until UNKEY or a fresh connection.
      if let decodedAt, now < decodedAt + Self.keyedIdleMS {
        quietUntil = decodedAt + Self.keyedIdleMS
      } else {
        finishAudio(now)
      }
      return
    }
    quietFloor = expected
    endBurst(now)
  }
  private var closing = false
  private var audioFinished = false
  private func finishAudio(_ now: Int) {
    keyedActivity = nil
    quietUntil = nil
    decodedAt = nil
    if !pcm.isEmpty && txTime == nil && now < pcmExpires {
      deliver(pcm + Array(repeating: 0, count: 160 - pcm.count), repairRanges, now, arrived: pcmExpires - LiveQueue.maxBacklogMS)
    }
    pcm.removeAll()
    previousVoice = []
    repairRanges = []
    if !audioFinished {
      audioFinished = true
      deliver([], [], now, arrived: now)
    }
  }
  private func endBurst(_ now: Int) {
    closing = false
    carrier = false
    carrierCheck = nil
    expected = nil
    keyTime = nil
    finishAudio(now)
    audioFinished = false
  }
  private var rxFormat: IAXFormat?, lastTime: Int?, expected: Int?, keyTime: Int?
  // A full frame can arrive after newer mini frames have already played.
  // Its format still governs future minis, but its audio must stay retired.
  private var formatTime = -1
  private var lastMediaArrival: Int?
  private func lateFormat(_ frame: IAXFrame, at stamp: Int) {
    guard !frame.mini, stamp > formatTime, stamp >= (keyTime ?? 0),
      let codec = IAXFormat(rawValue: frame.code),
      codec != .gsm || InternetVoice.frames(frame.data) != nil
    else { return }
    rxFormat = codec
    formatTime = stamp
  }
  private var early = [(IAXFrame, Int)]()
  private var waiting = [Int: (frame: IAXFrame, arrived: Int, expired: Bool)]()
  private var pcm = [Int16]()
  // A partial output frame may straddle packets. Keep the earliest
  // expiry of its contributors, including any synthesized samples.
  private var pcmExpires = 0
  private var previousExpires = 0
  private var previousVoice = [Int16]()
  private var repairRanges = [Range<Int>]()
  private func appendVoice(_ samples: ArraySlice<Int16>, repair: Bool, expires: Int, now: Int) {
    var rest = samples
    while !rest.isEmpty {
      let n = min(160 - pcm.count, rest.count)
      // Timestamp holes can start and finish within the same frame.
      // Mark only generated samples, leaving real speech on either side.
      if repair { repairRanges.append(pcm.count..<(pcm.count + n)) }
      pcmExpires = pcm.isEmpty ? expires : min(pcmExpires, expires)
      pcm.append(contentsOf: rest.prefix(n))
      rest = rest.dropFirst(n)
      if pcm.count == 160 {
        let frame = pcm, repaired = repairRanges
        pcm = []
        repairRanges = []
        deliver(frame, repaired, now, arrived: pcmExpires - LiveQueue.maxBacklogMS)
      }
    }
  }
  // With explicit carrier signalling, UDP minis can overtake KEY. Keep
  // them compressed, without extending a turn, delaying PTT or adding a
  // timer. KEY provides the full clock even after several 16-bit wraps.
  private var idle = [(frame: IAXFrame, arrival: Int)]()
  private func consumeIdle(_ frame: IAXFrame) {
    // G.711 is stateless. GSM prediction still advances during silence.
    if rxFormat == .gsm { _ = audio.decode(frame.data, as: .gsm) }
  }
  private func holdIdle(_ f: IAXFrame, _ now: Int) {
    while let first = idle.first, now - first.arrival > 85 {
      consumeIdle(idle.removeFirst().frame)
    }
    guard !idle.contains(where: { $0.frame.ts == f.ts }) else { return }
    if idle.count == 12 { consumeIdle(idle.removeFirst().frame) }
    idle.append((f, now))
  }
  private func beginReply(_ stamp: Int, _ now: Int) {
    let held = idle
    idle.removeAll()
    func offset(_ frame: IAXFrame) -> Int { Int(Int16(truncatingIfNeeded: frame.ts - stamp)) }
    for item in held.sorted(by: { offset($0.frame) < offset($1.frame) }) {
      let delta = offset(item.frame)
      guard now - item.arrival <= 85, (0...85).contains(delta) else {
        if delta < 0 { consumeIdle(item.frame) }
        continue
      }
      voice(item.frame, now, arrival: item.arrival)
    }
  }
  private func voice(_ f: IAXFrame, _ now: Int, arrival: Int? = nil, expired: Bool = false) {
    guard !f.data.isEmpty, f.data.count <= 960,
      let codec = f.mini ? rxFormat : IAXFormat(rawValue: f.code)
    else { return }
    let anchor = max(keyTime ?? 0, lastTime ?? 0)
    var ts = f.mini ? anchor + Int(Int16(truncatingIfNeeded: f.ts - anchor)) : f.ts
    // A signed 16-bit delta is ambiguous after 32.768 seconds. Between
    // turns only, accept a later cycle when the two clocks agree within
    // two seconds. A full KEY timestamp always takes precedence.
    if f.mini, expected == nil, keyTime == nil, !explicit || driven,
      let lastMediaArrival, let lastTime, now - lastMediaArrival >= 30000 {
      let projected = lastTime + (now - lastMediaArrival)
      let skew = Int(Int16(truncatingIfNeeded: f.ts - projected))
      if abs(skew) <= 2000 { ts = projected + skew }
    }
    if explicit && !driven && txTime == nil {
      if f.mini && (!carrier || (closing && ts > (waiting.keys.max() ?? -1))) {
        if !expired { holdIdle(f, arrival ?? now) }
        return
      }
      if !carrier && !f.mini {
        let older = idle.filter { Int16(truncatingIfNeeded: $0.frame.ts - ts) < 0 }
        idle.removeAll { Int16(truncatingIfNeeded: $0.frame.ts - ts) <= 0 }
        for item in older { consumeIdle(item.frame) }
        if codec == .gsm && InternetVoice.frames(f.data) == nil { return }
        guard ts > formatTime else { return }
        rxFormat = codec
        formatTime = ts
        lastTime = max(lastTime ?? 0, ts)
        consumeIdle(f)
        return
      }
    }
    guard ts >= 0, ts >= (quietFloor ?? 0) - 2 else { return }
    if let keyTime, f.mini && ts < keyTime { return }
    // A mini overtaking a codec change might be G.711 even if the
    // previous burst used GSM. Confirm its codec at playout.
    let needsFormat = codec == .gsm && InternetVoice.frames(f.data) == nil
    if needsFormat {
      guard f.mini, f.data.count % 160 == 0, let anchor = expected ?? keyTime,
        ts > anchor, ts - anchor <= 85
      else { return }
    }
    if let old = waiting[ts], f.mini || !old.frame.mini { return }
    if closing, let end = waiting.keys.max(), ts > end { return }
    if let expected, ts < expected - 2 {
      // An overlapping packet may still carry new speech beyond the
      // playback cursor. Use the same trim as queued audio, without
      // crossing a KEY or interpreting an old mini with a newer codec.
      let samples = codec == .gsm ? (InternetVoice.frames(f.data)?.count ?? 0) / 33 * 160 : f.data.count
      if ts < max(formatTime, keyTime ?? 0) || samples <= (expected - ts) * 8 {
        lateFormat(f, at: ts)
        return
      }
    }
    // After a new key, a mini may overtake the full frame specifying
    // this burst's codec. Reorder only within the normal jitter window.
    if expected == nil {
      if f.mini, let keyTime, keyTime > (lastTime ?? -1), ts - keyTime <= 85 {
        expected = keyTime
      } else {
        expected = ts
      }
    }
    if !f.mini && rxFormat == nil { rxFormat = codec }
    if ts > (lastTime ?? -1) {
      lastTime = ts
      lastMediaArrival = arrival ?? now
    }
    // Mini frames carry only the sender and timestamp. They can play
    // during one-way loss but cannot establish a working return path.
    // An authoritative full frame can replace a mini without extending
    // its deadline. The oldest outstanding arrival bounds the whole gap.
    let prior = waiting[ts]
    let arrived = min(prior?.arrived ?? now, arrival ?? now)
    waiting[ts] = (f, arrived, expired || prior?.expired == true)
    drain(now, force: waiting.count >= 12)
  }
  private var voiceDeadline: Int? { waiting.values.lazy.map { $0.arrived + 85 }.min() }
  private func drain(_ now: Int, force: Bool = false, discard: Bool = false) {
    while let t = waiting.keys.min(), let (f, arrived, expired) = waiting[t], let next = expected {
      let gap = t - next
      if gap > 2 && !force && now < (voiceDeadline ?? .max) { break }
      waiting[t] = nil
      // A multi-block packet can fill the hole and cover another queued
      // frame. Never replay covered samples or roll back the media clock.
      let overlap = gap < -2 ? -gap * 8 : 0
      guard let codec = f.mini ? rxFormat : IAXFormat(rawValue: f.code) else { continue }
      var payload = f.data
      var trim = overlap
      if overlap > 0 {
        // Skip whole duplicate frames before touching the GSM predictor.
        if codec == .gsm {
          guard let frames = InternetVoice.frames(payload) else { continue }
          payload = Array(frames.dropFirst((overlap / 160) * 33))
          trim %= 160
        }
        if payload.isEmpty || (codec != .gsm && trim >= payload.count) {
          lateFormat(f, at: t)
          continue
        }
      }
      guard let block = audio.decode(payload, as: codec) else { continue }
      if !f.mini {
        rxFormat = codec
        formatTime = t
      }
      expected = max(next, t + max(1, (overlap - trim + block.count) / 8))
      // Keep reliable ACKs, the codec and the playout cursor even if
      // the socket or the reorder queue outlived the listening window.
      if discard || expired || now - arrived >= LiveQueue.maxBacklogMS {
        pcm.removeAll()
        previousVoice.removeAll()
        repairRanges.removeAll()
        decodedAt = nil
        speechUntil = 0
        continue
      }
      guard txTime == nil && (driven || carrier || (!explicit && !repeated)) else { continue }
      // Give an ongoing reply a chance to finish after a missed PING.
      // Only newly decoded speech counts, never filler or duplicate minis.
      if let decodedAt, now - decodedAt <= 320 { speechUntil = now + 700 }
      decodedAt = now
      audioFinished = false
      if carrier {
        keyedActivity = .now
        carrierUntil = now + 10000
        // Avoid rescheduling the timer on every voice packet.
        if quietUntil == nil { quietUntil = now + Self.keyedIdleMS }
      } else {
        quietUntil = now + 400
      }
      activity()
      let speech = block.dropFirst(trim)
      if !pcm.isEmpty && now >= pcmExpires {
        pcm.removeAll()
        repairRanges.removeAll()
      }
      let expires = arrived + LiveQueue.maxBacklogMS
      if gap >= 5, gap <= 200, previousVoice.isEmpty || now < previousExpires, let next = speech.first {
        let fill = RadioPlayback.iaxGap(previous: previousVoice, next: next, milliseconds: gap)
        appendVoice(fill[...], repair: true, expires: previousVoice.isEmpty ? expires : min(previousExpires, expires), now: now)
      }
      previousExpires = expires
      previousVoice = speech.count <= 160 && trim == 0 ? block : Array(speech.suffix(160))
      if pcm.isEmpty && trim == 0 && block.count == 160 {
        deliver(block, [], now, arrived: arrived)
      } else {
        appendVoice(speech, repair: false, expires: expires, now: now)
      }
    }
    if closing && waiting.isEmpty { endBurst(now) }
  }
  var nextWake: Int {
    var due = phase == .online ? min(nextPing, confirmedAt + 30000) : start + 20000
    if !responded, let silentUntil { due = min(due, silentUntil) }
    if let announceAt { due = min(due, announceAt) }
    if let t = pending.map({ $0.due }).min() { due = min(due, t) }
    if let carrierCheck { due = min(due, carrierCheck) }
    if let quietUntil, waiting.isEmpty { due = min(due, quietUntil) }
    if let deadline = voiceDeadline { due = min(due, deadline) }
    if let t = early.first?.1 { due = min(due, t + 101) }
    return due
  }
  private func retireUnresponsivePeer(_ now: Int) {
    // Return traffic may be lost while the node still receives our frames.
    // Drain teardown once on the old socket, without waiting for another ACK.
    // A challenge or acceptance assigns the node's call number before
    // ANSWER. Retire that call too, leaving silent routes free to rotate.
    guard remote != 0 else { timeout(); return }
    close(now)
    stalled()
  }
  func tick(_ now: Int) {
    guard phase != .closed, phase != .idle else { return }
    // NEW at 0, 500, 1500 and 3500 ms. CALLTOKEN, authentication,
    // acceptance and explicit refusals all take precedence over fallback.
    if !responded, let silentUntil, now >= silentUntil {
      timeout()
      return
    }
    if (phase != .online && now - start >= 20000) || controlExpired(now) {
      retireUnresponsivePeer(now)
      return
    }
    if let time = announceAt, now >= time {
      announceAt = nil
      publishOnline(now)
    }
    drain(now)
    finishQuietTurn(now)
    if let check = carrierCheck, now >= check {
      if now >= carrierUntil {
        // A missing UNKEY never grants transmit permission. End this
        // call and require a complete new handshake on a fresh socket.
        close(now)
        stalled()
        return
      }
      carrierCheck = carrierUntil
    }
    early.removeAll { now - $0.1 > 100 }
    for i in pending.indices where now >= pending[i].due {
      guard pending[i].retries < 4 else {
        // Keep the outstanding sequence available for a late cumulative
        // ACK. No further probe sends, no renewal of PTT eligibility, and
        // no extension of the 30 s hard deadline or other reliable frames.
        if phase == .online, pending[i].wire[10] == 6, pending[i].wire[11] == 2,
          speechUntil > now
        {
          pending[i].requested = true
          pending[i].due = min(speechUntil, confirmedAt + 30000)
          continue
        }
        retireUnresponsivePeer(now)
        return
      }
      pending[i].retries += 1
      pending[i].requested = false
      pending[i].due = now + min(4000, 500 << pending[i].retries)
      retransmit(i)
    }
    if phase == .online && now >= nextPing {
      nextPing = now + 10000
      if !pending.contains(where: { $0.wire[10] == 6 && $0.wire[11] == 2 }) {
        reliable(6, 2, now - start, [], now)
      }
    }
  }
  // A cumulative ACK may retire older frames while the path is missing.
  // Keep those liveness updates separate from permission for a new press.
  private var pathReturn: Int?
  var awaitingRouteAck: Bool { pathReturn != nil }
  func requireRouteAck(after now: Int) { pathReturn = now }
  private static let controlWindow = 15000
  var freshUntil: Int { confirmedAt + Self.controlWindow }
  func canKey(_ now: Int) -> Bool {
    phase == .online && announceAt == nil && !carrier && !muted && waiting.isEmpty && early.isEmpty
      && (!awaitingRouteAck || transmitting) && now < freshUntil
  }
  func transmit(_ pcm: [Int16], _ now: Int) {
    guard canKey(now), pcm.count == 160, let format, let speech = audio.encode(pcm, as: format)
    else { return }
    var ts = max(now - start, afterRelease)
    if let previous = txTime {
      ts = max(ts, previous + 20)
      if repeated && now >= repeatAt {
        reliable(4, 12, ts, [], now)
        repeatAt = now + 2000
      }
    } else {
      // Admit the initial KEY and full voice frame together. Never key
      // the node if the first audio frame cannot enter the retry window.
      if !driven {
        guard pending.count <= Self.maxPending - 2 else {
          retireUnresponsivePeer(now)
          return
        }
        reliable(4, 12, ts, [], now)
      }
      repeatAt = now + 2000
    }
    guard phase == .online else { return }
    if txTime == nil || ts >> 15 != txTime! >> 15 {
      reliable(2, UInt8(format.rawValue), ts, speech, now)
    } else {
      send(be(local) + be(ts) + speech)
    }
    if phase == .online { txTime = ts }
  }
  private func releaseStamp(_ now: Int) -> Int? {
    guard let ts = txTime else { return nil }
    txTime = nil
    let stamp = max(now - start, ts + 1)
    afterRelease = stamp + 1
    return stamp
  }
  func release(_ now: Int) {
    guard transmitting else { return }
    guard pending.count < Self.maxPending else {
      retireUnresponsivePeer(now)
      return
    }
    if let stamp = releaseStamp(now) { reliable(4, 13, stamp, [], now) }
  }
  func close(_ now: Int) {
    guard phase != .closed else { return }
    // Final controls leave on the old socket without reserving retry
    // slots. Mark closed first so teardown cannot trigger another retry.
    clearOpening()
    phase = .closed
    pending = []
    guard remote != 0 else { txTime = nil; return }
    if let stamp = releaseStamp(now) {
      send(frame(4, 13, stamp, out))
      out = (out + 1) & 255
    }
    send(frame(6, 5, max(now - start, afterRelease), out, ie(42, [16])))
  }
}
#if targetEnvironment(simulator) || OFFLINE_IAX
  extension IAXCall {
    func checkSilentRoute() {
      let rejected: [([UInt8], String)] = [
        ([8, 14, 2, 0, 1, 15, 1, 99], "IAX requires MD5 challenge authentication."),
        ([7, 9, 4, 0, 0, 0, 16], "Unsupported IAX voice format.")
      ]
      for (reply, reason) in rejected {
        let test = IAXCall(node, call, local: 41)
        var commands = [UInt8](), errors = [String]()
        test.send = { commands.append($0[11]) }
        test.ended = { errors.append($0) }
        test.lost = { preconditionFailure("Negotiation failure reported as a timeout") }
        test.begin(0, alternate: true)
        test.accept([128, 123, 0, 41, 0, 0, 0, 0, 0, 1, 6] + reply, 10)
        test.close(11)
        test.tick(30000)
        precondition(commands == [1, 4, 5] && errors == [reason] && !test.canKey(30000))
      }
      for delay in [20000, 20001, 30000] {
        for decline in [false, true] {
          let test = IAXCall(node, call, local: 41)
          var commands = [UInt8](), losses = 0, refusals = 0
          test.send = { commands.append($0[11]) }
          test.lost = { losses += 1 }
          test.ended = { _ in refusals += 1 }
          test.begin(0, alternate: true)
          precondition(test.yieldToQueuedReply(delay))
          let head: [UInt8] = [128, 123, 0, 41, 0, 0, 0, 0]
          test.accept(head + [0, 1, 6, 4], delay) // ACK
          test.accept(head + [0, 1, 6, 40, 54, 1, 99], delay) // late token
          test.accept(head + [0, 1, 6, 8, 14, 2, 0, 2, 15, 1, 99], delay) // challenge
          test.accept(head + [1, 1, 6, 6], delay) // wrong sequence
          precondition(commands == [1] && losses == 0 && refusals == 0)
          if decline { test.accept(head + [0, 1, 6, 6], delay) }
          test.tick(delay)
          test.tick(delay + 1)
          precondition(commands == (decline ? [1, 4] : [1]))
          precondition(losses == (decline ? 0 : 1) && refusals == (decline ? 1 : 0))
          precondition(!test.yieldToQueuedReply(delay) && !test.canKey(delay))
        }
      }
      for alternate in [false, true] {
        for response in ["none", "wrong", "token", "refusal"] {
          let test = IAXCall(node, call, local: 41)
          var sends = 0, losses = 0, refusals = 0
          test.send = { if $0[10] == 6 && $0[11] == 1 { sends += 1 } }
          test.lost = { losses += 1 }
          test.ended = { _ in refusals += 1 }
          test.begin(100, alternate: alternate)
          for t in [600, 1600, 3600] { test.tick(t) }
          precondition(sends == 4 && test.nextWake == (alternate ? 5100 : 7600))
          let head: [UInt8] = [128, 123, 0, response == "wrong" ? 42 : 41, 0, 0, 0, 0, 0, 0, 6]
          if response == "token" || response == "wrong" {
            test.accept(head + [40, 54, 1, 99], 5099)
          } else if response == "refusal" {
            test.accept(head + [6], 5099)
          }
          test.tick(5100)
          test.tick(5101)
          let silent = response == "none" || response == "wrong"
          precondition(losses == (alternate && silent ? 1 : 0))
          precondition(refusals == (response == "refusal" ? 1 : 0))
          if response == "token" { precondition(test.responded && sends == 5 && test.nextWake == 5599) }
          if !alternate && silent {
            test.tick(7600)
            test.tick(11600)
            precondition(losses == 1 && sends == 5)
          }
        }
      }
    }
    private func checkQueuedSpeech() {
      let u = IAXFormat.muLaw, a = IAXFormat.aLaw
      let peer = IAXCall(node, call, local: 41)
      peer.phase = .online
      peer.remote = 123
      peer.nextPing = 10000
      var blocks = [Int16](), acks = 0, activity = 0, ages = [Int]()
      peer.receive = { samples, repairs, age in
        ages.append(age)
        precondition(repairs.isEmpty)
        blocks.append(samples[0])
      }
      peer.activity = { activity += 1 }
      peer.send = { frame in
        precondition(frame[10] == 6 && frame[11] == 4)
        acks += 1
      }
      func mini(_ ts: Int, _ codec: IAXFormat) -> Bytes {
        be(123) + be(ts) + Array(repeating: codec.pack(1500), count: 160)
      }
      func full(_ ts: Int, _ seq: UInt8, _ codec: IAXFormat) -> Bytes {
        let header: Bytes = [128, 123, 0, 41] + be(ts, 4) + [seq, 0, 2, UInt8(codec.rawValue)]
        return header + Array(repeating: codec.pack(800), count: 160)
      }
      peer.accept(mini(80, u), 1300, queuedMS: 1200)
      precondition(peer.early.isEmpty)
      peer.accept(full(100, 0, u), 1320, queuedMS: 1200)
      peer.accept(mini(120, u), 1321, queuedMS: 1199)
      precondition(acks == 1 && blocks == [u.unpack(u.pack(1500))] && ages == [1199])
      peer.skipBufferedSpeech(1340)
      // The format changes while the phone call owns the audio session.
      peer.accept(full(140, 1, a), 1341, queuedMS: 10, beforeResume: true)
      peer.accept(mini(160, a), 1342, queuedMS: 5, beforeResume: true)
      precondition(acks == 2 && blocks.count == 1 && activity == 1)
      peer.accept(mini(180, a), 1350)
      precondition(blocks.last == a.unpack(a.pack(1500)) && activity == 2)
      // Timer delayed while a gap was still waiting for a missing packet.
      peer.accept(mini(220, a), 1390)
      precondition(!peer.waiting.isEmpty)
      peer.tick(2600)
      precondition(peer.waiting.isEmpty && blocks.count == 2 && activity == 2)
      peer.accept(mini(240, a), 2610)
      precondition(blocks.count == 3 && activity == 3 && acks == 2)
    }
    func checkQuietTurns() {
      for delay in [0, 1199, 1200, 1201, 5000] {
        for stall in ["timer", "online", "first", "skip", "decline"] {
          let test = IAXCall(node, call, local: 41, portalToken: "fixture")
          test.phase = .accepted
          test.remote = 123
          var clock = 1700, events = [String](), fresh = false
          test.mediaClock = { clock }
          test.online = {
            events.append("online")
            if stall == "online" { clock += delay }
          }
          test.receive = { samples, repairs, age in
            precondition(age == (fresh ? 0 : clock - 1700))
            events.append(repairs.isEmpty ? "speech" : "repair")
            if stall == "first" { clock = 1700 + delay }
          }
          test.burstEnded = { events.append("end") }
          test.accept([128,123,0,41,0,0,0,1,0,0,4,4], 100)
          test.carrier = true
          test.rxFormat = .muLaw
          test.accept(be(123) + be(100) + Bytes(repeating: 25, count: 160), 110)
          test.accept(be(123) + be(140) + Bytes(repeating: 60, count: 160), 150)
          test.tick(290)
          test.endBurst(300)
          precondition(events.isEmpty && test.opening.count == 4)
          if stall == "decline" {
            test.fail("declined")
            test.tick(clock)
            precondition(test.opening.isEmpty && events.isEmpty)
            continue
          }
          if stall == "skip" { test.skipBufferedSpeech(400) }
          if stall == "timer" { clock += delay }
          test.tick(clock)
          var expected = ["online"]
          if stall != "skip" {
            if delay < 1200 { expected += ["speech", "repair", "speech"] }
            else if stall == "first" { expected.append("speech") }
            expected.append("end")
          }
          precondition(events == expected && test.openingSamples == 0)
          fresh = true
          test.deliver([1], [], clock + 1, arrived: clock + 1)
          precondition(events == expected + ["speech"])
        }
      }
      print("PASS WT greeting, refusal, skip, repairs and callback stalls")
      do {
        let test = IAXCall(node, call, local: 41)
        test.phase = .online
        test.remote = 123
        test.nextPing = 10000
        test.rxFormat = .muLaw
        var ages = [Int]()
        test.receive = { _, _, age in ages.append(age) }
        let half = Array(repeating: IAXFormat.muLaw.pack(1000), count: 80)
        test.accept(be(123) + be(100) + half, 100)
        test.accept(be(123) + be(120) + half + half, 120)
        test.accept(be(123) + be(110) + half, 140)
        precondition(ages == [40, 20])
        let initial = LiveQueue().startup(target: 960, at: 0, age: Double(ages[0]) / 1000)
        precondition(initial.padding == 640)
        test.accept(be(123) + be(140) + half, 150)
        test.endBurst(165)
        precondition(ages == [40, 20, 15])
        print("PASS IAX partial, reordered and padded blocks retain age through startup")
      }
      checkQueuedSpeech()
      for age in [1199, 1200, 1201] {
        for gap in [false, true] {
          let test = IAXCall(node, call)
          test.phase = .online
          test.remote = 123
          test.carrier = true
          test.rxFormat = .muLaw
          var frames = [[Int16]]()
          test.receive = { samples, _, _ in frames.append(samples) }
          test.accept(be(123) + be(100) + Bytes(repeating: 25, count: gap ? 160 : 80), 100)
          test.accept(be(123) + be(gap ? 140 : 110) + Bytes(repeating: 60, count: 160), 120)
          if gap {
            test.tick(100 + age)
            precondition(frames.count == (age < 1200 ? 3 : 2))
          } else {
            precondition(frames.count == 1)
            test.endBurst(120 + age)
            precondition(frames.count == (age < 1200 ? 2 : 1))
          }
          precondition(frames.last!.contains(IAXFormat.muLaw.unpack(60)))
        }
      }
      for sent in [25, 99, 100] {
        let peer = IAXCall(node, call, local: 41)
        peer.phase = .online
        peer.remote = 123
        peer.reliable(6, 2, sent, [], sent)
        peer.requireRouteAck(after: 100)
        func ack(_ now: Int) {
          peer.accept([128, 123, 0, 41, 0, 0, 0, 0, 0, UInt8(peer.out), 6, 4], now)
        }
        ack(110)
        precondition(peer.pending.isEmpty && peer.confirmedAt == 110 && !peer.canKey(110))
        peer.reliable(6, 2, 120, [], 120)
        peer.requireRouteAck(after: 125)
        ack(130)
        precondition(!peer.canKey(130))
        peer.reliable(6, 2, 140, [], 140)
        ack(150)
        precondition(peer.canKey(150))
      }
      // Voice-driven gateways may resume with only a low 16-bit time.
      for gap in [32768, 40000, 65300, 66000, 120000, 180000] {
        let test = IAXCall(node, call, local: 41)
        test.phase = .online
        test.remote = 123
        test.rxFormat = .muLaw
        var blocks = 0
        test.receive = { _, _, _ in blocks += 1 }
        let data = Array(repeating: IAXFormat.muLaw.pack(1000), count: 160)
        test.accept(be(123) + be(100) + data, 100)
        // Voice is quiet, but the node must still acknowledge our probes.
        // Keep the media timer delayed to exercise the arrival path.
        for t in stride(from: 10000, to: gap, by: 10000) {
          test.reliable(6, 2, t, [], t)
          let ack: Bytes = [128, 123, 0, 41, 0, 0, 0, 0, 0, UInt8(test.out), 6, 4]
          test.accept(ack, t + 1)
          precondition(test.confirmedAt == t + 1)
        }
        if gap == 40000 {
          test.accept(be(123) + be(80) + data, gap)
          precondition(blocks == 1 && test.lastTime == 100)
        }
        test.accept(be(123) + be(100 + gap) + data, 100 + gap)
        precondition(blocks == 2 && test.expected == 120 + gap, "lost IAX reply after silence")
        test.accept(be(123) + be(100 + gap) + data, 105 + gap)
        precondition(blocks == 2)
      }
      // Two 10 ms halves on either side of a delayed receive callback.
      for keyed in [false, true] {
        for full in [false, true] {
          for delay in [0, 1, 20, 21] {
            let test = IAXCall(node, call)
            test.phase = .online
            test.remote = 123
            test.nextPing = 10000
            test.rxFormat = .muLaw
            var blocks = [[Int16]](), ends = 0
            test.receive = { pcm, _, _ in blocks.append(pcm) }
            test.burstEnded = { ends += 1 }
            if keyed {
              test.accept(be(32768 + 123) + be(test.local) + be(65530, 4) + [0, 0, 4, 12], 1)
            }
            let half = Array(repeating: IAXFormat.muLaw.pack(1000), count: 80)
            test.lastTime = 65510
            test.accept(be(123) + be(65530) + half, 10)
            let due = 10 + (keyed ? Self.keyedIdleMS : 400)
            let header = full
              ? be(32768 + 123) + be(test.local) + be(65540, 4) + [UInt8(keyed ? 1 : 0), 0, 2, 4]
              : be(123) + be(65540)
            test.accept(header + half, due + delay)
            test.tick(due + delay)
            if keyed {
              // The first half already exceeded 1.2 s. Only the new
              // half may be flushed on UNKEY, with silence for padding.
              precondition(blocks.isEmpty && ends == (delay <= 20 ? 0 : 1))
              test.endBurst(due + delay + 1)
              precondition(blocks.count == 1 && blocks[0].prefix(80).allSatisfy { $0 != 0 }
                && blocks[0].suffix(80).allSatisfy { $0 == 0 })
              continue
            }
            precondition(blocks.count == 1)
            if delay <= 20 {
              precondition(ends == 0 && blocks[0].allSatisfy { $0 != 0 }, "split contiguous IAX audio")
            } else {
              precondition(ends == 1 && blocks[0].suffix(80).allSatisfy { $0 == 0 })
            }
          }
        }
      }
      for useTimer in [true, false] {
        let test = IAXCall(node, call)
        test.phase = .online
        test.remote = 123
        test.nextPing = 10000
        test.rxFormat = .muLaw
        var blocks = [[Int16]]()
        var ends = [Int]()
        test.receive = { pcm, repair, _ in
          precondition(repair.isEmpty)
          blocks.append(pcm)
        }
        test.burstEnded = { ends.append(blocks.count) }
        func packet(_ stamp: Int, _ arrival: Int, _ count: Int, _ value: Int16) {
          test.accept(
            be(123) + be(stamp) + Array(repeating: IAXFormat.muLaw.pack(value), count: count),
            arrival)
        }
        packet(100, 10, 240, 1000)
        test.tick(409)
        precondition(test.nextWake == 410 && blocks.count == 1 && ends.isEmpty)
        if useTimer { test.tick(410) }
        packet(100, 411, 240, 1000)
        precondition(ends == [2] && test.nextWake == 10000)
        precondition(
          blocks[1].prefix(80).elementsEqual(blocks[0].prefix(80))
            && blocks[1].suffix(80).allSatisfy { $0 == 0 })
        packet(530, 440, 160, 2000)
        precondition(
          blocks.count == 3
            && blocks[2].allSatisfy { $0 == IAXFormat.muLaw.unpack(IAXFormat.muLaw.pack(2000)) })
        packet(550, 460, 80, 3000)
        test.skipBufferedSpeech(470)
        test.tick(860)
        precondition(ends == [2, 3] && blocks.count == 3 && test.nextWake == 10000)
      }
    }
    func checkStalledKey() {
      for (unkey, resumes) in [(true, false), (false, false), (true, true)] {
        let test = IAXCall(node, call)
        test.phase = .online
        test.remote = 123
        test.nextPing = 25000
        test.rxFormat = .muLaw
        var stalls = 0
        test.stalled = { stalls += 1 }
        func signal(_ seq: UInt8, _ code: UInt8, _ time: Int) {
          test.accept(be(32768 + 123) + be(test.local) + be(time, 4) + [seq, 0, 4, code], time)
        }
        signal(0, 12, 100)
        precondition(!test.canKey(101) && test.nextWake == 10100)
        var ends = 0, blocks = [[Int16]]()
        test.receive = { samples, _, _ in blocks.append(samples) }
        test.burstEnded = { ends += 1 }
        test.accept(be(123) + be(7980) + Array(repeating: 25, count: 160), 7980)
        test.accept(be(123) + be(8000) + Array(repeating: 25, count: 80), 8000)
        precondition(test.nextWake == 9480)
        test.tick(9480)
        precondition(test.nextWake == 9500 && blocks.count == 1 && ends == 0)
        test.tick(9500)
        precondition(test.nextWake == 10100 && !test.canKey(9500) && ends == 1)
        // The keyed idle interval exceeds the live speech deadline.
        precondition(blocks.count == 1)
        if resumes {
          // The node resumes without a second KEY. Its old tail must
          // neither repeat nor get stitched into this new turn.
          test.accept(be(123) + be(9600) + Array(repeating: 60, count: 80), 9600)
          test.tick(9685)
          precondition(!test.canKey(9685) && blocks.count == 1)
          signal(1, 13, 9700)
          precondition(ends == 2 && blocks.count == 2 && test.canKey(9700))
          precondition(blocks[1].prefix(80).allSatisfy { $0 == IAXFormat.muLaw.unpack(60) }
            && blocks[1].suffix(80).allSatisfy { $0 == 0 })
          continue
        }
        test.tick(10100)
        precondition(stalls == 0 && test.nextWake == 18000)
        signal(1, 12, 12000)
        test.accept(be(123) + be(8000) + Array(repeating: 25, count: 160), 13000)
        test.tick(17999)
        precondition(stalls == 0 && test.nextWake == 18000)
        if unkey { signal(2, 13, 17999) }
        test.tick(18000)
        test.tick(18001)
        precondition(stalls == (unkey ? 0 : 1) && ends == 1 && blocks.count == 1)
        precondition(
          unkey ? test.phase == .online && test.nextWake == 25000 : test.phase == .closed)
        precondition(!test.canKey(18001))
      }
    }
    func checkPingGrace() {
      for kind in ["direct", "registered", "portal"] {
        for slept in [false, true] {
          let test = IAXCall(node, call, local: 41, portalToken: kind == "portal" ? "fixture" : nil,
                             registered: kind == "registered" ? "23456" : nil)
          test.phase = .accepted
          test.remote = 123
          let publication = kind == "portal" ? 1700 : 100
          var published = false
          test.online = { [unowned test] in
            precondition(test.canKey(publication) == !slept)
            published = true
          }
          let clock = RadioDeadline.SetupClock(elapsed: .now - .seconds(slept ? 1 : 0))
          if kind != "portal" { test.setupClock = clock }
          test.accept([128,123,0,41,0,0,0,1,0,0,4,4], 100)
          if kind == "portal" {
            precondition(!published)
            test.setupClock = clock
            test.tick(publication)
          }
          precondition(published)
          if kind == "registered" {
            test.accept([128,123,0,41,0,0,0,1,0,1,6,4], 101)
            precondition(test.canKey(101) == !slept)
          }
          test.tick(10100)
          test.accept([128,123,0,41,0,0,39,116,0,UInt8(test.out),6,4], 10101)
          precondition(test.canKey(10101))
        }
      }
      // A delayed ACK must not grant a fresh 15 seconds after wake.
      let queued = IAXCall(node, call, local: 41)
      queued.phase = .online
      queued.remote = 123
      queued.nextPing = 10000
      queued.tick(10000)
      let ack: Bytes = [128, 123, 0, 41, 0, 0, 39, 16, 0, 1, 6, 4]
      queued.accept(ack, 24000, queuedMS: 13950)
      precondition(queued.canKey(25049) && !queued.canKey(25050))
      queued.accept(ack, 25051)
      precondition(!queued.canKey(25051))
      let answering = IAXCall(node, call, local: 41)
      answering.phase = .accepted
      answering.remote = 123
      answering.accept([128,123,0,41,0,0,0,1,0,0,4,4], 17000, queuedMS: 16000)
      precondition(!answering.canKey(17000) && answering.nextWake <= 17000)
      answering.tick(17000)
      precondition(answering.pending.count == 1 && answering.pending[0].wire[11] == 2)
      answering.accept(ack, 17001)
      precondition(answering.canKey(17001))
      // Honor explicit departures even if the deadline and read race.
      for suffix in [Bytes(), [UInt8(0)]] {
        let test = IAXCall(node, call, local: 41)
        test.phase = .online
        test.remote = 123
        var ended = false, acks = 0
        test.ended = { ended = $0 == "AllStarLink node disconnected." }
        test.stalled = { preconditionFailure("Redial after explicit disconnect") }
        test.send = { b in
          precondition(b[10] == 6 && b[11] == 4)
          acks += 1
        }
        let header: Bytes = [128, 123, 0, 41, 0, 0, 39, 16, 0, 0, 7, 0]
        precondition(test.yieldToQueuedReply(30000))
        test.accept([128, 123, 0, 41, 0, 0, 39, 16, 0, 1, 6, 4], 30000)
        test.accept([0, 123, 0, 1, 255], 30000)
        test.accept([128, 124, 0, 41, 0, 0, 39, 16, 0, 0, 6, 5], 30000)
        test.accept([128, 123, 0, 41, 0, 0, 39, 16, 1, 0, 6, 5], 30000)
        precondition(!ended && acks == 0 && !test.canKey(30000))
        test.accept(header + Array("!!DISCONNECT!!".utf8) + suffix, 30000)
        test.tick(30001)
        precondition(ended && acks == 1 && !test.canKey(30001))
      }
      // The receive callback can beat the timer after the process wakes.
      for time in [24999, 25000, 29999, 30000, 32000] {
        let test = IAXCall(node, call, local: 41)
        test.phase = .online
        test.remote = 123
        test.nextPing = 10000
        var probes = 0, losses = 0, hangups = 0
        test.send = { frame in
          if frame[11] == 2 { probes += 1 }
          else if frame[11] == 5 { hangups += 1 }
          else { preconditionFailure("Unexpected media or control") }
        }
        test.stalled = { losses += 1 }
        test.tick(10000)
        let ack: Bytes = [128, 123, 0, 41, 0, 0, 39, 16, 0, 1, 6, 4]
        test.accept(ack, time)
        precondition(test.canKey(time) == (time < 25000), "Expired IAX probe authorized PTT")
        test.tick(time)
        if time >= 30000 {
          precondition(losses == 1 && hangups == 1 && probes == 1)
        } else {
          precondition(losses == 0 && probes == 2)
          test.accept(ack, time + 1)
          precondition(test.canKey(time + 1) == (time < 25000))
          var fresh = ack
          fresh[9] = 2
          test.accept(fresh, time + 2)
          precondition(test.canKey(time + 2) == (time + 2 < 30000))
        }
      }
      enum Case { case silent, lone, duplicate, recovered, exhausted, other }
      for scenario in [Case.silent, .lone, .duplicate, .recovered, .exhausted, .other] {
        let test = IAXCall(node, call)
        test.phase = .online
        test.remote = 123
        test.nextPing = 10000
        test.rxFormat = .muLaw
        var sends = 0
        var losses = 0
        var hangups = 0
        test.send = { b in
          if b[10] == 6 && b[11] == 5 { hangups += 1 } else { sends += 1 }
        }
        test.stalled = { losses += 1 }
        test.lost = { preconditionFailure("Established timeout skipped teardown") }
        if scenario == .other {
          test.reliable(4, 13, 10000, [], 10000)
          test.nextPing = 30000
        }
        for t in [10000, 10500, 11500, 13500, 17500, 20000] { test.tick(t) }
        precondition(sends == 5 && test.nextWake == 21500 && !test.canKey(20000))
        func speech(_ time: Int, _ ts: Int) {
          test.accept(be(123) + be(ts) + Array(repeating: 20, count: 160), time)
        }
        if scenario != .silent { speech(21400, 100) }
        if scenario == .duplicate { speech(21420, 100) }
        if [.recovered, .exhausted, .other].contains(scenario) { speech(21420, 120) }
        test.tick(21500)
        if scenario == .recovered || scenario == .exhausted {
          precondition(losses == 0 && test.nextWake == 21820 && !test.canKey(21500))
          if scenario == .recovered {
            test.tick(21820)
            precondition(test.nextWake == 22120)
            test.accept(be(32768 + 123) + be(test.local) + be(10000, 4) + [0, 1, 6, 4], 22000)
            precondition(test.canKey(22000) && test.nextWake == 30000 && losses == 0)
          } else {
            for t in stride(from: 21520, through: 29920, by: 100) {
              speech(t, t)
              test.tick(t)
              precondition(!test.canKey(t) && test.nextWake > t && losses == 0)
            }
            precondition(test.nextWake == 30000)
            test.tick(30000)
            precondition(losses == 1)
          }
        } else {
          precondition(losses == 1)
        }
        if scenario != .recovered { test.tick(31000); test.close(31001) }
        precondition(sends == 5 && hangups == (scenario == .recovered ? 0 : 1))
      }
    }
    private func checkReleaseOrdering() {
      for separateRelease in [false, true] {
        let test = IAXCall(node, call)
        test.phase = .online
        test.remote = 123
        test.format = .muLaw
        var stamps = [Int]()
        test.send = { packet in
          let range = packet.count == 164 ? 2..<4 : 4..<8
          stamps.append(packet[range].reduce(0) { ($0 << 8) | Int($1) })
        }
        let pcm = [Int16](repeating: 0, count: 160)
        test.transmit(pcm, 100)
        test.transmit(pcm, 100)
        test.release(101)
        test.transmit(pcm, 102)
        if separateRelease { test.release(150) }
        test.close(150)
        precondition(stamps == [100, 100, 120, 121, 122, 122, 150, 151])
      }
    }
    private func checkFullWindow() {
      enum Scenario: CaseIterable { case close, release, ping, carrier, firstKey, driven, rollover, registered }
      let pcm = [Int16](repeating: 0, count: 160)
      for scenario in Scenario.allCases {
        for first in [0, 223, 224, 255] {
          let test = IAXCall(node, call, local: 41, registered: scenario == .registered ? "54321" : nil)
          test.phase = scenario == .registered ? .accepted : .online
          test.remote = 123
          test.format = .muLaw
          test.out = first
          test.driven = scenario == .driven
          let keyed = ![Scenario.firstKey, .driven, .registered].contains(scenario)
          if keyed { test.transmit(pcm, 100); test.transmit(pcm, 100) }
          let limit = scenario == .firstKey ? 31 : 32
          for _ in test.pending.count..<limit { test.reliable(6, 3, 100, [], 100) }
          precondition(test.pending.count == limit)
          let sequence = test.out
          var frames = [Bytes](), retries = 0
          test.send = { frames.append($0) }
          test.online = { preconditionFailure("Closed setup reported online") }
          test.activity = { preconditionFailure("Closed node reported busy") }
          test.lost = { preconditionFailure("Skipped final controls") }
          test.stalled = { retries += 1 }
          let header: Bytes = [128, 123, 0, 41, 0, 0, 0, 101, 0, UInt8(first)]
          switch scenario {
          case .close: test.close(101)
          case .release: test.release(101)
          case .ping: test.accept(header + [6, 2], 101)
          case .carrier: test.accept(header + [4, 12], 101)
          case .registered: test.accept(header + [4, 4], 101)
          case .firstKey, .driven: test.transmit(pcm, 101)
          case .rollover:
            test.confirmedAt = 32760
            test.transmit(pcm, 32768)
          }
          precondition(test.phase == .closed && !test.transmitting && test.pending.isEmpty)
          test.close(102)
          test.release(103)
          test.tick(40000)
          precondition(retries == (scenario == .close ? 0 : 1))
          if [.ping, .carrier, .registered].contains(scenario) {
            precondition(frames.removeFirst()[10...11].elementsEqual([6, 4]))
          }
          precondition(frames.count == (keyed ? 2 : 1))
          if keyed {
            let release = frames[0]
            precondition(release[8] == sequence && release[10] == 4 && release[11] == 13)
            precondition(release[4..<8].elementsEqual(be(scenario == .rollover ? 32768 : 121, 4)))
          }
          let last = frames.last!
          precondition(last[8] == ((sequence + (keyed ? 1 : 0)) & 255) && last[10] == 6 && last[11] == 5)
          let stamp = scenario == .rollover ? 32769 : keyed ? 122 : 101
          precondition(last[4..<8].elementsEqual(be(stamp, 4)))
        }
      }
    }
    // Conference bridges can keep KEY asserted across speaker changes.
    // Match Android's loud–quiet–loud fixture, also losing the first frame
    // of each new speaker while mini-frame timestamps cross 65535.
    private func checkConference(_ format: IAXFormat, loss: Bool) {
      let test = IAXCall(node, call, local: 41)
      test.phase = .online
      test.remote = 123
      test.nextPing = 25000
      let encoder = InternetVoice(), level = ReceiveLevel()
      var power = Array(repeating: PlaybackPower(), count: 3)
      var frames = 0, ends = 0, repaired = [Int]()
      test.burstEnded = { ends += 1 }
      test.receive = { samples, gaps, _ in
        precondition(samples.count == 160 && frames < 120)
        if !gaps.isEmpty {
          precondition(gaps == [0..<160])
          repaired.append(frames)
        }
        var input = samples
        let output = level.playback(&input, mask: 0, concealed: gaps == [0..<160], repairs: gaps)
        precondition(input == samples)
        if frames % 40 >= 20 {
          power[frames / 40].observe(samples, output, excluding: gaps)
        }
        frames += 1
      }
      let header = be(32768 + 123) + be(test.local)
      test.accept(header + be(64980, 4) + [0, 0, 4, 12], 10)
      for f in 0..<120 {
        let stamp = 65000 + 20 * f, now = 30 + 20 * f
        let amplitude = f / 40 == 1 ? 1800.0 : 14400.0
        let samples = (0..<160).map { j -> Int16 in
          let phase = 2 * Double.pi * Double(f * 160 + j) / 50
          let shape = 0.65 * sin(phase) + 0.25 * sin(3 * phase) + 0.1 * sin(6 * phase)
          return Int16(amplitude * shape)
        }
        let payload = encoder.encode(samples, as: format)!
        if loss && (f == 40 || f == 80) { continue }
        let prefix = f == 0 ? header + be(stamp, 4) + [1, 0, 2, UInt8(format.rawValue)]
                            : be(123) + be(stamp)
        test.accept(prefix + payload, now)
        test.tick(now)
        precondition(test.carrier && ends == 0)
      }
      test.accept(header + be(67400, 4) + [2, 0, 4, 13], 2430)
      precondition(!test.carrier && ends == 1 && frames == 120)
      precondition(repaired == (loss ? [40, 80] : []))
      precondition(power.allSatisfy { $0.samples == 3200 })
      let step = min(power[0].before!, power[2].before!) - power[1].before!
      let heard = power.map { $0.after! }
      let spread = heard.max()! - heard.min()!
      print("IAX \(format) repaired \(repaired)", String(format: "step %.2f dB, settled spread %.2f dB", step, spread))
      precondition(step > 16 && spread < 1)
    }
    func checkVoiceTiming() {
      for format in [IAXFormat.muLaw, .aLaw, .gsm] {
        checkConference(format, loss: false)
        checkConference(format, loss: true)
      }
      checkFullWindow()
      checkReleaseOrdering()
      phase = .online
      nextPing = 10000
      carrier = true
      explicit = true
      var output = [Int16]()
      var repairs = [[Range<Int>]]()
      receive = { block, concealed, _ in
        output.append(block[0])
        repairs.append(concealed)
      }
      func inject(
        _ stamp: Int, _ now: Int, _ x: Int16, _ codec: IAXFormat, mini: Bool = false,
        count: Int = 160, payload: Bytes? = nil
      ) {
        var b = be(mini ? 123 : 32768 + 123)
        if mini {
          b += be(stamp)
        } else {
          b += be(local) + be(stamp, 4) + [0, 0, 2, UInt8(codec.rawValue)]
        }
        b += payload ?? Array(repeating: codec.pack(x), count: count)
        voice(IAXFrame(b)!, now)
      }
      let u = IAXFormat.muLaw
      let a = IAXFormat.aLaw
      inject(100, 0, 1000, u)
      inject(180, 10, 4000, u, mini: true)
      inject(160, 60, 3000, u, mini: true)
      inject(140, 90, 2000, u, mini: true)
      precondition(nextWake == 95 && output.count == 1)
      tick(94)
      precondition(output.count == 1)
      tick(95)
      precondition(repairs == [[], [0..<160], [], [], []])
      precondition(
        output == [
          u.unpack(u.pack(1000)), Int16(Int(u.unpack(u.pack(1000))) * 23 / 24),
          u.unpack(u.pack(2000)), u.unpack(u.pack(3000)), u.unpack(u.pack(4000)),
        ])
      endBurst(95)
      carrier = true
      keyTime = 65530
      output.removeAll()
      inject(65510, 100, 999, u, mini: true)
      inject(65550, 101, 999, u, mini: true)
      inject(65550, 105, 2000, a)
      inject(65570, 106, 3000, a, mini: true)
      precondition(output.isEmpty && nextWake == 186)
      inject(65530, 109, 1000, a)
      precondition(output == [1000, 2000, 3000].map { a.unpack(a.pack(Int16($0))) })
      precondition(nextWake == 1609)
      endBurst(109)
      carrier = true
      keyTime = 66000
      rxFormat = .gsm
      output.removeAll()
      inject(66020, 200, 2000, u, mini: true)
      inject(66000, 201, 1000, u)
      precondition(output == [1000, 2000].map { u.unpack(u.pack(Int16($0))) })
      // Resume between a partial frame and a queued change of codec.
      output.removeAll()
      repairs.removeAll()
      inject(66040, 220, 3000, u, count: 80)
      inject(66070, 230, 4000, a)
      precondition(output.isEmpty && !waiting.isEmpty && pcm.count == 80)
      skipBufferedSpeech(235)
      inject(66050, 240, 5000, u, mini: true)
      inject(66090, 241, 6000, a, mini: true)
      tick(350)
      precondition(output == [a.unpack(a.pack(6000))] && repairs == [[]])
      // Even a gap immediately after resumption cannot synthesize old speech.
      skipBufferedSpeech(355)
      inject(66130, 360, 7000, a, mini: true)
      tick(450)
      precondition(output.suffix(2) == [0, a.unpack(a.pack(7000))])
      inject(66170, 460, 8000, a, mini: true)
      closing = true
      var ends = 0
      burstEnded = { ends += 1 }
      let blocks = output.count
      skipBufferedSpeech(461)
      precondition(ends == 1 && !carrier && output.count == blocks && nextWake == 10000)
      // A reliable codec change arrives after the 85 ms repair window.
      // Never replay that packet or let an older announcement undo it.
      carrier = true
      output.removeAll()
      inject(66200, 470, 1000, u)
      inject(66240, 480, 2000, a, mini: true)
      tick(566)
      let count = output.count
      inject(66220, 570, 1000, a)
      inject(66200, 571, 1000, u)
      inject(66260, 580, 2700, a, mini: true)
      let corrected = output.count == count + 1 && output.last == a.unpack(a.pack(2700))
      // A wide packet completely covers a previously queued mini.
      inject(66300, 590, 2000, a, mini: true)
      inject(66280, 600, 3000, a, count: 480)
      let ordered = output.count == count + 4 && expected == 66340 && waiting.isEmpty
      precondition(corrected && ordered)
      // Preserve the uncovered suffix of a partially overlapped mini.
      inject(66360, 610, 5000, a, mini: true, count: 320)
      inject(66340, 620, 4000, a, count: 320)
      precondition(expected == 66400 && output.count == count + 7)
      precondition(output.suffix(3).elementsEqual([4000, 4000, 5000].map { a.unpack(a.pack(Int16($0))) }))
      let previousReceiver = receive
      var decoded = [Int16]()
      receive = { block, _, _ in decoded += block }
      let encoder = InternetVoice()
      let samples = (0..<640).map { Int16(($0 * 317) % 12000 - 6000) }
      let gsm = encoder.encode(samples, as: .gsm)!
      inject(66400, 630, 0, .gsm, payload: Array(gsm.prefix(33)))
      inject(66440, 640, 0, .gsm, mini: true, payload: Array(gsm.suffix(66)))
      inject(66420, 650, 0, .gsm, payload: Array(gsm[33..<99]))
      precondition(expected == 66480 && decoded == InternetVoice().decode(gsm, as: .gsm))
      // A short packet is already queued when the repair window expires.
      // The remaining 10 ms belongs before the hole, not after it.
      decoded.removeAll()
      repairs.removeAll()
      receive = { frame, repaired, _ in decoded += frame; repairs.append(repaired) }
      inject(66480, 660, 1200, u, count: 80)
      inject(66510, 670, 3100, a, count: 240)
      tick(756)
      precondition(decoded.count == 480 && repairs == [[80..<160], [0..<80], []])
      precondition(decoded.prefix(80).allSatisfy { $0 == u.unpack(u.pack(1200)) })
      precondition(decoded.suffix(240).allSatisfy { $0 == a.unpack(a.pack(3100)) })
      precondition(decoded[160] == 0 && pcm.isEmpty)
      // Run the same ranges through the Swift/native bridge. An extreme
      // replacement must be limited and leave the real samples untouched.
      let level = ReceiveLevel()
      let meter = ReceiveStats()
      for (i, spans) in repairs.enumerated() {
        var frame = Array(decoded[(i * 160)..<(i * 160 + 160)])
        for span in spans { for j in span { frame[j] = .min } }
        let original = frame
        let output = level.playback(&frame, mask: 0, concealed: false, repairs: spans)
        precondition(frame == original && output.count == 160)
        for span in spans {
          precondition(output[span].allSatisfy { $0 < 0 && $0 >= -9000.0 / 32768 })
        }
        meter.add(bytes: 320, width: 320, m17: false, echo: false, repaired: false,
          now: 0, decoded: [frame], repairs: spans)
      }
      meter.end()
      precondition(meter.display.filledMS == 20 && meter.display.power.samples == 320)
      precondition(meter.display.power.fullScaleSamples == 0)
      precondition(meter.display.power.magnitude == Int(a.unpack(a.pack(3100))))
      receive = previousReceiver
      rxFormat = a
      endBurst(756)
      // Reverse-order opening across more than one mini timestamp cycle.
      output.removeAll()
      let start = 196600
      inject(start - 20, 470, 900, a, mini: true)
      inject(start + 20, 471, 2200, a, mini: true)
      inject(start, 472, 1100, a, mini: true)
      inject(start, 473, 1100, a, mini: true)
      precondition(output.isEmpty && canKey(473) && nextWake == 10000)
      carrier = true
      keyTime = start
      beginReply(start, 474)
      precondition(output == [1100, 2200].map { a.unpack(a.pack(Int16($0))) })
      endBurst(474)
      output.removeAll()
      inject(start + 100, 480, 700, a, mini: true)
      carrier = true
      keyTime = start + 100
      beginReply(start + 100, 570)
      precondition(output.isEmpty)
      endBurst(570)
      inject(start + 200, 580, 700, a, mini: true)
      skipBufferedSpeech(581)
      precondition(idle.isEmpty)
      rxFormat = nil
      remote = 123
      accept(be(123) + be(700) + [1, 2, 3, 4], 500)
      precondition(early.count == 1)
      skipBufferedSpeech(501)
      precondition(early.isEmpty)
    }
  }
#endif
