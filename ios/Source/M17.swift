import Foundation

struct M17 {
  typealias B = [UInt8]
  // Two 10 ms flags per playback block. The second pair follows
  // pitch and energy in 1600 mode, or starts the next 3200 frame.
  static func voiceMask(_ data: B) -> UInt8 {
    guard data.count == 8 || data.count == 16 else { return 0 }
    let second = data.count == 16 ? data[8] >> 6 : data[1] & 3
    return (data[0] >> 6) | (second << 2)
  }
  static let alphabet = Array(" ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-/.".utf8)
  static func address(_ s: String) -> B {
    guard s.utf8.count <= 9 else { return [] }
    var value: UInt64 = 0
    for byte in s.utf8.reversed() {
      guard let digit = alphabet.firstIndex(of: byte) else { return [] }
      value = value * 40 + UInt64(digit)
    }
    return withUnsafeBytes(of: value.bigEndian) { Array($0.suffix(6)) }
  }
  static func caller(_ src: B) -> String? {
    var n = src.reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
    guard n <= 0xee6b_27ff_ffff, n % 40 != 0 else { return nil }
    var name = B()
    while n > 0 {
      name.append(alphabet[Int(n % 40)])
      n /= 40
    }
    if name.count == 9 && name[7] == 32 { name.removeLast() }
    return String(decoding: name, as: UTF8.self).trimmingCharacters(in: .whitespaces)
  }
  static func crc(_ b: B) -> B {
    var sum: UInt16 = 65535
    for byte in b.prefix(52) {
      sum ^= UInt16(byte) << 8
      for _ in 0..<8 { sum = (sum << 1) ^ (sum & 32768 == 0 ? 0 : 0x5935) }
    }
    return [UInt8(sum >> 8), UInt8(truncatingIfNeeded: sum)]
  }
  let client: B
  let destination: B
  let module: UInt8
  let echo: Bool
  init(_ call: String, _ target: String) {
    echo = target == "M17-M17 A#PARROT"
    client = Self.address(call.padding(toLength: 8, withPad: " ", startingAt: 0) + "D")
    let label = String(target.prefix(9))
    module = label.utf8.last ?? 0
    destination = echo ? [0xee, 0x6b, 0xa4, 0x6d, 0xf4, 0xb8] : Self.address(label)
  }
  var connect: B { Array("CONN".utf8) + client + [module] }
  var pong: B { Array("PONG".utf8) + client }
  var disconnect: B { Array("DISC".utf8) + client }
  func packet(_ stream: UInt32, _ seq: UInt32, _ audio: B, _ end: Bool) -> B {
    precondition(audio.count == 16 || audio.count == 8)
    var b = Array("M17 ".utf8)
    b += [UInt8(truncatingIfNeeded: stream >> 8), UInt8(truncatingIfNeeded: stream)]
    b += destination
    b += client
    b += [0, audio.count == 16 ? 5 : 7]
    b += B(repeating: 0, count: 14)
    b += [UInt8((seq >> 8) & 127) | (end ? 128 : 0), UInt8(truncatingIfNeeded: seq)]
    b += audio
    if audio.count == 8 { b += B(repeating: 0, count: 8) }
    return b + Self.crc(b)
  }
  struct Frame {
    // Preserve the socket timestamp through reorder, handoff and gap repair.
    var receivedAt: UInt64 = 0
    let stream: B
    let caller: String
    let n: Int
    let last: Bool
    let audio: B
  }
  func parse(_ b: B) -> Frame? {
    guard b.count == 54, b.starts(with: "M17 ".utf8), b[19] & 0x1d == 5,
      b.suffix(2).elementsEqual(Self.crc(b))
    else { return nil }
    let src = Array(b[12..<18])
    let all = b[6..<12].allSatisfy { $0 == 255 }
    guard let caller = Self.caller(src) else { return nil }
    if echo {
      guard all && src == client else { return nil }
    } else {
      guard src != client, all || b[6..<12].elementsEqual(destination) else { return nil }
    }
    let high = b[19] & 2 == 0
    return Frame(
      stream: Array(b[4..<6]) + src, caller: caller, n: Int(b[34] & 127) * 256 + Int(b[35]),
      last: b[34] & 128 != 0, audio: Array(b[36..<(high ? 52 : 44)]))
  }
}

