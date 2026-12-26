#if targetEnvironment(simulator)
import Foundation

// Local speech only. Compare codec output before receive leveling or speaker gain.
enum TransmitBench {
  static func report(_ samples: [Int16]) -> String {
    let v = samples.map { abs(Double($0)) }
    let rms = sqrt(v.reduce(0) { $0 + $1 * $1 } / Double(v.count))
    let peak = v.max()!
    let clipped = v.filter { $0 >= 32760 }.count
    return String(format: "%.2f %.2f %d", 20*log10(rms/32768), 20*log10(peak/32768), clipped)
  }
  static func run() {
    let dir = URL.documentsDirectory
    let input = try! Data(contentsOf: dir.appendingPathComponent("speech.f32"))
    let floats = input.withUnsafeBytes { Array($0.bindMemory(to: Float.self)) }
    let maxInput = floats.map { abs($0) }.max()!
    precondition(maxInput > 0 && floats.count >= 48000)
    precondition(TransmitGain.allCases.allSatisfy { $0.defaultDB == -12 })
    var rows = ["input mode gain txRMS txPeak txFull rxRMS rxPeak rxFull"]
    for level: Float in [0.04, 0.25, 0.95] {
      let processor = Speech(rate: 48000)
      var frames = [[Int16]]()
      for start in stride(from: 0, through: floats.count - 960, by: 960) {
        let block = floats[start..<(start+960)].map { level * $0 / maxInput }
        let frame = processor.normalize(processor.resample(block))
        precondition(frame.count == 160)
        frames.append(frame)
      }
      // Compare the actual buttons, including mode selection and per-mode trim,
      // at one fixed gain so only codec differences remain.
      let source = frames.flatMap { $0 }
      let baseline = VoiceComparison.dmr.render(source, db: -12)!
      for mode in [VoiceComparison.fusion, .nxdn, .p25, .m17, .m17Low] {
        let result = mode.render(source, db: -12)!
        let diff = zip(result, baseline).map { abs($0 - $1) }.max()!
        if mode == .fusion || mode == .nxdn { precondition(diff == 0) }
        let pcm = result.map { Int16($0 * 32768) }
        precondition(pcm.allSatisfy { abs(Int($0)) < 32760 })
        rows.append("button \(level) \(mode.rawValue) diff \(diff) decoded " + report(pcm))
      }
      for name in ["DMR+YSF+NXDN", "DSTAR", "P25", "M17", "GSM", "muLaw", "aLaw"] {
        for db in TransmitGain.steps.reversed() where db <= 0 {
          let codec = Codec(name == "DMR+YSF+NXDN", p25: name == "P25", m17: name == "M17")
          let internet = InternetVoice()
          let format: IAXFormat? = ["GSM": .gsm, "muLaw": .muLaw, "aLaw": .aLaw][name]
          let scale = TransmitGain.scale(db)
          var tx = [Int16](), rx = [Int16]()
          for frame in frames {
            let pcm = TransmitGain.apply(frame, scale: scale)
            tx += pcm
            if let format {
              rx += internet.decode(internet.encode(pcm, as: format)!, as: format)!
            } else {
              rx += codec.decodePCM(codec.encode(pcm))
            }
          }
          precondition(rx.count == tx.count && rx.contains { $0 != 0 })
          if db <= TransmitGain.recommendedDB {
            let peak = tx.reduce(Float(0)) { max($0, abs(Float($1)) / 32768) }
            precondition(peak <= pow(Float(10), -15 / 20.0))
            precondition(!rx.contains { abs(Int($0)) >= 32760 })
          }
          rows.append("\(level) \(name) \(db) " + report(tx) + " " + report(rx))
        }
      }
    }
    try! rows.joined(separator: "\n").write(to: dir.appendingPathComponent("tx-levels.txt"),
                                          atomically: true, encoding: .utf8)
  }
}
#endif
