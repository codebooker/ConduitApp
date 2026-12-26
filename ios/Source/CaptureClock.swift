import Foundation

/// Date microphone samples before dispatching their speech, even when
/// the engine supplies a continuous sample counter without a host time.
struct CaptureClock {
  private var expected: Int64?
  private var rate: Double = 0
  private var next: ContinuousClock.Instant?

  mutating func oldest(
    callback: ContinuousClock.Instant, hostStamp: ContinuousClock.Instant?,
    position: Int64?, frames: Int, sampleRate: Double
  ) -> ContinuousClock.Instant {
    let stamp = hostStamp.flatMap { $0 <= callback ? $0 : nil }
    guard let position, frames > 0, sampleRate.isFinite, sampleRate >= 8000 else {
      self = CaptureClock()
      return stamp ?? callback
    }
    // A dropped buffer, rate change or counter restart breaks continuity.
    // A valid host timestamp always takes precedence over extrapolation.
    let prior = position == expected && sampleRate == rate ? next : nil
    let first = stamp ?? min(callback, prior ?? callback)
    let (end, overflow) = position.addingReportingOverflow(Int64(frames))
    expected = overflow ? nil : end
    rate = sampleRate
    next = first.advanced(by: .seconds(Double(frames) / sampleRate))
    return first
  }
}
