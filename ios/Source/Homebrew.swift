import Foundation

extension DMRProfile {
  static func prefix(_ network: RadioNetwork, _ s: Station) -> String {
    "dmr.\(network.rawValue).\(s.call).\(s.radioID)"
  }
  func account(_ station: Station) -> String {
    Self.prefix(network, station) + "@" + endpoint.lowercased() + "#" + suffix
  }
  static func load(_ network: RadioNetwork, _ station: Station) -> DMRProfile {
    let p = UserDefaults.standard.stringArray(forKey: prefix(network, station)) ?? []
    var item = DMRProfile(
      network: network, server: network.defaultHost, port: "62031", suffix: "", key: "")
    if p.count == 3 {
      item.server = p[0]
      item.port = p[1]
      item.suffix = p[2]
      item.key = Credentials.load(station, profile: item)
    }
    return item
  }
  func save(_ station: Station) -> Bool {
    guard valid, (1_000_000...9_999_999).contains(station.id), !station.call.isEmpty,
      Credentials.save(station, profile: self)
    else { return false }
    UserDefaults.standard.set([server, port, suffix], forKey: Self.prefix(network, station))
    return true
  }
}
extension Station {
  mutating func loadProfile(_ network: RadioNetwork) {
    profile = network.homebrew ? DMRProfile.load(network, self) : nil
  }
}

// Track stream and timeslot independently of the endpoint ID. Never mix speakers.
struct HomebrewReceiver {
  private struct Stream: Equatable {
    let source: UInt32
    let slot: UInt8
    let token: Bytes
  }
  private var current: Stream?
  // A parse may drain the previous stream and accept its replacement.
  // Split the result after this many old frames, including any gap repairs.
  private(set) var newStreamOffset: Int?
  // Keep the original age across caller changes and synthetic gap frames.
  private(set) var deliveryAges: [TimeInterval] = []
  var turnClosed: Bool { current == nil }
  private var ended = [(Stream, TimeInterval)]()
  private var last: UInt8?
  private var stamp: TimeInterval = 0
  private var openingUntil = -Double.infinity
  func bufferedOpening(_ now: TimeInterval) -> TimeInterval {
    guard current != nil, !played else { return 0 }
    return max(0, openingUntil - now)
  }
  private var played = false
  private mutating func retire(_ now: TimeInterval) {
    if let current {
      if ended.count >= 32 { ended.removeFirst() }
      ended.append((current, now + 1.2))
    }
    wait.removeAll(keepingCapacity: true)
    current = nil
    openingUntil = -.infinity
    last = nil
    played = false
  }
  typealias Speech = (String, Bytes)
  private struct Packet {
    let serial: UInt8
    let audio: Bytes
    let deadline: TimeInterval
    let expires: TimeInterval
  }
  private var wait = [Packet]()
  private var gapDue: TimeInterval? { wait.map { $0.deadline }.min() }

  // A missing header can strand the next station behind the old stream.
  // Only keep one opening on the same slot, keyed by source and token.
  private struct Reply {
    let stream: Stream
    var until: TimeInterval
    var packets = [UInt8: Packet]()
    var skipThrough: UInt8 = 0
    var openingVoice: Bool { packets[1] != nil || packets[2]?.audio.isEmpty == false }
    var ready: Bool {
      packets[1] != nil && packets[2] != nil
        || openingVoice && packets[3]?.audio.isEmpty == false && packets[4] != nil
    }
    var confirmed: Bool {
      ready
        || (packets[3] != nil || packets[4] != nil)
          && openingVoice
    }
  }
  private var reply: Reply?
  var due: TimeInterval? {
    guard reply?.ready == true else { return gapDue }
    return min(gapDue ?? .infinity, stamp + 0.12)
  }
  private mutating func collect(
    _ b: Bytes, _ station: Station, _ stream: Stream, _ now: TimeInterval, expires: TimeInterval
  ) {
    let seq = b[4]
    let kind = b[15] & 63
    guard (1...4).contains(seq), stream.token.contains(where: { $0 != 0 }),
      seq == 1 ? kind == 16 : kind == seq - 1 || kind == 34
    else { return }
    if reply == nil && seq <= 2 {
      reply = Reply(stream: stream, until: now + (seq == 1 ? 0.135 : 0.075))
    }
    guard reply?.stream == stream, reply?.packets[seq] == nil else { return }
    let audio = kind == 34 ? [] : station.unpack(b)
    guard kind == 34 || audio.count == 27 else { return }
    // A distinct third voice burst buys at most one more burst interval.
    // Duplicates return above and cannot keep the candidate alive.
    if seq == 3, kind == 2, let candidate = reply, candidate.openingVoice, !candidate.ready {
      reply?.until = max(candidate.until, min(candidate.until + 0.060, now + 0.075))
    }
    reply?.packets[seq] = Packet(serial: seq, audio: audio, deadline: now + 0.075, expires: expires)
  }

