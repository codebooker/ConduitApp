import Foundation

// Live speech is mono 8 kHz. Track progress in samples, including call priming.
// A checkpoint every 100 ms avoids dispatching back to the UI for each frame.
struct LiveQueue {
  // The playback budget keeps running through sleep, even if the next
  // packet is delivered immediately after waking. Keep this clock local
  // to playout. The receive meter still measures active decoding time.
  private static let origin = ContinuousClock.now
  static var now: TimeInterval { origin.duration(to: .now) / .seconds(1) }

  struct Mark {
    let epoch: UInt64
    let end: Int
  }
  private var epoch: UInt64 = 0
  private var scheduled = 0
  private var consumed = 0
  var backlog: Int { scheduled - consumed }
  private var estimatedEnd: TimeInterval = 0

  // Check on the next live packet only. A short call can strand a buffer
  // well below the hard cap. Never time out an unmarked tail, or charge
  // the player for audio that is still scheduled ahead of a checkpoint.
  private var latestMark = 0
  private var progressDue: TimeInterval?
  func stalled(at now: TimeInterval) -> Bool {
    guard let progressDue else { return false }
    return now >= progressDue + 0.6
  }

  // Completions are deliberately sparse. Use elapsed time to avoid treating
  // a short, already-played tail as queued speech after a long silence.
  // Conversely a completion can only reduce this estimate. The hard overflow
  // limit still uses actual completions exclusively.
  private func remaining(at now: TimeInterval) -> TimeInterval {
    min(Double(backlog) / 8000, max(0, estimatedEnd - now))
  }
  func startup(target: Int, at now: TimeInterval, age: TimeInterval = 0) -> (padding: Int, ahead: Int) {
    let queued = Int((remaining(at: now) * 8000).rounded())
    let waited = age.isFinite && age > 0 ? Int((min(age, Double(target) / 8000) * 8000).rounded()) : 0
    let padding = max(0, target - waited - queued)
    return (padding, queued + padding)
  }

  static let maxBacklogMS = 1200
  // Socket receipt, resume and dispatch use the same monotonic nanosecond clock.
  static func reflectorAge(receipt: UInt64, resume: UInt64, now: UInt64) -> TimeInterval? {
    guard receipt >= resume, receipt <= now else { return nil }
    let ns = now - receipt
    guard ns < UInt64(maxBacklogMS) * 1_000_000 else { return nil }
    return Double(ns) / 1e9
  }
  // Reordered packets have an age at release. Include the time spent
  // delivering earlier frames and closing the preceding caller.
  static func deliveryAge(_ age: TimeInterval, released: UInt64, resume: UInt64, now: UInt64) -> TimeInterval? {
    guard age.isFinite, age >= 0, age < Double(maxBacklogMS) / 1000 else { return nil }
    let waited = UInt64((age * 1e9).rounded())
    guard released >= waited else { return nil }
    return reflectorAge(receipt: released - waited, resume: resume, now: now)
  }
  func wouldOverflow(_ count: Int) -> Bool { backlog + count > Self.maxBacklogMS * 8 }

  mutating func append(_ count: Int, at now: TimeInterval = Self.now)
    -> Mark?
  {
    estimatedEnd = now + remaining(at: now) + Double(count) / 8000
    let previous = scheduled
    scheduled += count
    guard previous / 800 != scheduled / 800 else { return nil }
    latestMark = scheduled
    if progressDue == nil { progressDue = estimatedEnd }
    return Mark(epoch: epoch, end: scheduled)
  }

  mutating func complete(_ mark: Mark, at now: TimeInterval = Self.now) {
    guard epoch == mark.epoch, mark.end > consumed else { return }
    consumed = mark.end
    progressDue = consumed == latestMark ? nil : now
  }

  mutating func reset() {
    epoch &+= 1
    scheduled = 0
    consumed = 0
    estimatedEnd = 0
    latestMark = 0
    progressDue = nil
  }
}
