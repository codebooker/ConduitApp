import Combine
import Foundation

enum LocationProvider: String {
  case hamDB = "HamDB", radioID = "RadioID"

  // A missing station is an ordinary result. A service failure should
  // suspend that source for the rest of the open globe's lookup pass.
  static func hasRecord(_ response: URLResponse, limit: Int64) throws -> Bool {
    guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
    if http.statusCode == 404 { return false }
    guard http.statusCode == 200 else { throw URLError(.badServerResponse) }
    guard response.expectedContentLength <= limit else { throw URLError(.dataLengthExceedsMaximum) }
    return true
  }
}

struct DirectoryEntry: Equatable {
  let call: String
  let name: String
  var city: Maidenhead?
  var label: String { name.isEmpty ? call : "\(name) · \(call)" }

  static func validCall(_ raw: String) -> Bool {
    raw.wholeMatch(of: /[A-Z0-9]{3,15}/) != nil && raw.contains(where: \.isLetter) && raw.contains(where: \.isNumber)
  }

  static func parse(_ data: Data, id: String) -> Self? {
    let byCall = validCall(id)
    guard data.count <= 65536, byCall || id.wholeMatch(of: /[1-9][0-9]{6}/) != nil,
      let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let rows = root["results"] as? [[String: Any]],
      (root["pages"] as? Int ?? 1) == 1,
      (root["count"] as? Int ?? rows.count) <= rows.count
    else { return nil }
    var calls = Set<String>()
    var names = Set<String>()
    for row in rows {
      let ids = ["id", "radio_id"].compactMap { key in
        (row[key] as? String) ?? (row[key] as? NSNumber)?.stringValue
      }.filter { !$0.isEmpty }
      guard byCall || ids.first == id, let raw = row["callsign"] as? String else { continue }
      let call = raw.trimmingCharacters(in: .whitespaces).uppercased()
      guard call.wholeMatch(of: /[A-Z0-9\/]{3,16}/) != nil, call.contains(where: \.isLetter),
        call.contains(where: \.isNumber)
      else { continue }
      if byCall && call != id { continue }
      calls.insert(call)
      let name = (row["fname"] as? String ?? "").trimmingCharacters(in: .whitespaces)
      if name.wholeMatch(of: /[\p{L}\p{M} '.’-]{1,32}/) != nil,
        name.contains(where: \.isLetter), !["UNKNOWN", "NONE", "NULL"].contains(name.uppercased())
      {
        names.insert(name)
      }
    }
    guard calls.count == 1, let call = calls.first else { return nil }
    return Self(call: call, name: names.count == 1 ? names.first! : "",
                city: rows.count == 1 ? CityMap.shared?.find(rows[0]) : nil)
  }
}

final class NoDirectoryRedirect: NSObject, URLSessionTaskDelegate {
  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
    completionHandler: @escaping (URLRequest?) -> Void
  ) { completionHandler(nil) }
}

// Public Pi-Star files only. The caller commits a validator together with
// its parsed snapshot. A cancelled download has no independent cache state.
struct DirectoryFile {
  let data: Data?
  let tag: String?
  private static let session: URLSession = {
    let config = URLSessionConfiguration.ephemeral
    config.urlCache = nil
    config.httpCookieStorage = nil
    config.timeoutIntervalForResource = 12
    return URLSession(configuration: config)
  }()