  private mutating func expireReply(_ now: TimeInterval) {
    guard let candidate = reply else { return }
    if candidate.ready ? now - stamp > 0.75 : now >= candidate.until { reply = nil }
  }

  private mutating func promote(
    _ now: TimeInterval, into output: inout [Speech], header: Bool = false
  ) {
    guard let candidate = reply,
      header || (current == nil ? candidate.confirmed : candidate.ready && now >= stamp + 0.12)
    else { return }
    reply = nil
    output += drainActive(now, flush: true)
    retire(now)
    newStreamOffset = output.count
    current = candidate.stream
    stamp = now
    last = candidate.skipThrough
    // Start ordinary gap recovery once the new stream is confirmed.
    for i: UInt8 in 1...4 {
      guard let packet = candidate.packets[i] else { continue }
      if i <= candidate.skipThrough {
        if packet.audio.isEmpty { retire(now); return }
        continue
      }
      wait.append(Packet(serial: i, audio: packet.audio, deadline: now + 0.075, expires: packet.expires))
      if packet.audio.isEmpty { break }
    }
    output += drainActive(now)
  }

  mutating func skipBufferedSpeech(_ now: TimeInterval) {
    deliveryAges.removeAll(keepingCapacity: true)
    newStreamOffset = nil
    expireReply(now)
    _ = drainActive(now, flush: true)
    // Keep the candidate's sequence evidence for a late header or
    // matching burst. Audio up to this point belongs to the interruption.
    if let highest = reply?.packets.keys.max() { reply?.skipThrough = highest }
    played = false
  }

