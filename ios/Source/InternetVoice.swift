// One codec per call. Never share a GSM predictor between input and output.
enum IAXFormat: Int {
  case gsm = 2
  case muLaw = 4
  case aLaw = 8

  func pack(_ sample: Int16) -> UInt8 {
    let signed = Int(sample)
    if self == .muLaw {
      let x = min(8191, abs(signed >> 2) + 33)
      let segment = Int.bitWidth - 6 - x.leadingZeroBitCount
      return UInt8((signed < 0 ? 0x7f : 0xff) ^ ((segment << 4) | ((x >> (segment + 1)) & 15)))
    }
    precondition(self == .aLaw)
    let x = signed < 0 ? ~(signed >> 3) : signed >> 3
    let segment = max(0, Int.bitWidth - 5 - x.leadingZeroBitCount)
    return UInt8((signed < 0 ? 0x55 : 0xd5) ^ ((segment << 4) | ((x >> max(1, segment)) & 15)))
  }
  func unpack(_ byte: UInt8) -> Int16 {
    precondition(self != .gsm)
    let b = Int(byte) ^ (self == .muLaw ? 255 : 85)
    let segment = b >> 4 & 7
    let q = b & 15
    if self == .muLaw {
      let x = (((q << 3) + 132) << segment) - 132
      return Int16(b >= 128 ? -x : x)
    }
    let x = segment == 0 ? (q << 4) + 8 : ((q << 4) + 264) << (segment - 1)
    return Int16(b >= 128 ? x : -x)
  }
}

final class InternetVoice {
  private var encoder: OpaquePointer?
  private var decoder: OpaquePointer?
  deinit {
    if let encoder { gsm_destroy(encoder) }
    if let decoder { gsm_destroy(decoder) }
  }
  func encode(_ pcm: [Int16], as format: IAXFormat) -> [UInt8]? {
    guard pcm.count == 160 || (format == .gsm && pcm.count == 640) else { return nil }
    if format != .gsm { return pcm.map(format.pack) }
    if encoder == nil { encoder = gsm_create() }
    guard let encoder else { return nil }
    var input = pcm
    var output = [UInt8](repeating: 0, count: pcm.count / 160 * 33)
    input.withUnsafeMutableBufferPointer { samples in
      output.withUnsafeMutableBufferPointer { bytes in
        for i in 0..<(samples.count / 160) {
          gsm_encode(encoder, samples.baseAddress! + i * 160, bytes.baseAddress! + i * 33)
        }
      }
    }
    return output
  }
  func decode(_ bytes: [UInt8], as format: IAXFormat) -> [Int16]? {
    guard !bytes.isEmpty, bytes.count <= 960 else { return nil }
    if format != .gsm { return bytes.map(format.unpack) }
    guard var input = Self.frames(bytes) else { return nil }
    if decoder == nil { decoder = gsm_create() }
    guard let decoder else { return nil }
    var output = [Int16](repeating: 0, count: input.count / 33 * 160)
    let ok = input.withUnsafeMutableBufferPointer { packed in
      output.withUnsafeMutableBufferPointer { pcm in
        for i in 0..<(packed.count / 33) {
          if gsm_decode(decoder, packed.baseAddress! + i * 33, pcm.baseAddress! + i * 160) != 0 {
            return false
          }
        }
        return true
      }
    }
    return ok ? output : nil
  }
  // Validate the entire packet before advancing decoder history. IAX may
  // carry two GSM frames in WAV49 order, sharing the middle byte.
  static func frames(_ data: [UInt8]) -> [UInt8]? {
    guard !data.isEmpty, data.count <= 198 else { return nil }
    if data.count % 33 == 0 {
      return stride(from: 0, to: data.count, by: 33).allSatisfy { data[$0] >> 4 == 13 } ? data : nil
    }
    guard data.count % 65 == 0 else { return nil }
    let count = data.count / 65 * 2
    var out = [UInt8](repeating: 0, count: count * 33)
    let fields =
      [6, 6, 5, 5, 4, 4, 3, 3]
      + Array(repeating: [7, 2, 2, 6] + Array(repeating: 3, count: 13), count: 4).flatMap { $0 }
    var source = 0
    for i in 0..<count {
      out[i * 33] = 0xd0
      var destination = i * 264 + 4
      for width in fields {
        for bit in 0..<width {
          let pos = destination + width - 1 - bit
          let value = (data[source >> 3] >> (source & 7)) & 1
          out[pos >> 3] |= value << (7 - (pos & 7))
          source += 1
        }
        destination += width
      }
    }
    return out
  }
}
