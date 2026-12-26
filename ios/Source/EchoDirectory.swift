import Foundation
import Network

enum EchoError: String, LocalizedError {
  case logout = "EchoLink logout unconfirmed. Check your connection before reconnecting."
  case unstable = "EchoLink connection unstable. Tap Connect to try again."
  case changed = "EchoLink station changed. Check the destination before reconnecting."
  case unreachable = "EchoLink directory connection unavailable."
  case proxy = "EchoLink proxy unavailable. Check its address and port."
  case proxyLost = "EchoLink proxy disconnected, logout unconfirmed. Check your connection before reconnecting."
  case proxyPassword = "EchoLink proxy password rejected."
  case proxyDenied = "EchoLink proxy access denied."
  case proxyDirectory = "Proxy could not open the EchoLink directory."
  case truncatedListing = "EchoLink disconnected before the station list finished."
  case malformed = "Incomplete or invalid EchoLink directory."
  case login = "EchoLink login unconfirmed."
  case password = "EchoLink password rejected."
  case validation = "EchoLink station awaiting validation."
  case offline = "EchoLink station offline."
  case busy = "EchoLink station busy."
  case target = "Check the EchoLink node number or call sign."
  case timeout = "EchoLink directory timed out."
  var errorDescription: String? { rawValue }
}

struct EchoDirectory {
  // Only the directory's own IPv4 records are eligible. Preserve resolver order.
  static func servers(_ records: [Bytes]) -> [String] {
    var result = [String]()
    for record in records where record.count == 4 {
      let address = record.map(String.init).joined(separator: ".")
      if ASLRoute.usable(address) && !result.contains(address) {
        result.append(address)
        if result.count == 3 { break }
      }
    }
    return result
  }
  struct Destination: Equatable { let call: String, node: String, address: String }
  enum Status { case online, busy, offline }
  static let limit = 8 * 1024 * 1024
  static func command(_ local: String, _ password: String, _ status: Status, date: Date = Date())
    throws -> Data
  {
    guard let id = EchoControl.station(local), !id.hasPrefix("*"),
      (1...128).contains(password.utf8.count),
      password.utf8.allSatisfy({ 32...126 ~= $0 })
    else { throw EchoError.login }
    let time = Calendar.current.dateComponents([.hour, .minute], from: date)
    let stamp = String(format: "(%02d:%02d)", time.hour ?? 0, time.minute ?? 0)
    let value =
      status == .offline ? "OFF-V3.40" : (status == .online ? "ONLINE3.38" : "BUSY3.40") + stamp
    var data = Data(("l" + id).utf8)
    data.append(contentsOf: [172, 172])
    data.append(contentsOf: password.utf8)
    data.append(contentsOf: ("\r" + value + "\rRelay\r").utf8)
    return data
  }
  static func lookup(_ data: Data, _ query: String) throws -> Destination {
    guard data.count <= limit else { throw EchoError.malformed }
    let numeric = query.wholeMatch(of: /[1-9][0-9]{0,8}/) != nil
    let station = EchoControl.station(query)
    guard numeric || station != nil else { throw EchoError.target }
    let bytes = Bytes(data)
    var offset = 0
    func line() throws -> String {
      let start = offset
      while offset < bytes.count && bytes[offset] != 10 {
        guard offset - start < 512, bytes[offset] != 0 else { throw EchoError.malformed }
        offset += 1
      }
      guard offset < bytes.count else { throw EchoError.malformed }
      let end = offset
      offset += 1
      let slice = bytes[start..<end]
      let text = slice.last == 13 ? slice.dropLast() : slice
      return String(bytes: text, encoding: .isoLatin1)?.trimmingCharacters(in: .whitespaces) ?? ""
    }
    guard try line() == "@@@" else { throw EchoError.malformed }
    let count = try line()
    guard count.wholeMatch(of: /[0-9]{1,6}/) != nil, var remaining = Int(count), remaining <= 100000
    else { throw EchoError.malformed }
    var notes = 0
    var busy = false
    var denied = false
    var validating = false
    var found: Destination?
    while remaining > 0 {
      let call = try line()
      let info = try line()
      let node = try line()
      let address = try line()
      if call == "." {
        notes += 1
        guard notes <= 256 else { throw EchoError.malformed }
      } else {
        remaining -= 1
      }
      if call == "." || call.isEmpty {
        let lower = info.lowercased()
        denied =
          denied
          || ["incorrect password", "invalid password", "wrong password", "bad password"].contains(
            where: lower.contains)
        validating = validating || lower.contains("being validated")
        continue
      }
      guard numeric ? node == query : call.uppercased() == station else { continue }
      guard found == nil, let valid = EchoControl.station(call),
        node.wholeMatch(of: /[1-9][0-9]{0,8}/) != nil, ASLRoute.usable(address)
      else { throw EchoError.malformed }
      if let marker = info.lastIndex(of: "[") {
        busy = info[marker...].uppercased().hasPrefix("[BUSY")
      }
      found = Destination(call: valid, node: node, address: address)
    }
    guard (3...5).contains(bytes.count - offset),
      ["+++", "+++\n", "+++\r\n"].contains(String(decoding: bytes[offset...], as: UTF8.self))
    else { throw EchoError.malformed }
    if denied && validating { throw EchoError.login }
    if denied { throw EchoError.password }
    if validating { throw EchoError.validation }
    guard let found else { throw EchoError.offline }
    if busy { throw EchoError.busy }
    return found
  }

