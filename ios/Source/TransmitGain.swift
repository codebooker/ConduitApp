import SwiftUI

enum TransmitGain: String, CaseIterable {
  case dmr = "DMR"
  case star = "D-STAR"
  case fusion = "System Fusion"
  case m17 = "M17"
  case nxdn = "NXDN"
  case p25 = "P25"
  case allStar = "AllStarLink"
  case iax = "IAX Direct"
  case echo = "EchoLink"

  static let android: [String: Self] = [
    "P25": .p25, "NXDN": .nxdn, "DMR": .dmr, "DSTAR": .star, "M17": .m17,
    "FUSION": .fusion, "ALLSTAR": .allStar, "IAX": .iax, "ECHO": .echo,
  ]
  #if !TEST_COPY
    static func mode(_ s: Station) -> Self {
      if s.echoTarget != nil { return .echo }
      if s.aslID != nil { return .allStar }
      if s.iax != nil { return .iax }
      if s.nxdn { return .nxdn }
      if s.p25 { return .p25 }
      if s.m17 { return .m17 }
      if s.fusion { return .fusion }
      return s.dmr ? .dmr : .star
    }

  #endif
  static let steps = Array(stride(from: -24, through: 6, by: 3))
  var key: String { "transmitGain." + String(describing: self) }
  // Speech.normalize limits the input to 0.68 FS. At −12 dB gain this
  // puts the maximum pre-codec level just below −15 dBFS in every mode.
  static let recommendedDB = -12
  var defaultDB: Int { Self.recommendedDB }
  static func lowerLoudModes(in defaults: UserDefaults) {
    for mode in allCases where mode.level(in: defaults) > recommendedDB {
      defaults.set(recommendedDB, forKey: mode.key)
    }
  }
  func level(in defaults: UserDefaults) -> Int {
    // integer(forKey:) cannot distinguish a saved 0 dB from a missing value.
    guard let value = defaults.object(forKey: key) as? Int, Self.steps.contains(value)
    else { return defaultDB }
    return value
  }
  var db: Int { level(in: .standard) }
  static func scale(_ db: Int) -> Float { pow(10, Float(db) / 20) }

  static func apply(_ samples: [Int16], scale: Float) -> [Int16] {
    guard scale != 1 else { return samples }
    return samples.map { rounded(Float($0) * scale) }
  }
  static func rounded(_ amplified: Float) -> Int16 {
    // Leave quiet speech linear. Round off boosted peaks before full scale.
    if abs(amplified) <= 23000 { return Int16(amplified.rounded()) }
    let magnitude = 23000 + 9500 * tanh((abs(amplified) - 23000) / 9500)
    return Int16(amplified < 0 ? -magnitude : magnitude)
  }
}

// Keep only scalar peaks for the last press, never the microphone samples.
struct TransmitPeaks {
  let mode: TransmitGain
  let gain: Int
  let online: Bool
  private(set) var input: Float = 0
  private(set) var output: Float = 0

  mutating func observeInput(_ data: [Float]) {
    for sample in data where sample.isFinite { input = max(input, abs(sample)) }
  }
  mutating func observeOutput(_ level: Float) { output = max(output, level) }
  static func label(_ peak: Float) -> String {
    peak > 0 ? String(format: "%.1f dBFS", 20 * log10(peak)) : "Silent"
  }
}

#if os(iOS)
  struct TransmitLevels: View {
    @State private var adjusted = false
    private struct Row: View {
      let mode: TransmitGain
      @AppStorage var db: Int
      init(_ mode: TransmitGain) {
        self.mode = mode
        _db = AppStorage(wrappedValue: mode.defaultDB, mode.key)
      }
      var body: some View {
        Picker(mode.rawValue, selection: $db) {
          ForEach(TransmitGain.steps, id: \.self) { step in
            Text((step > 0 ? "+" : "") + String(step) + " dB").tag(step)
          }
        }
      }
    }
    var body: some View {
      Form {
        Section {
          Button("Set all to −12 dB or quieter") {
            TransmitGain.lowerLoudModes(in: .standard)
            adjusted = true
          }
        } footer: {
          Text("Keeps quieter settings. Changes apply on your next press.")
        }
        Section {
          ForEach(TransmitGain.allCases, id: \.self) { Row($0) }
        } footer: {
          Text(
            "All modes start at −12 dB. Aim for voice peaks around −15 dBFS or lower on the mic meter. If you still sound loud, try −15 or −18 dB gain. All DMR networks share one setting."
          )
        }
      }
      .alert("Transmit levels updated", isPresented: $adjusted) {
        Button("OK") {}
      } message: { Text("All modes are set to −12 dB or quieter.") }
      .navigationTitle("Transmit gain").navigationBarTitleDisplayMode(.inline)
    }
  }
