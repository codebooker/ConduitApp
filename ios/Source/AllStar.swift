import Foundation

struct ASLError: LocalizedError {
  let reason: String
  let temporaryLookup: Bool
  let refused: Bool
  init(_ s: String, temporaryLookup: Bool = false, refused: Bool = false) {
    self.refused = refused
    reason = s
    self.temporaryLookup = temporaryLookup
  }
  static let directoryUnavailable = ASLError(
    "Could not reach the node directory. Check your network.", temporaryLookup: true)
  var errorDescription: String? { reason }
}
struct ASLRoute: Equatable {
  let host: String, port: UInt16, ham: Bool
  var priority = 0
  var active = false
  var hasAlternate = false
  // Shorten only an unanswered first leg. Keep the last available leg
  // on the normal protocol budget, including the third and final attempt.
  static func plan(_ routes: [ASLRoute], excluding: Set<String>, preferred: String?) throws -> ASLRoute {
    var route = try select(routes, excluding: excluding, preferred: preferred)
    route.hasAlternate = excluding.count < 2 && routes.contains {
      $0.id != route.id && !excluding.contains($0.id)
    }
    return route
  }
  var id: String { host + ":" + String(port) }
  // A remembered address is only a tie-breaker among fresh verified routes.
  // Take the actual record, including its HamVoIP flag, from this lookup.
  static func select(_ routes: [ASLRoute], excluding: Set<String>, preferred: String?) throws
    -> ASLRoute
  {
    let remaining = routes.filter { !excluding.contains($0.id) }
    guard let priority = remaining.map(\.priority).min() else {
      throw ASLError("No other verified address for this node.")
    }
    let tier = remaining.filter { $0.priority == priority }
    if let preferred, let route = tier.first(where: { $0.id == preferred }) {
      return route
    }
    // Prefer a live directory match on the first dial as well as retries.
    // The match must be in the current DNS tier and cannot displace a
    // known working endpoint in that tier.
    if let active = tier.first(where: \.active) { return active }
    // Stats can be unavailable. Give each equally ranked port a chance
    // before trying more addresses on a port that already timed out.
    if !excluding.isEmpty {
      let attempted = Set(
        excluding.compactMap { $0.split(separator: ":").last.flatMap { UInt16($0) } })
      let fresh = tier.filter { !attempted.contains($0.port) }
      let candidates = fresh.isEmpty ? tier : fresh
      // A third port on the same silent address can exhaust the login
      // budget. Keep the port and priority, using only current records.
      if excluding.count == 2, let port = candidates.first?.port {
        let hosts = Set(excluding.compactMap { $0.split(separator: ":").first })
        if hosts.count == 1,
          let other = candidates.first(where: { $0.port == port && !hosts.contains($0.host[...]) })
        { return other }
      }
      return candidates[0]
    }
    return tier[0]
  }
  static func usable(_ ip: String) -> Bool {
    let values = ip.split(separator: ".", omittingEmptySubsequences: false)
    let b = values.compactMap { UInt8($0) }
    guard values.count == 4, b.count == 4, b.map(String.init).joined(separator: ".") == ip else {
      return false
    }
    let a = b[0]
    let n = b[1]
    return a > 0 && a < 224 && a != 127 && a != 10 && !(a == 169 && n == 254)
      && !(a == 172 && (16...31).contains(n)) && !(a == 192 && n == 168)
      && !(a == 100 && (64...127).contains(n))
  }
  static func records(_ name: String, _ type: Int32, retry: Bool = true) async throws -> [Bytes] {
    do {
      return try await RadioDNS.records(retry: retry) { buf in
        let capacity = Int32(buf.count)
        return Int(node_records(name, type, &buf, capacity))
      }
    } catch RadioDNS.Failure.malformed {
      throw ASLError("Invalid AllStarLink DNS record.")
    } catch RadioDNS.Failure.unavailable {
      throw ASLError.directoryUnavailable
    }
  }
  // Retry the pair before looking up stats or requesting a one-use login.
  // A moved node can change both its port and its address in the same update.
  static func endpoints(
    _ host: String,
    query: @escaping @Sendable (String, Int32, Int) async throws -> [Bytes] = { name, type, _ in
      try await records(name, type, retry: false)
    }
  ) async throws -> (ips: [String], ranked: [(priority: Int, port: UInt16)], serviceUnavailable: Bool) {
    for pass in 0...1 {
      if pass == 1 { try await Task.sleep(for: .milliseconds(500)) }
      try Task.checkCancellation()
      async let srv = query("_iax._udp." + host, 33, pass)
      async let addresses = query(host, 1, pass)
      var ranked: [(priority: Int, port: UInt16)] = []
      var unavailable = false
      do {
        ranked = try await services(srv, host)
      } catch let error as ASLError where error.temporaryLookup {
        unavailable = true
      }
      let batch: [Bytes]
      do {
        batch = try await addresses
      } catch let error as ASLError where error.temporaryLookup && pass == 0 {
        continue
      }
      try Task.checkCancellation()
      guard batch.allSatisfy({ $0.count == 4 }) else {
        throw ASLError("Invalid AllStarLink address record.")
      }
      if batch.isEmpty && pass == 0 { continue }
      let ips = batch.map { $0.map(String.init).joined(separator: ".") }
      guard ips.contains(where: usable) else {
        throw ASLError("AllStarLink node offline or unavailable.")
      }
      if ranked.isEmpty && pass == 0 { continue }
      return (ips, ranked, unavailable)
    }
    throw ASLError.directoryUnavailable
  }
  static func ports(_ records: [Bytes], _ host: String) throws -> [UInt16] {
    try services(records, host).map(\.port)
  }
  static func services(_ records: [Bytes], _ host: String) throws -> [(priority: Int, port: UInt16)]
  {
    var options = [(Int, UInt16)]()
    for b in records {
      guard b.count >= 7 else { throw ASLError("Invalid node service record.") }
      var labels = [String]()
      var p = 6
      while p < b.count && b[p] != 0 {
        let n = Int(b[p])
        p += 1
        guard n <= 63, p + n < b.count, let label = String(bytes: b[p..<p + n], encoding: .ascii),
          label.wholeMatch(of: /[a-zA-Z0-9-]+/) != nil
        else { throw ASLError("Invalid node service name.") }
        labels.append(label.lowercased())
        p += n
      }
      let name = labels.joined(separator: ".") + "."
      let port = UInt16(b[4]) * 256 + UInt16(b[5])
      guard p == b.count - 1, b[p] == 0, name == host, port > 0 else {
        throw ASLError("Unverified or remote-base AllStarLink node.")
      }
      options.append((Int(b[0]) * 256 + Int(b[1]), port))
    }
    var seen = Set<UInt16>()
    return options.sorted { $0.0 < $1.0 }.filter { seen.insert($0.1).inserted }
  }
  static func routes(
    _ number: String, _ ips: [String], _ ports: [UInt16], _ data: Data?,
    serviceUnavailable: Bool = false, priorities: [UInt16: Int] = [:]
  ) throws
    -> [ASLRoute]
  {
    var seen = Set<String>()
    let addresses = ips.filter { usable($0) && seen.insert($0).inserted }
    var active: (ip: String, port: UInt16)?
    guard !addresses.isEmpty else { throw ASLError("No public address for this node.") }
    var ham = false
    if let data, let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let stats = json["stats"] as? [String: Any], String(describing: stats["node"] ?? "") == number
    {
      if let details = stats["data"] as? [String: Any],
        let version = details["apprptvers"] as? String
      {
        ham =
          version.lowercased().trimmingCharacters(in: .whitespaces).wholeMatch(
            of: /hamvoip([-_ ][0-9][a-z0-9.\/_+-]{0,55})?/) != nil
      }
      if let node = json["node"] as? [String: Any] {
        let remote = node["node_remotebase"] as? NSNumber
        let flag = remote.flatMap { CFGetTypeID($0) == CFBooleanGetTypeID() ? $0.boolValue : nil }
        if flag == true { throw ASLError("Remote-base nodes aren’t supported.") }
        if flag == false, node["Status"] as? String == "Active",
          let ip = node["ipaddr"] as? String, addresses.contains(ip),
          let port = UInt16(String(describing: node["port"] ?? "")), port > 0
        {
          if ports.isEmpty { return [ASLRoute(host: ip, port: port, ham: ham)] }
          active = (ip, port)
        }
      }
    }
    // A verified stats entry above can supply the port during an SRV outage.
    // An authoritative empty answer is different from a resolver failure.
    if ports.isEmpty && serviceUnavailable { throw ASLError.directoryUnavailable }
    guard !ports.isEmpty else { throw ASLError("AllStarLink couldn’t verify this node’s port.") }
    // DNS can return more addresses than the three-attempt budget. Promote
    // an exact active match within its port, without adding or reordering ports.
    return ports.flatMap { port -> [ASLRoute] in
      var ordered = addresses
      if let active, active.port == port, let i = ordered.firstIndex(of: active.ip), i > 0 {
        ordered.insert(ordered.remove(at: i), at: 0)
      }
      return ordered.map {
        ASLRoute(
          host: $0, port: port, ham: ham, priority: priorities[port] ?? 0,
          active: active?.port == port && active?.ip == $0)
      }
    }
  }
}
private final class NoRedirect: NSObject, URLSessionTaskDelegate {
  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
    completionHandler: @escaping (URLRequest?) -> Void
  ) { completionHandler(nil) }
}
// Stats, AppAuth and node registration have independent rate limits.
// Keep server deadlines separate from local request spacing.
struct ASLPauses {
  private var deadlines: [String: TimeInterval] = [:]

