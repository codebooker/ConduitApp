import Foundation

actor FusionDirectory {
  static let shared = FusionDirectory()
  static let p25 = FusionDirectory(p25: true)
  static let nxdn = FusionDirectory(p25: true, nxdn: true)
  static let xrf = FusionDirectory(xrf: true)
  private let isXRF: Bool
  private let isNXDN: Bool
  private let isP25: Bool
  init(p25: Bool = false, nxdn: Bool = false, xrf: Bool = false) {
    isXRF = xrf
    isP25 = p25
    isNXDN = nxdn
  }
  struct Entry {
    let host: String
    let port: UInt16
    let name: String
  }
  private var results = [String: Entry]()
  private var expires: ContinuousClock.Instant?
  private var tag: String?
  private var requestNumber = 0
  private var committed = 0
  static func validHost(_ host: String) -> Bool {
    guard host.count <= 253 else { return false }
    if host.wholeMatch(of: /([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}/) != nil {
      return !host.hasSuffix(".local") && !host.hasSuffix(".localhost")
    }
    let parts = host.split(separator: ".", omittingEmptySubsequences: false)
    let ip = parts.compactMap { UInt8($0) }
    guard ip.count == 4, ip.map({ String($0) }).joined(separator: ".") == host else { return false }
    let a = ip[0]
    let b = ip[1]
    let c = ip[2]
    return a > 0 && a < 224 && a != 10 && a != 127 && !(a == 100 && (64...127).contains(b))
      && !(a == 169 && b == 254) && !(a == 172 && (16...31).contains(b))
      && !(a == 192 && (b == 168 || b == 0 || b == 88 && c == 99))
      && !(a == 198 && (b == 18 || b == 19 || b == 51 && c == 100))
      && !(a == 203 && b == 0 && c == 113)
  }
  static func parse(_ data: Data, p25: Bool = false) -> [String: Entry] {
    guard data.count <= 524288 else { return [:] }
    var seen = Set<String>()
    var table = [String: Entry]()
    for line in String(decoding: data, as: UTF8.self).split(whereSeparator: \.isNewline)
    where !line.hasPrefix("#") && line.count <= 512 {
      var cols = line.split(separator: p25 ? "\t" : ";", omittingEmptySubsequences: false).map(
        String.init)
      if p25 {
        guard cols.count == 3, let num = UInt16(cols[0]), num > 0, String(num) == cols[0] else {
          continue
        }
        cols = [cols[0], "P25 " + cols[0], "", cols[1], cols[2], "", ""]
      }
      guard cols.count == 7, p25 || cols[0].wholeMatch(of: /[0-9]{5}/) != nil,
        let port = UInt16(cols[4]), port >= 1024, String(port) == cols[4]
      else { continue }
      let name = cols[1].trimmingCharacters(in: .whitespaces)
      let host = cols[3].lowercased()
      guard name.wholeMatch(of: /[ -~]{1,40}/) != nil, validHost(host) else { continue }
      table[cols[0]] =
        seen.insert(cols[0]).inserted ? Entry(host: host, port: port, name: name) : nil
    }
    return table
  }
  static func parseXRF(_ data: Data) -> [String: Entry] {
    guard data.count <= 262144 else { return [:] }
    var table = [String: Entry]()
    var ambiguous = Set<String>()
    for line in String(decoding: data, as: UTF8.self).split(whereSeparator: \.isNewline)
    where line.count <= 512 {
      let parts = line.split(whereSeparator: \.isWhitespace)
      guard parts.count >= 2 else { continue }
      let key = String(parts[0]), host = String(parts[1])
      guard key.wholeMatch(of: /XRF[0-9]{3}/) != nil, key != "XRF000",
        host.wholeMatch(of: /[0-9.]+/) != nil, validHost(host), !ambiguous.contains(key) else { continue }
      if let old = table[key], old.host != host {
        table[key] = nil
        ambiguous.insert(key)
      } else {
        table[key] = Entry(host: host, port: 30001, name: key)
      }
    }
    return table
  }
  private func download() async throws -> DirectoryFile {
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-directoryRace") {
        return DirectoryFile(data: try await DirectoryProbe.shared.fetch(), tag: nil)
      }
    #endif
    let url = URL(
      string: "https://www.pistar.uk/downloads/" + (isXRF ? "DExtra" : isNXDN ? "NXDN" : isP25 ? "P25" : "YSF")
        + "_Hosts.txt")!
    return try await DirectoryFile.load(url, limit: 524288, previous: tag)
  }
  #if targetEnvironment(simulator)
    func expireForTest() {
      precondition(CommandLine.arguments.contains("-directoryRace"))
      expires = ContinuousClock.now.advanced(by: .seconds(-1))
    }
  #endif
  func resolve(_ id: String) async throws -> Entry? {
    try await snapshot()[id]
  }
  func snapshot() async throws -> [String: Entry] {
    try Task.checkCancellation()
    if let expires, ContinuousClock.now < expires { return results }
    requestNumber += 1
    let current = requestNumber
    let file = try await download()
    // An interface change can cancel the caller while the last bytes are
    // arriving. Never let that operation replace a newer directory snapshot.
    try Task.checkCancellation()
    if current < committed { return results }
    if let data = file.data {
      let parsed = isXRF ? Self.parseXRF(data) : Self.parse(data, p25: isP25)
      guard !parsed.isEmpty else { throw URLError(.cannotParseResponse) }
      try Task.checkCancellation()
      results = parsed
      tag = file.tag
    } else if tag != file.tag || results.isEmpty {
      // Another request replaced the list while this revalidation was in flight.
      // A 304 for the earlier list cannot renew the replacement's lifetime.
      guard !results.isEmpty else { throw URLError(.badServerResponse) }
      return results
    }
    committed = current
    expires = ContinuousClock.now.advanced(by: .seconds(3600))
    return results
  }
}