struct M17Stream {
  typealias Speech = (String, [UInt8], stream: [UInt8], receivedAt: UInt64)
  private var current: [UInt8]?
  var turnClosed: Bool { current == nil }
  private var recent = [([UInt8], Double)]()
  private var next = 0
  private var opening = false
  // A final frame alone cannot establish a caller. Keep just one possible
  // reordered tail until its earlier audio arrives, without a wakeup.
  private var loneEnd: (frame: M17.Frame, until: Double)?
  private var last = -Double.infinity
  private var size = 0
  private var pending = [Int: (M17.Frame, Double)]()
  private var packetDue: Double? { pending.values.map { $0.1 }.min() }

  // A new talker can overtake the previous end, or the end can disappear.
  // Hold at most seven opening packets from one source and one Codec2 rate.
  private struct Reply {
    let first: M17.Frame
    let start: Double
    typealias Buffered = (frame: M17.Frame, due: Double)
    var frames = [Int: Buffered]()
    var latest: Double
    var skipThrough = -1
    var needsEnd = false
    func matches(_ f: M17.Frame) -> Bool {
      first.stream == f.stream && first.audio.count == f.audio.count
    }
    var ordered: [Buffered] {
      var result = [Buffered]()
      for n in 0...6 {
        guard let f = frames[n] else { continue }
        result.append(f)
        if f.frame.last { break }
      }
      return result
    }
    func confirmed(ended: Bool) -> Bool {
      let required = ended || frames[0] != nil ? 2 : 3
      return frames.count >= required && ordered.count >= required && (ordered.first?.frame.n ?? 7) <= 2
    }
  }
  private var reply: Reply?
  private var replyDue: Double? {
    guard let reply, !reply.needsEnd, reply.confirmed(ended: current == nil) else { return nil }
    let quiet = current == nil ? last : last + 0.2
    return reply.frames[0] == nil ? max(quiet, reply.start + 0.085) : quiet
  }
  var due: Double? {
    guard let time = replyDue else { return packetDue }
    return min(time, packetDue ?? .infinity)
  }
  private mutating func consider(_ f: M17.Frame, _ now: Double) {
    guard f.n <= 6, !(f.last && f.n == 0) else { return }
    if let r = reply, !r.matches(f) {
      guard f.n == 0 && r.frames[0] == nil else { return }
      reply = nil
    }
    if reply == nil {
      guard f.n <= 4 else { return }
      reply = Reply(first: f, start: now, latest: now)
    }
    guard reply?.frames[f.n] == nil else { return }
    reply?.frames[f.n] = (f, now + 0.085)
    reply?.latest = now
  }
  private mutating func close(_ now: Double) {
    if let current {
      recent.append((current, now + 1))
      if recent.count > 16 { recent.removeFirst() }
    }
    current = nil
    opening = false
    pending.removeAll()
  }
  mutating func accept(_ f: M17.Frame, _ now: Double) -> [Speech] {
    // The old talker's guard may outlast a reply packet's reorder window.
    // Merge real speech already here before the handoff synthesizes a gap.
    // Keep each later packet's original deadline and respect skipped audio.
    if !f.last, f.n < 6, let r = reply, r.matches(f), f.n > r.skipThrough,
      r.frames[f.n] == nil, let due = replyDue, now >= due, now < due + 0.085,
      let tail = r.ordered.last, f.n < tail.frame.n
    {
      consider(f, now)
      return drain(now)
    }
    // The receive callback can win the race with a due timer. Let the
    // real speech fill any part of a short gap before draining it. Keep
    // the original deadline even if an earlier packet is still missing.
    let ahead = (f.n - next) & 32767
    let fillsGap = current == f.stream && f.audio.count == size
      && !f.last && ahead < 12 && pending[f.n] == nil
      && packetDue.map { now >= $0 && now < $0 + 0.085 } == true
      && (ahead == 0 || pending.keys.contains { (ahead + 1...12).contains(($0 - next) & 32767) })
      && !pending.values.contains { $0.0.last && (($0.0.n - next) & 32767) < ahead }
    var out: [Speech] = fillsGap ? [] : drain(now)
    recent.removeAll { $0.1 <= now }
    guard !recent.contains(where: { $0.0 == f.stream }) else { return out }
    if let tail = loneEnd, now >= tail.until { loneEnd = nil }
    if current != f.stream {
      if reply?.matches(f) == true && f.n <= 6 {
        consider(f, now)
        return out + drain(now)
      }
      if current != nil && now - last <= 0.6 && !(f.n == 0 && !f.last && now - last >= 0.2) {
        consider(f, now)
        return out + drain(now)
      }
      if f.last {
        // Do not retire a real caller or extend the hold on duplicates.
        if (1...4).contains(f.n), loneEnd == nil {
          loneEnd = (f, now + 0.085)
        }
        return out
      }
      reply = nil
      close(now)
      current = f.stream
      opening = (1...4).contains(f.n)
      next = opening ? 0 : f.n
      size = f.audio.count
      if let tail = loneEnd, tail.frame.stream == f.stream, tail.frame.audio.count == size,
        tail.frame.n > f.n
      {
        pending[tail.frame.n] = (tail.frame, tail.until)
      }
      loneEnd = nil
    }
    let delta = (f.n - next) & 32767
    guard f.audio.count == size, delta < 16384, pending[f.n] == nil else { return out }
    // A delayed end is authoritative even when packets beyond it have
    // already arrived. Compare offsets relative to next across rollover.
    if pending.values.contains(where: { $0.0.last && (($0.0.n - next) & 32767) < delta }) {
      return out
    }
    // An early reply can overtake both the final syllable and END.
    // After more current speech, require an explicit END inside the
    // original reorder window. Silence alone cannot promote this reply.
    if f.last {
      reply?.needsEnd = false
    } else if !pending.values.contains(where: { $0.0.last }) {
      if let r = reply, now - r.start >= 0.085 { reply = nil } else { reply?.needsEnd = true }
    }
    // After real silence, restart immediately. Within a burst a sequence
    // jump must not discard earlier speech still inside its reorder window.
    if delta > 12 && pending.isEmpty && now - last >= 0.085 {
      next = f.n
    }
    last = now
    pending[f.n] = (f, now + 0.085)
    out += drain(now)
    return out
  }
  mutating func skipBufferedSpeech(_ now: Double) {
    loneEnd = nil
    _ = drainPackets(now, flush: true)
    // Keep a candidate reply for validation without replaying its prefix.
    // Dropping the whole candidate would lose fresh words 3...6 as well.
    if let highest = reply?.frames.keys.max() { reply?.skipThrough = highest }
  }
  mutating func drain(_ now: Double) -> [Speech] {
    var out = drainPackets(now)
    if let r = reply, r.needsEnd && now - r.start >= 0.085 { reply = nil }
    if let r = reply {
      if let deadline = replyDue, now >= deadline {
        reply = nil
        close(now)
        current = r.first.stream
        size = r.first.audio.count
        last = r.latest
        let opening = r.ordered
        next = max(opening[0].frame.n, r.skipThrough + 1)
        if let (tail, _) = opening.last, tail.last && tail.n < next {
          close(now)
          return out
        }
        // Time spent waiting for the old caller counts toward each
        // packet's reorder window. A later arrival cannot restart it.
        for (f, due) in opening where f.n >= next { pending[f.n] = (f, due) }
        out += drainPackets(now)
      } else if now - r.start >= 0.285 && !r.confirmed(ended: current == nil) {
        reply = nil
      }
    }
    return out
  }
  private mutating func drainPackets(_ now: Double, flush: Bool = false) -> [Speech] {
    var out = [Speech]()
    while !pending.isEmpty {
      guard let (f, _) = pending.removeValue(forKey: next) else {
        guard let deadline = packetDue, flush || pending.count > 12 || now >= deadline,
          let closest = pending.values.min(by: {
            (($0.0.n - next) & 32767) < (($1.0.n - next) & 32767)
          })?.0
        else { break }
        let gap = (closest.n - next) & 32767
        // Treat a long outage as a discontinuity, never a burst of
        // synthetic speech. Keep the existing three-packet repair cap.
        // A missing prefix has no decoder history to repeat. Start on
        // the first real sample and count only gaps inside the call.
        if !opening && gap <= 12 {
          for _ in 0..<min(3, gap) { out.append((closest.caller, [], closest.stream, closest.receivedAt)) }
        }
        next = closest.n
        continue
      }
      opening = false
      out.append((f.caller, f.audio, f.stream, f.receivedAt))
      next = (next + 1) & 32767
      if f.last {
        close(now)
        break
      }
    }
    return out
  }
}
