import Foundation

// NXDN48 reflector group calls. Four raw 49-bit AMBE words per 80 ms burst.
struct NXDN {
  let call: String
  let source: UInt16
  let group: UInt16
  static func number(_ s: String) -> UInt16 {
    guard s.wholeMatch(of: /[0-9]{1,5}/) != nil, let id = UInt16(s), id < 65535 else { return 0 }
    return id
  }
  private func pair(_ n: UInt16) -> Bytes { [UInt8(n >> 8), UInt8(truncatingIfNeeded: n)] }
  var poll: Bytes { "NXDNP".bytes + call.field(10) + pair(group) }
  var unlink: Bytes { "NXDNU".bytes + call.field(10) + pair(group) }
  func accepts(_ b: Bytes) -> Bool {
    b.count == 17 && b.starts(with: "NXDNP".bytes) && b.suffix(2).elementsEqual(pair(group))
  }
  private static func bit(_ b: Bytes, _ n: Int) -> UInt8 { (b[n / 8] >> (7 - n % 8)) & 1 }
  private static func set(_ b: inout Bytes, _ n: Int) { b[n / 8] |= 128 >> (n % 8) }
  private static func offset(_ n: Int) -> Int { 120 + n + (n >= 98 ? 14 : 0) }
  private static func crc(_ b: Bytes) -> UInt8 {
    var r: UInt8 = 63
    for i in 88..<114 { r = ((r << 1) ^ (bit(b, i) == (r >> 5) ? 0 : 39)) & 63 }
    return r
  }
  enum Kind { case header, voice, end }
  func packet(_ kind: Kind, _ phase: UInt32 = 0, _ audio: Bytes = []) -> Bytes? {
    guard source > 0, source < 65535, group > 0, audio.count == (kind == .voice ? 36 : 0) else {
      return nil
    }
    var b = "NXDND".bytes + pair(source) + pair(group) + Bytes(repeating: 0, count: 34)
    var control: Bytes = [kind == .end ? 8 : 1, 0, 32]
    control += pair(source) + pair(group) + Bytes(repeating: 0, count: 7)
    if kind == .voice {
      let index = Int(phase & 3)
      b[9] = 1
      b[10] = 0xac
      b[11] = UInt8(1 | ((3 - index) << 6))
      for i in 0..<18 where Self.bit(control, 18 * index + i) != 0 { Self.set(&b, 96 + i) }
      for frame in 0..<4 {
        var bits = Bytes(repeating: 0, count: 49)
        let start = frame * 9
        _ = unpackVoiceWord(Array(audio[start..<start + 9]), &bits)
        for i in 0..<49 where bits[i] == 1 { Self.set(&b, Self.offset(49 * frame + i)) }
      }
    } else {
      b[9] = kind == .end ? 9 : 5
      b[10] = 0x81
      b[11] = 1
      b[12] = 16
      for start in [15, 29] { b.replaceSubrange(start..<start + 14, with: control) }
    }
    b[14] |= Self.crc(b)
    return b
  }
  struct Frame {
    let source: UInt16
    let kind: Kind
    let phase: Int?
    let ran: UInt8
    let audio: Bytes
  }
  func parse(_ b: Bytes) -> Frame? {
    guard b.count == 43, b.starts(with: "NXDND".bytes), b[7...8].elementsEqual(pair(group)) else {
      return nil
    }
    let from = UInt16(b[5]) << 8 | UInt16(b[6])
    guard from > 0, from < 65535, from != source else { return nil }
    if b[10] & 0xfd == 0x81 {
      guard (b[9] == 5 && b[15] == 1) || (b[9] == 9 && b[15] == 8) else { return nil }
      return Frame(source: from, kind: b[9] == 5 ? .header : .end, phase: nil, ran: 0, audio: [])
    }
    guard b[10] & 0xfd == 0xac, b[9] == 1 else { return nil }
    let phase = b[14] & 63 == Self.crc(b) ? 3 - Int(b[11] >> 6) : nil
    var audio = Bytes()
    for frame in 0..<4 {
      let bits = (0..<49).map { Self.bit(b, Self.offset(frame * 49 + $0)) }
      var packed = Bytes(repeating: 0, count: 9)
      packVoiceWord(bits, &packed)
      audio += packed
    }
    return Frame(source: from, kind: .voice, phase: phase, ran: b[11] & 63, audio: audio)
  }
}

struct NXDNStream {
  private var openingSource: UInt16?
  private var openingUntil = -Double.infinity
  func bufferedOpening(_ now: TimeInterval) -> TimeInterval {
    max(0, openingUntil - now)
  }
  private var previous: NXDN.Frame?
  private var stamp = -Double.infinity
  private var steady = 0
  mutating func resumedAfterInterruption() {
    // Keep the previous burst for duplicate rejection. Relearn cadence
    // before inferring a loss so the pause never creates synthetic audio.
    steady = 0
  }
  mutating func accept(_ f: NXDN.Frame, _ now: TimeInterval) -> [HomebrewReceiver.Speech] {
    if f.kind == .header {
      // After a header-only turn, the same radio can key again. Track
      // duplicate arrivals without extending the original handoff window.
      if openingSource != f.source || now >= stamp + 1 {
        self = NXDNStream()
        openingSource = f.source
        openingUntil = now + 1
      }
      stamp = now
      return []
    }
    if f.kind == .end {
      if f.source == openingSource || f.source == previous?.source { self = NXDNStream() }
      return []
    }
    openingSource = nil
    openingUntil = -.infinity
    let interval = now - stamp
    var gap = false
    if let old = previous, old.source == f.source, old.ran == f.ran, let n = f.phase,
      let p = old.phase
    {
      let step = (n - p + 4) % 4
      if step == 0 && interval < 0.06 && old.audio == f.audio { return [] }
      gap = steady >= 2 && step == 2 && (0.135...0.195).contains(interval)
      steady = step == 1 && (0.045...0.115).contains(interval) ? min(2, steady + 1) : 0
    } else {
      steady = 0
    }
    previous = f
    stamp = now
    let caller = String(f.source)
    var result = [HomebrewReceiver.Speech]()
    if gap { for _ in 0..<4 { result.append((caller, [])) } }
    result.append((caller, f.audio))
    return result
  }
}
