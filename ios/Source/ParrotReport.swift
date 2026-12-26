import Foundation

// Temporary diagnostics for the last private test. No packet data or identifiers.
final class ParrotReport {
  private static let writer = DispatchQueue(label: "Parrot counters", qos: .utility)
  private static let url = URL.cachesDirectory.appendingPathComponent("parrot-counts.json")
  // The five-minute timer cannot run while the app is terminated.
  static func clearPreviousLaunch() {
    writer.async { try? FileManager.default.removeItem(at: url) }
  }
  private static var current: ParrotReport?
  private var counters = [String: Int]()
  private var scheduled = false
  private let started = ProcessInfo.processInfo.systemUptime
  init(watch: Bool) {
    Self.current = self
    count(watch ? "watch" : "phone")
    DispatchQueue.main.asyncAfter(deadline: .now() + 300) { [weak self] in
      guard let self, Self.current === self else { return }
      Self.current = nil
      Self.writer.async { try? FileManager.default.removeItem(at: Self.url) }
    }
  }
  func count(_ name: String) {
    guard Self.current === self, ProcessInfo.processInfo.systemUptime - started < 40 else { return }
    counters[name, default: 0] += 1
    guard !scheduled else { return }
    scheduled = true
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
      guard let self, Self.current === self else { return }
      self.scheduled = false
      let snapshot = self.counters
      Self.writer.async {
        try? JSONEncoder().encode(snapshot).write(to: Self.url, options: .atomic)
      }
    }
  }
  func received(_ kind: Int, _ body: Bytes, _ station: Station) {
    switch kind {
    case 0: count("heartbeat")
    case 0x911:
      count("header")
      guard body.count >= 9 else { count("shortHeader"); return }
      count(body[0] & 63 == 3 ? "private" : "otherType")
      count(body[3...5].elementsEqual(station.id.triple) ? "toMe" : "otherDestination")
      count(body[6...8].elementsEqual(station.tg.triple) ? "fromParrot" : "otherSource")
    case 0x912: count("end")
    case 0x920: count(body.count == 27 ? "voice" : "wrongSize")
    default: count("otherControl")
    }
  }
}
