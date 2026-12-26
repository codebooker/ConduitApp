import Foundation

// Monotonic timestamps for one local press. No account, destination or PCM.
struct PressTiming {
  let start: TimeInterval
  let mode: String
  let headset: Bool
  let online: Bool
  let tone: TalkPermit
  var requested: TimeInterval?
  var finished: TimeInterval?
  var firstInput: TimeInterval?
  var firstPacket: TimeInterval?

  func milliseconds(_ stamp: TimeInterval?) -> Int? {
    guard let stamp, (0...120).contains(stamp - start) else { return nil }
    return Int(((stamp - start) * 1000).rounded())
  }

  var complete: Bool {
    guard let firstInput, milliseconds(firstInput) != nil else { return false }
    if tone != .none {
      guard let requested, let finished,
        start <= requested, requested <= finished, finished <= firstInput else { return false }
    }
    if online {
      guard let firstPacket, firstInput <= firstPacket, milliseconds(firstPacket) != nil else { return false }
    }
    return true
  }
}

// Keep comparable presses together. An interrupted press has no completed
// timings and must not erase previous results.
struct RecentPressTimings {
  private var presses: [PressTiming] = []
  var count: Int { presses.count }

  mutating func add(_ t: PressTiming) {
    guard t.complete else { return }
    if let prior = presses.last {
      guard prior.start != t.start else { return }
      if prior.mode != t.mode || prior.headset != t.headset || prior.tone != t.tone
        || prior.online != t.online {
        presses.removeAll(keepingCapacity: true)
      }
    }
    if presses.count == 5 { presses.removeFirst() }
    presses.append(t)
  }

  func median(_ key: KeyPath<PressTiming, TimeInterval?>) -> Int? {
    guard count >= 3 else { return nil }
    let times = presses.compactMap { $0.milliseconds($0[keyPath: key]) }.sorted()
    guard times.count == count else { return nil }
    return (times[(count - 1) / 2] + times[count / 2] + 1) / 2
  }
}
