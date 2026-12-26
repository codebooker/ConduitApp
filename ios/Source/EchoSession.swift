import Foundation
import Network

final class EchoSession {
  private static var previousLogout: Task<Void, Never>?
  // Watch actual changes to the primary interface, not cost or DNS updates.
  private var observer: NWPathMonitor?
  private var router = WiFiRoute()
  private var primary: NWInterface.InterfaceType?
  private struct Origin {
    let interface: NWInterface.InterfaceType
    let router: WiFiRoute
  }
  private var drainUntil: ContinuousClock.Instant?
  private var drainCheck: Task<Void, Never>?
  private var waitedForBacklog = false
  private var moveDeadline: Task<Void, Never>?
  private var deferredOrigin: Origin? {
    didSet {
      if deferredOrigin == nil {
        waitedForBacklog = false
        drainCheck?.cancel()
        drainCheck = nil
        moveDeadline?.cancel()
        moveDeadline = nil
      }
    }
  }
  // Match Android's upper bound for an uninterrupted stream. A second path
  // update must not extend the original deadline or end a later conversation.
  private func boundSpeechMove() {
    guard moveDeadline == nil, let wire else { return }
    let end = RadioDeadline.SpeechMove().end
    moveDeadline = Task { @MainActor [weak self, weak wire] in
      do { try await Task.sleep(until: end, clock: .continuous) } catch { return }
      guard !Task.isCancelled, let self, let wire, self.wire === wire, self.deferredOrigin != nil,
        !self.stopped, !self.recovering else { return }
      wire.checkDeparture()
      if self.wire === wire && self.deferredOrigin != nil { self.recover(pathChanged: true) }
    }
  }
  // A full UDP batch or partial proxy record leaves the next packet unknown. Yield the
  // main queue for one GSM interval at most, even if traffic never stops.
  private func holdBacklog() {
    guard !waitedForBacklog, peer?.betweenBursts == true else { return }
    waitedForBacklog = true
    let next = ContinuousClock.now.advanced(by: .milliseconds(80))
    drainUntil = max(drainUntil ?? next, next)
  }
  // The decoder can finish before the speaker. Allow the same playback
  // tail as Android, then drain queued media and sign-offs before moving.
  private func checkAfterPlayback() {
    guard deferredOrigin != nil, let peer, peer.betweenBursts, let end = drainUntil else { return }
    drainCheck?.cancel()
    drainCheck = Task { @MainActor [weak self, weak peer] in
      do { try await Task.sleep(until: end, clock: .continuous) } catch { return }
      guard !Task.isCancelled, let self, let peer, self.peer === peer,
        self.deferredOrigin != nil, !self.stopped, !self.recovering,
        let wire = self.wire else { return }
      let drained = wire.processPending(verifyIdle: true)
      guard self.wire === wire, self.peer === peer, self.deferredOrigin != nil,
        self.drainUntil == end, peer.betweenBursts else { return }
      if !drained && !self.waitedForBacklog {
        self.holdBacklog()
        self.checkAfterPlayback()
        return
      }
      self.recover(pathChanged: true)
    }
  }
  private var onlineSince: TimeInterval?
  private var recovering = false
  private enum UnsentLogin { case direct, proxy }
  private var restart: UnsentLogin?
  private var drainingRefresh: Task<Void, Never>?
  private var unavailable = false
  private var waitingToStart = false
  private var movedDuringLogin = false
  private var retryPolicy = EchoRetry()
  private var previousStation: String?
  var interrupted: ((Bool) -> Void)?
  var recoveryPathChanged: ((Bool) -> Void)?
  private func watch() {
    guard observer == nil else { return }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-echoSession")
        && !CommandLine.arguments.contains("-observePath")
      {
        return
      }
    #endif
    let monitor = NWPathMonitor()
    observer = monitor
    monitor.pathUpdateHandler = { [weak self, weak monitor] path in
      guard let self, let monitor, self.observer === monitor else { return }
      let type: [NWInterface.InterfaceType] = [.wiredEthernet, .wifi, .cellular]
      self.pathChanged(path.status != .unsatisfied, type.first { path.usesInterfaceType($0) }, gateways: path.gateways)
    }
    monitor.start(queue: .main)
  }
  func pathChanged(_ available: Bool, _ interface: NWInterface.InterfaceType?, gateways: [NWEndpoint] = []) {
    guard !stopped else { return }
    let previous = primary
    let oldRouter = router
    // Direct media uses AF_INET. A proxy can use either family, even
    // when the remote EchoLink station has an IPv4 directory address.
    let family: WiFiRoute.Family? = wire != nil && proxy == nil
      ? .ipv4 : WiFiRoute.family(of: proxy?.localEndpoint)
    let movedRouter = router.moved(available, interface, gateways, family: family,
      original: deferredOrigin?.interface == .wifi ? deferredOrigin?.router : nil)
    let changed = movedRouter || (interface != nil && primary != nil && interface != primary)
    if let interface { primary = interface }
    let wasUnavailable = unavailable
    unavailable = !available
    if changed || unavailable != wasUnavailable { pathRevision &+= 1 }
    if waitingToStart {
      if available {
        waitingToStart = false
        if wasUnavailable { interrupted?(false) }
        start()
      } else {
        interrupted?(true)
      }
      return
    }
    if recovering {
      // Report both edges immediately, even while OFF or backoff is in progress.
      // The interruption already cleared audio and revoked transmit permission.
      if wasUnavailable != unavailable { recoveryPathChanged?(unavailable) }
      if available { resumeRoute() }
      return
    }
    // Wi-Fi can return before its gateways do. The first populated
    // snapshot sets a baseline without reporting a router change, so
    // compare it to the original socket even on an unchanged interface.
    if available, let origin = deferredOrigin, origin.interface == interface,
      interface != .wifi || !origin.router.hasGateway(for: family) || origin.router.matches(router, family: family) == true
    {
      deferredOrigin = nil
      wire?.pathRestored()
      return
    }
    guard !available || changed else { return }
    if negotiating {
      // Do not interrupt a directory write. Its outcome determines whether
      // another login is safe and whether an OFF is required first.
      movedDuringLogin = true
      directLogin?.abandonUnsentLogin()
      proxy?.networkMoved()
      return
    }
    guard let wire else { return }
    // Losing a temporary default route does not prove that the old
    // media socket has failed. Keep the original handoff deadline and
    // PTT hold. Playback completion or a real wire failure handles loss.
    if unavailable, deferredOrigin != nil,
      peer?.receiving == true || (peer?.betweenBursts == true && drainUntil.map { $0 > .now } == true)
    {
      return
    }
    // The monitor can report no default path before the replacement
    // interface appears. The original socket can still deliver audio.
    // Use the same bounded wait and PTT guard in either event order.
    if let previous, previous == .wifi || previous == .cellular,
      unavailable || interface == .wifi || interface == .cellular,
      onlineSince != nil {
      // NWPathMonitor can run ahead of either media reader. Give a
      // queued sign-off or first GSM packet the same priority as at PTT.
      // Reading can synchronously close or replace this session.
      if peer?.betweenBursts == true {
        let drained = wire.processPending(verifyIdle: true)
        guard self.wire === wire, !stopped, !recovering else { return }
        if !drained { holdBacklog() }
      }
      let draining = peer?.betweenBursts == true && drainUntil.map { $0 > .now } == true
      if peer?.receiving == true || draining {
        if deferredOrigin == nil {
          deferredOrigin = Origin(interface: previous, router: oldRouter)
          boundSpeechMove()
        }
        // A second path change can find a backlog near the end of an
        // existing playback tail. Re-arm against the updated deadline.
        if draining { checkAfterPlayback() }
        return
      }
    }
    deferredOrigin = nil
    // Drain any queued refusal or sign-off before considering a redial.
    wire.checkDeparture()
    if !stopped && !recovering { recover(pathChanged: true) }
  }
  private var canReturnDirect = false
  private func recover(pathChanged: Bool = false, manualProxy: Bool = false) {
    guard !stopped, !recovering, registered, onlineSince != nil || pathChanged else { return }
    let now = ProcessInfo.processInfo.systemUptime
    let duration = onlineSince.map { now - $0 } ?? 0
    guard retryPolicy.next(onlineFor: duration, pathChanged: pathChanged, at: RetryClock.now) != nil
    else {
      fail(EchoError.unstable)
      return
    }
    deferredOrigin = nil
    canReturnDirect = onlineSince != nil && account.route == .auto && !manualProxy
    recovering = true
    onlineSince = nil
    wire?.event = nil
    wire?.cancel()
    wire?.close()
    wire = nil
    peer = nil
    drainUntil = nil
    // Ignore any further audio. A delayed proxy sign-off must still cancel recovery.
    if let proxy {
      proxy.media = { [weak self] control, bytes, _ in
        guard let self, control, self.recovering, let message = EchoControl.parse(bytes),
          message.bye,
          message.call == nil || message.call == self.previousStation
        else { return }
        self.close()
        self.failure?("EchoLink station disconnected.")
      }
    }
    if renewing { drainingRefresh = task } else { task?.cancel() }
    task = nil
    interrupted?(unavailable)
    if !unavailable { resumeRoute() }
  }
  // Leave recovery armed for the next path notification, without polling.
  private func routeAvailable() -> Bool {
    guard unavailable else { return true }
    task = nil
    interrupted?(true)
    return false
  }
  private func resumeRoute() {
    guard !stopped, recovering, task == nil else { return }
    task = Task { @MainActor [weak self] in
      guard let self else { return }
      do {
        // A second outage can arrive while OFF is in flight. Once acknowledged,
        // resume directly at login without repeating OFF or the retry delay.
        if self.registered || self.restart != nil {
          let remaining = self.retryPolicy.remaining(at: RetryClock.now)
          try await Task.sleep(for: .seconds(remaining))
          try self.requireActive()
        }
        if self.registered {
          await self.drainingRefresh?.value
          self.drainingRefresh = nil
          try self.requireActive()
          guard self.routeAvailable() else { return }
          try await self.releaseRoute()
          self.proxy?.stop()
          self.proxy = nil
        }
        try self.requireActive()
        guard self.routeAvailable() else { return }
        self.recovering = false
        let direct = self.restart == .direct
        self.restart = nil
        if !direct && self.account.route != .direct {
          if self.account.route == .auto { self.changingRoute?() }
          self.proxy = self.makeProxy()
        }
        try await self.connectRoute()
      } catch { if !self.stopped { self.fail(error) } }
    }
  }
  private var task: Task<Void, Never>?
  private var registered = false
  private var renewing = false
  private var negotiating = false
  // A user can leave while the directory is processing ONLINE or BUSY.
  // Finish only that bounded exchange, then undo any acknowledged login.
  private func requireActive() throws {
    try Task.checkCancellation()
    if stopped { throw CancellationError() }
  }
  @MainActor private func releaseRoute() async throws {
    negotiating = true
    defer { negotiating = false }
    registered = false
    do { try await status(.offline) } catch { throw EchoError.logout }
    try requireActive()
  }
  var changingRoute: (() -> Void)?
  private var refreshInterval: Int {
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-fastRenew") { return 1 }
    #endif
    return 300
  }
  private var stopped = false
  private var server = ""
  private var directoryServers = [String]()
  private var pathRevision: UInt64 = 0
  private var directoryRevision: UInt64?
  // One extra DNS query per answered call, only after successful sign-out.
  private var directoryRepairAvailable = false
  // Only select a new server before ONLINE. BUSY and OFF must stay pinned
  // to the directory that acknowledged this session, even after a handoff.
  @MainActor private func currentServers(repair: Bool) async throws -> [String] {
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-echoSession") {
        port = CommandLine.arguments.contains("-blockedDirectory") ? 25201 : 25200
        if directoryRevision != nil && CommandLine.arguments.contains("-rotateDirectory") {
          if CommandLine.arguments.contains("-dnsSettling") {
            precondition(!registered && !canKey)
            if CommandLine.arguments.contains("-cancelDNSRepair") {
              precondition(!repair)
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                guard let self else { return }
                precondition(!self.directoryRepairAvailable && !self.canKey && !self.stopped)
                self.close()
                try! "cancelled".write(to: URL.documentsDirectory.appendingPathComponent("handoff.txt"),
                  atomically: true, encoding: .utf8)
              }
            }
            if !repair || CommandLine.arguments.contains("-dnsPersistent") {
              throw ASLError.directoryUnavailable
            }
          }
          if CommandLine.arguments.contains("-dnsEmpty") {
            precondition(!repair)
            return []
          }
          return ["127.0.0.2"]
        }
        return CommandLine.arguments.contains("-alternateDirectory")
          ? ["127.0.0.2", "127.0.0.1"] : ["127.0.0.1"]
      }
    #endif
    return EchoDirectory.servers(try await ASLRoute.records("servers.echolink.org.", 1, retry: !repair))
  }
  @MainActor private func refreshDirectory() async throws {
    guard directoryRevision != pathRevision else { return }
    for _ in 0..<3 {
      try requireActive()
      if unavailable { return }
      let revision = pathRevision
      let addresses: [String]
      do {
        do {
          addresses = try await currentServers(repair: false)
        } catch let failure as ASLError where failure.temporaryLookup && directoryRepairAvailable
          && !registered && revision == pathRevision {
          // The resolver already retried once. Give cellular DNS time to
          // settle without another OFF, station login or proxy connection.
          try requireActive()
          directoryRepairAvailable = false
          try await Task.sleep(for: .seconds(2))
          try requireActive()
          guard revision == pathRevision else { continue }
          addresses = try await currentServers(repair: true)
        }
      } catch {
        try requireActive()
        if pathRevision != revision { continue }
        throw error
      }
      try requireActive()
      guard revision == pathRevision else { continue }
      guard let first = addresses.first else { throw URLError(.cannotFindHost) }
      directoryServers = addresses
      if !addresses.contains(server) { server = first }
      directoryRevision = revision
      return
    }
    if !unavailable { throw URLError(.networkConnectionLost) }
  }
  private let local: String
  private let target: String
  private let password: String
  private let account: EchoAccount
  private var proxy: EchoProxy?
  // Scoped to this session's immutable account. Only learn from a station reply.
  private var preferredProxyAddress: String?
  private func makeProxy() -> EchoProxy {
    EchoProxy(account, call: local, preferredAddress: preferredProxyAddress)
  }
  private var fallback: Bool { account.route == .auto && proxy == nil }
  var usingProxy: Bool { proxy != nil }
  var offersProxy: Bool {
    deferredOrigin == nil && fallback && registered && onlineSince != nil && !stopped && !recovering && !unavailable
  }
  // Control reports prove the station answered, not that UDP audio can
  // traverse the network. Silence alone must never disconnect a quiet node.
  @discardableResult func tryProxy() -> Bool {
    // Draining the sockets can itself finish a burst. Protect the same
    // speaker tail as automatic path changes before clearing playback.
    guard offersProxy, let wire, wire.idleForRouteSwitch(), self.wire === wire,
      offersProxy, drainUntil.map({ $0 > .now }) != true else { return false }
    recover(pathChanged: true, manualProxy: true)
    return true
  }
  private var directLogin: EchoExchange?
  private var loginSource: in_addr_t?
  @MainActor private func request(_ data: Data, dialLimit: ContinuousClock.Instant? = nil,
    login: Bool = false, mediaSource: in_addr_t? = nil)
    async throws -> Data
  {
    if let proxy { return try await proxy.exchange(data, server: server) }
    var host = server
    var destinationPort = port
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-echoSession") && server == "127.0.0.2" {
        host = "127.0.0.1"
        destinationPort = 25201
      }
    #endif
    if login {
      try requireActive()
      let exchange = EchoExchange(host: host, port: destinationPort, listing: false)
      directLogin = exchange
      defer { directLogin = nil }
      let response = try await exchange.run(data, dialLimit: dialLimit)
      loginSource = response.source
      #if targetEnvironment(simulator)
        if host == "127.0.0.1", CommandLine.arguments.contains("-moveEchoLoginSource"),
          let source = loginSource {
          loginSource = source ^ 1
        }
      #endif
      return response.data
    }
    return try await EchoExchange.request(data, server: host, port: destinationPort,
      dialLimit: dialLimit, mediaSource: mediaSource)
  }
  private(set) var listenOnly: Bool
  func setListenOnly(_ value: Bool) {
    listenOnly = value
    peer?.setListenOnly(value)
  }
  private var port: UInt16 = 5200
  private var peer: EchoPeer?
  private var wire: EchoDirect?
  var online: (() -> Void)?
  var audio: (([Int16], String, TimeInterval) -> Void)?
  var burstEnded: (() -> Void)?
  var failure: ((String) -> Void)?
  var voiceStarted: Bool { peer?.voiceStarted == true }
  var canKey: Bool { deferredOrigin == nil && wire?.canKey == true }
  func wake() { wire?.wake() }
  #if targetEnvironment(simulator)
    func simulateSleep(_ seconds: Int) {
      precondition(wire != nil)
      wire?.simulateSleep(seconds)
    }
  #endif
  func checkPress() -> Bool {
    guard deferredOrigin == nil, let wire else { return false }
    return wire.checkPress() && self.wire === wire && canKey
  }
  var freshnessChanged: ((Bool) -> Void)?
  init(local: String, target: String, account: EchoAccount, listenOnly: Bool) {
    self.local = local
    self.target = target
    self.account = account
    self.password = account.password
    self.listenOnly = listenOnly
  }
  @MainActor private func status(_ value: EchoDirectory.Status, dialLimit: ContinuousClock.Instant? = nil)
    async throws
  {
    let data = try EchoDirectory.command(local, password, value)
    let response: Data
    if value == .online, let proxy {
      let others = directoryServers.filter { $0 != server }
      response = try await proxy.exchange(data, server: server, loginAlternates: others)
      // Pin the successful OPEN for listing, renewal and OFF, including
      // cleanup when the user canceled while ONLINE was in flight.
      server = proxy.directoryAddress
    } else {
      // The initial BUSY precedes the UDP pair. Only live direct
      // renewals must match its address. OFF still needs to reach the
      // directory after the old voice sockets have closed.
      var mediaSource: in_addr_t?
      if value == .busy, proxy == nil, renewing {
        guard let source = wire?.mediaSource else { throw EchoError.unreachable }
        mediaSource = source
      }
      response = try await request(data, dialLimit: dialLimit, login: value == .online,
        mediaSource: mediaSource)
    }
    guard response.starts(with: [79, 75]) else { throw EchoError.login }
  }
  func start() {
    guard task == nil, !stopped, !waitingToStart, !recovering else { return }
    if observer == nil {
      watch()
      // The first path observation establishes a baseline before DNS/login.
      if observer != nil {
        waitingToStart = true
        return
      }
    }
    if unavailable {
      waitForStart()
      return
    }
    task = Task { @MainActor [weak self] in
      guard let self else { return }
      do {
        await Self.previousLogout?.value
        try Task.checkCancellation()
        guard self.account.valid else { throw EchoError.login }
        if self.account.route == .proxy { self.proxy = self.makeProxy() }
        try await self.connectRoute()
      } catch { if !self.stopped { self.fail(error) } }
    }
  }
  private func waitForStart() {
    task = nil
    waitingToStart = true
    interrupted?(true)
  }
  private func retryMovedLogin() -> Bool {
    guard movedDuringLogin || unavailable else { return false }
    movedDuringLogin = false
    recover(pathChanged: true)
    return true
  }
  // A path change before the first byte of ONLINE is distinct from a
  // dropped acknowledgement. Only the former is safe to retry without OFF.
  private func restartUnsent(_ mode: UnsentLogin) {
    proxy = nil
    recovering = true
    task = nil
    restart = mode
    _ = retryPolicy.next(onlineFor: 0, pathChanged: true, at: RetryClock.now)
    interrupted?(unavailable)
    if !unavailable { resumeRoute() }
  }
  @MainActor private func connectRoute() async throws {
    try requireActive()
    try await refreshDirectory()
    try requireActive()
    if unavailable {
      if let proxy {
        // A proxy fallback can finish its Direct OFF while the phone
        // drops offline. Preserve that route choice through the outage.
        proxy.stop()
        self.proxy = nil
        recovering = true
        _ = routeAvailable()
      } else {
        waitForStart()
      }
      return
    }
    movedDuringLogin = false
    negotiating = true
    defer { negotiating = false }
    do {
      try await login()
    } catch is EchoProxy.ClosedBeforeLogin {
      try requireActive()
      // Only automatic recovery of an established call can return to
      // Direct. The last login has already signed out. Keep PTT locked.
      guard canReturnDirect, !registered else { throw EchoError.proxy }
      canReturnDirect = false
      guard retryPolicy.next(onlineFor: 0, pathChanged: false,
        at: RetryClock.now) != nil else { throw EchoError.unstable }
      proxy = nil
      restart = .direct
      recovering = true
      task = nil
      if unavailable { interrupted?(true) } else { resumeRoute() }
      return
    } catch is EchoProxy.GreetingInterrupted {
      try requireActive()
      restartUnsent(.proxy)
      return
    }
    if waitingToStart || recovering { return }
    canReturnDirect = false
    self.registered = true
    try requireActive()
    if retryMovedLogin() { return }
    try await selectStation()
  }
  @MainActor private func login() async throws {
    if proxy != nil {
      try await status(.online)
      return
    }
    // Keep every subsequent command (including OFF) on the server that
    // accepted ONLINE. Only an unsent command may move to the next server.
    let original = server
    let candidates = [original] + directoryServers.filter { $0 != original }
    let end = ContinuousClock.now.advanced(by: .seconds(12))
    for address in candidates {
      try requireActive()
      let now = ContinuousClock.now
      guard now < end else { break }
      server = address
      do {
        try await status(
          .online, dialLimit: min(end, now.advanced(by: .seconds(12.0 / Double(candidates.count)))))
        return
      } catch EchoError.unreachable {
        try requireActive()
        server = original
        if movedDuringLogin {
          restartUnsent(.direct)
          return
        }
        if unavailable {
          waitForStart()
          return
        }
      }
    }
    guard fallback else { throw EchoError.unreachable }
    changingRoute?()
    try requireActive()
    proxy = makeProxy()
    try await status(.online)
  }
  @MainActor private func selectStation() async throws {
    // Once ONLINE is acknowledged, transport failure at either directory
    // step can safely change routes only after OFF succeeds.
    // Use one lookup window through parsing, BUSY and the first probe.
    // Keep definitive directory decisions even if we woke to a late reply.
    let stationDeadline = ContinuousClock.now.advanced(by: .seconds(proxy == nil ? 12 : 15))
    let entry: EchoDirectory.Destination
    do {
      let listing = try await request(Data([115]))
      try requireActive()
      entry = try await Task.detached(priority: .userInitiated) { [target = self.target] in
        try EchoDirectory.lookup(listing, target)
      }.value
      try requireActive()
      if let previousStation, previousStation != entry.call { throw EchoError.changed }
      previousStation = entry.call
      if retryMovedLogin() { return }
      guard ContinuousClock.now < stationDeadline else { throw EchoError.timeout }
      try await self.status(.busy)
      try requireActive()
      if retryMovedLogin() { return }
    } catch
      where !Task.isCancelled
      && (error is NWError || (error as? EchoError) == .timeout
        || (error as? EchoError) == .truncatedListing || (error as? EchoError) == .unreachable)
    {
      try requireActive()
      if retryMovedLogin() { return }
      guard fallback else { throw error }
      switchToProxy()
      return
    }
    do { try self.dial(entry, before: stationDeadline) } catch {
      if fallback { switchToProxy() } else { throw error }
    }
  }
  private func switchToProxy() {
    guard fallback, !stopped else { return }
    changingRoute?()
    wire?.event = nil
    wire?.close()
    wire = nil
    peer = nil
    drainUntil = nil
    task = Task { @MainActor [self] in
      do {
        try requireActive()
        try await releaseRoute()
        proxy = makeProxy()
        try await connectRoute()
      } catch { if !stopped { fail(error) } }
    }
  }
  private func dial(_ entry: EchoDirectory.Destination, before deadline: ContinuousClock.Instant) throws {
    guard ContinuousClock.now < deadline else { throw EchoError.timeout }
    guard
      let peer = EchoPeer(
        local: local, name: "Conduit", target: entry.call, direct: proxy == nil,
        listenOnly: listenOnly)
    else { throw EchoError.target }
    self.peer = peer
    let wire = EchoDirect(peer: peer, stationDeadline: deadline)
    self.wire = wire
    wire.event = { [weak self, weak peer] item in
      guard let self, let peer, self.peer === peer, !self.stopped else { return }
      switch item {
      case .freshnessChanged(let stale):
        self.freshnessChanged?(stale)
      case .answered:
        if let proxy = self.proxy { self.preferredProxyAddress = proxy.currentAddress }
        self.previousStation = entry.call
        self.directoryRepairAvailable = true
        self.onlineSince = ProcessInfo.processInfo.systemUptime
        self.refresh()
        self.online?()
      case .audio(let samples, let missing, let ageMS):
        let age = Double(ageMS) / 1000
        // Empty marks one bounded 80 ms hole, even after a long sequence jump.
        if missing > 0 { self.audio?([], entry.call, age) }
        self.audio?(samples, entry.call, age)
      case .endBurst:
        self.drainUntil = ContinuousClock.now.advanced(by: .milliseconds(500))
        self.burstEnded?()
        self.checkAfterPlayback()
      case .ended:
        if (peer.state == .expired || peer.state == .lost) && self.onlineSince != nil
          && (self.proxy == nil || peer.state == .expired)
        {
          self.recover()
          return
        }
        let message: String
        switch peer.state {
        case .refused: message = "EchoLink station declined the call."
        case .left: message = "EchoLink station disconnected."
        case .lost where self.fallback && self.onlineSince == nil:
          // The Direct socket may fail asynchronously after open, before
          // an answer. Use the same acknowledged OFF as a silent probe.
          self.switchToProxy()
          return
        case .unanswered:
          if self.fallback {
            self.switchToProxy()
            return
          }
          message =
            self.usingProxy
            ? "No answer through EchoLink proxy."
            : "No answer. Direct needs UDP ports 5198 and 5199."
        default:
          // A dead tunnel cannot carry OFF. Preserve any explicit proxy refusal.
          message = self.proxy?.mediaFailure?.rawValue ?? "EchoLink connection lost."
        }
        self.close()
        self.failure?(message)
      default: break
      }
    }
    if let proxy {
      try wire.tunnel(proxy, address: entry.address)
      return
    }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-echoSession") {
        try wire.open(address: "127.0.0.1", local: 15198, remote: 25198, fallback: fallback, loginSource: loginSource)
        return
      }
    #endif
    try wire.open(address: entry.address, fallback: fallback, loginSource: loginSource)
  }
  private func refresh() {
    task = Task { @MainActor [weak self] in
      var failures = 0
      while !Task.isCancelled, self?.stopped == false, self?.recovering == false {
        do {
          let interval = self?.refreshInterval ?? 300
          var wait = [interval, 15, 45][failures]
          #if targetEnvironment(simulator)
            if CommandLine.arguments.contains("-echoSession")
              && CommandLine.arguments.contains("-renewTimeout")
            {
              wait = 1
            }
          #endif
          try await Task.sleep(for: .seconds(wait))
          guard let self, !self.stopped, !self.recovering, !Task.isCancelled else { return }
          self.renewing = true
          defer { self.renewing = false }
          try await self.status(.busy)
          failures = 0
        } catch {
          guard let self, !self.stopped, !Task.isCancelled else { return }
          // A path move drains an outstanding BUSY before another ONLINE.
          // A negative reply still belongs to this account on either path.
          // Stop recovery before it can redial. close() serializes the OFF.
          if self.recovering {
            if let reason = error as? EchoError {
              switch reason {
              case .login, .password, .validation, .proxyDenied, .proxyPassword:
                self.fail(reason)
              default: break
              }
            }
            return
          }
          failures += 1
          // Direct directory TCP and station UDP are independent. A missed BUSY
          // refresh can use the existing backoff without redialing the peer.
          let directoryError = error as? EchoError
          let retryDirect =
            !self.usingProxy && (directoryError == .timeout || directoryError == .unreachable)
          if failures >= 3 || (directoryError != nil && !retryDirect) {
            self.fail(error)
            return
          }
        }
      }
    }
  }
  private func fail(_ error: Error) {
    close()
    failure?(
      (error as? EchoError)?.rawValue
        ?? "EchoLink unavailable. Check your connection and ports.")
  }
  func speak(_ samples: [Int16]) {
    guard deferredOrigin == nil, let wire, let peer, peer.transmitting || wire.begin() else { return }
    wire.speak(samples)
  }
  func skipBufferedSpeech() { wire?.skipBufferedSpeech() }
  func cancel() { wire?.cancel() }
  func finish() { wire?.finish() }
  func close() {
    guard !stopped else { return }
    stopped = true
    directLogin?.abandonUnsentLogin()
    proxy?.cancelUnsentLogin()
    deferredOrigin = nil
    observer?.cancel()
    observer = nil
    // Serialize sign-out with in-flight directory writes. A new session
    // waits for previousLogout so an old OFF cannot end the new login.
    let drain = drainingRefresh ?? (renewing || negotiating ? task : nil)
    if drainingRefresh != nil || drain == nil { task?.cancel() }
    drainingRefresh = nil
    task = nil
    wire?.close()
    wire = nil
    peer = nil
    drainUntil = nil
    if registered || drain != nil {
      Self.previousLogout = Task { @MainActor [self] in
        await drain?.value
        if registered {
          registered = false
          try? await status(.offline)
        }
        proxy?.stop()
      }
    } else {
      proxy?.stop()
    }
  }
}