  private static func temporary(_ status: Int) -> Bool {
    [408, 502, 503, 504].contains(status)
  }

  mutating func observe(_ response: HTTPURLResponse, now: TimeInterval) throws {
    let hint = response.value(forHTTPHeaderField: "Retry-After")
    // A bare 503 can use the existing bounded retry for an established
    // node or required stats lookup. Keep the portal POST on its prior
    // pause policy, and always honor explicit delays and rate limits.
    let status = response.statusCode
    let portalOutage = status == 503 && response.url?.host == "api.allstarlink.org"
    guard status == 429 || portalOutage || (hint != nil && Self.temporary(status)) else { return }
    let header = hint?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    let parser = DateFormatter()
    parser.locale = Locale(identifier: "en_US_POSIX")
    parser.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
    let seconds = Double(header) ?? parser.date(from: header)?.timeIntervalSinceNow ?? 60
    if let host = response.url?.host {
      let delay = seconds.isFinite ? min(86400, max(5, seconds)) : 60
      deadlines[host] = max(deadlines[host] ?? 0, now + delay)
      try check(host, now: now)
    }
    throw ASLError("AllStarLink requested a pause. Try again later.")
  }

  mutating func validate(_ request: URLRequest, _ response: HTTPURLResponse, now: TimeInterval) throws {
    // Apply server pauses before classifying temporary outages.
    try observe(response, now: now)
    if request.url?.host == "stats.allstarlink.org", response.statusCode != 200 {
      if Self.temporary(response.statusCode) { throw ASLError.directoryUnavailable }
      throw ASLError("AllStarLink couldn’t verify this node’s port.")
    }
    if request.url?.host == "register.allstarlink.org",
      Self.temporary(response.statusCode)
    {
      throw NodeRegistry.TemporaryFailure()
    }
    guard response.statusCode == 200 else {
      throw ASLPortal.rejection(request, status: response.statusCode)
    }
  }

