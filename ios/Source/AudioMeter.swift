import Combine
import Foundation

// Hold the largest sample in each 60 ms display window. No polling when
// the stream stops. The clock is monotonic even across time zone changes.
struct MeterWindow {
  private var pending: Float?
  private var lastInput = -Double.infinity
  private(set) var due: Double?
  private(set) var level: Float = 0
  mutating func sample(_ peak: Float, at now: Double) {
    lastInput = now
    if let deadline = due {
      pending = max(pending ?? 0, peak)
      due = min(deadline, now + 0.06)
    } else {
      level = peak
      due = now + 0.06
    }
  }
  mutating func tick(_ now: Double) {
    guard let due, due <= now else { return }
    if now - lastInput >= 0.4 {
      self = MeterWindow()
    } else if let pending {
      level = pending
      self.pending = nil
      self.due = min(now + 0.06, lastInput + 0.4)
    } else {
      self.due = lastInput + 0.4
    }
  }
}

// Only the meter observes this object. No screen-wide publishes per frame.
final class AudioMeter: ObservableObject {
  @Published private(set) var level: Float = 0
  // Truncating negative dB toward zero turns near-full-scale peaks into 0 dBFS.
  var wholeDecibels: Int? {
    guard level.isFinite && level > 0 else { return nil }
    return Int(floor(20 * log10(min(Double(level), 1))))
  }
  // Keep the last segment for the final 0.1 dB. A normal -2 dB peak
  // should leave visible headroom even on a short 20-segment meter.
  var segments: Int {
    guard level.isFinite && level > 0 else { return 0 }
    let db = 20 * log10(Double(level))
    if db >= -0.1 { return 20 }
    return max(0, min(19, Int(ceil((db + 60) / 3))))
  }
  private var window = MeterWindow()
  private var timer: Timer?
  var visible = true {
    didSet { if !visible { reset() } }
  }
  var scheduled: Bool { timer?.isValid == true }
  deinit { timer?.invalidate() }
  func reset() {
    timer?.invalidate()
    timer = nil
    window = MeterWindow()
    if level != 0 { level = 0 }
  }
  func sample(_ peak: Float) {
    guard visible else { return }
    let due = window.due
    window.sample(peak, at: ProcessInfo.processInfo.systemUptime)
    if window.due != due { schedule() }
  }
  private func schedule() {
    if level != window.level { level = window.level }
    timer?.invalidate()
    timer = nil
    guard let due = window.due else { return }
    let next = Timer(
      timeInterval: max(0.001, due - ProcessInfo.processInfo.systemUptime), repeats: false
    ) { [weak self] _ in
      guard let self else { return }
      self.window.tick(ProcessInfo.processInfo.systemUptime)
      self.schedule()
    }
    timer = next
    RunLoop.main.add(next, forMode: .common)
  }
}
