// Playback-only concealment for decoded 8 kHz digital radio speech.
// The receive pipeline delivers loss one 20 ms block at a time.
struct RadioPlayback {
  private var tail: [Int16] = []
  private var continuation: [Int16] = []
  private var recovering = false

  // Match Android Incoming.Playback. Remove DC and reject weak, inconsistent
  // cycles or a loud transient outside the comparison window.
  private static func pitch(_ tail: [Int16]) -> Int {
    var best = 0.88, period = 0
    for lag in 20...100 {
      var dot = 0.0, power = 0.0, left = 0.0, right = 0.0
      for i in 100..<160 {
        let a = Double(tail[i]), b = Double(tail[i - lag])
        left += a
        right += b
        dot += a * b
        power += a * a + b * b
      }
      power -= (left * left + right * right) / 60
      guard power >= 120 * 140 * 140 else { continue }
      let score = 2 * (dot - left * right / 60) / power - 0.0005 * Double(lag)
      if score > best { best = score; period = lag }
    }
    guard period > 0 else { return 0 }
    var recent = 0, cycle = 0, peak = 0
    for i in (160 - max(60, period))..<160 {
      let square = Int(tail[i]) * Int(tail[i])
      if i >= 100 { recent += square }
      if i >= 160 - period { cycle += square; peak = max(peak, square) }
    }
    return cycle * 60 <= 2 * recent * period && peak * 60 <= 16 * recent ? period : 0
  }

  // Fit the remaining timing error to the slope of the previous cycle.
  // Only adjust if the shift explains at least half of the mismatch.
  private static func refine(_ tail: [Int16], _ period: Int) -> Double {
    let base = Double(period)
    guard period > 0 else { return base }
    var dot = 0.0, power = 0.0, error = 0.0
    for i in 101..<160 {
      let j = i - period
      let slope = (Double(tail[j + 1]) - Double(tail[j - 1])) * 0.5
      let difference = Double(tail[j]) - Double(tail[i])
      dot += slope * difference
      power += slope * slope
      error += difference * difference
    }
    guard power > 0, error > 0, dot * dot >= 0.5 * power * error else { return base }
    let offset = dot / power
    return abs(offset) > 0.55 ? base : base + offset
  }

  private static func predicted(
    _ tail: [Int16], period: Int, exact: Double, index: Int, end: Int, taper: Int
  ) -> Int16 {
    let phase = index % period
    var value = Int(tail[160 - period + phase])
    if exact != Double(period) {
      // Wrap inside the checked cycle without rounding each repetition.
      let cycles = (Double(index + 1) / exact).rounded(.up)
      let at = max(Double(160 - period), min(159, Double(160 + index) - cycles * exact))
      let j = min(158, Int(at))
      let step = Double(tail[j + 1]) - Double(tail[j])
      value = Int((Double(tail[j]) + step * (at - Double(j)) + 0.5).rounded(.down))
    }
    // Keep the smooth entry into the gap. At later cycle boundaries,
    // correct only the period mismatch, bounded by the original crossfade.
    if phase < 4 && (exact == Double(period) || index < 4) {
      let last = Int(tail[159])
      var join = last
      if index >= period {
        let aligned = value + last - Int(tail[159 - period])
        join = max(min(value, last), min(max(value, last), aligned))
      }
      value = (value * phase + join * (4 - phase)) / 4
    }
    return Int16(value * min(taper, end - index) / taper)
  }

  // IAX timestamps give the exact length of a short hole. Only use the
  // previous decoded packet, never a prediction from a previous gap.
  static func iaxGap(previous: [Int16], next: Int16, milliseconds: Int) -> [Int16] {
    guard (5...200).contains(milliseconds) else { return [] }
    let count = min(60, milliseconds) * 8
    var fill = [Int16](repeating: 0, count: count)
    let period = previous.count == 160 ? pitch(previous) : 0
    let last = Int(previous.last ?? 0)
    if period > 0 {
      let exact = refine(previous, period)
      let end = min(320, count) - 1
      let taper = max(end - 79, (end + 1) / 2)
      for i in 0..<end {
        fill[i] = predicted(previous, period: period, exact: exact, index: i, end: end, taper: taper)
      }
    }
    let ramp = min(24, count / 2)
    for i in 0..<ramp {
      if period == 0 { fill[i] = Int16(last * (ramp - i - 1) / ramp) }
      let j = count - 1 - i
      fill[j] = Int16((Int(next) * (ramp - i - 1) + Int(fill[j]) * (i + 1)) / ramp)
    }
    return fill
  }

  mutating func render(_ input: [Int16], missing: Bool, multiBlock: Bool) -> [Int16] {
    precondition(input.count == 160)
    if !missing {
      var output = input
      if recovering {
        // If real speech arrives early, blend out the remaining prediction.
        for i in 0..<24 {
          let predicted = continuation.isEmpty ? 0 : Int(continuation[i])
          output[i] = Int16((predicted * (24 - i) + Int(input[i]) * i) / 24)
        }
      }
      recovering = false
      continuation = []
      tail = output
      return output
    }
    recovering = true
    if !continuation.isEmpty {
      defer { continuation = [] }
      return continuation
    }
    var fill = [Int16](repeating: 0, count: 160)
    guard tail.count == 160 else { return fill }
    defer { tail = [] }
    let period = Self.pitch(tail)
    if period == 0 {
      // Do not replay an unvoiced consonant or an earlier impulse.
      let last = Int(tail[159])
      for i in 0..<24 { fill[i] = Int16(last * (23 - i) / 23) }
      return fill
    }
    let exact = Self.refine(tail, period)
    let end = multiBlock ? 319 : 159
    let taper = max(end - 79, (end + 1) / 2)
    if multiBlock { continuation = fill }
    for i in 0..<end {
      let sample = Self.predicted(tail, period: period, exact: exact, index: i, end: end, taper: taper)
      if i < 160 { fill[i] = sample } else { continuation[i - 160] = sample }
    }
    return fill
  }
}
