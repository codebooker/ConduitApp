import Foundation

// Shared REWIND envelope for the phone and Watch. Payload validation
// depends on the session stage and remains with the receiving mode.
enum RewindWire {
  static func frame(_ type: Int, _ data: Bytes, sequence seq: UInt32) -> Bytes {
    let media = type >= 0x911
    var result = Array("REWIND01".utf8)
    result += [UInt8(type & 255), UInt8(type >> 8), media ? 1 : 0, 0]
    result += withUnsafeBytes(of: seq.littleEndian) { Array($0) }
    result += [UInt8(data.count & 255), UInt8(data.count >> 8)]
    return result + data
  }
  static func unpack(_ b: Bytes) -> (Int, UInt32, Bytes)? {
    guard b.count >= 18, b.starts(with: Array("REWIND01".utf8)),
      Int(b[16]) + 256 * Int(b[17]) == b.count - 18
    else { return nil }
    let seq = b[12..<16].reversed().reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
    return (Int(b[8]) + 256 * Int(b[9]), seq, Array(b.dropFirst(18)))
  }
}
