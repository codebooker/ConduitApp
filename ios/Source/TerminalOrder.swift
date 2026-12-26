import Foundation

// REWIND voice and empty ends lack a source. Only infer a previous
// speaker when two station headers share a short, continuous sequence.
struct RewindHandoff {
  private var current: (id: UInt32, header: UInt32, last: UInt32, time: Double)?
  private var previous: (id: UInt32, header: UInt32, until: Double)?
  private func behind(_ n: UInt32, at now: Double) -> UInt32? {
    guard let current, let previous, now < previous.until,
      n &- previous.header < current.header &- previous.header
    else { return nil }
    return current.header &- n
  }
  func priorTail(_ n: UInt32, at now: Double) -> Bool {
    guard let distance = behind(n, at: now) else { return false }
    return distance <= 4
  }
  mutating func header(_ n: UInt32, from id: UInt32, active: Bool, at now: Double) -> Bool {
    if active && id == previous?.id && behind(n, at: now) != nil { return false }
    if let old = current, active && old.id == id { return true }
    if let old = current, old.id != id, now - old.time <= 1.2,
      (1...4).contains(n &- old.last), (1...0x7fff_ffff).contains(n &- old.header)
    {
      previous = (old.id, old.header, now + 1.2)
    } else {
      previous = nil
    }
    current = (id, n, n, now)
    return true
  }
  mutating func voice(_ n: UInt32, at now: Double) {
    guard let old = current, (1...0x7fff_ffff).contains(n &- old.last) else { return }
    current = (old.id, old.header, n, now)
  }
}

// REWIND numbers 60 ms bursts with UInt32. DPlus repeats 0...20 every 420 ms.
// Keep only a short forward window. Each packet owns its original deadline.
struct TerminalOrder {
  private struct Packet {
    let number: UInt32
    let bytes: Bytes
    let deadline: TimeInterval
    let expires: TimeInterval
  }
  private var last: UInt32?
  private var opening: UInt32?
  mutating func startDMR(_ header: UInt32) {
    opening = header
  }
  private var stamp: TimeInterval = 0
  private var pending = [Packet]()
  private var dmr = false
  private var end: (number: UInt32, deadline: TimeInterval)?
  var ending: Bool { end != nil }
  private var window: TimeInterval { dmr ? 0.075 : 0.055 }
  var due: TimeInterval? {
    let gap = pending.map(\.deadline).min()
    guard let end else { return gap }
    return min(gap ?? .infinity, end.deadline)
  }

  // An end marker occupies the sequence slot after the final voice.
  // Wait only for a small, unambiguous gap. Repeated ends never extend it.
  mutating func holdEnd(_ number: UInt32, now: TimeInterval) -> Bool {
    if ending { return true }
    guard last != nil, dmr || number <= 20 else { return false }
    let step = distance(number)
    guard (2...5).contains(step), pending.allSatisfy({ distance($0.number) < step }) else {
      return false
    }
    end = (number, now + window)
    return true
  }

  func finished(_ now: TimeInterval) -> Bool {
    guard let end else { return false }
    return now >= end.deadline || distance(end.number) == 1
  }

  private func distance(_ number: UInt32) -> UInt32 {
    guard let last else { return 1 }
    return dmr ? number &- last : (number + 21 - last) % 21
  }

  // One age per returned frame, including repair markers.
  private(set) var deliveryAges: [TimeInterval] = []
  mutating func drain(_ now: TimeInterval, flush: Bool = false) -> [Bytes] {
    deliveryAges.removeAll(keepingCapacity: true)
    return drainPending(now, flush: flush)
  }

  private mutating func drainPending(_ now: TimeInterval, flush: Bool = false) -> [Bytes] {
    var result = [Bytes]()
    while let next = pending.first {
      let step = distance(next.number)
      guard step == 1 || flush || now >= (due ?? now) else { break }
      pending.removeFirst()
      // Advance past expired packets without inventing repairs for them.
      guard now < next.expires else {
        opening = nil
        last = next.number
        continue
      }
      let start = result.count
      if opening == nil && step > 1 && step <= (dmr ? 3 : 5) {
        // One empty payload denotes one 20 ms codec erasure.
        result += Array(repeating: Bytes(), count: Int(step - 1) * (dmr ? 3 : 1))
      }
      opening = nil
      last = next.number
      result.append(next.bytes)
      deliveryAges += repeatElement(max(0, now + 1.2 - next.expires), count: result.count - start)
    }
    return result
  }

  mutating func accept(_ number: UInt32, _ bytes: Bytes, dmr: Bool, now: TimeInterval, age: TimeInterval = 0) -> [Bytes] {
    deliveryAges.removeAll(keepingCapacity: true)
    guard bytes.count == (dmr ? 27 : 9), dmr || number <= 20 else { return [] }
    // The receive callback can win the race with an overdue timer. Only
    // accept an unfilled position before the queued speech or end.
    let fillsGap = dmr && self.dmr && last != nil && now - stamp <= 0.75
      && due.map { now >= $0 } == true
      && (end?.number ?? pending.last?.number).map {
        distance(number) > 0 && distance(number) < distance($0)
      } == true && !pending.contains(where: { $0.number == number })
    var result = fillsGap ? [] : drainPending(now)
    if let end, (!fillsGap && finished(now)) || distance(number) >= distance(end.number) {
      return result
    }
    if !ending && !dmr && now - stamp > 0.2 && pending.isEmpty { last = nil }
    self.dmr = dmr
    // A few servers count voice independently. Seed only when the
    // first burst is close enough to be an out-of-order opening.
    if dmr, let opening, last == nil, (2...4).contains(number &- opening) {
      last = opening
    }
    let step = distance(number)
    guard step > 0, step <= (dmr ? 0x7fff_ffff : 10),
      !pending.contains(where: { $0.number == number })
    else { return result }
    stamp = now
    if step > 4 {
      result += drainPending(now, flush: true)
      last = nil
    }
    let index = pending.firstIndex { distance($0.number) > step } ?? pending.count
    pending.insert(
      Packet(number: number, bytes: bytes, deadline: now + window, expires: now - age + 1.2), at: index)
    return result + drainPending(now)
  }
}
