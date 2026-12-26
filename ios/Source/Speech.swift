import Accelerate
import Foundation

// Band-limit before decimation. Keep fractional timing for 44.1 kHz hardware.
final class Speech {
  private let rate: Double
  private let weights: [[Float]]
  // Track position in 1/8000 of an input sample. Integer hardware rates
  // then advance exactly, even across irregular microphone callbacks.
  private var history: [Float]
  private var offset = 0.0
  private var x: Float = 0, y: Float = 0
  private var gain: Float = 1
  private var recoveryHold = 0
  private let cleanup: Bool
  private var floor: Float = 0.003, envelope: Float = 1
  private var quietFrames = 0
  private static let filters44100 = filters(rate: 44100, phases: 80)
  private static func filters(rate: Double, phases: Int) -> [[Float]] {
    let n = Int(ceil(rate * 0.00225))
    let fc = 3400 / rate
    return (0..<phases).map { phase in
      let fraction = Double(phase) / Double(phases)
      let taps = (-n...n).map { index -> Double in
        let i = Double(index) - fraction
        let t = Double.pi * i / Double(n)
        let sinc = i == 0 ? 2 * fc : sin(2 * Double.pi * fc * i) / (Double.pi * i)
        return sinc * (0.42 + 0.5 * cos(t) + 0.08 * cos(2 * t))
      }
      let scale = taps.reduce(0, +)
      return taps.map { Float($0 / scale) }
    }
  }
  init(rate: Double, cleanup: Bool = false) {
    self.cleanup = cleanup
    self.rate = rate
    // A fractional position selects a shifted low-pass filter. Keep a
    // single filter for 8/16/32/48 kHz and one dot product per output.
    if rate == 44100 {
      weights = Self.filters44100
    } else {
      // Limit storage on uncommon routes. 22.05 and 11.025 kHz need
      // 160 and 320 distinct positions, respectively.
      let phases = rate.truncatingRemainder(dividingBy: 8000) == 0 ? 1 :
        rate == 11025 ? 320 : rate == 22050 ? 160 : 80
      weights = Self.filters(rate: rate, phases: phases)
    }
    history = Array(repeating: 0, count: weights[0].count - 1)
  }
  func resample(_ block: [Float]) -> [Float] {
    let source = history + block
    history = Array(source.suffix(history.count))
    let limit = Double(block.count) * 8000
    var result = [Float]()
    source.withUnsafeBufferPointer { p in
      while offset < limit {
        let index = Int(offset / 8000)
        let fraction = offset - Double(index) * 8000
        let phase = Int(fraction * Double(weights.count) / 8000)
        let taps = weights[phase]
        var v: Float = 0
        vDSP_dotpr(p.baseAddress! + index, 1, taps, 1, &v, vDSP_Length(taps.count))
        y = v - x + 0.92 * y
        x = v
        result.append(y)
        offset += rate
      }
    }
    offset -= limit
    return result
  }
  func normalize(_ frame: [Float]) -> [Int16] {
    let peak = frame.map { abs($0) }.max() ?? 0
    let target = min(6, 0.68 / max(0.001, peak))
    let previous = gain
    // Limit immediately, then wait 40 ms after a substantial reduction.
    // Recover by at most 0.5 dB per 20 ms so gaps between syllables stay quiet.
    if target < gain {
      if target < gain * 0.95 { recoveryHold = 2 }
      gain = target
    } else if recoveryHold > 0 {
      recoveryHold -= 1
    } else if peak > 0.008 {
      gain += min(0.12 * (target - gain), gain * 0.05925)
    }
    // Ramp within this block. Finish a reduction before the first sample
    // that would exceed the encoder headroom at the previous gain.
    var ramp = frame.count
    if gain < previous {
      ramp = min(64, frame.firstIndex { abs($0) * previous > 0.68 } ?? frame.count)
    }
    let step = (gain - previous) / Float(max(1, ramp))
    let pcm = frame.enumerated().map { i, sample -> Int16 in
      let g = i < ramp ? previous + step * Float(i) : gain
      return Int16(max(-0.68, min(0.68, sample * g)) * 32767)
    }
    return cleanup ? clean(frame, pcm) : pcm
  }

  // Apply attenuation only after a sustained steady pause. The normal gain
  // path always runs, so speech can return at the same level immediately.
  private func clean(_ frame: [Float], _ pcm: [Int16]) -> [Int16] {
    let power = frame.reduce(Float(0)) { $0 + $1 * $1 }
    let rms = sqrt(power / Float(frame.count))
    let voiced =
      rms > 0.0005
      && frame.withUnsafeBufferPointer { buf -> Bool in
        guard let p = buf.baseAddress else { return false }
        for lag in 19...100 {
          let n = vDSP_Length(frame.count - lag)
          var xy: Float = 0
          var xx: Float = 0
          var yy: Float = 0
          vDSP_dotpr(p, 1, p + lag, 1, &xy, n)
          vDSP_svesq(p, 1, &xx, n)
          vDSP_svesq(p + lag, 1, &yy, n)
          if 2 * xy > 0.52 * (xx + yy) { return true }
        }
        return false
      }
    if voiced || rms > 0.012 || (quietFrames > 0 && rms > 1.4 * floor) {
      quietFrames = 0
      envelope = 1
      return pcm
    }
    if quietFrames == 0 || rms < 0.65 * floor {
      quietFrames = 0
      floor = max(0.0005, rms)
    }
    floor += 0.15 * (max(0.0005, rms) - floor)
    quietFrames += 1
    guard quietFrames > 12 else {
      envelope = 1
      return pcm
    }
    let start = envelope
    envelope += (0.2 - envelope) * 0.4
    return pcm.enumerated().map { i, x in
      Int16(Float(x) * (start + (envelope - start) * Float(i + 1) / Float(pcm.count)))
    }
  }
}
