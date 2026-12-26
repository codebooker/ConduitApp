import Foundation

// One clear-voice IMBE word per record. Group, source and algorithm are
// distributed across an 18-record cycle and must be checked afresh.
struct P25 {
  let source: UInt32
  let group: UInt32
  static func padding(_ total: Int) -> Int { (18 - total % 18) % 18 }
  static let end: Bytes = [128] + Bytes(repeating: 0, count: 16)
  static let lengths = [22, 14, 17, 17, 17, 17, 17, 17, 16]
  static let offsets = [10, 1, 5, 5, 5, 5, 5, 5, 4]
  static let control: [UInt32] = [
    0, 0, 0, 0, 0, 0xf09d6a, 0x19d426, 0xe0eb7b, 0, 0, 0, 0, 0, 0, 0x800000, 0xacb8a4, 0x9bdc75, 0,
  ]
  func packet(_ seq: UInt32, _ bits: Bytes) -> Bytes {
    precondition(bits.count == 11)
    let i = Int(seq % 18)
    let slot = i % 9
    var b = Bytes(repeating: 0, count: Self.lengths[slot])
    b[0] = UInt8(0x62 + i)
    switch slot {
    case 0: b.replaceSubrange(1...9, with: [2, 2, 12, 11, 18, 100, 0, 0, 128])
    case 8: b[3] = 2
    default:
      if slot != 1 {
        let field = i == 3 ? group : i == 4 ? source : Self.control[i]
        b.replaceSubrange(1...3, with: field.triple)
      }
      b[b.count - 1] = 2
    }
    let offset = Self.offsets[slot]
    b.replaceSubrange(offset..<offset + 11, with: bits)
    return b
  }
  struct Word: Equatable {
    let index: Int
    let field: UInt32
    let voice: Bytes
    init?(_ bytes: Bytes) {
      guard let type = bytes.first, (0x62...0x73).contains(type) else { return nil }
      index = Int(type) - 0x62
      let slot = index % 9
      let start = P25.offsets[slot]
      guard bytes.count == P25.lengths[slot] else { return nil }
      field = bytes[1...3].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
      voice = Array(bytes[start..<start + 11])
    }
  }
}

