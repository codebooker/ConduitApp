import CryptoKit
import Foundation
import Network
import os

// One TCP stream for the directory and media. Serialize all state on main.
// Never submit station credentials before the proxy confirms directory OPEN.
final class EchoProxy: @unchecked Sendable {
  private enum Phase { case greeting, idle, opening, reading, closing, dead }
  private var phase = Phase.greeting
  private let host: String
  private let port: NWEndpoint.Port
  private var connection: NWConnection?
  var localEndpoint: NWEndpoint? { connection?.currentPath?.localEndpoint }
  private var candidates = [String]()
  private var greetingTimer: Task<Void, Never>?
  private var greetingBy: ContinuousClock.Instant?
  private let call: String
  private var token: String
  // Network.framework does not supply UDP-style timestamps for a TCP
  // stream. Stamp reads on a serial queue before waiting for main.
  // All parser and session state stays on main.
  private let callbacks = DispatchQueue(label: "Conduit.EchoProxy")
  // A press on main must not overtake a read already awaiting delivery.
  private let deliveries = OSAllocatedUnfairLock(initialState: 0)
  private var resumedAt: ContinuousClock.Instant?
  private var interruptedPrefix = 0
  var skippedVoice: ((Bytes) -> Void)?
  func markAudioResume() {
    resumedAt = .now
    interruptedPrefix = buffer.count
  }
  private var buffer = Data()
  // An incomplete TCP record retains the arrival of its first byte.
  private var recordStart: ContinuousClock.Instant?
  // A receive callback can leave part of the next record in memory.
  // During dispatch the current record has already been removed.
  var drained: Bool {
    phase != .dead && buffer.isEmpty && !writeExpired && deliveries.withLock { $0 == 0 }
  }
  private var server = Bytes()
  private var remainingDirectories = [String]()
  private var unsentLogin = false
  private var movedBeforeLogin = false
  func cancelUnsentLogin() {
    // Once the directory accepted OPEN we must finish processing its reply
    // and sign out if necessary. Never interrupt a pending OFF.
    if unsentLogin { stop() }
  }
  private(set) var directoryAddress = ""

  // Do not abandon a pending OPEN until the proxy can report a refusal.
  func networkMoved() {
    remainingDirectories.removeAll()
    if unsentLogin { movedBeforeLogin = true }
    abandonGreeting()
  }
  private var request = Data()
  private var response = EchoDirectory.Reply(listing: false)
  private var pending: CheckedContinuation<Data, Error>?
  private var timeout: Task<Void, Never>?
  private var deadline: ContinuousClock.Instant?
  // The network callback can reach main before the timeout task after sleep.
  // Keep the same elapsed deadline through DNS, proxy and directory rotation.
  private func expireExchange() {
    if phase == .greeting, buffer.isEmpty, unsentLogin {
      stop(ClosedBeforeLogin())
    } else {
      stop(EchoError.timeout)
    }
  }
  private func canSubmit() -> Bool {
    guard pending != nil, let deadline else { return false }
    guard ContinuousClock.now < deadline else {
      expireExchange()
      return false
    }
    return true
  }
  private var transaction = UUID()
  // A count alone cannot detect a stalled write on a quiet channel.
  // Use one continuous timer while writes are pending, including time asleep.
  private struct Write {
    let id: UInt64
    let end: ContinuousClock.Instant
  }
  private var serial: UInt64 = 0
  private var writes = [Write]()
  private var writeTimer: Task<Void, Never>?
  private var writeExpired: Bool {
    guard let first = writes.first else { return false }
    return ContinuousClock.now >= first.end
  }
  private func watchWrites() {
    guard writeTimer == nil, let end = writes.first?.end else { return }
    writeTimer = Task { @MainActor [weak self] in
      do { try await Task.sleep(until: end, clock: .continuous) } catch { return }
      guard !Task.isCancelled, let self, self.phase != .dead else { return }
      self.writeTimer = nil
      if self.writeExpired { self.stop(EchoError.proxy) }
      else { self.watchWrites() }
    }
  }
  private var target = Bytes()
  var media: ((Bool, Bytes, ContinuousClock.Instant) -> Void)?
  var lost: (() -> Void)?
  private(set) var mediaFailure: EchoError?
  private let preferredAddress: String?
  private(set) var currentAddress: String?
  init(_ account: EchoAccount, call: String, preferredAddress: String? = nil) {
    self.preferredAddress = preferredAddress
    self.call = call
    token = account.token
    host = account.host
    port = NWEndpoint.Port(rawValue: account.port)!
  }

