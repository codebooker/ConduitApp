import Combine
import Foundation

// Aggregate raw decoder samples before speaker processing. Store only
// totals. Pauses encoded by the sender count, locally repaired speech does not.
struct ReceivedPower: Equatable {
  private(set) var samples = 0
  private(set) var magnitude = 0
  private(set) var fullScaleSamples = 0
  private var energy = 0.0

  mutating func observe(_ frames: [[Int16]], excluding repairs: [Range<Int>] = []) -> Float {
    var peak = 0
    func measure(_ span: ArraySlice<Int16>) {
      var sum: Int64 = 0
      for value in span {
        if value == .min || value == .max { fullScaleSamples += 1 }
        let x = Int(value)
        peak = max(peak, abs(x))
        sum += Int64(x * x)
      }
      energy += Double(sum)
      samples += span.count
    }
    for frame in frames {
      var start = 0
      for gap in repairs {
        measure(frame[start..<gap.lowerBound])
        start = gap.upperBound
      }
      measure(frame[start...])
    }
    magnitude = max(magnitude, peak)
    return Float(peak) / 32768
  }

  var peakDB: Double? { magnitude > 0 ? 20 * log10(Double(magnitude) / 32768) : nil }
  var rmsDB: Double? { energy > 0 ? 10 * log10(energy / Double(samples) / (32768 * 32768)) : nil }
  static func label(_ db: Double?) -> String {
    guard let db else { return "Silence" }
    if db < 0 && db > -0.05 { return "<0 dBFS" }
    return String(format: "%.1f dBFS", db)
  }
}

// Match Android RadioSignal. Compare the exact same 160 original samples
// on either side of playback processing. Carry short IAX runs across gaps.
struct PlaybackPower: Equatable {
  private var count = 0
  private var rawBlock = 0.0, processedBlock = 0.0
  private var rawEnergy = 0.0, processedEnergy = 0.0
  private(set) var samples = 0

  mutating func observe(_ raw: [Int16], _ processed: [Float], excluding repairs: [Range<Int>]) {
    guard raw.count == processed.count else { return }
    func measure(_ range: Range<Int>) {
      for i in range {
        let x = Double(raw[i]), y = Double(processed[i]) * 32768
        rawBlock += x * x
        processedBlock += y * y
        count += 1
        if count == 160 {
          // The unmodified input controls eligibility, even for loud output.
          if rawBlock >= 160 * 104 * 104 {
            samples += 160
            rawEnergy += rawBlock
            processedEnergy += processedBlock
          }
          count = 0
          rawBlock = 0
          processedBlock = 0
        }
      }
    }
    var start = 0
    for gap in repairs {
      measure(start..<gap.lowerBound)
      start = gap.upperBound
    }
    measure(start..<raw.count)
  }

  private func db(_ energy: Double) -> Double? {
    guard samples > 0, energy > 0 else { return nil }
    return 10 * log10(energy / Double(samples) / (32768 * 32768))
  }
  var before: Double? { db(rawEnergy) }
  var after: Double? { db(processedEnergy) }
}

// Count time represented in the receive pipeline, including replacement
// speech. A single missing datagram may account for several codec frames.
struct ReceiveSummary: Equatable {
  enum Unit: Equatable {
    case packets(Int), frames, iax, unavailable
  }
  var unit = Unit.packets(1)
  var underruns = 0
  var startupMS: Int?
  var paddingMS: Int?
  var queueResets = 0
  var maxLateMS = 0
  var packetCounts: (received: Int, missing: Int)? {
    guard case .packets(let width) = unit, width > 0, blocks % width == 0,
      filledSamples % (160 * width) == 0 else { return nil }
    return ((blocks - filled) / width, filled / width)
  }
  var lossText: String {
    guard blocks > 0 else { return "Waiting for voice" }
    switch unit {
    case .frames: return "Frame loss   " + gapLabel
    case .iax: return "Filled   \(filledMS) ms"
    case .unavailable: return "Loss unavailable"
    case .packets: return packetCounts == nil ? "Audio gaps   " + gapLabel : "Packet loss   " + gapLabel
    }
  }
  var power = ReceivedPower()
  var playback = PlaybackPower()
  var levelingEnabled: Bool?
  var levelReport: String {
    guard power.samples > 0 else { return "No decoded audio to measure." }
    let partial = power.samples < blocks * 160 - filledSamples ? " (partial)" : ""
    return
      "Peak \(ReceivedPower.label(power.peakDB))\nAverage (RMS) \(ReceivedPower.label(power.rmsDB))\(partial)\nFull-scale samples  \(power.fullScaleSamples) of \(power.samples)\n\nMeasured before leveling and volume changes. Replacement audio is excluded."
  }
  var active = false
  var blocks = 0
  var filledSamples = 0
  var filled: Int { filledSamples / 160 }
  // Missing entire P25 cycles cannot be counted from sequence numbers.
  // Keep timing estimates out of the codec and power measurements.
  var estimated = 0
  var interruptions = 0
  var percent: Double {
    blocks == 0 ? 0 : 100 * Double(filledSamples + estimated * 160) / Double((blocks + estimated) * 160)
  }
  var gapLabel: String {
    let value = percent > 0 && percent < 0.05 ? "<0.1" : String(format: "%.1f", percent)
    return (estimated > 0 ? "≈" : "") + value + "%"
  }
  var gapReport: String {
    let confirmed = "Conduit filled in \(filledMS) ms of missing audio."
    if estimated == 0 {
      return confirmed
        + " The percentage measures replacement audio. Long gaps or losses upstream may go undetected."
    }
    return confirmed
      + " P25 timing suggests another \(estimated * 20) ms missing across \(interruptions) short pause(s). The estimate includes these pauses. Delayed packets can look like loss."
  }
  var seconds: Double { Double(blocks + estimated) * 0.02 }
  var filledMS: Int { filledSamples / 8 }
}

