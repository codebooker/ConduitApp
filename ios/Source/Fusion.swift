import Foundation

// Classic YSF V/D mode 2. Each 100 ms frame holds five 49-bit speech blocks.
struct Fusion {
  typealias B = [UInt8]
  enum Kind: Int { case header, voice, end }
  let station: String
  init(_ call: String) { station = call.padding(toLength: 10, withPad: " ", startingAt: 0) }
  var poll: B { Array(("YSFP" + station).utf8) }
  var unlink: B { Array(("YSFU" + station).utf8) }
  private static let sync: B = [0xd4, 0x71, 0xc9, 0x63, 0x4d]
  private static let mask: B = [
    0x93, 0xd7, 0x51, 0x21, 0x9c, 0x2f, 0x6c, 0xd0, 0xef, 0x0f, 0xf8, 0x3d, 0xf1, 0x73, 0x20, 0x94,
    0xed, 0x1e, 0x7c, 0xd8,
  ]
  private static func bit(_ b: B, _ i: Int) -> Int { Int(b[i / 8] >> (7 - i % 8)) & 1 }
  private static func set(_ b: inout B, _ i: Int, _ v: Int) {
    if v != 0 { b[i / 8] |= 128 >> (i % 8) }
  }
  private static func checked(_ input: B) -> B {
    var crc: UInt16 = 0
    for b in input {
      crc ^= UInt16(b) << 8
      for _ in 0..<8 { crc = (crc << 1) ^ (crc & 0x8000 == 0 ? 0 : 0x1021) }
    }
    return input + [UInt8(~crc >> 8), UInt8(truncatingIfNeeded: ~crc)]
  }
  private static let words: [Int] = (0..<4096).map { message in
    var remainder = message << 11
    for pos in (11...22).reversed() where remainder & (1 << pos) != 0 {
      remainder ^= 0xc75 << (pos - 11)
    }
    let word = message << 11 | remainder
    return word << 1 | (word.nonzeroBitCount & 1)
  }
  private static func parity(_ reg: Int) -> Int {
    ((reg & 25).nonzeroBitCount & 1) * 2 + ((reg & 23).nonzeroBitCount & 1)
  }
  private static func protect(_ input: B) -> B {
    let steps = input.count * 8 + 4
    let cols = steps / 20
    var out = B(repeating: 0, count: steps / 4)
    var reg = 0
    for i in 0..<steps {
      reg = (reg << 1) | (i < steps - 4 ? bit(input, i) : 0)
      let pair = parity(reg)
      let pos = 40 * (i % cols) + 2 * (i / cols)
      set(&out, pos, pair >> 1)
      set(&out, pos + 1, pair & 1)
    }
    return out
  }
  private static func control(_ kind: Kind, _ index: Int) -> B {
    let b = checked([UInt8(kind.rawValue << 6 | 32), UInt8(index << 3 | 6), 2, 0])
    var encoded = B()
    for i in 0..<4 {
      var value = 0
      for j in 0..<12 { value = value << 1 | bit(b, 12 * i + j) }
      for shift in [16, 8, 0] { encoded.append(UInt8(truncatingIfNeeded: words[value] >> shift)) }
    }
    return protect(encoded)
  }
  // Recover the convolutional code with a terminated 16-state Viterbi decoder.
  private static func decode(_ packet: B) -> Kind? {
    var cost = [Int](repeating: 999, count: 16)
    var next = cost
    var paths = [Int](repeating: 0, count: 100)
    cost[0] = 0
    for i in 0..<100 {
      let offset = 320 + 40 * (i % 5) + 2 * (i / 5)
      let pair = bit(packet, offset) * 2 + bit(packet, offset + 1)
      for s in 0..<16 {
        let a = cost[s / 2] + (pair ^ parity(s)).nonzeroBitCount
        let b = cost[s / 2 + 8] + (pair ^ parity(s + 16)).nonzeroBitCount
        if b < a { paths[i] |= 1 << s }
        next[s] = min(a, b)
      }
      swap(&next, &cost)
    }
    var coded = B(repeating: 0, count: 12)
    var raw = B(repeating: 0, count: 6)
    var state = 0
    for i in (0..<100).reversed() {
      if i < 96 { set(&coded, i, state & 1) }
      state = state / 2 | ((paths[i] >> state & 1) << 3)
    }
    for i in 0..<4 {
      let word = coded[3 * i..<3 * i + 3].reduce(0) { $0 << 8 | Int($1) }
      var value = word >> 12
      if (words[value] ^ word).nonzeroBitCount > 3 {
        guard let corrected = words.firstIndex(where: { ($0 ^ word).nonzeroBitCount <= 3 }) else {
          return nil
        }
        value = corrected
      }
      for j in 0..<12 { set(&raw, 12 * i + j, value >> (11 - j) & 1) }
    }
    guard checked(Array(raw.prefix(4))) == raw, raw[2] & 3 == 2 else { return nil }
    return Kind(rawValue: Int(raw[0] >> 6))
  }
  private static func data(_ out: inout B, _ offset: Int, _ text: String) {
    let coded = protect(checked(zip(text.utf8, mask).map(^)))
    let width = coded.count / 5
    for i in 0..<5 {
      let start = 65 + 18 * i + offset
      out.replaceSubrange(start..<start + width, with: coded[i * width..<(i + 1) * width])
    }
  }
  private static func pos(_ block: Int, _ i: Int) -> Int {
    (70 + 18 * block) * 8 + 4 * (i % 26) + i / 26
  }
  func packet(_ kind: Kind, _ sequence: Int, _ bits: B = []) -> B {
    precondition(kind != .voice || (bits.count == 245 && sequence > 0))
    var out = Array(("YSFD" + station + station + "ALL       ").utf8) + B(repeating: 0, count: 121)
    out[34] = UInt8((sequence & 127) * 2 + (kind == .end ? 1 : 0))
    out.replaceSubrange(35..<40, with: Self.sync)
    let index = kind == .voice ? (sequence - 1) % 7 : 0
    out.replaceSubrange(40..<65, with: Self.control(kind, index))
    if kind == .voice {
      Self.data(&out, 0, index == 0 ? "**********" : index <= 3 ? station : "          ")
      for block in 0..<5 {
        for i in 0..<104 {
          let value = i == 103 ? 0 : Int(bits[49 * block + (i < 81 ? i / 3 : i - 54)])
          Self.set(&out, Self.pos(block, i), value ^ Self.bit(Self.mask, i))
        }
      }
    } else {
      Self.data(&out, 0, "**********" + station)
      Self.data(&out, 9, station + station)
    }
    return out
  }
  struct Frame {
    // Preserve the socket timestamp through reorder, handoff and gap repair.
    var receivedAt: UInt64 = 0
    let caller: String
    let kind: Kind
    let sequence: Int
    let bits: B
  }
  func parse(_ b: B, echo: Bool = false) -> Frame? {
    guard b.count == 155, b.starts(with: "YSFD".utf8), b[35..<40].elementsEqual(Self.sync),
      b[14..<24].allSatisfy({ (32...126).contains($0) })
    else { return nil }
    let call = String(decoding: b[14..<24], as: UTF8.self).trimmingCharacters(in: .whitespaces)
    guard echo || call != station.trimmingCharacters(in: .whitespaces),
      call.wholeMatch(of: /[A-Z0-9][A-Z0-9\/ -]{1,9}/) != nil,
      let kind = Self.decode(b), (b[34] & 1 == 1) == (kind == .end)
    else { return nil }
    var bits = B()
    if kind == .voice {
      for block in 0..<5 {
        for j in 0..<49 {
          let p = j < 27 ? 3 * j : 54 + j
          var votes = 0
          for k in p..<p + (j < 27 ? 3 : 1) {
            votes += Self.bit(b, Self.pos(block, k)) ^ Self.bit(Self.mask, k)
          }
          bits.append(votes >= (j < 27 ? 2 : 1) ? 1 : 0)
        }
      }
    }
    return Frame(caller: call, kind: kind, sequence: Int(b[34] >> 1), bits: bits)
  }
}