  private func beginGreeting() {
    #if targetEnvironment(simulator)
      if host == "127.0.0.1", port.rawValue == 28100,
        CommandLine.arguments.contains("-proxyRoutes") {
        dialResolved(["::1", host])
        return
      }
    #endif
    guard case .name = NWEndpoint.Host(host) else {
      candidates = [host]
      dial()
      return
    }
    DispatchQueue.global(qos: .userInitiated).async { [weak self, host] in
      let addresses = RadioRoutes.resolve(host, tcp: true)
      DispatchQueue.main.async { [weak self] in
        guard let self, self.phase == .greeting else { return }
        self.dialResolved(addresses)
      }
    }
  }

  private func dialResolved(_ addresses: [String]) {
    // RadioRoutes only honors a preference present in today's DNS results.
    var routes = RadioRoutes()
    if let preferredAddress { routes.answered(preferredAddress) }
    while candidates.count < min(3, addresses.count), let next = routes.select(addresses) {
      candidates.append(next)
      routes.missed(next)
    }
    if candidates.isEmpty { candidates = [host] }
    dial()
  }

  private func dial() {
    guard canSubmit() else { return }
    greetingTimer?.cancel()
    greetingBy = nil
    let previous = connection
    let tcp = NWProtocolTCP.Options()
    tcp.noDelay = true
    let address = candidates.removeFirst()
    let endpoint = NWEndpoint.Host(address)
    currentAddress = address.contains("%") ? nil : address
    if case .name = endpoint { currentAddress = nil }
    let socket = NWConnection(host: endpoint, port: port,
      using: NWParameters(tls: nil, tcp: tcp))
    connection = socket
    previous?.cancel()
    socket.stateUpdateHandler = { [weak self, weak socket] state in
      DispatchQueue.main.async { [weak self, weak socket] in
        guard let self, let socket, self.connection === socket else { return }
        if case .failed = state { self.disconnected() }
      }
    }
    // DNS and previous sockets share the transaction deadline. Reserve a
    // share for each remaining address until the first challenge byte.
    if !candidates.isEmpty, let deadline {
      let now = ContinuousClock.now
      let share = now.duration(to: deadline) / (candidates.count + 1)
      let end = now.advanced(by: min(.seconds(4), share))
      greetingBy = end
      greetingTimer = Task { @MainActor [weak self, weak socket] in
        do { try await Task.sleep(until: end, clock: .continuous) } catch { return }
        guard let self, let socket, self.connection === socket,
          self.phase == .greeting, self.buffer.isEmpty, self.greetingBy == end else { return }
        self.dial()
      }
    }
    socket.start(queue: callbacks)
    read()
  }

  struct ClosedBeforeLogin: Error {}
  private func disconnected() {
    if phase == .greeting, buffer.isEmpty {
      if !candidates.isEmpty { dial(); return }
      // No nonce byte arrived on any address. Only automatic recovery
      // of a signed-out session may spend another attempt on Direct.
      if unsentLogin { stop(ClosedBeforeLogin()); return }
    }
    stop(EchoError.proxy)
  }

  // Before the complete nonce, neither proxy authentication nor a
  // directory command has left this socket. Later states must drain.
  struct GreetingInterrupted: Error {}
  private func abandonGreeting() {
    guard phase == .greeting, pending != nil else { return }
    stop(GreetingInterrupted())
  }