final class ReceiveStats: ObservableObject {
  @Published private(set) var display = ReceiveSummary()
  private(set) var running = ReceiveSummary()
  // Device output callbacks are batched. Estimate late refills from the
  // actual 8 kHz samples submitted, independent of delayed UI callbacks.
  private var due: TimeInterval?
  func beginOutput(buffer: Int, at now: TimeInterval, ahead: Int? = nil, padding: Int? = nil) {
    if running.startupMS == nil {
      running.startupMS = buffer / 8
      running.paddingMS = ((padding ?? buffer) + 4) / 8
    }
    due = now + Double(ahead ?? buffer) / 8000
  }
  func resetOutputQueue() {
    running.queueResets += 1
    due = nil
  }
  func submitted(_ samples: Int, at now: TimeInterval, overflow: Bool) {
    guard samples > 0 else { return }
    if overflow { resetOutputQueue() }
    if let due, now - due > 0.005 {
      running.underruns += 1
      running.maxLateMS = max(running.maxLateMS, Int(((now - due) * 1000).rounded()))
    }
    due = max(now, due ?? now) + Double(samples) / 8000
  }
  private var nextUpdate = -Double.infinity
  static let quietInterval = 0.6
  private var quietAt: TimeInterval = 0
  private var timeout: Timer?
  var scheduled: Bool { timeout != nil }
  deinit { timeout?.invalidate() }
  var visible = true {
    didSet {
      guard visible != oldValue else { return }
      cancelTimeout()
      if visible {
        checkQuiet()
        publish()
      }
    }
  }
  private func cancelTimeout() {
    timeout?.invalidate()
    timeout = nil
  }
  // One pending wakeup per visible stream. Packets move the deadline
  // without creating a timer per frame. Never change audio or PTT here.
  private func checkQuiet() {
    guard running.active && visible else { return }
    let remaining = quietAt - ProcessInfo.processInfo.systemUptime
    if remaining <= 0 { end() } else { schedule(remaining) }
  }
  private func schedule(_ delay: TimeInterval) {
    guard visible, timeout == nil else { return }
    let timer = Timer(timeInterval: delay, repeats: false) { [weak self] fired in
      guard let self, self.timeout === fired else { return }
      self.timeout = nil
      self.checkQuiet()
    }
    timeout = timer
    RunLoop.main.add(timer, forMode: .common)
  }
  private func publish() {
    if visible && display != running { display = running }
  }
  private var p25Caller: String?
  private var p25Time = -Double.infinity
  static let p25Window = 1.4
  func closeP25() {
    p25Caller = nil
    p25Time = -.infinity
  }
  func beginP25(_ caller: String, at now: TimeInterval) {
    let elapsed = now - p25Time
    if p25Caller != caller || elapsed < 0 || elapsed >= Self.p25Window {
      reset()
    } else if elapsed > Self.quietInterval {
      // Speech is released in validated 18 × 20 ms batches, not one
      // datagram at a time. Subtract the normal batch interval once.
      running.estimated += Int(((elapsed - 0.36) / 0.02).rounded())
      running.interruptions += 1
      nextUpdate = -.infinity
    }
    p25Caller = caller
    p25Time = now
  }
  func reset() {
    closeP25()
    cancelTimeout()
    due = nil
    running = ReceiveSummary()
    nextUpdate = -.infinity
    publish()
  }
  func end() {
    cancelTimeout()
    due = nil
    running.active = false
    nextUpdate = -.infinity
    publish()
  }
  func comparePlayback(_ raw: [Int16], _ processed: [Float], enabled: Bool,
                       concealed: Bool, repairs: [Range<Int>] = []) {
    guard running.active, !concealed else { return }
    if running.levelingEnabled != enabled {
      running.levelingEnabled = enabled
      running.playback = PlaybackPower()
    }
    running.playback.observe(raw, processed, excluding: repairs)
  }
  @discardableResult
  func add(
    bytes: Int, width: Int, m17: Bool, echo: Bool, repaired: Bool, now: TimeInterval,
    decoded: [[Int16]] = [], repairs: [Range<Int>] = [], unit: ReceiveSummary.Unit = .packets(1)
  ) -> Float? {
    guard width > 0, bytes >= 0, bytes % width == 0 else { return nil }
    let peak = repaired || bytes == 0 || decoded.isEmpty ? nil : running.power.observe(decoded, excluding: repairs)
    let count = m17 ? 2 : bytes == 0 ? (echo ? 4 : 1) : bytes / width
    running.unit = unit
    running.active = true
    let grace = p25Caller == nil ? Self.quietInterval : Self.p25Window
    quietAt = now + grace
    schedule(grace)
    running.blocks += count
    if repaired || bytes == 0 {
      running.filledSamples += count * 160
    } else {
      running.filledSamples += repairs.reduce(0) { $0 + $1.count }
    }
    if now >= nextUpdate {
      nextUpdate = now + 0.5
      publish()
    }
    return peak
  }
}
