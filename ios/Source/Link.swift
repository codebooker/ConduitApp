import Foundation
import Network

final class Link {
  private(set) var station: Station
  var parrotReport: ParrotReport?

  private var subscriptionRetries = 0
  var subscribing: (() -> Void)?
  private var addressedSubscriptions = false
  private var switchingGroup: (old: Bytes, subscribing: Bool, sent: UInt64, until: ContinuousClock.Instant)?
  private var switchTimer: Timer?
  private func clearSwitch() {
    switchTimer?.invalidate()
    switchTimer = nil
    switchingGroup = nil
  }
  private func armSwitch(old: Bytes, subscribing: Bool) {
    switchTimer?.invalidate()
    switchingGroup = (old, subscribing, clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW), .now + .seconds(5))
    #if targetEnvironment(simulator)
      if station.host == "127.0.0.1" && CommandLine.arguments.contains("-groupChange")
        && CommandLine.arguments.contains(subscribing ? "-sleepJoin" : "-sleepLeave") {
        switchingGroup?.until = .now
      }
    #endif
    switchTimer = RadioDeadline.after(5) { [weak self] in self?.rejoinGroup() }
  }
  private func rejoinGroup() {
    guard switchingGroup != nil, !closed else { return }
    let graceful = unlinkDigitalSession()
    transportLost(drainControl: graceful)
  }
  private func handleSwitch(_ type: Int, _ body: Bytes, receivedAt: UInt64) {
    guard let change = switchingGroup else { return }
    guard ContinuousClock.now < change.until else {
      rejoinGroup()
      return
    }
    // Ignore media and stale control replies throughout both steps.
    // A previous visit to the same group can have identical reply bytes.
    // Require a packet received after this particular join or leave.
    guard type == (change.subscribing ? 0x901 : 0x902),
      receivedAt == 0 || receivedAt >= change.sent else { return }
    guard !body.isEmpty else {
      rejoinGroup()
      return
    }
    guard body == (change.subscribing ? station.subscription : change.old) else { return }
    if change.subscribing {
      armSwitch(old: change.old, subscribing: false)
      send(terminal.frame(0x902, change.old))
    } else {
      clearSwitch()
      let age = Self.queueAge(receivedAt)
      last = ProcessInfo.processInfo.systemUptime - age
      radioControl = .now - .seconds(age)
      // A subscription confirms the peer, but the default path can
      // still be missing. Reconcile both before publishing readiness.
      checkFreshness()
      guard !closed, stage == 3, socketReady else { return }
      poll = .init(sent: last)
      scheduleSessionPoll()
      writable = true
      online?()
    }
  }

  // Reconcile on traffic or a tune request without a per-burst idle timer.
  // A pending reorder deadline still owns the last packets of the call.
  private func expireRewindTurn(at now: TimeInterval) {
    guard station.dmr, station.profile == nil, !station.parrot, stage == 3,
      !closed, seq == 0, terminalOrder.due == nil, terminal.expireRewind(at: now)
    else { return }
    terminalOrder = TerminalOrder()
    finishReceivedTurn()
  }

  // Individual calls subscribe to our own ID. Only change the peer filter
  // between turns. REWIND voice packets carry no source ID of their own.
  func retargetBrandMeister(_ code: String) -> Bool {
    let now = ProcessInfo.processInfo.systemUptime
    expireRewindTurn(at: now)
    guard station.dmr, !station.parrot, station.profile == nil, stage == 3, socketReady,
      writable, !closed, !reportedStale, !expiredRadioControl, now - last < RadioDeadline.freshness,
      seq == 0, !hasSpeech, terminal.caller == nil, terminalOrder.due == nil,
      now - lastSpeech >= RadioDeadline.rewindIdle
    else { return false }
    var next = station
    next.group = code
    guard next.valid, !next.parrot, next.directDMR == station.directDMR else { return false }
    let old = station.subscription
    if !station.directDMR {
      guard addressedSubscriptions, old != next.subscription,
        Favorite.parse(code, network: .bm)?.code == code
      else { return false }
    }
    gapTimer?.invalidate()
    gapTimer = nil
    terminalOrder = TerminalOrder()
    let clean = Terminal()
    clean.control = terminal.control
    clean.voice = terminal.voice
    terminal = clean
    station = next
    if !next.directDMR {
      writable = false
      pingSent = nil
      serverPing = RadioDeadline.ServerPing()
      // The switch timer owns both subscription steps. A poll sent here
      // cannot be acknowledged until the previous group is removed.
      timer?.invalidate()
      poll = nil
      armSwitch(old: old, subscribing: true)
      send(terminal.frame(0x901, next.subscription))
    }
    return true
  }
  private var socket: NWConnection?
  private var echo: EchoSession?
  var networkDetail: String? {
    if let echo { return echo.usingProxy ? "Proxy" : "Direct" }
    return hamVoIP ? "HamVoIP" : nil
  }
  var offersEchoProxy: Bool { !closed && stage == 3 && echo?.offersProxy == true }
  func tryEchoProxy() -> Bool { offersEchoProxy && echo?.tryProxy() == true }
  var echoInterrupted: ((Bool) -> Void)?
  var echoRecoveryPathChanged: ((Bool) -> Void)?
  var switchingToProxy: (() -> Void)?
  func echoListenOnly(_ value: Bool) {
    guard let echo else { return }
    echo.setListenOnly(value)
    writable = stage == 3 && !value && !closed
  }
  private func startEcho(_ target: String) {
    guard echo == nil, station.valid, let account = EchoLogin.read(station.call) else {
      failed?("Check your EchoLink login.")
      return
    }
    let locked = UserDefaults.standard.object(forKey: "listenOnly") as? Bool ?? true
    let session = EchoSession(
      local: station.call, target: target, account: account, listenOnly: locked)
    echo = session
    session.recoveryPathChanged = { [weak self, weak session] offline in
      guard let self, let session, self.echo === session, !self.closed, self.stage != 3 else { return }
      self.echoRecoveryPathChanged?(offline)
    }
    session.interrupted = { [weak self, weak session] offline in
      guard let self, let session, self.echo === session, !self.closed else { return }
      self.stage = 0
      self.writable = false
      self.terminal = Terminal()
      self.hasSpeech = false
      self.echoInterrupted?(offline)
    }
    session.changingRoute = { [weak self] in self?.switchingToProxy?() }
    session.online = { [weak self] in
      guard let self, !self.closed else { return }
      self.stage = 3
      self.writable = self.echo?.listenOnly == false
      self.online?()
    }
    session.freshnessChanged = { [weak self, weak session] stale in
      guard let self, let session, self.echo === session, self.stage == 3, !self.closed else {
        return
      }
      self.freshnessChanged?(stale)
    }
    session.audio = { [weak self] pcm, id, age in
      self?.linearAudio(pcm, from: id, age: age)
    }
    session.burstEnded = { [weak self] in
      self?.finishReceivedTurn()
    }
    session.failure = { [weak self] message in
      guard let self, !self.closed else { return }
      self.writable = false
      self.failed?(message)
    }
    session.start()
  }
  private var iax: IAXCall?
  private var resolvedNode: IAXNode?
  private var portalToken: String?
  private var registration: Task<Void, Never>?
  private var localNumber: String?
  // Keep only the assigned number across socket changes. A replacement
  // transport must register again before sending its first IAX frame.
  private var establishedNumber: String?
  // A socket may already be registering when the old path reports a
  // refusal. Only a confirmed answer ends this chain of retries.
  private var aslConfirmation = 0
  private func stopRefusedHandoff(_ error: Error, since confirmation: Int) {
    guard !closed, stage != 3, aslConfirmation == confirmation,
      let denial = error as? ASLError, denial.refused else { return }
    close()
    failed?(denial.reason)
  }
  private func registerNode(_ connection: NWConnection, _ node: IAXNode) {
    guard registration == nil else { return }
    guard case .hostPort(_, let localPort)? = connection.currentPath?.localEndpoint,
      localPort.rawValue > 0
    else {
      failed?("Could not determine the local IAX port.")
      return
    }
    let call = station.call
    guard let number = DedicatedNode.read(call)?.number, number != node.number else {
      failed?("Choose a different destination and check your assigned node.")
      return
    }
    guard establishedNumber == nil || establishedNumber == number else {
      failed?("Assigned node changed. Reconnect to use the new number.")
      return
    }
    registration = Task { @MainActor [weak self, weak connection] in
      var confirmation = 0
      do {
        while !Task.isCancelled {
          guard connection != nil, self?.socket === connection, self?.closed == false,
            let current = self?.aslConfirmation else { return }
          confirmation = current
          let seconds = try await ASLPortal.shared.register(
            call, number, port: localPort.rawValue,
            mayRetry: self?.iax != nil || self?.establishedNumber == number)
          try Task.checkCancellation()
          if let link = self, let connection, link.socket === connection, !link.closed {
            if link.iax == nil {
              link.localNumber = number
              link.beginIAX(node)
              link.read(connection)
            }
          } else {
            return
          }
          try await Task.sleep(for: .seconds(seconds))
        }
      } catch {
        if Task.isCancelled { self?.stopRefusedHandoff(error, since: confirmation); return }
        guard let self, let connection, self.socket === connection, !self.closed else { return }
        self.writable = false
        self.failed?((error as? ASLError)?.reason ?? "AllStarLink registration interrupted.")
      }
    }
  }
  private func stopRegistration() {
    registration?.cancel()
    registration = nil
    localNumber = nil
  }
  private var radioRoutes = RadioRoutes()
  private var alternateAvailable = false
  // The HS identifier is random. A retry belongs to the same socket and
  // must reuse its original login without advancing the inactivity clock.
  private var pendingDPlus: (packet: Bytes, sent: TimeInterval, retries: Int)?
  private var repeatedGreeting = false
  private var resolvedAddress: String?
  #if targetEnvironment(simulator)
    private var delayedLookup = false
    private var handoffLookups = 0
    private func lookupFixture(_ results: [String], host: String) -> [String] {
      guard host == "route.invalid", CommandLine.arguments.contains("-expireDNS") else { return results }
      if delayedLookup { return ["127.0.0.1"] }
      delayedLookup = true
      // Hold this simulator callback across the deadline so the timeout
      // cannot run first. A second lookup returns a different address.
      Thread.sleep(forTimeInterval: 8.1)
      return results
    }
  #endif
  private var resolverDeadline: Task<Void, Never>?
  private func expireLookup() {
    guard !closed, resolverDeadline != nil else { return }
    discardRoute()
    scheduleRetry()
  }
  private func resolveRadioHost(_ host: String) {
    guard lookup == nil else { return }
    let end = ContinuousClock.now.advanced(by: .seconds(8))
    resolverDeadline = Task { @MainActor [weak self] in
      do { try await Task.sleep(until: end, clock: .continuous) } catch { return }
      guard !Task.isCancelled else { return }
      self?.expireLookup()
    }
    lookup = Task { @MainActor [weak self] in
      // A path update can retire a lookup before its main-actor task runs.
      // Avoid starting blocking getaddrinfo work for a cancelled or expired dial.
      guard !Task.isCancelled, self != nil else { return }
      guard ContinuousClock.now < end else { self?.expireLookup(); return }
      #if targetEnvironment(simulator)
        let handoff = host == "route.invalid" && CommandLine.arguments.contains("-dnsHandoff")
        if handoff {
          precondition(self?.primary == .cellular || self?.primary == .wifi)
          self?.handoffLookups += 1
        }
      #endif
      let worker = Task.detached(priority: .userInitiated) { () -> [String] in
        guard !Task.isCancelled, ContinuousClock.now < end else { return [] }
        #if targetEnvironment(simulator)
          if CommandLine.arguments.contains("-dmrRoutes")
            || CommandLine.arguments.contains("-reflectorAddresses")
          {
            return ["::1", "127.0.0.1"]
          }
          if CommandLine.arguments.contains("-homebrewTest")
            || CommandLine.arguments.contains("-directoryRace")
          {
            return ["127.0.0.1"]
          }
          if host == "route.invalid", CommandLine.arguments.contains("-dualDirect") {
            return ["::1", "127.0.0.1"]
          }
        #endif
        return RadioRoutes.resolve(host)
      }
      let addresses = await withTaskCancellationHandler {
        await worker.value
      } onCancel: {
        worker.cancel()
      }
      #if targetEnvironment(simulator)
        if handoff, let self, self.handoffLookups == 1 {
          // Retire the first running lookup just as its answer arrives.
          precondition(self.primary == .cellular)
          self.setupPath(available: true, primary: .wifi)
          precondition(Task.isCancelled)
        }
      #endif
      guard !Task.isCancelled, let self, !self.closed, !self.offline else { return }
      #if targetEnvironment(simulator)
        if handoff { precondition(self.handoffLookups == 2 && self.primary == .wifi) }
        let results = handoff ? ["127.0.0.1"] : self.lookupFixture(addresses, host: host)
      #else
        let results = addresses
      #endif
      // A DNS completion and the timeout can both be queued after sleep.
      // Never let callback ordering authorize a stale login.
      guard ContinuousClock.now < end else { self.expireLookup(); return }
      self.resolverDeadline?.cancel()
      self.resolverDeadline = nil
      self.lookup = nil
      guard let selected = self.radioRoutes.select(results) else {
        self.reflector = nil
        self.scheduleRetry()
        return
      }
      self.alternateAvailable = self.radioRoutes.hasAlternate(results, after: selected)
      self.resolvedAddress = selected
      self.start()
    }
  }
  private var tried = Set<String>()
  // Scoped to this Link and its destination. Never persist a route or login token.
  private var lastAnsweredRoute: String?
  private(set) var hamVoIP = false
  private func resolveASL(_ number: String) {
    guard lookup == nil else { return }
    let call = station.call
    let history = tried
    let preferred = lastAnsweredRoute
    let registered = station.registered
    let confirmation = aslConfirmation
    lookup = Task { @MainActor [weak self] in
      do {
        let (route, token) = try await ASLPortal.shared.connect(
          number, call, excluding: history, preferred: preferred, registered: registered)
        guard let self, !self.closed, !Task.isCancelled else { return }
        self.lookup = nil
        self.resolvedNode =
          registered
          ? IAXNode(
            number: number, host: route.host, port: String(route.port), user: "radio", ext: number,
            context: "radio-secure")
          : IAXNode(
            number: number, host: route.host, port: String(route.port), user: "allstar-public",
            ext: "s", context: "allstar-public", password: "allstar")
        self.alternateAvailable = route.hasAlternate
        self.hamVoIP = route.ham
        self.portalToken = token
        self.tried.insert(route.id)
        if self.offline {
          self.resolvedNode = nil
          self.portalToken = nil
          self.tried = history
          return
        }
        self.start()
      } catch {
        if Task.isCancelled { self?.stopRefusedHandoff(error, since: confirmation); return }
        guard let self, !self.closed else { return }
        self.lookup = nil
        if self.offline { return }
        // Only an established call may retry a transient directory outage.
        // Never repeat a portal POST, refusal or invalid directory result.
        if preferred != nil, (error as? ASLError)?.temporaryLookup == true,
          self.directoryRetries < 2
        {
          self.directoryRetries += 1
          self.scheduleRetry()
          return
        }
        self.failed?(
          (error as? ASLError)?.reason ?? "AllStarLink unavailable. Check your connection.")
      }
    }
  }
  // IAX wire timestamps are relative to begin(). Keep the entire call,
  // including ACK, login and retry deadlines, on one sleep-aware clock.
  private var iaxOrigin = ContinuousClock.now
  private var ms: Int { Int(iaxOrigin.duration(to: .now) / .milliseconds(1)) }
  #if targetEnvironment(simulator)
    func simulateIAXSleepForTest() {
      precondition(iax != nil && stage == 3 && CommandLine.arguments.contains("-iaxWake"))
      iaxOrigin = iaxOrigin.advanced(by: .seconds(-16))
    }
  #endif
  var canKey: Bool {
    !station.xrf && !movePending && (!defaultPathMissing || iax == nil) && (echo?.canKey ?? iax?.canKey(ms) ?? (!station.linearVoice))
  }
  func checkEchoPress() -> Bool { echo?.checkPress() ?? true }
  private var iaxDue: Int?
  private weak var deferredIAX: Timer?
  private func scheduleIAX(waking: Bool = false) {
    guard let iax, !closed else { return }
    // A node can unkey us on QUELCH or an incoming carrier without
    // a local finish(). Check after each call state transition.
    if preferenceAfterRelease && !iax.transmitting { resumePreference() }
    checkFreshness()
    guard self.iax === iax, !closed else { return }
    // A one-shot timer is invalid by the time a queued receive runs.
    // Keep the pending tick so a stream of packets cannot postpone it.
    if let timer, timer === deferredIAX { return }
    // Share the reliable-frame timer. Once stale, wait for a real reply
    // or the next retry instead of repeatedly scheduling an expired date.
    let due = stage == 3 && !reportedStale ? min(iax.nextWake, iax.freshUntil) : iax.nextWake
    // Don't churn the timer during speech. The first schedule replaces
    // the login watchdog, which has a different callback.
    if let previous = iaxDue, let timer, timer.isValid {
      if previous != due || (waking && due <= ms) {
        timer.fireDate = Date(timeIntervalSinceNow: Double(max(1, due - ms)) / 1000)
        iaxDue = due
      }
      return
    }
    timer?.invalidate()
    iaxDue = due
    let t = Timer(timeInterval: Double(max(1, due - ms)) / 1000, repeats: false) {
      [weak self, weak iax] fired in
      guard let self, let iax, self.iax === iax, self.timer === fired else { return }
      // Network.framework delivers UDP messages on this same queue. Give
      // an already queued receive one turn before login retry, fallback,
      // AppAuth confirmation or flushing a partial block.
      if iax.yieldToQueuedReply(self.ms) {
        self.deferredIAX = fired
        DispatchQueue.main.async { [weak self, weak iax, weak fired] in
          guard let self, let iax, let fired else { return }
          self.fireIAX(iax, fired)
        }
      } else {
        self.fireIAX(iax, fired)
      }
    }
    timer = t
    RunLoop.main.add(t, forMode: .common)
  }
  private func fireIAX(_ peer: IAXCall, _ fired: Timer) {
    guard !closed, iax === peer, timer === fired else { return }
    deferredIAX = nil
    iaxDue = nil
    timer = nil
    peer.tick(ms)
    scheduleIAX()
  }
  private func beginIAX(_ node: IAXNode) {
    guard iax == nil else { return }
    let peer = IAXCall(node, station.call, portalToken: portalToken, registered: localNumber)
    portalToken = nil
    iax = peer
    peer.send = { [weak self] b in self?.send(b) }
    peer.mediaClock = { [weak self] in self?.ms ?? Int.max }
    peer.online = { [weak self] in
      guard let self else { return }
      self.tried.removeAll()
      if let node = self.resolvedNode {
        self.lastAnsweredRoute = node.host + ":" + node.port
      }
      self.aslConfirmation += 1
      self.establishedNumber = self.localNumber
      self.stage = 3
      self.established()
      self.checkFreshness()
      self.writable = true
      self.online?()
    }
    peer.receive = { [weak self] pcm, repairs, ageMS in
      guard let self else { return }
      self.linearAudio(pcm, from: self.station.destination, repairs: repairs, age: Double(ageMS) / 1000)
    }
    peer.burstEnded = { [weak self] in
      self?.finishReceivedTurn()
    }
    peer.activity = { [weak self] in self?.activity?() }
    peer.ended = { [weak self] reason in self?.failed?(reason) }
    peer.stalled = { [weak self, weak peer] in
      guard let self, let peer, self.iax === peer else { return }
      self.transportLost(drainControl: true)
    }
    peer.lost = { [weak self, weak peer] in
      DispatchQueue.main.async {
        guard let self, let peer, self.iax === peer else { return }
        self.transportLost()
      }
    }
    peer.begin(ms, alternate: alternateAvailable)
    scheduleIAX()
  }
  private var stage = 0, last = ProcessInfo.processInfo.systemUptime
  // Use the existing heartbeat timer for UI updates. Recheck synchronously
  // on touch-down, including the interval between two heartbeat ticks.
  var freshnessChanged: ((Bool) -> Void)?
  private var speechGrace: TimeInterval {
    guard hasSpeech, terminal.caller != nil else { return 1 }
    if station.dmr && station.profile == nil { return RadioDeadline.rewindIdle }
    if (station.ref || station.xrf) && terminal.stream != nil { return RadioDeadline.dplusIdle }
    return 1
  }
  // Only handoff waits for a carrier. KEY must never refresh the login,
  // count as audio or grant permission to transmit on a stale socket.
  private var moveWindow: (instant: ContinuousClock.Instant?, grace: TimeInterval) {
    if let keyed = iax?.keyedActivity {
      return (keyed, Double(IAXCall.keyedIdleMS) / 1000)
    }
    return (speechInstant, speechGrace)
  }
  private var bufferedMoveDelay: TimeInterval {
    let now = ProcessInfo.processInfo.systemUptime
    if station.dmr {
      return station.profile == nil ? terminal.rewindOpening(now) : homebrew.bufferedOpening(now)
    }
    if station.nxdn { return nxStream.bufferedOpening(now) }
    if station.ref || station.xrf { return terminal.starOpening(now) }
    if station.p25 { return p25Stream.bufferedOpening(now) }
    if station.fusion { return fusionStream.bufferedOpening(now) }
    if station.m17, let due = m17Stream.due { return max(0, due + 0.04 - now) }
    return 0
  }
  // The normal poll uses uptime. After deep sleep its deadline can still
  // be seconds away even though the last reply has expired in real time.
  func resumeSessionClock() {
    if let echo { echo.wake() } else { checkOnWake() }
  }
  func checkOnWake() {
    if iax != nil {
      scheduleIAX(waking: true)
      return
    }
    if let change = switchingGroup, ContinuousClock.now >= change.until {
      rejoinGroup()
      return
    }
    if !closed && socketReady && loginExpired(at: ProcessInfo.processInfo.systemUptime) { return }
    checkFreshness()
    guard !closed, stage == 3, socketReady, !movePending, switchingGroup == nil,
      expiredRadioControl, !station.usesIAX, station.echoTarget == nil else { return }
    // M17 receives reflector-initiated PINGs. Never send a second CONN
    // on a live socket. Include sleep in the remaining no-PING timeout.
    if m17 != nil {
      scheduleM17Deadline()
      return
    }
    // D-STAR has its own repeating keepalive. The other reflectors
    // share the session poll, including receive-only monitoring.
    guard let current = poll, !pingOutstanding else { return }
    let now = ProcessInfo.processInfo.systemUptime
    guard now < current.expires(last: last, speech: lastSpeech, grace: speechGrace) else { return }
    sendSessionPoll(current.policy, at: now)
    scheduleSessionPoll()
  }
  private(set) var reportedStale = false
  private var peerStale: Bool {
    iax.map { ms >= $0.freshUntil }
      ?? (expiredRadioControl || ProcessInfo.processInfo.systemUptime - last >= RadioDeadline.freshness)
  }
  var holdingOnViablePath: Bool {
    (defaultPathMissing || radioPathCheck != .clear) && !closed && stage == 3 && socketReady && !movePending && !peerStale
  }
  func checkFreshness() {
    guard !closed, stage == 3, station.echoTarget == nil else { return }
    let stale = peerStale
    // A monitor change alone requires a stale peer. An explicit better
    // path or changed router can move a healthy peer once speech drains.
    let oldPathStale = stale && supersededInterface.map { socketUses($0) } == true
    if (movePending || oldPathStale), socketReady, let c = socket {
      let window = moveWindow
      let opening = bufferedMoveDelay
      if speechMove == nil {
        speechMove = RadioDeadline.SpeechMove(opening: opening, voice: window.instant)
      }
      guard let due = speechMove?.check(voice: window.instant, grace: window.grace, opening: opening) else {
        betterPathAvailable()
        return
      }
      // Reuse the pending check until it fires. New voice advances the
      // quiet boundary without cancelling and creating tasks per packet.
      if quietHandoff == nil {
        quietHandoff = Task { @MainActor [weak self, weak c] in
          do { try await Task.sleep(until: due, clock: .continuous) } catch { return }
          guard !Task.isCancelled, let self, let c, self.socket === c else { return }
          self.quietHandoff = nil
          self.checkFreshness()
        }
      }
    } else {
      cancelQuietHandoff()
    }
    let blocked = stale || movePending || defaultPathMissing || radioPathCheck != .clear || iax?.awaitingRouteAck == true
    if blocked != reportedStale {
      reportedStale = blocked
      freshnessChanged?(blocked)
    }
  }
  #if targetEnvironment(simulator)
    func withdrawNearPollDeadlineForTest() {
      precondition(stage == 3 && poll != nil && (station.p25 || station.fusion))
      // A poll was sent during speech on a path about to be replaced.
      // The preferred path vanishes before the next freshness deadline.
      let now = ProcessInfo.processInfo.systemUptime
      last = now - RadioDeadline.freshness + 0.5
      markSpeech()
      preferredPathChanged(true)
      precondition(reportedStale && !canKey && quietHandoff != nil)
      poll = .init(sent: now, answered: false)
      scheduleSessionPoll()
      preferredPathChanged(false)
      precondition(!reportedStale && canKey && quietHandoff == nil)
    }
    func confirmPathForTest() {
      precondition(station.profile == nil && station.host == "127.0.0.1" && reportedStale)
      if !station.dmr {
        precondition(station.ref)
        accept([3, 96, 0], receivedAt: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
        return
      }
      markProbe()
      accept(Terminal().frame(0))
    }
    func checkPollReturnForTest(_ reply: Bytes) {
      precondition(poll != nil && stage == 3 && !reportedStale)
      for duringGap in [false, true] {
        if !duringGap { markProbe() }
        setupPath(available: false, primary: nil)
        if duringGap { markProbe() }
        precondition(reportedStale)
        setupPath(available: true, primary: .wifi)
        precondition(reportedStale, "Returned path restored PTT without a fresh probe")
        accept(reply)
        precondition(reportedStale && !pingOutstanding, "Pre-return probe restored PTT")
        markProbe()
        accept(reply, receivedAt: probeStarted - 1)
        precondition(reportedStale && pingOutstanding)
        accept(reply, receivedAt: probeStarted)
        precondition(!reportedStale && !pingOutstanding && writable)
      }
    }
    func expectRewindReplyForTest() {
      precondition(station.dmr && station.profile == nil && stage == 3)
      precondition(
        (station.host == "127.0.0.1" && CommandLine.arguments.contains("-handoffTest"))
          || CommandLine.arguments.contains("-homebrewTest"))
      markProbe()
    }
    func simulateRadioSleepForTest(age: TimeInterval = RadioDeadline.freshness) {
      precondition(stage == 3 && (CommandLine.arguments.contains("-homebrewTest")
        || CommandLine.arguments.contains("-dmrWake") || CommandLine.arguments.contains("-reflectorWake")
        || CommandLine.arguments.contains("-m17ExpiredWake")))
      radioControl = .now.advanced(by: .seconds(-age))
      pingSent = radioControl
      checkFreshness()
    }
    func checkQueuedSwitchForTest() {
      precondition(socket == nil && !socketReady)
      socketReady = true  // Model a retained socket for the synthetic leave ACK.
      defer { socketReady = false }
      precondition(stage == 3 && station.profile == nil && CommandLine.arguments.contains("-homebrewTest"))
      var old = station
      old.group = "3100"
      let server = Terminal()
      writable = false
      armSwitch(old: old.subscription, subscribing: true)
      let join = server.frame(0x901, station.subscription)
      let leave = server.frame(0x902, old.subscription)
      accept(join, receivedAt: switchingGroup!.sent - 1)
      precondition(switchingGroup?.subscribing == true && !writable)
      accept(join, receivedAt: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
      precondition(switchingGroup?.subscribing == false && !writable)
      accept(leave, receivedAt: switchingGroup!.sent - 1)
      precondition(switchingGroup != nil && !writable)
      let now = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
      switchingGroup?.sent = now - 3_000_000_000
      accept(leave, receivedAt: now - 2_000_000_000)
      precondition(writable && switchingGroup == nil && (2..<3).contains(controlAgeForTest))
    }
    func delayedDMRReplyForTest(_ packet: Bytes) {
      precondition(station.dmr && stage == 3 && CommandLine.arguments.contains("-homebrewTest"))
      // Probe nine seconds ago, reply one second later, then the main
      // queue was suspended for eight seconds before processing it.
      let now = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
      pingSent = .now - .seconds(9)
      probeStarted = now - 9_000_000_000
      accept(packet, receivedAt: now - 8_000_000_000)
      precondition((8..<9).contains(controlAgeForTest), "DMR lost queued response age")
    }
    func pollHomebrewForTest() {
      precondition(station.profile != nil && CommandLine.arguments.contains("-homebrewTest"))
      probeHomebrew()
    }
    var openingForTest: TimeInterval { bufferedMoveDelay }
    var handoffPendingForTest: Bool { quietHandoff != nil }
    var readySocketForTest: Bool { socketReady }
    var awaitingProofForTest: Bool { station.dmr && socketReady && stage == 1 }
    func speechAgeForTest(_ age: Double) {
      precondition(station.host == "127.0.0.1" && CommandLine.arguments.contains("-stalePath"))
      markSpeech(age: age)
    }
    func sleepDuringLoginForTest() {
      precondition(station.dmr && stage < 3 && CommandLine.arguments.contains("-homebrewTest"))
      radioControl = .now - .seconds(18)
    }
    func ageForTest(_ age: Double) {
      precondition(
        station.host == "127.0.0.1" && CommandLine.arguments.contains("-handoffTest")
          || CommandLine.arguments.contains("-homebrewTest")
          || CommandLine.arguments.contains("-dmrExpiredPath"))
      last = ProcessInfo.processInfo.systemUptime - age
    }
  #endif
  #if targetEnvironment(simulator)
    private(set) var m17DeadlineFires = 0
    private(set) var m17DeadlineStarts = 0
  #endif
  // Never retime a login poll or the deadline from a replaced socket.
  private weak var m17Deadline: Timer?
  private func scheduleM17Deadline() {
    guard stage == 3, !closed, let c = socket else { return }
    let now = ProcessInfo.processInfo.systemUptime
    let age = radioControl.duration(to: .now) / .seconds(1)
    guard
      let delay = RadioDeadline.m17Delay(
        last: min(last, now - age), speech: lastSpeech, stale: reportedStale, now: now
      )
    else {
      transportLost()
      return
    }
    if let existing = m17Deadline, timer === existing,
      RadioDeadline.move(existing, after: delay)
    {
      return
    }
    timer?.invalidate()
    #if targetEnvironment(simulator)
      m17DeadlineStarts += 1
    #endif
    let next = Timer(timeInterval: delay, repeats: false) { [weak self, weak c] fired in
      guard let self, let c, self.socket === c, self.timer === fired else { return }
      #if targetEnvironment(simulator)
        self.m17DeadlineFires += 1
      #endif
      self.m17Deadline = nil
      self.checkFreshness()
      if self.timer === fired { self.scheduleM17Deadline() }
    }
    m17Deadline = next
    timer = next
    RunLoop.main.add(next, forMode: .common)
  }
  private var poll: RadioDeadline.SessionPoll?
  private weak var sessionDeadline: Timer?
  #if targetEnvironment(simulator)
    private(set) var sessionDeadlineMoves = 0
    private(set) var timestampedRadioForTest = false
    var controlAgeForTest: TimeInterval { ProcessInfo.processInfo.systemUptime - last }
  #endif
  private func sendSessionPoll(_ policy: RadioDeadline.SessionPoll.Policy, at now: TimeInterval) {
    poll = .init(sent: now, answered: false, policy: policy)
    if policy == .homebrew {
      probeHomebrew()
    } else {
      markProbe()
      send(hello)
    }
  }
  private func scheduleSessionPoll() {
    guard let poll, stage == 3, !closed, let c = socket else { return }
    let schedule = poll.schedule(last: last, speech: lastSpeech, stale: reportedStale, grace: speechGrace)
    let delay = max(0.001, schedule.deadline - ProcessInfo.processInfo.systemUptime)
    // A reply moves the pending retry to the normal interval on the same socket.
    if let pending = sessionDeadline, pending === timer, pending.isValid {
      pending.tolerance = schedule.tolerance
      if RadioDeadline.move(pending, after: delay) {
        #if targetEnvironment(simulator)
          sessionDeadlineMoves += 1
        #endif
        return
      }
    }
    timer?.invalidate()
    let next = Timer(timeInterval: delay, repeats: false) { [weak self, weak c] fired in
      guard let self, let c, self.socket === c, self.timer === fired,
        let current = self.poll else { return }
      self.sessionDeadline = nil
      self.checkFreshness()
      guard self.socket === c, !self.closed else { return }
      let now = ProcessInfo.processInfo.systemUptime
      if now >= current.expires(last: self.last, speech: self.lastSpeech, grace: self.speechGrace) {
        self.transportLost(reason: "No heartbeat reply for \(Int(current.timeout)) s")
        return
      }
      if now >= current.due {
        self.sendSessionPoll(current.policy, at: now)
      }
      self.scheduleSessionPoll()
    }
    next.tolerance = schedule.tolerance
    sessionDeadline = next
    timer = next
    RunLoop.main.add(next, forMode: .common)
  }
  private var timer: Timer?
  private var stream: UInt32 = 0, seq: UInt32 = 0
  private(set) var terminal = Terminal()
  private var retry: Task<Void, Never>?
  private var retryPolicy = LinkRetry()
  private func established() {
    radioControl = .now
    if let resolvedAddress { radioRoutes.answered(resolvedAddress) }
    last = ProcessInfo.processInfo.systemUptime
    reportedStale = false
    // Only established, repeating radio polls can share a wakeup. Never
    // delay authentication, PTT, audio repair or one-shot liveness timers.
    if !station.usesIAX && !station.m17, let timer {
      timer.tolerance = min(0.15, timer.timeInterval * 0.05)
    }
    retryPolicy.connected(uptime: last)
    directoryRetries = 0
  }
  private var monitor: NWPathMonitor?
  // A newly started monitor has no authoritative route until its first update.
  private var awaitingPath = false
  private var offline = false
  private var router = WiFiRoute()
  private var primary: NWInterface.InterfaceType?
  // A reply to a poll sent before or during a route gap can maintain
  // liveness, but only the next post-return exchange can reopen PTT.
  private var radioPathCheck = RadioDeadline.PathCheck.clear
  private var digitalSetup: RadioDeadline.SetupClock?

  private func requireDigitalConfirmation() {
    // DMR can temporarily clear its poll while switching groups. M17
    // and D-STAR rely on peer heartbeats and must not repeat login.
    guard !station.linearVoice else { return }
    serverPing = RadioDeadline.ServerPing()
    radioPathCheck.requireConfirmation(
      polling: station.dmr || station.p25 || station.fusion || station.nxdn,
      now: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
  }
  private var defaultPathMissing = false
  private var preferredMove = false
  private var originalRouter: WiFiRoute?
  private var movePending: Bool { preferredMove || originalRouter != nil }
  // Keep a single deadline through repeated route notifications and new
  // talkers. Only a withdrawn move or a new connection gets a fresh budget.
  private var speechMove: RadioDeadline.SpeechMove?
  private var quietHandoff: Task<Void, Never>?
  private func openingEnded() {
    guard quietHandoff != nil, bufferedMoveDelay == 0,
      speechMove?.finishOpening() == true else { return }
    quietHandoff?.cancel()
    quietHandoff = nil
    checkFreshness()
  }
  private func cancelQuietHandoff() {
    speechMove = nil
    quietHandoff?.cancel()
    quietHandoff = nil
  }
  private var supersededInterface: NWInterface.InterfaceType? {
    didSet {
      if supersededInterface != oldValue && !movePending { cancelQuietHandoff() }
    }
  }
  private var socketReady = false
  var waitingForNetwork: (() -> Void)?
  private func watchPath() {
    guard monitor == nil, !awaitingPath else { return }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-simulateOutage") {
        if CommandLine.arguments.contains("-pathBaseline"), primary == nil, !offline {
          awaitingPath = true
        }
        return
      }
    #endif
    awaitingPath = true
    let watcher = NWPathMonitor()
    monitor = watcher
    watcher.pathUpdateHandler = { [weak self, weak watcher] path in
      guard let self, let watcher, self.monitor === watcher else { return }
      let kinds: [NWInterface.InterfaceType] = [.wiredEthernet, .wifi, .cellular]
      self.setupPath(
        available: path.status != .unsatisfied,
        primary: kinds.first { path.usesInterfaceType($0) }, gateways: path.gateways)
    }
    watcher.start(queue: .main)
  }
  private func stopWatchingPath() {
    awaitingPath = false
    monitor?.cancel()
    monitor = nil
    router = WiFiRoute()
    defaultPathMissing = false
    radioPathCheck = .clear
    digitalSetup = nil
    preferredMove = false
    originalRouter = nil
    cancelQuietHandoff()
    primary = nil
    supersededInterface = nil
    offline = false
  }
  private func socketUses(_ kind: NWInterface.InterfaceType) -> Bool {
    #if targetEnvironment(simulator)
      if station.host == "127.0.0.1" {
        if CommandLine.arguments.contains("-stalePath") {
          return kind == (station.dmr ? .wifi : .cellular)
        }
        if CommandLine.arguments.contains("-wifiSession") { return kind == .wifi }
      }
    #endif
    return socket?.currentPath?.usesInterfaceType(kind) == true
  }

  // A new default interface or a better-path hint does not invalidate
  // a responding IAX socket. Finish the handshake on that socket so a
  // queued ANSWER or REJECT cannot be replaced by a second login.
  // Actual loss, explicit offline events and protocol timers still apply.
  private var awaitingIAXAnswer: Bool { stage != 3 && socketReady && iax?.responded == true }

  // The default path can move between usable networks without an outage.
  // For established sockets leave ordinary interface changes to NWConnection.
  // A changed router on the same Wi-Fi interface may not affect viability.
  func setupPath(
    available: Bool, primary next: NWInterface.InterfaceType?, gateways: [NWEndpoint] = []
  ) {
    guard !closed else { return }
    let before = router
    // A default-path gap or a cellular detour can leave the established
    // Wi-Fi socket alive. Keep its gateway until a comparable snapshot
    // arrives. stopWatchingPath clears the baseline on socket retirement.
    let keepRouter = stage == 3 && (!available || (next != .wifi && socketUses(.wifi)))
    // The UDP path already has a family while authentication is pending.
    // A change in the other family must not restart that handshake.
    let family = socketReady ? WiFiRoute.family(of: socket?.currentPath?.localEndpoint) : nil
    let routerChanged = !keepRouter && router.moved(available, next, gateways, family: family, original: originalRouter)
    if stage == 3 {
      // A viable socket may outlast the default route. Keep receiving and
      // let an existing transmission finish, but withhold new talk permits.
      let missing = !available
      if defaultPathMissing != missing {
        defaultPathMissing = missing
        if available {
          iax?.requireRouteAck(after: ms)
          requireDigitalConfirmation()
        }
        if !available { supersededInterface = nil }
        recheckDeferredMove()
        guard stage == 3 else { return }
      }
      if available, next == .wifi, originalRouter?.matches(router, family: family) == true {
        originalRouter = nil
        recheckDeferredMove()
        if stage != 3 { return }
      } else if routerChanged && socketUses(.wifi) {
        requestMove(from: before)
        return
      }
      guard available, let next else {
        supersededInterface = nil
        return
      }
      let previous = primary
      primary = next
      if previous != next {
        supersededInterface = nil
        if let previous,
          (previous == .wifi && next == .cellular)
            || (previous == .cellular && next == .wifi)
        {
          supersededInterface = previous
        }
      }
      if supersededInterface != nil { checkFreshness() }
      return
    }
    if awaitingPath {
      awaitingPath = false
      primary = available ? next : nil
      if !available || offline {
        pathUnavailable(!available)
      } else if retry == nil {
        start()
      }
      return
    }
    let moved =
      available && !offline && (routerChanged || (primary != nil && next != nil && primary != next))
    if available, let next { primary = next }
    guard moved else {
      pathUnavailable(!available)
      return
    }
    if awaitingIAXAnswer { return }
    discardRoute()
    if socket != nil {
      transportLost(routeChanged: true)
    } else {
      // Leave an existing retry in place, even during rapid interface changes.
      scheduleRetry()
    }
  }
  private func discardRoute() {
    resolverDeadline?.cancel()
    resolverDeadline = nil
    resolvedAddress = nil
    reflector = nil
    radioRoutes.moved()
    lookup?.cancel()
    lookup = nil
    if station.aslID != nil {
      tried.removeAll()
      resolvedNode = nil
      portalToken = nil
    }
  }
  func pathUnavailable(_ unavailable: Bool) {
    guard !closed, stage != 3, unavailable != offline else { return }
    offline = unavailable
    if offline {
      retryPolicy.suspended(at: RetryClock.now)
      retry?.cancel()
      retry = nil
      // A route or portal token resolved on a previous network cannot be
      // reused after handoff. A cancelled lookup may still complete later.
      discardRoute()
      if socket != nil { transportLost() } else { waitingForNetwork?() }
    } else {
      retryPolicy.restored(at: RetryClock.now)
      scheduleRetry()
    }
  }
  private var closed = false
  var recovering: ((Int) -> Void)?
  private var homebrew = HomebrewReceiver()
  private var m17Stream = M17Stream()
  private let m17: M17?
  private var p25Stream = P25Stream()
  var p25Arrival: TimeInterval { p25Stream.lastVerifiedAt }
  private var skippingQueuedRadio = false
  private var audioResumeTime: UInt64 = 0
  func discardBufferedSpeech() {
    // Called before audio resumes or unmutes. Advance sequence numbers
    // past the interrupted window without replaying it or its concealment.
    // A validated end already covers its missing predecessors. Retire
    // that turn now, before any late pre-resume voice can reach playback.
    // UDP datagrams can still be waiting behind this callback.
    audioResumeTime = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
    if let iax {
      iax.skipBufferedSpeech(ms)
      scheduleIAX()
    } else if let echo {
      echo.skipBufferedSpeech()
    } else {
      skipRadioBuffers()
    }
  }
  private func skipRadioBuffers() {
    let now = ProcessInfo.processInfo.systemUptime
    if station.nxdn {
      nxStream.resumedAfterInterruption()
    } else if station.p25 {
      p25Stream.skipBufferedSpeech()
      finishBatch()
    } else if station.m17 {
      m17Stream.skipBufferedSpeech(now)
      finishBatch()
    } else if station.fusion {
      fusionStream.skipBufferedSpeech(now)
      finishBatch()
    } else if station.profile != nil {
      homebrew.skipBufferedSpeech(now)
      finishBatch()
    } else if terminalOrder.due != nil, let caller = terminal.caller {
      _ = terminalOrder.drain(now, flush: true)
      finishOrdered([], caller: caller, now: now, retireEnding: true)
    }
  }
  private var nxStream = NXDNStream()
  private var fusionStream = FusionStream()
  private var lookup: Task<Void, Never>?
  private var reflector: FusionDirectory.Entry?
  private var directoryRetries = 0
  // Control validation can close the decoder without an on-wire END.
  // Report a real END separately, after any buffered tail has drained.
  private var p25EndPending = false
  var p25Ended: (() -> Void)?
  var turnEnded: (() -> Void)?
  var activity: (() -> Void)?
  private var gapTimer: Timer?
  private var gapDeadline = Double.infinity
  private var terminalOrder = TerminalOrder()
  #if targetEnvironment(simulator)
    private(set) var preResumeHomebrewPackets = 0
    var bufferedTerminalSpeech: Bool { terminalOrder.due != nil }
  #endif
  private func finishOrdered(
    _ frames: [Bytes], caller: String, now: TimeInterval, retireEnding: Bool = false
  ) {
    let finished = (retireEnding && terminalOrder.ending) || terminalOrder.finished(now)
    let ages = terminalOrder.deliveryAges
    if finished { terminalOrder = TerminalOrder() }
    deliver(frames.map { (caller, $0) }, ages: ages)
    if finished {
      terminal.caller = nil
      terminal.stream = nil
      if station.parrot { terminal.endEcho() }
      hasSpeech = false
      turnEnded?()
      openingEnded()
    }
  }

  private func radioActivity() {
    if !skippingQueuedRadio { activity?() }
  }
  private func ordered(
    _ data: Bytes?, _ number: UInt32, previous: String?, stream: UInt16?, receivedAt: UInt64
  ) {
    let now = ProcessInfo.processInfo.systemUptime
    // A validated header can precede the first playable voice by a burst.
    // Let a pending local cue yield immediately, even with an empty jitter buffer.
    if terminal.boundary == .header || terminal.boundary == .restart { radioActivity() }
    // Only a validated end packet can carry a delayed voice boundary.
    if terminal.boundary == .end, let previous {
      if terminalOrder.holdEnd(number, now: now) {
        terminal.caller = previous
        terminal.stream = stream
        let frames = terminalOrder.drain(now)
        finishOrdered(frames, caller: previous, now: now)
        return
      }
      if station.parrot { terminal.endEcho() }
    }
    defer {
      if terminal.caller == nil && (terminal.boundary == .end || stream != nil) { openingEnded() }
    }
    if terminal.caller != previous || stream != terminal.stream
      || terminal.boundary == .restart || (terminal.boundary == .header && terminalOrder.ending)
    {
      let tail = terminalOrder.drain(now, flush: true)
      let tailAges = terminalOrder.deliveryAges
      terminalOrder = TerminalOrder()
      if station.dmr && terminal.boundary == .header { terminalOrder.startDMR(number) }
      gapTimer?.invalidate()
      if let previous, !tail.isEmpty {
        let current = terminal.caller
        deliver(tail.map { (previous, $0) }, ages: tailAges)
        terminal.caller = current
      }
      if previous != nil {
        hasSpeech = false
        turnEnded?()
      }
    }
    guard let data, let caller = terminal.caller else { return }
    let frames = terminalOrder.accept(number, data, dmr: station.dmr, now: now, age: Self.queueAge(receivedAt))
    finishOrdered(frames, caller: caller, now: now)
  }
  // A reflector can keep sending speech while its poll replies are missing.
  // Only validated media can defer a timeout. It must never clear the
  // stale-control guard on a new PTT or carry over to the next socket.
  private var lastSpeech = -Double.infinity
  private var speechInstant: ContinuousClock.Instant?
  private func markSpeech(age: TimeInterval = 0) {
    // A late reordered word cannot move the last valid speech backward.
    let heard = ProcessInfo.processInfo.systemUptime - age
    guard heard >= lastSpeech else { return }
    lastSpeech = heard
    speechInstant = ContinuousClock.now.advanced(by: .seconds(-age))
  }
  // A terminator may arrive before the last voice frame. Ask the
  // reorderer only after its complete batch has reached the receiver.
  private var hasSpeech = false

  // IAX and EchoLink identify a node, which may carry consecutive speakers.
  // Honor boundaries after the transport has drained any reordered audio.
  private(set) var iaxRepairs = [Range<Int>]()
  var repairedAudio: Bool { iaxRepairs.count == 1 && iaxRepairs[0] == 0..<160 }
  private func linearAudio(_ pcm: [Int16], from id: String, repairs: [Range<Int>] = [], age: TimeInterval = 0) {
    guard !closed, stage == 3 else { return }
    terminal.caller = id
    iaxRepairs = repairs
    packetAge = age
    defer { iaxRepairs = []; packetAge = 0 }
    if !pcm.isEmpty {
      hasSpeech = true
      if !repairedAudio { markSpeech() }
    }
    receive?(pcm.withUnsafeBytes { Array($0) })
  }
  private func finishReceivedTurn() {
    guard !closed, stage == 3, hasSpeech else { return }
    hasSpeech = false
    turnEnded?()
  }

  private var turnClosed: Bool {
    if station.m17 { return m17Stream.turnClosed }
    if station.p25 { return p25Stream.turnClosed }
    if station.fusion { return fusionStream.turnClosed }
    if station.profile != nil { return homebrew.turnClosed }
    return false
  }
  // One reorder batch can contain the old tail and a new opening from
  // the same station. Split on delivered stream IDs, never on arrival.
  private var deliveredM17: Bytes?
  private func deliverM17(_ frames: [M17Stream.Speech]) {
    for (caller, audio, stream, receivedAt) in frames {
      guard !closed, stage == 3, seq == 0 else { return }
      if hasSpeech && deliveredM17 != stream {
        hasSpeech = false
        turnEnded?()
        guard !closed, stage == 3, seq == 0 else { return }
      }
      guard let age = reflectorAge(receivedAt) else { continue }
      deliveredM17 = stream
      deliverFrame(caller, audio, age: age)
    }
    finishBatch()
  }
  // A delayed timer or a slow previous caller can leave only part of a
  // batch playable. Check each packet after any turn-ending callbacks.
  private func reflectorAge(_ receivedAt: UInt64) -> TimeInterval? {
    LiveQueue.reflectorAge(receipt: receivedAt, resume: audioResumeTime, now: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
  }
  private func deliverP25(_ frames: [P25Stream.Speech]) {
    var index = 0
    var delivered = false
    while let batch = P25Stream.nextBatch(frames, index: &index, age: reflectorAge) {
      guard !closed, stage == 3, seq == 0 else { return }
      let wait = p25Stream.startupAge(batch.age, now: ProcessInfo.processInfo.systemUptime)
      deliverFrame(batch.caller, batch.audio, age: wait)
      delivered = true
    }
    if !frames.isEmpty && !delivered { finishReceivedTurn() }
    finishBatch()
  }
  private func deliverFusion(_ frames: [FusionStream.Speech]) {
    let split = fusionStream.newTurnOffset
    for (i, frame) in frames.enumerated() {
      if split == i { finishReceivedTurn() }
      guard !closed, stage == 3, seq == 0 else { return }
      guard let age = reflectorAge(frame.receivedAt) else { continue }
      deliverFrame(frame.0, frame.1, age: age)
    }
    if split == frames.count { finishReceivedTurn() }
    finishBatch()
  }
  private(set) var packetAge: TimeInterval = 0
  private func deliverFrame(_ caller: String, _ audio: Bytes, age: TimeInterval = 0) {
    guard !skippingQueuedRadio else { return }
    if !audio.isEmpty { markSpeech(age: age) }
    terminal.caller = caller
    hasSpeech = true
    packetAge = age
    defer { packetAge = 0 }
    receive?(audio)
  }
  private func deliver(
    _ frames: [HomebrewReceiver.Speech], newStreamAt split: Int? = nil, ages: [TimeInterval] = [],
    released: UInt64 = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
  ) {
    // A replacement header may carry no audio. End the old turn even
    // when the split is at the end of the batch or the batch is empty.
    for i in frames.indices {
      if split == i { finishReceivedTurn() }
      guard !closed, stage == 3, seq == 0 else { return }
      guard let age = LiveQueue.deliveryAge(
        ages.indices.contains(i) ? ages[i] : 0, released: released, resume: audioResumeTime,
        now: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) else { continue }
      deliverFrame(frames[i].0, frames[i].1, age: age)
    }
    if split == frames.count { finishReceivedTurn() }
    finishBatch()
    if station.profile != nil && homebrew.turnClosed { openingEnded() }
  }
  private func finishBatch() {
    if station.p25 && p25EndPending && turnClosed {
      p25EndPending = false
      p25Ended?()
    }
    if hasSpeech && turnClosed {
      hasSpeech = false
      turnEnded?()
    }
    if let due =
      (station.m17
        ? m17Stream.due
        : station.p25
          ? p25Stream.due : station.fusion ? fusionStream.due : homebrew.due ?? terminalOrder.due),
      !closed, stage == 3, seq == 0
    {
      if gapTimer?.isValid == true && gapDeadline == due { return }
      gapDeadline = due
      let delay = max(0, due - ProcessInfo.processInfo.systemUptime)
      if RadioDeadline.move(gapTimer, after: delay) { return }
      let t = Timer(timeInterval: delay, repeats: false) { [weak self] fired in
        guard let self, self.gapTimer === fired else { return }
        self.gapTimer = nil
        let now = ProcessInfo.processInfo.systemUptime
        if self.terminalOrder.due != nil, let caller = self.terminal.caller {
          let frames = self.terminalOrder.drain(now)
          self.finishOrdered(frames, caller: caller, now: now)
          return
        }
        if self.station.m17 {
          let frames = self.m17Stream.drain(now)
          self.deliverM17(frames)
          return
        }
        if self.station.fusion {
          self.deliverFusion(self.fusionStream.drain(now))
        } else if self.station.p25 {
          self.deliverP25(self.p25Stream.drain(self.receiverP25, now))
        } else {
          self.deliver(self.homebrew.drain(now), newStreamAt: self.homebrew.newStreamOffset,
                       ages: self.homebrew.deliveryAges)
        }
      }
      gapTimer = t
      RunLoop.main.add(t, forMode: .common)
    } else {
      gapTimer?.invalidate()
      gapTimer = nil
    }
  }
  // Suppress repeated wake probes while a regular poll is still fresh.
  // Count sleep against the probe window even if the poll timer hasn't fired.
  private var pingSent: ContinuousClock.Instant?
  // NWProtocolIP timestamps use CLOCK_MONOTONIC_RAW. A queued reply can
  // reach the main thread after a newer poll. Keep the pending poll intact.
  private var probeStarted: UInt64 = 0
  private var serverPing = RadioDeadline.ServerPing()
  var dmrPingText: String? {
    guard station.dmr, stage == 3, !closed else { return nil }
    return serverPing.text(at: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
  }
  private func acceptDMRReply(_ receivedAt: UInt64) {
    serverPing.replied(receivedAt == 0 ? clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) : receivedAt)
    acceptPollReply()
  }
  private func acceptPollReply() {
    radioPathCheck.confirmed(outstanding: pingOutstanding)
    pingSent = nil
  }
  private func markProbe() {
    radioPathCheck.sentProbe()
    probeStarted = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
    if station.dmr { serverPing.sent(probeStarted, replacing: pingSent != nil) }
    pingSent = .now
  }
  private var pingOutstanding: Bool {
    guard let pingSent else { return false }
    return pingSent.duration(to: .now) < .seconds(RadioDeadline.freshness)
  }
  private var radioControl: ContinuousClock.Instant = .now
  private var expiredRadioControl: Bool {
    radioControl.duration(to: .now) >= .seconds(RadioDeadline.freshness)
  }
  var writable = false
  var online: (() -> Void)?
  var failed: ((String) -> Void)?
  var receive: ((Bytes) -> Void)?
  let monitorOwn: Bool
  private var receiverP25: P25 {
    monitorOwn ? P25(source: 0, group: station.p25Radio.group) : station.p25Radio
  }
  init(_ station: Station, monitorOwn: Bool = false) {
    self.station = station
    m17 = station.m17Code.map { M17(station.call, $0) }
    self.monitorOwn = station.p25 && monitorOwn
  }

  // Let the user respond to the system prompt while the socket waits.
  // Check only at failure or timeout, before rotating to another address.
  private func stopForLocalDenial(_ reason: NWPath.UnsatisfiedReason?) -> Bool {
    guard !closed, !socketReady, station.iax != nil, station.aslID == nil,
      reason == .localNetworkDenied else { return false }
    close()
    failed?("Allow Local Network access for Conduit in Settings, then tap Connect.")
    return true
  }
  #if targetEnvironment(simulator)
    func checkLocalDenial() {
      var messages = [String]()
      failed = { messages.append($0) }
      precondition(!stopForLocalDenial(nil) && !stopForLocalDenial(.notAvailable))
      precondition(!closed && messages.isEmpty)
      precondition(stopForLocalDenial(.localNetworkDenied))
      precondition(closed && !stopForLocalDenial(.localNetworkDenied))
      precondition(messages.count == 1 && messages[0].contains("Local Network"))
    }
  #endif
  func start() {
    guard !closed, !offline, socket == nil, retry == nil else { return }
    if let target = station.echoTarget {
      startEcho(target)
      return
    }
    watchPath()
    guard !awaitingPath else { return }
    if let number = station.aslID, resolvedNode == nil {
      resolveASL(number)
      return
    }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-reflectorAddresses") {
        let fixturePort: UInt16 =
          station.nxdn
          ? 41400 : station.fusion ? 42101 : station.p25 ? 41000 : station.m17 ? 17000 : station.xrf ? 30001 : 0
        if fixturePort != 0 {
          reflector = FusionDirectory.Entry(
            host: CommandLine.arguments.contains("-xrfOpening") ? "127.0.0.1" : "reflector.invalid",
            port: fixturePort, name: "Local")
        }
      }
    #endif
    if let code = station.m17Code, reflector == nil {
      guard station.valid, let entry = M17Site.find(code) else {
        failed?("Choose a listed M17 reflector and module.")
        return
      }
      reflector = FusionDirectory.Entry(host: entry.host, port: entry.port, name: entry.name)
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-m17Test")
          || CommandLine.arguments.contains("-voiceOnlyTest")
        {
          reflector = FusionDirectory.Entry(host: "127.0.0.1", port: 17000, name: "Test")
        }
      #endif
    }
    let xrf = station.xrf
    if let id = station.nxdnGroup ?? station.fusionID ?? station.p25ID ?? (xrf ? station.reflector : nil),
      reflector == nil {
      let isP25 = station.p25
      let nx = station.nxdn
      let mode = xrf ? "XRF" : nx ? "NXDN" : isP25 ? "P25" : "YSF"
      guard station.valid, lookup == nil else { return }
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-recordCheck")
          || CommandLine.arguments.contains(nx ? "-nxdnTest" : isP25 ? "-p25Test" : "-fusionTest")
        {
          reflector = FusionDirectory.Entry(
            host: "127.0.0.1", port: nx ? 41400 : isP25 ? 41000 : 42101, name: "Local test")
          start()
          return
        }
      #endif
      lookup = Task { @MainActor [weak self] in
        do {
          let entry = try await
            (xrf ? FusionDirectory.xrf : nx ? FusionDirectory.nxdn : isP25 ? FusionDirectory.p25 : FusionDirectory.shared)
            .resolve(id)
          guard let self, !self.closed, !Task.isCancelled else { return }
          self.lookup = nil
          guard let entry else {
            self.failed?((xrf ? id : mode + " " + id) + " is missing or ambiguous in the directory.")
            return
          }
          self.reflector = entry
          self.start()
        } catch {
          guard let self, !self.closed, !Task.isCancelled else { return }
          self.lookup = nil
          if let network = error as? URLError, self.directoryRetries < 2,
            [
              URLError.Code.timedOut, .networkConnectionLost, .cannotFindHost, .dnsLookupFailed,
              .cannotConnectToHost, .notConnectedToInternet,
            ].contains(network.code)
          {
            self.directoryRetries += 1
            self.scheduleRetry()
            return
          }
          self.failed?(mode + " directory unavailable. Check your connection and retry.")
        }
      }
      return
    }
    last = ProcessInfo.processInfo.systemUptime
    radioControl = .now
    speechInstant = nil
    lastSpeech = -.infinity
    poll = nil
    let port: UInt16
    if let node = resolvedNode ?? station.iax {
      guard station.valid, let n = UInt16(node.port) else {
        failed?("Check IAX Direct settings.")
        return
      }
      port = n
    } else if let reflector {
      port = reflector.port
    } else if let profile = station.profile {
      guard profile.valid, station.valid, let number = UInt16(profile.port) else {
        failed?("Check DMR network settings.")
        return
      }
      port = number
    } else {
      port = station.dmr ? 54006 : station.ref ? 20001 : 30001
    }
    let target = resolvedNode?.host ?? reflector?.host ?? station.host
    if station.aslID == nil && resolvedAddress == nil {
      alternateAvailable = false
      radioRoutes.bind(target, port: port)
      if station.valid, case .name = NWEndpoint.Host(target) {
        resolveRadioHost(target)
        return
      }
    }
    var host = NWEndpoint.Host(resolvedAddress ?? target)
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-homebrewTest")
        || CommandLine.arguments.contains("-directoryRace")
      {
        host = .ipv4(.loopback)
      }
    #endif
    let params = NWParameters.udp
    (params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.shouldCalculateReceiveTime = true
    if station.registered {
      params.requiredLocalEndpoint = .hostPort(host: .ipv4(.any), port: 4569)
    }
    let c = NWConnection(
      host: host, port: NWEndpoint.Port(rawValue: port)!,
      using: params)
    socket = c
    repeatedGreeting = false
    socketReady = false
    c.betterPathUpdateHandler = { [weak self, weak c] better in
      guard let self, let c, self.socket === c, self.socketReady else { return }
      self.pathPreference(better)
    }
    c.viabilityUpdateHandler = { [weak self, weak c] viable in
      guard let self, let c, self.socket === c, !viable, self.socketReady else { return }
      self.transportLost(routeChanged: true, reason: "Network path unavailable")
    }
    c.stateUpdateHandler = { [weak self, weak c] state in
      guard let self, let c, self.socket === c else { return }
      switch state {
      case .ready:
        guard !self.socketReady else { return }
        self.socketReady = true
        if let node = self.resolvedNode ?? self.station.iax {
          if self.station.registered {
            self.registerNode(c, node)
            return
          }
          self.beginIAX(node)
        } else {
          self.digitalSetup = .init()
          self.send(self.hello)
        }
        self.read(c)
      case .failed(.posix(.EADDRINUSE)) where self.station.registered:
        self.failed?("UDP port 4569 is already in use.")
      case .failed:
        if !self.stopForLocalDenial(c.currentPath?.unsatisfiedReason) { self.transportLost() }
      case .waiting where self.socketReady: self.transportLost(routeChanged: true)
      default: break
      }
    }
    c.start(queue: .main)
    if station.usesIAX {
      timer = RadioDeadline.after(20) { [weak self, weak c] in
        guard let self, let c, self.socket === c else { return }
        if !self.stopForLocalDenial(c.currentPath?.unsatisfiedReason) { self.transportLost() }
      }
      return
    }
    timer = Timer(timeInterval: station.profile == nil && !station.nxdn ? 3 : 5, repeats: true) {
      [weak self, weak c] _ in
      guard let self, let c, self.socket === c else { return }
      let now = ProcessInfo.processInfo.systemUptime
      let timeout: TimeInterval = self.station.m17 || self.station.nxdn ? 30 : 18
      if self.loginExpired(at: now) { return }
      if now - self.last > timeout && now - self.lastSpeech > self.speechGrace {
        self.transportLost()
      } else if self.stage == 0 && c.state == .ready {
        // A ready UDP socket doesn't mean the peer answered. Allow one
        // lost greeting before moving to an untried address on this host.
        if self.alternateAvailable && self.repeatedGreeting {
          self.transportLost()
          return
        }
        self.repeatedGreeting = true
        self.send(self.hello)
      } else if self.stage == 1 && self.station.ref {
        if let login = self.pendingDPlus, login.retries < 2, now - login.sent >= 2.5,
          now - self.last < timeout, c.state == .ready
        {
          self.pendingDPlus = (login.packet, now, login.retries + 1)
          self.send(login.packet)
        }
      } else if self.stage == 2 && self.station.dmr && self.station.profile == nil {
        // Retry only the group request on this authenticated socket. Neither
        // extend the 18 s deadline nor replay the login proof.
        let elapsed = now - self.last
        let due = elapsed >= 9 ? 2 : elapsed >= 3 ? 1 : 0
        if due > self.subscriptionRetries {
          self.subscriptionRetries = due
          self.linkEvent?("Retrying destination request")
          self.send(self.terminal.frame(0x901, self.station.subscription))
        }
      } else if self.stage == 2 && self.station.profile != nil {
        // The config ACK or a previous PONG may have been lost.
        self.probeHomebrew()
      } else if self.stage == 3 {
        guard self.switchingGroup == nil else { return }
        self.checkFreshness()
        guard self.socket === c else { return }
        // Only D-STAR retains the repeating timer after login.
        guard self.station.ref || self.station.xrf else { return }
        self.send(self.station.ref ? [3, 96, 0] : self.station.ping)
      }
    }
    if let timer { RunLoop.main.add(timer, forMode: .common) }
  }

  // Unlink while the old socket still owns its session. Never send
  // this on the replacement path, even if the destination is unchanged.
  @discardableResult
  private func unlinkDigitalSession() -> Bool {
    if (stage == 3 || (stage == 2 && station.profile != nil)) && !station.linearVoice {
      send(
        station.nxdn
          ? station.nxRadio.unlink
          : m17?.disconnect
            ?? (station.p25
              ? [0xf1] + station.call.field(10)
              : station.fusion
                ? Fusion(station.call).unlink
                : station.profile != nil
                  ? station.bye
                  : station.dmr ? terminal.frame(1) : station.ref ? [5, 0, 24, 0, 0] : station.bye))
      return true
    }
    return false
  }

  // A preference can disappear while the original connection is viable.
  // Router replacements remain necessary even if the OS withdraws a preference.
  // A brief preference is advisory. Keep a healthy radio socket
  // while iOS settles. Actual socket errors and router loss bypass this wait.
  private var preferenceTimer: Timer?
  // A better-path notification is edge-triggered. Keep it across a
  // radio burst without polling or interrupting a viable socket.
  private var preferenceAfterRelease = false
  private func cancelPreference() {
    preferenceAfterRelease = false
    preferenceTimer?.invalidate()
    preferenceTimer = nil
  }
  // UI feedback only. Keep route deferral and admission independent.
  var voiceStarted: Bool { echo?.voiceStarted ?? sendingVoice }
  private var sendingVoice: Bool { seq != 0 || iax?.transmitting == true }
  func pathPreference(_ better: Bool) {
    // A transient hint during login or a talkgroup change must not
    // discard the in-flight exchange. Staleness belongs to the online
    // socket and may still describe the previous connection during login.
    guard better, station.echoTarget == nil, socketReady,
      stage != 3 || !reportedStale, let c = socket else {
      cancelPreference()
      preferredPathChanged(better)
      return
    }
    guard preferenceTimer == nil else { return }
    if sendingVoice {
      preferenceAfterRelease = true
      return
    }
    settlePreference(on: c)
  }
  private func settlePreference(on c: NWConnection) {
    preferenceTimer = RadioDeadline.after(1) { [weak self, weak c] in
      guard let self, let c, self.socket === c else { return }
      self.preferenceTimer = nil
      if self.sendingVoice {
        self.preferenceAfterRelease = true
        return
      }
      self.preferredPathChanged(true)
    }
  }
  func preferredPathChanged(_ better: Bool) {
    if better {
      requestMove()
    } else if preferredMove {
      preferredMove = false
      recheckDeferredMove()
    }
  }
  private func recheckDeferredMove() {
    let wasBlocked = reportedStale
    checkFreshness()
    // A poll scheduled while a move blocked PTT could skip the 11 s
    // freshness check. Restore it without advancing the next packet.
    if wasBlocked && !reportedStale && poll != nil { scheduleSessionPoll() }
    if iax != nil { scheduleIAX() }
    if m17 != nil { scheduleM17Deadline() }
  }
  private func requestMove(from previous: WiFiRoute? = nil) {
    guard socketReady, !closed else { return }
    let window = moveWindow
    let recent = window.instant.map { $0.duration(to: .now) < .seconds(window.grace) } ?? false
    guard stage == 3, !sendingVoice, recent || bufferedMoveDelay > 0 else {
      betterPathAvailable()
      return
    }
    if let previous {
      if originalRouter == nil { originalRouter = previous }
    } else {
      preferredMove = true
    }
    checkFreshness()
  }
  // A preferred interface can appear while the old socket still works.
  // Give that peer the normal unkey/hangup before detaching the socket.
  func betterPathAvailable() {
    guard socketReady, !closed, !awaitingIAXAnswer else { return }
    cancelPreference()
    let graceful: Bool
    if let iax, stage == 3 {
      iax.close(ms)
      graceful = true
    } else {
      if stage == 3 && seq > 0 { finish(discardPartial: true) }
      graceful = unlinkDigitalSession()
    }
    transportLost(routeChanged: true, drainControl: graceful, reason: "Switching network paths")
  }
  private func retire(_ old: NWConnection) {
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) { old.cancel() }
  }
  // Never replay media across a transport change. Only a fresh login can unlock PTT.
  var linkEvent: ((String) -> Void)?
  func transportLost(routeChanged: Bool = false, drainControl: Bool = false, reason: String? = nil) {
    guard !closed, let old = socket else { return }
    // A path callback may run before the login timer after a stall.
    if loginExpired(at: ProcessInfo.processInfo.systemUptime) { return }
    if stage == 3 {
      linkEvent?(reason ?? (routeChanged ? "Network path changed" : "Connection interrupted"))
    }
    // Capture the reason and clocks before teardown clears the path and
    // tune state. Closing the socket must not earn stable session credit.
    retryPolicy.lost(
      at: RetryClock.now, uptime: ProcessInfo.processInfo.systemUptime,
      moving: routeChanged || defaultPathMissing || movePending || switchingGroup != nil)
    cancelPreference()
    clearSwitch()
    addressedSubscriptions = false
    // A retry reuses Link. Never count the next socket's traffic as a reply.
    parrotReport?.count("transportLost")
    parrotReport = nil
    socket = nil
    socketReady = false
    iaxDue = nil
    gapTimer?.invalidate()
    timer?.invalidate()
    if drainControl { retire(old) } else { old.cancel() }
    // The socket can outlive the directory snapshot. Ask the directory
    // again on rejoin so its cache, rather than this session, owns expiry.
    reflector = nil
    stopRegistration()
    // Numeric Direct endpoints skip DNS and never set resolvedAddress.
    // A reply pins login on those endpoints just as it does for names.
    if station.aslID == nil && stage != 3 && !offline && !routeChanged && iax?.responded == true {
      resolvedAddress = nil
      iax = nil
      failed?("IAX node replied but did not complete login.")
      return
    }
    if let address = resolvedAddress {
      resolvedAddress = nil
      if offline || routeChanged {
        radioRoutes.moved()
      } else if stage != 3 {
        // Never rotate a login that has already received a challenge.
        if station.dmr && stage != 0 {
          close()
          failed?("DMR login interrupted. Tap Connect to try again.")
          return
        }
        radioRoutes.missed(address)
      }
    }
    if station.aslID != nil {
      resolvedNode = nil
      portalToken = nil
      if stage != 3 && !offline && !routeChanged && (iax?.responded == true || tried.count >= 3) {
        iax = nil
        failed?("AllStarLink node did not complete login.")
        return
      }
      if offline || routeChanged { tried.removeAll() }
    }
    iax = nil
    // Re-sample availability before redialing. While connected the default
    // path may have been down even as this specific peer remained reachable.
    if stage == 3 { stopWatchingPath() }
    stage = 0
    pendingDPlus = nil
    seq = 0
    writable = false
    hasSpeech = false
    terminal = Terminal()
    terminalOrder = TerminalOrder()
    nxStream = NXDNStream()
    m17Stream = M17Stream()
    deliveredM17 = nil
    p25EndPending = false
    p25Stream = P25Stream()
    fusionStream = FusionStream()
    homebrew = HomebrewReceiver()
    pingSent = nil
    serverPing = RadioDeadline.ServerPing()
    watchPath()
    if offline {
      waitingForNetwork?()
      return
    }
    scheduleRetry()
  }
  private func scheduleRetry() {
    guard !closed, !offline, socket == nil, retry == nil else { return }
    guard var wait = retryPolicy.wait(at: RetryClock.now) else {
      close()
      failed?("Connection lost. Check your network and tap Connect.")
      return
    }
    let delay = Int(wait.rounded(.up))
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-repeatHandoff") && station.host == "127.0.0.1" {
        wait *= 0.01
      }
    #endif
    let due = ContinuousClock.now.advanced(by: .seconds(wait))
    retry = Task { @MainActor [weak self] in
      do { try await Task.sleep(until: due, clock: .continuous) } catch { return }
      guard !Task.isCancelled, let self, !self.closed, !self.offline else { return }
      self.retryPolicy.beganRetry()
      self.retry = nil
      self.start()
    }
    recovering?(delay)
  }

  private func read(_ c: NWConnection) {
    guard socket === c else { return }
    c.receiveMessage { [weak self, weak c] data, context, _, error in
      guard let self, let c, self.socket === c else { return }
      if error != nil {
        self.transportLost()
        return
      }
      if let data, data.count <= (self.iax == nil ? 512 : 4096) {
        let ip = context?.protocolMetadata(definition: NWProtocolIP.definition) as? NWProtocolIP.Metadata
        #if targetEnvironment(simulator)
          if let ip, ip.receiveTime > 0 { self.timestampedRadioForTest = true }
        #endif
        self.accept(Array(data), receivedAt: ip?.receiveTime ?? 0)
      }
      self.read(c)
    }
  }
  var hello: Bytes {
    if station.nxdn { return station.nxRadio.poll }
    if let m17 { return m17.connect }
    if station.p25 { return [0xf0] + station.call.field(10) }
    if station.fusion { return Fusion(station.call).poll }
    if station.profile != nil { return station.login }
    return station.dmr
      ? terminal.frame(0, station.terminal) : station.ref ? [5, 0, 24, 0, 1] : station.login
  }
  private func probeHomebrew() {
    markProbe()
    send(station.ping)
  }

  // Stop on an unanswered login proof. A delayed reply between timer ticks
  // must not advance an expired handshake or automatically repeat the proof.
  private func loginExpired(at now: TimeInterval, challenge: Bool = false) -> Bool {
    guard station.dmr, stage == 1 || stage == 2 || (stage == 0 && challenge),
      now - last >= 18 || radioControl.duration(to: .now) >= .seconds(18) else { return false }
    let reason =
      stage == 0
      ? "DMR login reply expired."
      : stage == 1
      ? "Authentication timed out."
      : station.profile != nil
        ? "DMR connection not confirmed." : "BrandMeister didn’t confirm the talkgroup."
    close()
    failed?(reason + " Tap Connect to try again.")
    return true
  }

  private func receiveStar(_ frame: Bytes, receivedAt: UInt64) {
    let previous = terminal.caller
    let id = terminal.stream
    let audio = terminal.star(frame, station)
    let numbered = audio != nil || terminal.boundary == .end
    ordered(audio, numbered ? UInt32(frame[16] & 31) : 0, previous: previous, stream: id, receivedAt: receivedAt)
  }

  private static func queuedNanoseconds(_ receivedAt: UInt64) -> UInt64 {
    guard receivedAt != 0 else { return 0 }
    let now = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
    return now >= receivedAt ? now - receivedAt : 0
  }
  private static func queueAge(_ receivedAt: UInt64) -> TimeInterval {
    Double(queuedNanoseconds(receivedAt)) / 1e9
  }
  func accept(_ b: Bytes, receivedAt: UInt64 = 0) {
    guard !closed, !offline, retry == nil else { return }
    // Parse explicit refusals before classifying late replies. Check the
    // deadline before a challenge can cause any login action.
    if let iax {
      iax.accept(b, ms, queuedMS: Int(Self.queuedNanoseconds(receivedAt) / 1_000_000),
                 beforeResume: receivedAt != 0 && receivedAt < audioResumeTime)
      scheduleIAX()
      return
    }
    // Read old headers, sequence numbers and ends so the first live
    // packet can continue the same call. Never replay a buffered prefix,
    // report an old carrier or interrupt a new local transmission.
    func mayProcessMedia() -> Bool {
      guard receivedAt != 0,
        receivedAt < audioResumeTime || Self.queuedNanoseconds(receivedAt) >= UInt64(LiveQueue.maxBacklogMS) * 1_000_000
      else { return true }
      guard seq == 0 else { return false }
      skippingQueuedRadio = true
      return true
    }
    defer {
      if skippingQueuedRadio {
        skipRadioBuffers()
        skippingQueuedRadio = false
      }
    }
    // Timestamp only positive control decisions. Media and explicit
    // refusals follow their own paths, even with a pending wake probe.
    // Matching a DMR poll identifies the reply. Preserve its queue age
    // too, so a delayed callback cannot grant a new full transmit window.
    let wasOnline = stage == 3
    var delay: TimeInterval = 0
    func timelyControl() -> Bool {
      delay = Self.queueAge(receivedAt)
      guard delay < RadioDeadline.freshness,
        radioPathCheck.allowsControl(receivedAt: receivedAt, probe: pingSent == nil ? nil : probeStarted) else {
        checkFreshness()
        return false
      }
      return true
    }
    if station.nxdn {
      let radio = station.nxRadio
      if radio.accepts(b) {
        guard timelyControl() else { return }
        if stage == 0 {
          stage = 3
          writable = radio.source != 0
        }
      } else {
        guard stage == 3, let f = radio.parse(b), mayProcessMedia() else { return }
        if f.kind == .end {
          guard seq == 0 else { return }
        } else {
          // A different station on our group can arrive after the local cue.
          // Yield before cancellation so finish() cannot send an end packet
          // over that station. Keep this first packet for the receive path.
          endDigitalBurst()
          radioActivity()
        }
        if f.kind == .end && hasSpeech && terminal.caller == String(f.source) {
          hasSpeech = false
          turnEnded?()
        }
        let output = nxStream.accept(f, ProcessInfo.processInfo.systemUptime)
        // All four NXDN words and any concealment share one datagram.
        deliver(output, released: receivedAt == 0 ? clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) : receivedAt)
        if f.kind == .end { openingEnded() }
        return
      }
    } else if let m17 {
      if b == "NACK".bytes || ([4, 10].contains(b.count) && b.starts(with: "DISC".bytes)) {
        failed?("M17 reflector declined or closed this connection.")
        return
      }
      if stage == 0 && b == "ACKN".bytes {
        guard timelyControl() else { return }
        stage = 3
        writable = true
      } else if stage == 3 && b.count == 10 && b.starts(with: "PING".bytes) {
        guard timelyControl() else { return }
        send(m17.pong)
      } else if stage == 3, var f = m17.parse(b) {
        f.receivedAt = receivedAt == 0 ? clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) : receivedAt
        guard mayProcessMedia() else { return }
        // Echo is our own voice. A delayed final packet alone cannot claim
        // a channel, but validated speech from another station takes priority.
        if seq != 0 {
          guard !m17.echo, !f.last else { return }
          endDigitalBurst()
        }
        if !f.last { radioActivity() }
        let frames = m17Stream.accept(f, ProcessInfo.processInfo.systemUptime)
        deliverM17(frames)
        return
      } else {
        return
      }
    } else if station.p25 {
      if b.count == 11 && b.first == 0xf0 {
        guard timelyControl() else { return }
        if stage == 0 {
          stage = 3
          writable = !monitorOwn
        }
      } else {
        guard stage == 3, seq == 0 else { return }
        let word = P25.Word(b)
        guard word != nil || (b.count == 17 && b.first == 128), mayProcessMedia() else { return }
        if word == nil { p25EndPending = true }
        // Notify only after the tail guard and outside the stream mutation.
        var observed = false
        let now = ProcessInfo.processInfo.systemUptime
        let output = p25Stream.accept(word, receiverP25, now, arrivedAt: now - Self.queueAge(receivedAt),
          receivedAt: receivedAt == 0 ? clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) : receivedAt) {
          observed = true
        }
        if observed { radioActivity() }
        deliverP25(output)
        return
      }
    } else if let id = station.fusionID {
      if b.count == 14 && b.starts(with: "YSFP".bytes) {
        guard timelyControl() else { return }
        if stage == 0 {
          stage = 3
          writable = true
        }
      } else {
        guard stage == 3, seq == 0, b.count == 155, b.starts(with: "YSFD".bytes), mayProcessMedia() else { return }
        guard var frame = Fusion(station.call).parse(b, echo: id == "22022") else {
          radioActivity()
          return
        }
        frame.receivedAt = receivedAt == 0 ? clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) : receivedAt
        if frame.kind == .header { radioActivity() }
        let output = fusionStream.accept(frame, ProcessInfo.processInfo.systemUptime)
        deliverFusion(output)
        return
      }
    } else if let profile = station.profile {
      if ["MSTNAK", "RPTNAK", "MSTCL"].contains(where: { b.starts(with: $0.bytes) }) {
        failed?(
          profile.network.label
            + (stage == 3
              ? " closed this session." : " declined login. Check the ID, suffix and network key."))
        return
      }
      let ack = b.count == 10 && b.starts(with: "RPTACK".bytes)
      if stage < 3 && loginExpired(at: ProcessInfo.processInfo.systemUptime, challenge: ack) { return }
      if stage < 3 && ack {
        let data = Array(b.suffix(4))
        if stage == 0 {
          stage = 1
          send(station.authenticate(data))
        } else if data != station.address {
          return
        } else if stage == 1 {
          stage = 2
          send(station.config)
        } else {
          // Proof and configuration ACKs are byte-identical. Duplicates
          // cannot confirm readiness, refresh the deadline or flood probes.
          if !pingOutstanding { probeHomebrew() }
          return
        }
      } else if (stage == 2 || stage == 3) && pingOutstanding
        && b == "MSTPONG".bytes + station.address && timelyControl()
      {
        acceptDMRReply(receivedAt)
        if stage == 2 {
          stage = 3
          writable = true
        }
      } else {
        if stage == 3, seq == 0, mayProcessMedia() {
          #if targetEnvironment(simulator)
            if skippingQueuedRadio && receivedAt < audioResumeTime && b.count == 55 && b.starts(with: "DMRD".bytes) {
              preResumeHomebrewPackets &+= 1
            }
          #endif
          let frames = homebrew.parse(b, station, age: Self.queueAge(receivedAt))
          let released = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
          if homebrew.newStreamOffset != nil || !frames.isEmpty { radioActivity() }
          deliver(frames, newStreamAt: homebrew.newStreamOffset, ages: homebrew.deliveryAges, released: released)
        }
        return
      }
    } else if station.dmr {
      guard let (type, n, body) = RewindWire.unpack(b) else {
        if station.parrot { parrotReport?.count("invalidPacket") }
        return
      }
      if station.parrot {
        parrotReport?.received(type, body, station)
        if seq != 0 && type >= 0x911 { parrotReport?.count("duringTX") }
      }
      if [1, 8, 0x929, 0x200].contains(type) {
        failed?("Master declined or ended this session.")
        return
      }
      if stage < 3 && loginExpired(
        at: ProcessInfo.processInfo.systemUptime, challenge: type == 2 && body.count == 4
      ) { return }
      if switchingGroup != nil {
        handleSwitch(type, body, receivedAt: receivedAt)
        return
      }
      switch (stage, type) {
      case (0, 2) where body.count == 4:
        stage = 1
        send(terminal.frame(3, station.proof(body)))
      case (1, 0):
        stage = 2
        subscriptionRetries = 0
        send(terminal.frame(0x901, station.subscription))
        subscribing?()
      case (2, 0x901) where body.isEmpty || body == station.subscription:
        guard timelyControl() else { return }
        addressedSubscriptions = !body.isEmpty
        stage = 3
        writable = true
      case (3, 0):
        // Login success and heartbeat replies use the same type. A late
        // or duplicate ACK cannot restore readiness without a pending poll.
        guard pingOutstanding && timelyControl() else { return }
        acceptDMRReply(receivedAt)
      case (3, _):
        guard seq == 0, mayProcessMedia() else { return }
        expireRewindTurn(at: ProcessInfo.processInfo.systemUptime)
        if station.parrot && terminalOrder.ending && type == 0x911 { terminal.endEcho() }
        let old = terminal.caller
        let audio = terminal.receive(type, n, body, station)
        if station.parrot {
          if type == 0x911 && terminal.caller != nil { parrotReport?.count("headerAccepted") }
          if audio != nil { parrotReport?.count("accepted") }
        }
        ordered(audio, n, previous: old, stream: nil, receivedAt: receivedAt)
        return
      default: return
      }
    } else if station.ref {
      if b == [5, 0, 24, 0, 0] {
        pendingDPlus = nil
        failed?("Reflector disconnected.")
        return
      }
      if stage == 0 && b == hello {
        guard timelyControl() else { return }
        stage = 1
        let login = station.dplusLogin
        pendingDPlus = (login, ProcessInfo.processInfo.systemUptime, 0)
        send(login)
      } else if stage == 1 && b.count == 8 && b.starts(with: [8, 192, 4]) {
        let response = String(decoding: b.suffix(4), as: UTF8.self)
        guard response == "OKRO" || response == "OKRW" else {
          pendingDPlus = nil
          failed?("Reflector busy or login declined.")
          return
        }
        guard timelyControl() else { return }
        pendingDPlus = nil
        writable = response == "OKRW"
        stage = 3
      } else if stage == 3 {
        if b != [3, 96, 0] {
          guard seq == 0, mayProcessMedia() else { return }
          receiveStar(b, receivedAt: receivedAt)
          return
        }
        guard timelyControl() else { return }
      } else {
        return
      }
    } else {
      guard station.xrf else { return }
      if b.count == 14 && b.prefix(10).elementsEqual(station.login.prefix(10)) {
        if b[10...12].elementsEqual("NAK".bytes) {
          failed?("XRF declined the link. Check the module and access.")
          return
        }
        guard stage == 0, b[10...12].elementsEqual("ACK".bytes) else { return }
        guard timelyControl() else { return }
        stage = 3
        writable = false
      } else {
        guard stage == 3 else { return }
        if let frame = station.dextraFrame(b) {
          guard mayProcessMedia() else { return }
          receiveStar(frame, receivedAt: receivedAt)
          return
        }
        guard b.count == 9, b.last == 0 else { return }
        guard timelyControl() else { return }
      }
    }
    // Commit the receipt and its deadlines before notifying Home. Audio
    // startup can stall or change the session from inside the callback.
    let becameOnline = !wasOnline && stage == 3
    if becameOnline { established() }
    last = ProcessInfo.processInfo.systemUptime - delay
    radioControl = .now - .seconds(delay)
    if !station.dmr { acceptPollReply() }
    // Arm only after retiring the login reply (including Homebrew PONG).
    // Publish the hold before Home or a hardware button can observe Online.
    if becameOnline {
      if digitalSetup?.slept() == true { requireDigitalConfirmation() }
      digitalSetup = nil
    }
    if reportedStale || radioPathCheck != .clear { checkFreshness() }
    if m17 != nil { scheduleM17Deadline() }
    // REWIND reaches this point only for accepted control replies.
    // Leave the original greeting timer in place throughout authentication.
    if stage == 3 && switchingGroup == nil && (station.p25 || station.fusion || station.nxdn || station.dmr) {
      if poll == nil {
        poll = .init(sent: last, policy: station.nxdn ? .nxdn : station.profile != nil ? .homebrew : .adaptive)
        scheduleSessionPoll()
      } else if poll?.answered == false {
        poll?.answered = true
        scheduleSessionPoll()
      }
    }
    if becameOnline { online?() }
  }
  private func send(_ b: Bytes) {
    guard let c = socket else { return }
    c.send(
      content: Data(b),
      completion: .contentProcessed { [weak self, weak c] err in
        if err != nil, let c, self?.socket === c { self?.transportLost() }
      })
  }
  func speak(_ payload: Bytes, final: Bool = false) {
    guard stage == 3, writable, !closed, !movePending else { return }
    if let echo {
      guard payload.count == 320 else { return }
      echo.speak(payload.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) })
      return
    }
    if let iax {
      guard payload.count == 320 else { return }
      iax.transmit(payload.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) }, ms)
      scheduleIAX()
      return
    }
    if station.nxdn {
      let radio = station.nxRadio
      guard let voice = radio.packet(.voice, seq, payload) else { return }
      if seq == 0, let header = radio.packet(.header) {
        nxStream = NXDNStream()
        send(header)
      }
      send(voice)
      seq &+= 1
      return
    }
    if let m17 {
      guard payload.count == 16 else { return }
      if seq == 0 {
        gapTimer?.invalidate()
        m17Stream = M17Stream()
        let old = stream
        repeat { stream = UInt32.random(in: 1...65535) } while stream == old
      }
      send(m17.packet(stream, seq, payload, final))
      if final { endDigitalBurst() } else { seq += 1 }
      return
    }
    if station.p25 {
      guard payload.count == 11 else { return }
      if seq == 0 {
        gapTimer?.invalidate()
        p25EndPending = false
        p25Stream = P25Stream()
      }
      send(station.p25Radio.packet(seq, payload))
      seq += 1
      return
    }
    guard payload.count == station.framesPerPacket * 9 else { return }
    if station.fusion {
      let codec = Fusion(station.call)
      if seq == 0 {
        gapTimer?.invalidate()
        fusionStream = FusionStream()
        send(codec.packet(.header, 0))
        seq = 1
      }
      send(codec.transmit(payload, Int(seq)))
      seq += 1
      return
    }
    if station.profile != nil {
      if seq == 0 {
        gapTimer?.invalidate()
        homebrew = HomebrewReceiver()
        stream = UInt32.random(in: 1...UInt32.max)
        send(station.packet(stream, 0))
        seq = 1
      }
      send(station.packet(stream, seq, payload))
      seq += 1
      return
    }
    if seq == 0 {
      gapTimer?.invalidate()
      terminalOrder = TerminalOrder()
      if station.parrot { parrotReport?.count("txStart"); terminal.beginEcho() }
      stream = UInt32.random(in: 1...65535)
      send(station.dmr ? terminal.frame(0x911, station.header) : station.dplus(stream, 0))
      seq = 1
    }
    if station.parrot { parrotReport?.count("txPackets") }
    send(station.dmr ? terminal.frame(0x920, payload) : station.dplus(stream, seq, payload))
    seq += 1
  }
  // A burst may end on release, in the final M17 payload, or when
  // NXDN/M17 yields to another caller. Resume a deferred move only once.
  private func endDigitalBurst() {
    seq = 0
    resumePreference()
  }
  private func resumePreference() {
    guard preferenceAfterRelease else { return }
    preferenceAfterRelease = false
    if !closed, let socket { settlePreference(on: socket) }
  }
  func finish(discardPartial: Bool = false) {
    if station.echoTarget != nil {
      if discardPartial { echo?.cancel() } else { echo?.finish() }
      return
    }
    if let iax {
      iax.release(ms)
      scheduleIAX()
      return
    }
    if let m17 {
      // Normal release sets the final bit on the last payload and resets seq.
      // An interruption can discard that payload. Never resend the last speech.
      if seq > 0 {
        let codec = Codec(false, m17: true)
        let silence = [Int16](repeating: 0, count: 160)
        let audio = codec.encode(silence) + codec.encode(silence)
        if audio.count == 16 { send(m17.packet(stream, seq, audio, true)) }
      }
      endDigitalBurst()
      return
    }
    if seq > 0 {
      if station.nxdn {
        if let end = station.nxRadio.packet(.end) { send(end) }
        endDigitalBurst()
        return
      }
      if station.p25 {
        send(P25.end)
        endDigitalBurst()
        return
      }
      if station.fusion {
        send(Fusion(station.call).packet(.end, Int(seq)))
        endDigitalBurst()
        return
      }
      if station.profile != nil {
        send(station.packet(stream, seq, end: true))
      } else {
        if station.parrot { parrotReport?.count("txEnd"); terminal.awaitEcho() }
        send(
          station.dmr ? terminal.frame(0x912, station.header) : station.dplus(stream, seq, end: true))
      }
      endDigitalBurst()
    }
  }
  func close() {
    closed = true
    cancelPreference()
    clearSwitch()
    echo?.close()
    echo = nil
    stopRegistration()
    resolvedNode = nil
    portalToken = nil
    stopWatchingPath()
    discardRoute()
    retry?.cancel()
    retry = nil
    writable = false
    gapTimer?.invalidate()
    timer?.invalidate()
    if let peer = iax {
      peer.close(ms)
      iax = nil
    } else {
      finish()
    }
    unlinkDigitalSession()
    let old = socket
    socket = nil
    stage = 0
    pendingDPlus = nil
    if let old { retire(old) }
  }
}