  func select(_ ip: String) throws {
    guard phase == .idle, let v4 = IPv4Address(ip) else { throw EchoError.proxy }
    if target.isEmpty {
      // The directory already has one read. Keep enough ordered receives
      // for a live queue of 80 ms voice records while main restores audio.
      // Each completion can replace only its own read, bounding memory.
      for _ in 1..<(LiveQueue.maxBacklogMS / 80) { read() }
    }
    target = Bytes(v4.rawValue)
  }
  func send(_ control: Bool, _ payload: Bytes) -> Bool {
    guard target.count == 4, phase != .dead else { return false }
    return frame(control ? 6 : 5, target, Data(payload))
  }
  private func write(_ data: Data) -> Bool {
    guard phase != .dead, writes.count < 32, !writeExpired, let connection else {
      stop(EchoError.proxy)
      return false
    }
    #if targetEnvironment(simulator)
      let stall = host == "127.0.0.1" && port.rawValue == 28100 && data.first == 6
        && CommandLine.arguments.contains("-stallProxyControl")
    #endif
    serial &+= 1
    let id = serial
    writes.append(Write(id: id, end: .now.advanced(by: .seconds(2))))
    watchWrites()
    connection.send(
      content: data,
      completion: .contentProcessed { [weak self] error in
        DispatchQueue.main.async { [weak self] in
          guard let self else { return }
          #if targetEnvironment(simulator)
            if stall && error == nil { return }
          #endif
          guard let index = self.writes.firstIndex(where: { $0.id == id }) else { return }
          // A completion can beat the timer to main after the phone wakes.
          if error != nil || self.writeExpired { self.stop(EchoError.proxy); return }
          self.writes.remove(at: index)
          if self.writes.isEmpty {
            self.writeTimer?.cancel()
            self.writeTimer = nil
          }
        }
      })
    return true
  }
  @discardableResult private func frame(_ type: UInt8, _ address: Bytes = [], _ body: Data = Data())
    -> Bool
  {
    var wire = Data([type])
    wire.append(contentsOf: address.isEmpty ? [0, 0, 0, 0] : address)
    withUnsafeBytes(of: UInt32(body.count).littleEndian) { wire.append(contentsOf: $0) }
    wire.append(body)
    return write(wire)
  }
  private func open() {
    guard canSubmit() else { return }
    phase = .opening
    frame(1, server)
  }
  private func handle(_ type: UInt8, _ ip: Bytes, _ body: Data, received: ContinuousClock.Instant) throws {
    switch type {
    case 7: throw body.first == 1 ? EchoError.proxyPassword : EchoError.proxyDenied
    case 5, 6:
      if ip == target { media?(type == 6, Bytes(body), received) }
    case 4 where phase == .opening:
      // OPEN only establishes TCP. Even a successful reply can arrive on a
      // retired path. No ONLINE has left yet, so restart without an OFF.
      // Explicit proxy refusals (type 7) remain terminal.
      if unsentLogin && movedBeforeLogin { throw GreetingInterrupted() }
      if body.contains(where: { $0 != 0 }) {
        // Negative TCP_STATUS proves this OPEN failed before sending ONLINE.
        // Reuse the authenticated tunnel and the original transaction timer.
        guard buffer.isEmpty else { throw EchoError.proxyDirectory }
        guard !remainingDirectories.isEmpty else { throw EchoError.proxyDirectory }
        directoryAddress = remainingDirectories.removeFirst()
        guard let next = IPv4Address(directoryAddress) else { throw EchoError.proxyDirectory }
        server = Bytes(next.rawValue)
        open()
        return
      }
      guard canSubmit() else { return }
      remainingDirectories.removeAll()
      unsentLogin = false
      phase = .reading
      frame(2, [], request)
      request = Data()
    case 2 where phase == .reading || phase == .closing:
      if try response.append(body), phase == .reading {
        phase = .closing
        frame(3)
      }
    case 3 where phase == .closing || phase == .reading:
      let ok = phase == .closing
      phase = .idle
      timeout?.cancel()
      let c = pending
      pending = nil
      if ok {
        c?.resume(returning: response.data)
      } else {
        c?.resume(throwing: EchoError.malformed)
      }
      response = EchoDirectory.Reply(listing: false)
    default: throw EchoError.proxy
    }
  }
  private func consume(_ block: Data, arrived: ContinuousClock.Instant) throws {
    if buffer.isEmpty { recordStart = arrived }
    buffer.append(block)
    if let resumedAt, arrived < resumedAt { interruptedPrefix = buffer.count }
    #if targetEnvironment(simulator)
      if host == "127.0.0.1", port.rawValue == 28100, unsentLogin,
        (phase == .greeting && buffer.count >= 8 && CommandLine.arguments.contains("-expireProxyNonce"))
          || (phase == .opening && CommandLine.arguments.contains("-expireProxyOpen")) {
        deadline = .now
      }
    #endif
    if phase == .greeting {
      greetingTimer?.cancel()
      greetingBy = nil
      candidates.removeAll()
      guard buffer.count >= 8 else { return }
      let nonce = buffer.prefix(8)
      guard nonce.allSatisfy({ 32...126 ~= $0 }) else { throw EchoError.proxy }
      var digest = Insecure.MD5()
      digest.update(data: Data(token.uppercased().utf8))
      digest.update(data: nonce)
      token = ""
      var login = Data((call + "\n").utf8)
      login.append(contentsOf: digest.finalize())
      guard canSubmit() else { return }
      buffer.removeFirst(8)
      recordStart = arrived
      guard write(login) else { return }
      open()
    }
    while phase != .dead && buffer.count >= 9 {
      let header = Bytes(buffer.prefix(9))
      let n = header[5...8].reversed().reduce(0) { $0 * 256 + Int($1) }
      switch header[0] {
      case 2 where (1...65536).contains(n), 3 where n == 0, 4 where n == 4,
        5 where (1...65507).contains(n), 6 where (1...65507).contains(n), 7 where n == 1:
        break
      default: throw EchoError.proxy
      }
      guard buffer.count >= 9 + n else { return }
      let data = Data(buffer.dropFirst(9).prefix(n))
      let received = recordStart ?? arrived
      buffer.removeFirst(9 + n)
      recordStart = arrived
      let interrupted = interruptedPrefix > 0
      interruptedPrefix = max(0, interruptedPrefix - 9 - n)
      let ip = Bytes(header[1...4])
      // Age a complete or split voice record from its first byte. Always
      // consume the framing so fresh speech and control can follow in this read.
      if header[0] == 5 && received.duration(to: .now) >= .milliseconds(LiveQueue.maxBacklogMS) {
        continue
      }
      if interrupted && header[0] == 5 {
        if ip == target { skippedVoice?(Bytes(data)) }
      } else {
        try handle(header[0], ip, data, received: received)
      }
    }
  }
  private func read() {
    guard phase != .dead, let connection else { return }
    connection.receive(minimumIncompleteLength: 1, maximumLength: 16384) {
      [weak self, weak connection, deliveries] block, _, end, error in
      let arrival = ContinuousClock.now
      deliveries.withLock { $0 += 1 }
      DispatchQueue.main.async { [weak self, weak connection] in
        deliveries.withLock { $0 -= 1 }
        guard let self, let connection, self.connection === connection, self.phase != .dead else { return }
        // After sleep, a queued read may run before the route timer. Retire
        // the old socket before consuming a late first byte, including EOF.
        // Once any greeting byte was accepted we stay on that route.
        if let end = self.greetingBy, self.phase == .greeting, self.buffer.isEmpty {
          var now = ContinuousClock.now
          #if targetEnvironment(simulator)
            if self.host == "127.0.0.1", self.port.rawValue == 28100,
              CommandLine.arguments.contains("-expiredProxyRoute") { now = end }
          #endif
          if now >= end {
            self.dial()
            return
          }
        }
        do { if let block, !block.isEmpty { try self.consume(block, arrived: arrival) } } catch {
          self.stop(error)
          return
        }
        // A clean EOF between records proves no directory command was sent
        // only while waiting for OPEN. A partial reply may be a refusal.
        if end, error == nil, self.phase == .opening, self.unsentLogin, self.buffer.isEmpty {
          // A clean close on a displaced route is equivalent to a late
          // TCP_STATUS. Reopen the proxy without sending ONLINE on this
          // socket or falling back to Direct on an unconfirmed path.
          if self.movedBeforeLogin {
            self.stop(GreetingInterrupted())
          } else {
            self.stop(ClosedBeforeLogin())
          }
        } else if end || error != nil {
          self.disconnected()
        } else {
          self.read()
        }
      }
    }
  }
  @MainActor func exchange(_ data: Data, server address: String, loginAlternates: [String]? = nil)
    async throws -> Data
  {
    try Task.checkCancellation()
    guard pending == nil, phase == .idle || phase == .greeting, let ip = IPv4Address(address) else {
      throw EchoError.proxy
    }
    let tag = UUID()
    transaction = tag
    return try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { c in
        pending = c
        directoryAddress = address
        movedBeforeLogin = false
        unsentLogin = loginAlternates != nil
        remainingDirectories = Array((loginAlternates ?? []).prefix(2))
        server = Bytes(ip.rawValue)
        request = data
        response = EchoDirectory.Reply(listing: data == Data([115]))
        var budget: Duration = .seconds(15)
        #if targetEnvironment(simulator)
          // Simulate DNS consuming twelve seconds of this exchange.
          if phase == .greeting, host == "127.0.0.1", port.rawValue == 28100,
            CommandLine.arguments.contains("-shortProxyBudget") { budget = .seconds(3) }
        #endif
        let end = ContinuousClock.now.advanced(by: budget)
        deadline = end
        timeout = Task { @MainActor [weak self] in
          do { try await Task.sleep(until: end, clock: .continuous) } catch { return }
          guard let self, self.transaction == tag, self.pending != nil else { return }
          self.expireExchange()
        }
        if phase == .greeting {
          beginGreeting()
        } else {
          open()
        }
      }
    } onCancel: {
      DispatchQueue.main.async { [weak self] in
        if self?.transaction == tag && self?.pending != nil { self?.stop(CancellationError()) }
      }
    }
  }
  func stop(_ error: Error = CancellationError()) {
    guard phase != .dead else { return }
    // The media callback can synchronously close the session before a
    // suspended BUSY resumes. Preserve the reason before either callback.
    if lost != nil {
      switch error as? EchoError {
      case .proxyPassword: mediaFailure = .proxyPassword
      case .proxyDenied: mediaFailure = .proxyDenied
      default: mediaFailure = .proxyLost
      }
    }
    let stalled = writeExpired
    phase = .dead
    writeTimer?.cancel()
    writeTimer = nil
    writes.removeAll()
    unsentLogin = false
    remainingDirectories.removeAll()
    token = ""
    request = Data()
    timeout?.cancel()
    greetingTimer?.cancel()
    if stalled { connection?.forceCancel() } else { connection?.cancel() }
    connection = nil
    pending?.resume(throwing: error)
    pending = nil
    media = nil
    skippedVoice = nil
    let callback = lost
    lost = nil
    callback?()
  }
  deinit { greetingTimer?.cancel(); writeTimer?.cancel(); connection?.cancel() }
}