  // Preserve partial lines across TCP segments. A description can contain +++.
  struct Reply {
    let listing: Bool
    private(set) var data = Data()
    private var lines = 0, column = 0, marker = true
    init(listing: Bool) { self.listing = listing }
    mutating func append(_ block: Data) throws -> Bool {
      guard block.count <= (listing ? limit : 4096) - data.count else { throw EchoError.malformed }
      data.append(block)
      if !listing { return data.count >= 2 }
      for b in block {
        if b == 10 {
          lines += 1
          column = 0
          marker = true
          continue
        }
        if b != 43 { marker = false }
        column += 1
        guard column <= 512 else { throw EchoError.malformed }
        if marker && column == 3 && lines % 4 == 2 { return true }
      }
      return false
    }
  }
}

// Keep directory I/O off the audio thread. Every exchange has its own
// connection, deadline and once-only completion, including cancellation.
final class EchoExchange: @unchecked Sendable {
  private let connection: NWConnection
  private let queue = DispatchQueue(label: "Conduit.EchoDirectory")
  private var reply: EchoDirectory.Reply
  typealias Response = (data: Data, source: in_addr_t?)
  private var source: in_addr_t?
  private var continuation: CheckedContinuation<Response, Error>?
  private var cancelled = false
  private var deadlineTask: Task<Void, Never>?
  private var submitted = false
  private var abandoned = false
  // Order cancellation and send on the same queue. Once submitted, the
  // caller must drain the response and sign out any acknowledged login.
  func abandonUnsentLogin() {
    queue.async { [self] in
      guard !submitted else { return }
      abandoned = true
      finish(.failure(EchoError.unreachable))
    }
  }
  init(host: String, port: UInt16, listing: Bool) {
    connection = NWConnection(
      host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: port)!, using: .tcp)
    reply = EchoDirectory.Reply(listing: listing)
  }
  // Match the IPv4 bytes used by the UDP socket, including a mapped
  // endpoint. An unrelated IPv6 address cannot identify that socket.
  static func sourceAddress(_ endpoint: NWEndpoint?) -> in_addr_t? {
    guard case .hostPort(let host, _) = endpoint else { return nil }
    let address: IPv4Address
    switch host {
    case .ipv4(let ip): address = ip
    case .ipv6(let ip) where ip.isIPv4Mapped:
      guard let mapped = ip.asIPv4 else { return nil }
      address = mapped
    default: return nil
    }
    let value = address.rawValue.withUnsafeBytes { $0.loadUnaligned(as: in_addr_t.self) }
    return value == 0 ? nil : value
  }
  private func finish(_ result: Result<Data, Error>) {
    guard let current = continuation else { return }
    continuation = nil
    deadlineTask?.cancel()
    connection.stateUpdateHandler = nil
    connection.cancel()
    current.resume(with: result.map { ($0, source) })
  }
  private func read() {
    guard continuation != nil else { return }
    connection.receive(minimumIncompleteLength: 1, maximumLength: 32768) {
      [self] data, _, end, error in
      do {
        if let data, try reply.append(data) {
          finish(.success(reply.data))
        } else if let error {
          finish(.failure(error))
        } else if end {
          // EOF on a read-only list can use Automatic fallback. A partial
          // login or logout remains ambiguous and must never be replayed.
          finish(.failure(reply.listing ? EchoError.truncatedListing : EchoError.malformed))
        } else {
          read()
        }
      } catch { finish(.failure(error)) }
    }
  }
  func run(_ request: Data, dialLimit: ContinuousClock.Instant?, mediaSource: in_addr_t? = nil)
    async throws -> Response
  {
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { c in
        queue.async { [self] in
          continuation = c
          guard !cancelled else {
            finish(.failure(CancellationError()))
            return
          }
          guard !abandoned else {
            finish(.failure(EchoError.unreachable))
            return
          }
          var timeout = 12.0
          #if targetEnvironment(simulator)
            if CommandLine.arguments.contains("-echoSession")
              && CommandLine.arguments.contains("-renewTimeout")
            {
              timeout = 0.5
            }
          #endif
          // Sleep counts against both deadlines. Only the connect phase
          // shares a budget with alternate servers. After ONLINE, wait for
          // the original response deadline and never repeat the login.
          let end = ContinuousClock.now.advanced(by: .seconds(timeout))
          let connectBy = min(dialLimit ?? end, end)
          guard ContinuousClock.now < connectBy else {
            finish(.failure(EchoError.unreachable))
            return
          }
          deadlineTask = Task { [weak self] in
            do {
              if connectBy < end {
                try await Task.sleep(until: connectBy, clock: .continuous)
                self?.queue.async { [weak self] in
                  guard let self, !self.submitted else { return }
                  self.finish(.failure(EchoError.unreachable))
                }
              }
              try await Task.sleep(until: end, clock: .continuous)
              self?.queue.async { [weak self] in
                guard let self else { return }
                self.finish(.failure(self.submitted ? EchoError.timeout : EchoError.unreachable))
              }
            } catch { return }
          }
          connection.stateUpdateHandler = { [weak self] state in
            guard let self, self.continuation != nil else { return }
            switch state {
            case .ready where !self.submitted:
              #if targetEnvironment(simulator)
                if CommandLine.arguments.contains("-echoSession"),
                  case .hostPort(let host, let port) = self.connection.endpoint,
                  host == NWEndpoint.Host("127.0.0.1"), port.rawValue == 25201
                {
                  if CommandLine.arguments.contains("-expireDirectCandidate") { Thread.sleep(forTimeInterval: 6.1) }
                  if CommandLine.arguments.contains("-expireDirectBudget") { Thread.sleep(forTimeInterval: 12.1) }
                }
                if CommandLine.arguments.contains("-echoSession"),
                  CommandLine.arguments.contains("-unsentMove"),
                  case .hostPort(let host, let port) = self.connection.endpoint,
                  host == NWEndpoint.Host("127.0.0.1"), port.rawValue == 25200
                { return } // Hold the local fixture before its first write.
              #endif
              // Capture the address while the connection is ready. A later
              // directory command runs on its own TCP connection.
              self.source = Self.sourceAddress(self.connection.currentPath?.localEndpoint)
              // A new directory TCP socket can follow cellular while the
              // existing UDP call finishes on Wi-Fi. Back off before sending
              // BUSY on a different or unconfirmed local address.
              if let mediaSource, self.source != mediaSource {
                self.finish(.failure(EchoError.unreachable))
                return
              }
              // A ready callback may run ahead of an overdue timer.
              guard ContinuousClock.now < connectBy else {
                self.finish(.failure(EchoError.unreachable))
                return
              }
              self.submitted = true
              self.connection.send(
                content: request,
                completion: .contentProcessed { [self] error in
                  if let error { self.finish(.failure(error)) } else { self.read() }
                })
            case .failed(let error):
              if self.submitted {
                self.finish(.failure(error))
              } else {
                self.finish(.failure(EchoError.unreachable))
              }
            case .waiting where !self.submitted: self.finish(.failure(EchoError.unreachable))
            default: break
            }
          }
          connection.start(queue: queue)
        }
      }
    } onCancel: {
      self.queue.async { [self] in
        cancelled = true
        finish(.failure(CancellationError()))
      }
    }
  }
  static func request(_ bytes: Data, server: String, port: UInt16 = 5200,
    dialLimit: ContinuousClock.Instant? = nil, mediaSource: in_addr_t? = nil)
    async throws -> Data
  {
    try Task.checkCancellation()
    let task = EchoExchange(host: server, port: port, listing: bytes == Data([115]))
    let data = try await task.run(bytes, dialLimit: dialLimit, mediaSource: mediaSource).data
    try Task.checkCancellation()
    return data
  }
}