  func check(_ host: String, now: TimeInterval) throws {
    if let end = deadlines[host], now < end {
      let service: String
      switch host {
      case "register.allstarlink.org": service = "node registration"
      case "stats.allstarlink.org": service = "directory"
      default: service = "portal"
      }
      // Show the remaining delay on each attempt without a polling timer.
      let seconds = Int(min(86400, end - now).rounded(.up))
      let wait = seconds < 120 ? "\(seconds) sec" :
        seconds < 7200 ? "\((seconds + 59) / 60) min" : "\((seconds + 3599) / 3600) hr"
      throw ASLError("AllStarLink \(service) paused. Try again in \(wait).")
    }
  }

  func checkRoute(registered: Bool, hasService: Bool, now: TimeInterval) throws {
    if !registered { try check("api.allstarlink.org", now: now) }
    // Without SRV the stats service is required to verify the port.
    if !hasService { try check("stats.allstarlink.org", now: now) }
  }
}

actor ASLPortal {
  static let shared = ASLPortal()
  private var pauses = ASLPauses()
  private var nextLogin: ContinuousClock.Instant?
  private var registrationAfter: ContinuousClock.Instant?
  // Only the HTTP exchange survives cancellation of the socket that sent
  // it. Never keep a renewal timer or retry running on a retired route.
  var pendingNodePost: (node: DedicatedNode, task: Task<Double, Error>)?

  // A replacement socket can be ready just after a registration on the
  // previous path. Wait once for local spacing, then recheck ownership.
  // Server pauses are checked separately by data() before every request.
  func reserveLogin(registered: Bool) async throws {
    let due = registered ? registrationAfter : nextLogin
    if let due, due > .now {
      try await Task.sleep(until: due, clock: .continuous)
    }
    try Task.checkCancellation()
    let now = ContinuousClock.now
    if registered {
      guard registrationAfter == due else { throw ASLError("Please wait before registering again.") }
      registrationAfter = now.advanced(by: .seconds(1))
    } else {
      guard nextLogin == due else { throw ASLError("Wait before retrying AllStarLink.") }
      nextLogin = now.advanced(by: .milliseconds(1100))
    }
  }
  #if targetEnvironment(simulator)
    var testRegistrations = 0
    var testDrainWaiters = 0
    var testRoutes = 0
  #endif
  // Bound the whole optional lookup, including a server that sends a few
  // bytes at a time. Keep the full budget for required directory results.
  static func configuration(optionalStats: Bool) -> URLSessionConfiguration {
    let cfg = URLSessionConfiguration.ephemeral
    cfg.httpCookieStorage = nil
    cfg.urlCache = nil
    cfg.urlCredentialStorage = nil
    cfg.timeoutIntervalForRequest = optionalStats ? 3 : 7
    cfg.timeoutIntervalForResource = optionalStats ? 3 : 10
    return cfg
  }
  private let session = URLSession(
    configuration: ASLPortal.configuration(optionalStats: false), delegate: NoRedirect(), delegateQueue: nil)
  private let optionalStatsSession = URLSession(
    configuration: ASLPortal.configuration(optionalStats: true), delegate: NoRedirect(), delegateQueue: nil)
  static func rejection(_ request: URLRequest, status: Int) -> ASLError {
    guard status == 401 || status == 403 else { return ASLError("AllStarLink unavailable.") }
    if request.url?.host == "register.allstarlink.org" {
      return ASLError("Registration declined. Check your assigned node and node password.", refused: true)
    }
    return ASLError("Check the AllStarLink portal login.", refused: true)
  }
  func data(_ req: URLRequest, _ cap: Int, optionalStats: Bool = false) async throws -> Data {
    try Task.checkCancellation()
    guard let host = req.url?.host else { throw ASLError("Invalid AllStarLink address.") }
    try pauses.check(host, now: RetryClock.now)
    let client = optionalStats ? optionalStatsSession : session
    let (stream, response) = try await client.bytes(for: req)
    guard let http = response as? HTTPURLResponse else {
      throw ASLError("AllStarLink unavailable.")
    }
    try pauses.validate(req, http, now: RetryClock.now)
    var bytes = Data()
    for try await byte in stream {
      guard bytes.count < cap else { throw ASLError("AllStarLink response too large.") }
      bytes.append(byte)
    }
    return bytes
  }
  // Only the read-only stats GET can extend discovery after a path change.
  // If DNS supplied the port, missing metadata need not delay the call.
  static func missingStats(_ error: Error, required: Bool) throws -> Data? {
    try Task.checkCancellation()
    guard required else { return nil }
    if NodeRegistry.transient(error) { throw ASLError.directoryUnavailable }
    throw error
  }
  static func token(_ data: Data) throws -> String {
    struct Reply: Decodable {
      let status: Bool
      let authToken: String?
      enum CodingKeys: String, CodingKey {
        case status
        case authToken = "auth-token"
      }
    }
    guard let r = try? JSONDecoder().decode(Reply.self, from: data) else {
      throw ASLError("Invalid AllStarLink reply.")
    }
    guard r.status else { throw ASLError("AllStarLink declined login. Check your portal account.", refused: true) }
    guard let value = r.authToken, value.wholeMatch(of: /[0-9a-fA-F]{64}/) != nil else {
      throw ASLError("Missing AllStarLink token.")
    }
    return value
  }
  func connect(
    _ number: String, _ call: String, excluding: Set<String>, preferred: String?,
    registered: Bool = false
  )
    async throws -> (
      ASLRoute, String?
    )
  {
    guard number.wholeMatch(of: /[1-9][0-9]{3,6}/) != nil,
      call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil
    else { throw ASLError("Check node and call sign.") }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-activeFirst") {
        precondition(call == "N0ABC" && number == "12345" && excluding.isEmpty)
        let candidates = [
          ASLRoute(host: "127.0.0.1", port: 14570, ham: true),
          ASLRoute(host: "127.0.0.1", port: 14569, ham: true, active: true),
        ]
        let route = try ASLRoute.plan(candidates, excluding: excluding, preferred: preferred)
        return (route, registered ? nil : String(repeating: "a", count: 64))
      }
      if CommandLine.arguments.contains("-directoryRecovery") {
        precondition(call == "N0ABC" && number == "12345" && excluding.isEmpty)
        testRoutes += 1
        let route = ASLRoute(host: "127.0.0.1", port: 14569, ham: true)
        precondition(preferred == (testRoutes == 1 ? nil : route.id))
        precondition(testRoutes <= 4)
        if testRoutes > 1 {
          if CommandLine.arguments.contains("-invalidDirectory") {
            throw ASLError("Invalid AllStarLink DNS record.")
          }
          if testRoutes < 4 || CommandLine.arguments.contains("-persistentDNS") {
            if CommandLine.arguments.contains("-statsOutage") {
              _ = try Self.missingStats(URLError(.networkConnectionLost), required: true)
              preconditionFailure("Missing required directory result was ignored")
            }
            throw ASLError.directoryUnavailable
          }
        }
        return (route, registered ? nil : String(repeating: testRoutes == 1 ? "a" : "c", count: 64))
      }
      if CommandLine.arguments.contains("-reuseASL") {
        precondition(call == "N0ABC" && number == "12345")
        if testRoutes == 0 { try await IAXCheck.checkNodeRefresh() }
        let silent = ASLRoute(host: "127.0.0.1", port: 14570, ham: false)
        let working = ASLRoute(host: "127.0.0.1", port: 14569, ham: true, active: !registered && testRoutes > 0)
        testRoutes += 1
        precondition(testRoutes <= 3)
        precondition(preferred == (testRoutes == 3 ? working.id : nil))
        precondition(excluding == (testRoutes == 2 ? [silent.id] : []))
        let route = try ASLRoute.plan(
          [
            silent, ASLRoute(host: "127.0.0.2", port: 14570, ham: false),
            ASLRoute(host: "127.0.0.3", port: 14570, ham: false), working,
          ], excluding: excluding, preferred: preferred)
        let token = String(repeating: ["b", "a", "c"][testRoutes - 1], count: 64)
        return (route, registered ? nil : token)
      }
      if CommandLine.arguments.contains("-routeOutage") || CommandLine.arguments.contains("-routeMove") {
        precondition(call == "N0ABC" && number == "12345" && excluding.isEmpty)
        testRoutes += 1
        if testRoutes == 1 {
          // A cancelled directory request can still return a usable but stale endpoint.
          let succeeds = CommandLine.arguments.contains("-staleSuccess")
          let delay: Duration = .milliseconds(succeeds ? 500 : 1600)
          await Task.detached { try? await Task.sleep(for: delay) }.value
          precondition(Task.isCancelled)
          if succeeds {
            return (ASLRoute(host: "127.0.0.1", port: 14570, ham: true),
                    registered ? nil : String(repeating: "b", count: 64))
          }
          throw ASLError("Stale directory reply")
        }
        precondition(testRegistrations == 0, "Registered before fresh route lookup")
        guard testRoutes == 2 else { throw ASLError("Duplicate route lookup") }
      }
      if CommandLine.arguments.contains("-nodeTest") {
        if CommandLine.arguments.contains("-registrySpacing") {
          try await IAXCheck.checkLoginSpacing()
        }
        guard registered, call == "N0ABC", number == "12345", excluding.isEmpty else {
          throw ASLError("Invalid node fixture")
        }
        return (ASLRoute(host: "127.0.0.1", port: 14569, ham: true), nil)
      }
      if CommandLine.arguments.contains("-aslTest") {
        if CommandLine.arguments.contains("-cascade"), call == "N0ABC", number == "12345" {
          if excluding.isEmpty {
            return (
              ASLRoute(host: "127.0.0.1", port: 14570, ham: false, hasAlternate: true),
              String(repeating: "b", count: 64)
            )
          }
          guard excluding == ["127.0.0.1:14570"] else { throw ASLError("Unexpected route") }
        } else if call != "N0ABC" || number != "12345" || !excluding.isEmpty {
          throw ASLError("Invalid fixture")
        }
        return (
          ASLRoute(host: "127.0.0.1", port: 14569, ham: true), String(repeating: "a", count: 64)
        )
      }
    #endif
    // Don't wake the resolver while a required login service is paused.
    try pauses.check(registered ? "register.allstarlink.org" : "api.allstarlink.org",
                     now: RetryClock.now)
    let host = number + ".nodes.allstarlink.org."
    let (ips, ranked, serviceUnavailable) = try await ASLRoute.endpoints(host)
    try Task.checkCancellation()
    try pauses.checkRoute(
      registered: registered, hasService: !ranked.isEmpty, now: RetryClock.now)
    let stats: Data?
    do {
      stats = try await data(
        URLRequest(url: URL(string: "https://stats.allstarlink.org/api/stats/" + number)!), 262144,
        optionalStats: !ranked.isEmpty)
    } catch {
      stats = try Self.missingStats(error, required: ranked.isEmpty)
    }
    try Task.checkCancellation()
    try pauses.checkRoute(
      registered: registered, hasService: !ranked.isEmpty, now: RetryClock.now)
    let candidates = try ASLRoute.routes(
      number, ips, ranked.map(\.port), stats, serviceUnavailable: serviceUnavailable,
      priorities: Dictionary(uniqueKeysWithValues: ranked.map { ($0.port, $0.priority) }))
    let route = try ASLRoute.plan(candidates, excluding: excluding, preferred: preferred)
    try Task.checkCancellation()
    if registered { return (route, nil) }
    try await reserveLogin(registered: false)
    try Task.checkCancellation()
    guard let secret = ASLLogin.read(call) else {
      throw ASLError("Set up your AllStarLink portal login.")
    }
    let key = "AllStarLinkClientID"
    let client = UserDefaults.standard.string(forKey: key) ?? UUID().uuidString.lowercased()
    UserDefaults.standard.set(client, forKey: key)
    var req = URLRequest(url: URL(string: "https://api.allstarlink.org/v1/appauth/request")!)
    req.httpMethod = "POST"
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    req.setValue("application/json", forHTTPHeaderField: "Accept")
    req.httpBody = try JSONEncoder().encode([
      "username": call, "password": secret, "client-id": client,
    ])
    return (route, try await Self.token(data(req, 8192)))
  }
}
