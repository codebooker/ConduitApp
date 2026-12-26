import Foundation

// Simulate 60 ms of 8 kHz, 8-bit voice in each direction. No microphone,
// network sockets, commands or station identifiers in this protocol.
struct WristProbe {
  static let count = 60
  private static let header = Data("Conduit-test-2".utf8)
  static func packet(_ index: Int, nonce: UUID) -> Data {
    precondition((0..<count).contains(index))
    var data = header
    var id = nonce.uuid
    withUnsafeBytes(of: &id) { data.append(contentsOf: $0) }
    data.append(UInt8(index))
    var bits = UInt32(index + 1)
    for _ in 0..<480 {
      bits = bits &* 1664525 &+ 1013904223
      data.append(UInt8(bits >> 24))
    }
    return data
  }
  static func isProbe(_ data: Data) -> Bool {
    data.count == header.count + 17 + 480 && data.starts(with: header)
  }

  // Phone uptime is used only for differences between arrivals on that phone.
  // No assumption about alignment between the Watch and iPhone clocks.
  static func response(_ data: Data, at now: Double) -> Data? {
    guard isProbe(data) else { return nil }
    var result = data
    var stamp = UInt64((now * 1000).rounded()).littleEndian
    withUnsafeBytes(of: &stamp) { result.append(contentsOf: $0) }
    return result
  }
  private var arrivals = [Int: UInt64]()
  var largestGap: UInt64? {
    let stamps = arrivals.values.sorted()
    guard stamps.count >= 2 else { return nil }
    return zip(stamps, stamps.dropFirst()).map { $1 - $0 }.max()
  }
  let nonce = UUID()
  private var pending = [Int: Double]()
  private var times = [Int]()
  private var next = 0
  var received: Int { times.count }
  mutating func send(_ index: Int, at now: Double) -> Data? {
    guard index == next, index < Self.count else { return nil }
    next += 1
    guard pending.count < 8 else { return nil }
    pending[index] = now
    return Self.packet(index, nonce: nonce)
  }
  mutating func reply(_ data: Data, index: Int, at now: Double) {
    guard let sent = pending[index], now >= sent, data.count >= 8,
          data.dropLast(8) == Self.packet(index, nonce: nonce) else { return }
    arrivals[index] = data.suffix(8).reversed().reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
    pending[index] = nil
    times.append(Int(((now - sent) * 1000).rounded()))
  }
  var summary: String {
    let sorted = times.sorted()
    guard !sorted.isEmpty else { return "No replies. Open the updated app on iPhone." }
    let upper = (sorted.count * 95 + 99) / 100 - 1
    let gap = largestGap.map { "\nMax gap \($0) ms" } ?? ""
    return "\(received)/\(Self.count) returned\nMedian \(sorted[(received - 1) / 2]) ms\nP95 \(sorted[upper]) ms" + gap
  }
}