  static func validator(_ raw: String?) -> String? {
    guard let raw, raw.utf8.count <= 256 else { return nil }
    let tag = raw.hasPrefix("W/") ? raw.dropFirst(2) : raw[...]
    guard tag.utf8.count >= 2, tag.utf8.first == 34, tag.utf8.last == 34,
      tag.utf8.dropFirst().dropLast().allSatisfy({ (33...126).contains($0) && $0 != 34 })
    else { return nil }
    return raw
  }
  static func load(_ url: URL, limit: Int, previous: String?, using client: URLSession? = nil)
    async throws -> DirectoryFile
  {
    var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
    let condition = validator(previous)
    request.setValue(condition, forHTTPHeaderField: "If-None-Match")
    let (bytes, response) = try await (client ?? session).bytes(for: request, delegate: NoDirectoryRedirect())
    guard let http = response as? HTTPURLResponse, http.url == url, url.scheme == "https"
    else { throw URLError(.badServerResponse) }
    if http.statusCode == 304, let condition {
      return DirectoryFile(data: nil, tag: condition)
    }
    guard http.statusCode == 200, http.expectedContentLength <= limit
    else { throw URLError(.badServerResponse) }
    var body = Data()
    for try await byte in bytes {
      guard body.count < limit else { throw URLError(.dataLengthExceedsMaximum) }
      body.append(byte)
    }
    try Task.checkCancellation()
    return DirectoryFile(data: body, tag: validator(http.value(forHTTPHeaderField: "ETag")))
  }
}

// Use a stable task identifier while the desk is hidden. Incoming radio
// packets still update local history but cannot start directory requests.
enum DirectoryDemand: Equatable {
  case off, idle, roster
  case caller(String)
  static func current(enabled: Bool, visible: Bool, connected: Bool, id: String? = nil, byCall: Bool = false) -> Self {
    guard enabled else { return .off }
    guard visible, connected else { return .idle }
    guard let id else { return .roster }
    if byCall { return DirectoryEntry.validCall(id) ? .caller(id) : .idle }
    return id.wholeMatch(of: /[1-9][0-9]{6}/) != nil ? .caller(id) : .idle
  }
}

@MainActor final class RadioDirectory: ObservableObject {
  @Published fileprivate var entries = [String: DirectoryEntry]()
  // NXDN IDs have a separate namespace. Load a shared roster instead of
  // including heard IDs in a request. This instance is dedicated to NXDN.
  private var rosterTag: String?
  private var nextRoster: ContinuousClock.Instant?
  private var generation = 0
  private var pendingID: String?
  func apply(_ demand: DirectoryDemand) async {
    guard !Task.isCancelled else { return }
    generation += 1
    let token = generation
    // A cancelled request may still be unwinding as Home reappears.
    // Never let it suppress or overwrite a new request for the same ID.
    if let pendingID { attempts[pendingID] = nil }
    pendingID = nil
    switch demand {
    case .off:
      nextRoster = nil
      await update("", enabled: false)
    case .idle: return
    case .caller(let id):
      pendingID = id
      await update(id, enabled: true, byCall: DirectoryEntry.validCall(id))
      if generation == token { pendingID = nil }
    case .roster:
      if let nextRoster, ContinuousClock.now < nextRoster { return }
      do {
        let result: [String: DirectoryEntry]?
        let tag: String?
        if let fetchRoster {
          result = try await fetchRoster()
          tag = nil
        } else {
          let url = URL(string: "https://www.pistar.uk/downloads/NXDN.csv")!
          let file = try await DirectoryFile.load(url, limit: 4_194_304, previous: entries.isEmpty ? nil : rosterTag)
          tag = file.tag
          result = await Self.parseRoster(file.data)
          if result?.isEmpty == true { throw URLError(.cannotParseResponse) }
        }
        guard !Task.isCancelled, generation == token else { return }
        if let result { entries = result }
        rosterTag = tag
        nextRoster = ContinuousClock.now.advanced(by: .seconds(86400))
      } catch {
        if !Task.isCancelled && generation == token {
          nextRoster = ContinuousClock.now.advanced(by: .seconds(300))
        }
      }
    }
  }
  nonisolated static func nxEntries(_ data: Data) -> [String: DirectoryEntry] {
    guard data.count <= 4_194_304, let text = String(data: data, encoding: .utf8) else {
      return [:]
    }
    let lines = text.split(whereSeparator: \.isNewline)
    guard let header = lines.first,
      header.replacingOccurrences(of: "\u{feff}", with: "").hasPrefix(
        "RADIO_ID,CALLSIGN,FIRST_NAME,")
    else { return [:] }
    var conflicts = Set<String>()
    var rows = [String: DirectoryEntry]()
    for line in lines.dropFirst() where line.utf8.count <= 1024 {
      let f = line.split(separator: ",", maxSplits: 3, omittingEmptySubsequences: false)
      guard f.count == 4, f[0].wholeMatch(of: /[0-9]{1,5}/) != nil,
        let id = UInt16(f[0]), id > 0, id < 65535
      else { continue }
      let key = String(id)
      let call = f[1].trimmingCharacters(in: .whitespaces).uppercased()
      guard !conflicts.contains(key), call.wholeMatch(of: /[A-Z0-9\/]{3,16}/) != nil,
        call.contains(where: \.isLetter), call.contains(where: \.isNumber)
      else { continue }
      var name = f[2].trimmingCharacters(in: .whitespaces)
      if name.wholeMatch(of: /[\p{L}\p{M} '.’-]{1,32}/) == nil || !name.contains(where: \.isLetter)
        || ["UNKNOWN", "NONE", "NULL"].contains(name.uppercased())
      {
        name = ""
      }
      if let previous = rows[key] {
        if previous.call != call {
          rows[key] = nil
          conflicts.insert(key)
          continue
        }
        if previous.name.lowercased() != name.lowercased() { name = "" }
      }
      rows[key] = DirectoryEntry(call: call, name: name)
    }
    return rows
  }
  private nonisolated static func parseRoster(_ data: Data?) async -> [String: DirectoryEntry]? {
    guard !Task.isCancelled, let data else { return nil }
    return nxEntries(data)
  }
  private var attempts = [String: ContinuousClock.Instant]()
  private var retryService: ContinuousClock.Instant?
  nonisolated private static let session: URLSession = {
    let config = URLSessionConfiguration.ephemeral
    config.urlCache = nil
    config.httpCookieStorage = nil
    config.timeoutIntervalForResource = 10
    return URLSession(configuration: config)
  }()
  typealias Fetch = (URL, String) async throws -> DirectoryEntry?
  private let fetch: Fetch
  typealias RosterFetch = () async throws -> [String: DirectoryEntry]
  private let fetchRoster: RosterFetch?
  init(roster: RosterFetch? = nil, fetch: Fetch? = nil) {
    self.fetch = fetch ?? Self.lookup
    self.fetchRoster = roster
  }
  func city(_ id: String) -> Maidenhead? { entries[id]?.city }
  func firstName(_ id: String) -> String? { entries[id]?.name }
  func call(_ id: String) -> String { entries[id]?.call ?? id }
  func label(_ id: String) -> String { entries[id]?.label ?? id }

  func update(_ id: String, enabled: Bool, byCall: Bool = false) async {
    guard enabled else {
      rosterTag = nil
      entries.removeAll()
      attempts.removeAll()
      retryService = nil
      return
    }
    let field = byCall ? "callsign" : "id"
    guard (byCall ? DirectoryEntry.validCall(id) : id.wholeMatch(of: /[1-9][0-9]{6}/) != nil),
      let url = URL(string: "https://radioid.net/api/users?\(field)=\(id)")
    else { return }
    if let retryService, retryService > .now { return }
    if let last = attempts[id],
      ContinuousClock.now < last.advanced(by: .seconds(entries[id] == nil ? 300 : 86400))
    {
      return
    }
    if attempts.count >= 256, let oldest = attempts.min(by: { $0.value < $1.value })?.key {
      entries[oldest] = nil
      attempts[oldest] = nil
    }
    let started = ContinuousClock.now
    attempts[id] = started
    do {
      let result = try await fetch(url, id)
      try Task.checkCancellation()
      if attempts[id] == started { entries[id] = result }
    } catch {
      guard attempts[id] == started else { return }
      attempts[id] = nil
      if !Task.isCancelled { retryService = .now.advanced(by: .seconds(30)) }
    }
  }
  private nonisolated static func lookup(_ url: URL, _ id: String) async throws -> DirectoryEntry? {
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-sceneTest") {
        await SceneCheck.lookup(id)
        return DirectoryEntry(call: "N0XYZ", name: "Test")
      }
    #endif
    guard let data = try await directoryData(url) else { return nil }
    return DirectoryEntry.parse(data, id: id)
  }
  nonisolated static func cityForCall(_ call: String) async throws -> Maidenhead? {
    guard call.wholeMatch(of: /[A-Z0-9]{3,15}/) != nil,
      let url = URL(string: "https://radioid.net/api/users?callsign=" + call),
      let data = try await directoryData(url),
      let json = try JSONSerialization.jsonObject(with: data) as? [String:Any],
      (json["pages"] as? Int ?? 1) == 1, (json["count"] as? Int ?? 1) == 1,
      let rows = json["results"] as? [[String:Any]], rows.count == 1,
      (rows[0]["callsign"] as? String)?.uppercased() == call else { return nil }
    return CityMap.shared?.find(rows[0])
  }
  private nonisolated static func directoryData(_ url: URL) async throws -> Data? {
    let (bytes, response) = try await Self.session.bytes(
      for: URLRequest(url: url), delegate: NoDirectoryRedirect())
    guard try LocationProvider.hasRecord(response, limit: 65536) else { return nil }
    var data = Data()
    for try await byte in bytes {
      guard data.count < 65536 else { throw URLError(.dataLengthExceedsMaximum) }
      data.append(byte)
    }
    return data
  }
}

// Resolve against the recorded network, even when Home has changed modes.
enum RecordingLookup: Equatable {
  case radio(String)
  case nx(String)
  case none
  init(mode: String, caller: String) {
    switch mode {
    case "DMR", "P25":
      self = caller.wholeMatch(of: /[1-9][0-9]{6}/) != nil ? .radio(caller) : .none
    case "NXDN":
      self = UInt16(caller).map { $0 > 0 ? RecordingLookup.nx(String($0)) : .none } ?? .none
    default: self = .none
    }
  }
  @MainActor func entry(ids: RadioDirectory, nx: RadioDirectory) -> DirectoryEntry? {
    switch self {
    case .radio(let id): return ids.entries[id]
    case .nx(let id): return nx.entries[id]
    case .none: return nil
    }
  }
}
