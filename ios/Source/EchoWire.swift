import Foundation

struct EchoControl: Equatable {
  let call: String?
  let bye: Bool
  static func station(_ text: String) -> String? {
    guard text.utf8.count <= 15, text.utf8.allSatisfy({ $0 < 128 }) else { return nil }
    let s = text.trimmingCharacters(in: .whitespaces).uppercased()
    guard s.wholeMatch(of: /(?:[A-Z0-9][A-Z0-9\/]{1,11}(?:-[LR])?|\*[A-Z0-9_-]{1,13}\*)/) != nil
    else { return nil }
    return s
  }

  private static func compound(_ kind: UInt8, _ body: Bytes) -> Bytes {
    var result: Bytes = [192, 201, 0, 1, 0, 0, 0, 0, 193, kind, 0, 0, 0, 0, 0, 0]
    result += body
    while !result.count.isMultiple(of: 4) { result.append(0) }
    result[11] = UInt8((result.count - 12) / 4)
    return result
  }
  static let goodbye = compound(203, [7] + Array("jan2002".utf8))
  static func hello(_ raw: String, name: String) -> Bytes? {
    guard let call = station(raw), name.utf8.count <= 80, name.utf8.allSatisfy({ 32...126 ~= $0 })
    else { return nil }
    let label = call.padding(toLength: 15, withPad: " ", startingAt: 0) + name
    var body = Bytes()
    for (index, s) in ["CALLSIGN", label, "CALLSIGN", "08:30"].enumerated() {
      body += [UInt8(index + 1), UInt8(s.utf8.count)]
      body += s.utf8
    }
    return compound(202, body + [0, 0])
  }
  // Validate the entire compound packet before acting on a disconnect.
  static func parse(_ d: Bytes) -> Self? {
    guard (16...4096).contains(d.count), d.count.isMultiple(of: 4) else { return nil }
    var p = 0
    var bye = false
    var call: String?
    while p < d.count {
      let flags = Int(d[p])
      let kind = d[p + 1]
      let count = flags & 31
      let next = p + 4 * (1 + Int(d[p + 2]) * 256 + Int(d[p + 3]))
      guard next <= d.count, flags >> 6 == 3 || flags >> 6 == 1 else { return nil }
      var end = next
      if flags & 32 != 0 {
        let pad = Int(d[next - 1])
        guard p > 0, next == d.count, pad > 0, pad <= next - p - 4 else { return nil }
        end -= pad
      }
      if p == 0 {
        guard kind == 200 || kind == 201, end >= (kind == 201 ? 8 : 28) + 24 * count else {
          return nil
        }
      } else if kind == 202 {
        guard count == 1, end >= p + 9, call == nil else { return nil }
        var i = p + 8
        while i < end && d[i] != 0 {
          guard i + 2 <= end else { return nil }
          let item = d[i]
          let n = Int(d[i + 1])
          i += 2
          guard i + n <= end else { return nil }
          if item == 2 {
            let id = d[i..<(i + n)].prefix(while: { $0 > 32 })
            guard call == nil, let valid = station(String(decoding: id, as: UTF8.self)) else {
              return nil
            }
            call = valid
          }
          i += n
        }
        guard call != nil, i < end, d[i..<end].allSatisfy({ $0 == 0 }) else { return nil }
      } else if kind == 203 {
        let reason = p + 4 + 4 * count
        guard !bye, count > 0, reason <= end else { return nil }
        if reason < end {
          let after = reason + 1 + Int(d[reason])
          guard after <= end, end - after <= 3, d[after..<end].allSatisfy({ $0 == 0 }) else {
            return nil
          }
        }
        bye = true
      } else if kind != 204 || end < p + 12 {
        return nil
      }
      p = next
    }
    return call == nil && !bye ? nil : Self(call: call, bye: bye)
  }
}

