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
    return samples.map {
      let amplified = Float($0) * scale
      // Leave quiet speech linear. Round off boosted peaks before full scale.
      if abs(amplified) <= 23000 { return Int16(amplified.rounded()) }
      let magnitude = 23000 + 9500 * tanh((abs(amplified) - 23000) / 9500)
      return Int16(amplified < 0 ? -magnitude : magnitude)
    }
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
