import Foundation

// node_records returns a length-prefixed record batch, 0 for an authoritative
// empty answer, -1 for transient resolver trouble, and -2 for invalid data.
enum RadioDNS {
  enum Failure: Error { case malformed, unavailable }
  typealias Query = @Sendable (inout [UInt8]) -> Int
  static func records(retry: Bool = true, query: @escaping Query) async throws -> [[UInt8]] {
    for attempt in 0...1 {
      try Task.checkCancellation()
      let result = await Task.detached(priority: .userInitiated) {
        var buffer = [UInt8](repeating: 0, count: 8192)
        let n = query(&buffer)
        return (n, buffer)
      }.value
      try Task.checkCancellation()
      let (size, bytes) = result
      if size == -1 {
        guard retry, attempt == 0 else { throw Failure.unavailable }
        try await Task.sleep(for: .milliseconds(500))
        continue
      }
      guard size >= 0, size <= bytes.count else { throw Failure.malformed }
      var pos = 0
      var records = [[UInt8]]()
      while pos < size {
        guard size - pos >= 2 else { throw Failure.malformed }
        let count = Int(bytes[pos]) * 256 + Int(bytes[pos + 1])
        pos += 2
        guard count > 0, count <= size - pos else { throw Failure.malformed }
        records.append(Array(bytes[pos..<pos + count]))
        pos += count
      }
      return records
    }
    throw Failure.unavailable
  }
}