struct EchoVoice: Equatable {
  let wire: Bytes
  // Local timing must never change duplicate detection or the wire format.
  let arrivedMS: Int
  static func == (lhs: Self, rhs: Self) -> Bool { lhs.wire == rhs.wire }
  var sequence: UInt16 { UInt16(wire[2]) << 8 | UInt16(wire[3]) }
  var payload: Bytes { Array(wire.dropFirst(12)) }
  init?(_ wire: Bytes, arrivedMS: Int = 0) {
    guard wire.count == 144, wire[0] == 192, wire[1] == 3,
      stride(from: 12, to: 144, by: 33).allSatisfy({ wire[$0] >> 4 == 13 })
    else { return nil }
    self.wire = wire
    self.arrivedMS = arrivedMS
  }
  init?(sequence: UInt16, pcm: [Int16], codec: InternetVoice) {
    guard pcm.count == 640, let packed = codec.encode(pcm, as: .gsm) else { return nil }
    self.init(
      [192, 3, UInt8(sequence >> 8), UInt8(truncatingIfNeeded: sequence), 0, 0, 0, 0, 0, 0, 0, 0]
        + packed)
  }
}

// Times in monotonic milliseconds. Reorder before touching the GSM predictor.
struct EchoPlayout {
  private var opening: (packet: EchoVoice, due: Int)?
  private var pending: [(packet: EchoVoice, due: Int)] = []
  private var next: UInt16?
  private var expected: UInt16?
  typealias Sink = (EchoVoice, Int) -> Void
  var deadline: Int? { opening?.due ?? pending.map(\.due).min() }
  private func distance(_ frame: EchoVoice) -> UInt16 { frame.sequence &- (next ?? frame.sequence) }
  private mutating func emit(_ frame: EchoVoice, _ sink: Sink) {
    let gap = distance(frame)
    next = frame.sequence &+ 1
    sink(frame, Int(gap))
  }
  private mutating func flush(_ sink: Sink) {
    if let first = opening {
      opening = nil
      emit(first.packet, sink)
    }
  }
  mutating func drain(_ now: Int, _ sink: Sink) {
    if let first = opening, now >= first.due { flush(sink) }
    while let first = pending.first, first.packet.sequence == next || now >= (deadline ?? Int.max) {
      let frame = pending.removeFirst().packet
      emit(frame, sink)
    }
  }
  func gapDue(_ now: Int) -> Bool {
    if let opening { return now >= opening.due }
    return !pending.isEmpty && now >= (deadline ?? Int.max)
  }
  // Merge queued speech up to the due packet. A genuine loss before a
  // usable frame must not discard that frame or inflate its loss count.
  mutating func repairDue(_ frames: inout [EchoVoice], at now: Int, _ sink: Sink) -> Bool {
    // The Direct reader can wake with the missing first packet already
    // queued. Only prepend its immediate predecessor before decoding starts.
    if let first = opening {
      guard now >= first.due,
        let index = frames.firstIndex(where: { $0.sequence == (first.packet.sequence &- 1) })
      else { return false }
      emit(frames.remove(at: index), sink)
      flush(sink)
      return true
    }
    var repaired = false
    while let first = pending.first, first.packet.sequence == next || gapDue(now) {
      var limit = distance(first.packet)
      var best: Int?
      for i in frames.indices where distance(frames[i]) < limit {
        best = i
        limit = distance(frames[i])
      }
      if let best {
        emit(frames.remove(at: best), sink)
        repaired = true
      } else {
        emit(pending.removeFirst().packet, sink)
      }
    }
    return repaired
  }
  @discardableResult
  mutating func accept(_ frame: EchoVoice, at now: Int, direct: Bool, _ sink: Sink) -> Bool {
    drain(now, sink)
    if let first = opening {
      let step = frame.sequence &- first.packet.sequence
      if step == 65535 {
        emit(frame, sink)
        flush(sink)
        return true
      }
      guard step > 0, step < 32768 else { return false }
      flush(sink)
    }
    if next == nil {
      if direct && frame.sequence != expected {
        opening = (frame, now + 40)
      } else {
        emit(frame, sink)
      }
      return true
    }
    guard distance(frame) < 32768 else { return false }
    while distance(frame) > 3 && !pending.isEmpty {
      let first = pending.removeFirst().packet
      emit(first, sink)
      drain(now, sink)
    }
    let delta = distance(frame)
    if delta == 0 || delta > 3 {
      emit(frame, sink)
      drain(now, sink)
      return true
    }
    guard !pending.contains(where: { $0.packet.sequence == frame.sequence }) else { return false }
    let index = pending.firstIndex(where: { distance($0.packet) > delta }) ?? pending.count
    pending.insert((frame, now + 80), at: index)
    return true
  }
  mutating func end(_ sink: Sink) {
    flush(sink)
    for item in pending { emit(item.packet, sink) }
    pending.removeAll()
    expected = next
    next = nil
  }
}