// One bounded reorder window. Do not borrow control words from an earlier
// cycle. Empty data marks a missing 20 ms interval for PCM concealment.
struct P25Stream {
  typealias Speech = (String, Bytes, receivedAt: UInt64)
  // Verification can take a full 360 ms cycle. Count additional dispatch
  // delay against startup padding, while expiring each word independently.
  func startupAge(_ oldest: TimeInterval, now: TimeInterval) -> TimeInterval {
    min(oldest, max(0, now - lastVerifiedAt))
  }
  // Each delivery may block in the decoder. Check the next five words only
  // when ready to deliver them, including any previously held gap.
  static func nextBatch(_ words: [Speech], index: inout Int, age: (UInt64) -> TimeInterval?)
    -> (caller: String, audio: Bytes, age: TimeInterval)?
  {
    while index < words.count {
      let (caller, first, receipt) = words[index]
      index += 1
      guard var oldest = age(receipt) else { continue }
      if first.isEmpty { return (caller, [], oldest) }
      var packet = first
      packet.reserveCapacity(55)
      while index < words.count, packet.count < 55, words[index].0 == caller,
        !words[index].1.isEmpty, let next = age(words[index].receivedAt)
      {
        oldest = max(oldest, next)
        packet += words[index].1
        index += 1
      }
      return (caller, packet, oldest)
    }
    return nil
  }
  private var receipts = [Int: UInt64]()
  private var openingReceipts = [Int: UInt64]()
  private var words = [Int: P25.Word]()
  private var opening = [Int: P25.Word]()
  // Retain controls for validation, but never replay speech already buffered
  // while the audio session was interrupted, even as loss concealment.
  private var firstAllowed = 0
  private var openingFirstAllowed = 0
  mutating func skipBufferedSpeech() {
    firstAllowed = opening.isEmpty ? high + 1 : 18
    openingFirstAllowed = (opening.keys.max() ?? -1) + 1
    // END covers every outstanding slot. Preserve the next opening's
    // control metadata, but don't let the old deadline produce audio.
    if ending { advanceCycle() }
  }
  // Reordering uses processing time. Only words in a verified cycle may
  // move the caller deadline, and they keep their original receive time.
  private var latestArrival = -Double.infinity
  private(set) var lastVerifiedAt = -Double.infinity
  private var stamp = -Double.infinity
  private var ending = false
  private var previous: UInt32?
  // A new cycle can already be buffering while the prior speaker ends.
  var turnClosed: Bool { previous == nil }
  private var previousEndUntil = -Double.infinity
  private var previousTail = [P25.Word?](repeating: nil, count: 4)
  private var tailUntil = -Double.infinity
  private(set) var due: TimeInterval?
  private var high: Int { words.keys.max() ?? -1 }
  // No caller is known until this cycle passes the metadata checks.
  func bufferedOpening(_ now: TimeInterval) -> TimeInterval {
    guard !words.isEmpty, !ending, now - stamp <= 0.32 else { return 0 }
    // Allow one 360 ms cycle, a gap timer and a final packet period.
    return max(0, (due ?? (stamp + 0.46)) + 0.02 - now)
  }
  private mutating func discardCycle() {
    // END still bounds late arrivals when the old cycle was incomplete.
    let deadline = tailUntil
    // accept can return an older batch drained on this same read.
    let verifiedAt = lastVerifiedAt
    self = P25Stream()
    lastVerifiedAt = verifiedAt
    tailUntil = deadline
  }
  mutating func accept(_ frame: P25.Word?, _ radio: P25, _ now: TimeInterval,
                       arrivedAt: TimeInterval? = nil, receivedAt: UInt64 = 0, activity: () -> Void = {}) -> [Speech] {
    var output = drain(radio, now)
    // Nine-word batches can arrive 180 ms apart. Never combine a stale
    // opening with the clear marker from a later 360 ms cycle.
    if now - stamp > 0.32 { discardCycle() }
    guard let frame else {
      if ending || (now < tailUntil && high < 4 && previous == nil) { return output }
      tailUntil = now + 0.09
      // END is unnumbered. A recently completed cycle can be followed by
      // a few opening words before its END. Never carry a source or
      // algorithm marker across the boundary.
      if words.isEmpty || (previous != nil && now <= previousEndUntil && high < 4) {
        previous = nil
        return output
      }
      // END can overtake a voice word, never accept missing controls after it.
      guard verified(radio) else {
        discardCycle()
        return output
      }
      ending = true
      due = min(due ?? .infinity, now + 0.09)
      return output
    }
    let i = frame.index
    // Draining END can promote a buffered reply on this same read.
    // Keep expired markers and tail words out of its opening for one reorder window,
    // without holding audio or extending the END deadline.
    if !ending && now < tailUntil + 0.09 && high < 8 && i >= 14 { return output }
    // A finished cycle can be followed by delayed copies even without
    // END. Until the next cycle reaches slot 9, keep its predecessor's
    // marker and last three voice words out of the new reorder window.
    // Use the fixed completion horizon so duplicates cannot extend it.
    if !ending && now <= previousEndUntil && high < 9 && i >= 14 {
      let prior = previousTail[i - 14]
      // A concealed slot has no bytes to match. Once the first nine
      // words have arrived, allow a reordered second batch as usual.
      if prior == frame || (prior == nil && high < 8) { return output }
    }
    // A duplicate from the first batch can trail the second batch.
    // These speech slots cannot identify a new caller. Do not let an
    // exact repeat flush the tail or renew the busy-channel timer.
    if (5...8).contains(i), high >= 9, now - stamp <= 0.12, words[i] == frame {
      return output
    }
    activity()
    if ending && i <= 2 {
      // Keep the old deadline. A late tail may still complete the verified
      // cycle, but the next opening must supply its own control words.
      if i == 2, let old = opening[i], old.field != frame.field {
        discardCycle()
        return output
      }
      if opening[i] == nil {
        opening[i] = frame
        openingReceipts[i] = receivedAt
      }
      return output
    }
    if ending && (i < 5 || (i < 14 && !opening.isEmpty)) {
      output += finish(radio)
    }
    if ending && (i <= 14 || words[i] != nil) { return output }
    // Once another opening has started, only late speech from slots
    // 15–17 can complete the old tail. Never backfill its control fields.
    if !opening.isEmpty {
      if i == 14 {
        if words[i]?.field != frame.field { words.removeValue(forKey: i) }
        return output
      }
      if (3...13).contains(i) { output += finish(radio) }
    }
    if !ending && high >= 9 && i < 9 && (i < 3 || words[i] != nil || now - stamp > 0.12) {
      if words[i] == frame && now - stamp < 0.045 && high < 14 { return output }
      if high >= 14 && (high < 17 || words[15] == nil || words[16] == nil) && i <= 2 {
        if i == 2, let old = opening[i], old.field != frame.field {
          discardCycle()
          return output
        }
        if opening[i] == nil {
          opening[i] = frame
          openingReceipts[i] = receivedAt
        }
        due = min(due ?? .infinity, now + 0.09)
        return output
      }
      output += finish(radio)
    }
    if let old = words[i] {
      if old == frame { return output }
      // Conflicting metadata invalidates this candidate cycle.
      if [2, 3, 4, 14].contains(i) && old.field != frame.field { discardCycle() }
      return output
    }
    stamp = now
    latestArrival = max(latestArrival, arrivedAt ?? now)
    words[i] = frame
    receipts[i] = receivedAt
    if words.count == 18 || (!opening.isEmpty && (15...17).allSatisfy({ words[$0] != nil })) {
      output += finish(radio)
    } else if high == 17 || (high >= 14 && due == nil) {
      due = min(due ?? .infinity, now + 0.1)
    }
    return output
  }
  mutating func drain(_ radio: P25, _ now: TimeInterval) -> [Speech] {
    guard let due, now >= due else { return [] }
    return finish(radio)
  }
  private func verified(_ radio: P25) -> Bool {
    guard let kind = words[2]?.field, kind & 0xff0040 == 0, words[3]?.field == radio.group,
      let source = words[4]?.field, source > 0, source != radio.source,
      words[14]?.field == 0x800000
    else { return false }
    return true
  }
  private mutating func advanceCycle() {
    firstAllowed = openingFirstAllowed
    openingFirstAllowed = 0
    // The promoted prefix only contains slots 0–2. A valid cycle
    // still needs fresh group, source and clear controls after it.
    latestArrival = -.infinity
    receipts = openingReceipts
    openingReceipts = [:]
    words = opening
    opening = [:]
    due = nil
    if ending { previous = nil }
    ending = false
  }
  private mutating func finish(_ radio: P25) -> [Speech] {
    defer { advanceCycle() }
    guard verified(radio), let source = words[4]?.field else {
      previous = nil
      return []
    }
    let first = max(firstAllowed, previous == source ? 0 : (words.keys.min() ?? 0))
    if first < 18 { lastVerifiedAt = latestArrival }
    previous = source
    previousEndUntil = stamp + 0.12
    for i in 14...17 { previousTail[i - 14] = words[i] }
    // Anchor missing slots to the next received word. A missing suffix
    // uses the final received word. Never date a gap from timer expiry.
    guard let tail = receipts[high] else { return [] }
    var anchor = tail
    var result = [Speech]()
    for i in (first..<18).reversed() {
      if let receipt = receipts[i] { anchor = receipt }
      result.append((String(source), words[i]?.voice ?? [], anchor))
    }
    return result.reversed()
  }
}
