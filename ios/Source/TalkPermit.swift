import Foundation

enum TalkPermit: String, CaseIterable {
  case regular = "Regular"
  case motorola = "Motorola style"
  case none = "None"

  static let phoneKey = "phoneTalkPermit"
  static let headsetKey = "headsetTalkPermit"

  static func selected(headset: Bool, defaults: UserDefaults = .standard) -> Self {
    Self(rawValue: defaults.string(forKey: headset ? headsetKey : phoneKey) ?? "") ?? .regular
  }

  // Android PRF1 stores permit and silent separately for each route.
  static func imported(_ bits: Int32, headset: Bool) -> Self {
    let pair = (bits >> (headset ? 20 : 18)) & 3
    return pair >= 2 ? .none : pair == 1 ? .motorola : .regular
  }

  // Local speaker PCM on the existing mono 8 kHz player. Fade each note
  // to zero and leave room for the acoustic tail before opening the mic.
  func samples(headset: Bool) -> [Float] {
    guard self != .none else { return [] }
    let pitches = self == .regular ? [880] : [1568, 1047, 1568, 1319]
    let count = self == .regular ? (headset ? 360 : 480) : 320
    var result = [Float]()
    for hz in pitches {
      let step = 2 * Double.pi * Double(hz) / 8000
      for i in 0..<count {
        let envelope = sin(Double.pi * Double(i) / Double(count - 1))
        let gain = self == .regular ? 0.11 * envelope : 0.08 * envelope * envelope
        result.append(Float(gain * sin(step * Double(i))))
      }
    }
    result.append(contentsOf: repeatElement(0, count: headset ? 240 : 120))
    return result
  }
}
