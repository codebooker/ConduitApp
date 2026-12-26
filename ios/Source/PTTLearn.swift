// Only active during the user's short Settings check. Neither a held key at
// entry nor a gap in sampling proves a deliberate press and release.
struct PTTLearn {
  enum State: Equatable {
    case neutral, listening
    case holding(Int)
    case release(Int)
    case found(Int)
    case expired
  }
  private(set) var state: State = .neutral
  private let end: Double
  private var previous: Double?
  private var start = 0.0
  init(now: Double) { end = now + 15 }

  mutating func sample(_ keys: [Int], at now: Double) {
    switch state {
    case .expired, .found: return
    default: break
    }
    guard now < end else {
      state = .expired
      return
    }
    if let previous, now < previous || now - previous > 0.2 { state = .neutral }
    previous = now
    if keys.isEmpty {
      if case .release(let key) = state { state = .found(key) } else { state = .listening }
      return
    }
    guard keys.count == 1, let key = keys.first, (1...20).contains(key) else {
      state = .neutral
      return
    }
    switch state {
    case .listening:
      start = now
      state = .holding(key)
    case .holding(let held) where held == key:
      if now - start >= 0.35 { state = .release(key) }
    case .release(let held) where held == key: break
    default: state = .neutral
    }
  }
}