#endif

// Mono 8 kHz. One filter bank per press, with the same state across 20 ms
// boundaries for live encoding and for every offline codec preview.
struct VoiceEQ: Equatable, Sendable {
  var bass = 0, mid = 0, high = 0
  var lowHz = 300, midHz = 1100, highHz = 2600
  static let frequencies = [
    Array(stride(from: 100, through: 700, by: 25)),
    Array(stride(from: 500, through: 2100, by: 50)),
    Array(stride(from: 1600, through: 3600, by: 50)),
  ]
  static func load(_ prefs: UserDefaults = .standard) -> Self {
    guard let a = prefs.array(forKey: "speechEQ") as? [Int], a.count == 3,
          a.allSatisfy({ (-6...6).contains($0) }) else { return Self() }
    var eq = Self(bass: a[0], mid: a[1], high: a[2])
    if let hz = prefs.array(forKey: "speechEQHz") as? [Int], hz.count == 3 {
      if frequencies[0].contains(hz[0]) { eq.lowHz = hz[0] }
      if frequencies[1].contains(hz[1]) { eq.midHz = hz[1] }
      if frequencies[2].contains(hz[2]) { eq.highHz = hz[2] }
    }
    return eq
  }
  func save(_ prefs: UserDefaults = .standard) {
    prefs.set([bass, mid, high], forKey: "speechEQ")
    prefs.set([lowHz, midHz, highHz], forKey: "speechEQHz")
  }
}

struct VoiceChain {
  private struct Band {
    let b0, b1, b2, a2: Double
    var z1 = 0.0, z2 = 0.0
    init(_ hz: Double, _ db: Int) {
      let w = Double.pi * hz / 4000
      let a = pow(10.0, Double(db) / 40), alpha = sin(w) / 1.6
      let d = 1 + alpha / a
      b0 = (1 + alpha * a) / d
      b1 = -2 * cos(w) / d
      b2 = (1 - alpha * a) / d
      a2 = (1 - alpha / a) / d
    }
    mutating func process(_ x: Double) -> Double {
      let y = b0 * x + z1
      z1 = b1 * (x - y) + z2
      z2 = b2 * x - a2 * y
      return y
    }
  }
  private var bands: [Band] = []
  private var reduction: Float = 1
  static let ceiling: Float = 5827 // floor(32768 * 10^(-15/20))
  let protect: Bool
  init(_ eq: VoiceEQ = VoiceEQ(), protect: Bool = false) {
    self.protect = protect
    if eq.bass != 0 { bands.append(Band(Double(eq.lowHz), eq.bass)) }
    if eq.mid != 0 { bands.append(Band(Double(eq.midHz), eq.mid)) }
    if eq.high != 0 { bands.append(Band(Double(eq.highHz), eq.high)) }
  }
  private mutating func shape(_ sample: Int16) -> Float {
    var y = Double(sample)
    for i in bands.indices { y = bands[i].process(y) }
    return Float(y)
  }
  mutating func apply(_ samples: [Int16], scale: Float) -> [Int16] {
    if bands.isEmpty && !protect { return TransmitGain.apply(samples, scale: scale) }
    // Smoothly release attenuation after an unusually loud syllable. No lookahead.
    return samples.map { sample in
      var y = shape(sample) * scale
      if protect {
        reduction = min(reduction + (1 - reduction) * 0.0008, Self.ceiling / max(1, abs(y)))
        y *= reduction
      }
      return TransmitGain.rounded(y)
    }
  }

  enum Result: Equatable {
    case clipped, tooShort, tooQuiet, tooLoud
    case level(Int, Float)
  }
  static func measure(_ pcm: [Int16], input: Float, eq: VoiceEQ) -> Result {
    guard input.isFinite, input < 0.9999 else { return .clipped }
    guard pcm.count >= 16000 else { return .tooShort }
    var shape = VoiceChain(eq), peak: Float = 0, energy: Float = 0, active = 0
    for (index, sample) in pcm.enumerated() {
      peak = max(peak, abs(shape.shape(sample)))
      energy += Float(sample) * Float(sample)
      if index % 160 == 159 {
        if energy > 160 * 650 * 650 { active += 1 }
        energy = 0
      }
    }
    guard active >= 40, peak >= 4600, input > 0.01 else { return .tooQuiet }
    // Pick the loudest available step which stays under the target.
    for db in TransmitGain.steps.reversed() where db <= 0 {
      let value = peak * TransmitGain.scale(db)
      if value <= ceiling { return .level(db, value / 32768) }
    }
    return .tooLoud
  }
}