  mutating func drain(_ now: TimeInterval) -> [Speech] {
    deliveryAges.removeAll(keepingCapacity: true)
    newStreamOffset = nil
    expireReply(now)
    var output = drainActive(now)
    promote(now, into: &output)
    return output
  }
  // DMR occupies 60 ms per burst. Match Android's 75 ms deadline, only
  // scheduling a timer for a gap. Never extend a queued burst's deadline.
  private mutating func drainActive(_ now: TimeInterval, flush: Bool = false) -> [Speech] {
    var output = [Speech]()
    while let stream = current, let previous = last, let first = wait.first {
      if !flush && first.serial != previous &+ 1 && now < (gapDue ?? now) { break }
      wait.removeFirst()
      last = first.serial
      if first.audio.isEmpty {
        retire(now)
        break
      }
      guard now < first.expires else { continue }
      let start = output.count
      let distance = first.serial &- previous
      if played && (2...3).contains(distance) {
        // One burst holds three 20 ms codec frames. Never invent a lead-in or tail.
        for _ in 0..<(Int(distance - 1) * 3) { output.append((String(stream.source), [])) }
      }
      played = true
      openingUntil = -.infinity
      output.append((String(stream.source), first.audio))
      deliveryAges += repeatElement(max(0, now + 1.2 - first.expires), count: output.count - start)
    }
    return output
  }
  mutating func parse(
    _ b: Bytes, _ station: Station, now: TimeInterval = ProcessInfo.processInfo.systemUptime, age: TimeInterval = 0
  ) -> [Speech] {
    deliveryAges.removeAll(keepingCapacity: true)
    newStreamOffset = nil
    expireReply(now)
    var output = ingest(b, station, now, expires: now - age + 1.2)
    promote(now, into: &output)
    return output
  }
  private mutating func ingest(_ b: Bytes, _ station: Station, _ now: TimeInterval, expires: TimeInterval) -> [Speech] {
    guard b.count == 55, b.starts(with: "DMRD".bytes), b[15] & 64 == 0,
      b[8...10].elementsEqual(station.tg.triple)
    else { return drainActive(now) }
    let from = b[5...7].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
    let kind = b[15] & 63
    let echo =
      (station.profile?.network == .tgif && [9990, 31000].contains(station.tg))
      || (station.profile?.network == .systemx && station.tg == 9990)
    guard from > 0, from != station.id || echo, kind <= 5 || [16, 33, 34].contains(kind) else {
      return drainActive(now)
    }
    let stream = Stream(source: from, slot: b[15] >> 7, token: Array(b[16...19]))
    // Keep the original deadline. If this callback beat the timer, insert
    // any missing burst before draining the queued speech or end.
    let fillsGap = stream == current && kind < 33 && now - stamp <= 0.75
      && gapDue.map { now >= $0 } == true && last.map { previous in
        let step = b[4] &- previous
        return step > 0 && wait.last.map { step < ($0.serial &- previous) } == true
          && !wait.contains { $0.serial == b[4] }
      } == true
    var output: [Speech] = fillsGap ? [] : drainActive(now)
    // Reject late traffic before letting it retire a newer, quiet stream.
    ended.removeAll { $0.1 <= now }
    guard !ended.contains(where: { $0.0 == stream }) else { return output }
    if stream != current {
      if let active = current, now - stamp <= 0.75 {
        guard stream.slot == active.slot, stream.token != active.token else { return output }
        if kind != 33 {
          collect(b, station, stream, now, expires: expires)
          return output
        }
      }
      if let candidate = reply, candidate.stream == stream {
        if kind == 33 && b[4] == 0 {
          promote(now, into: &output, header: true)
          return output
        }
        if kind != 33 && b[4] <= 4 {
          if current != nil { retire(now) }
          collect(b, station, stream, now, expires: expires)
          return output
        }
      }
      if kind == 34 { return output }
      reply = nil
    }
    if now - stamp > 0.75, let active = current {
      if active == stream {
        // A network gap is not an explicit unlink. Resume at the next forward burst.
        if kind != 33, let last, now - stamp < 7.5 {
          let delta = b[4] &- last
          guard delta > 0 && delta < 128 else { return output }
        }
        last = nil
        played = false
      } else {
        retire(now)
      }
    }
    if current != stream {
      guard current == nil || kind == 33 else { return output }
      output += drainActive(now, flush: true)
      retire(now)
      newStreamOffset = output.count
      current = stream
      // Scope the wait to the first accepted header, never a repeated header.
      openingUntil = kind == 33 ? now + 0.75 : -.infinity
      // Without a header, a numbered stream beginning on burst B may
      // still receive voice sync. Use the normal gap window just once.
      if b[4] == 2 && kind == 1 && stream.token.contains(where: { $0 != 0 }) {
        last = 0
        openingUntil = now + 0.075
      }
    }
    if kind == 33 {
      if last == nil {
        last = b[4]
        stamp = now
      }
      return output
    }
    if last == nil { last = b[4] &- 1 }
    guard let previous = last else { return output }
    let distance = b[4] &- previous
    guard distance > 0, distance < 128,
      !wait.contains(where: {
        $0.serial == b[4] || ($0.audio.isEmpty && ($0.serial &- previous) < distance)
      })
    else { return output }
    stamp = now
    if kind != 34 { reply = nil }
    if distance > 4 {
      output += drainActive(now, flush: true)
      guard current != nil else { return output }
      last = b[4] &- 1
    }
    let audio = kind == 34 ? [] : station.unpack(b)
    guard kind == 34 || audio.count == 27 else { return output }
    wait.append(Packet(serial: b[4], audio: audio, deadline: now + 0.075, expires: expires))
    wait.sort { ($0.serial &- previous) < ($1.serial &- previous) }
    return output + drainActive(now)
  }
}
