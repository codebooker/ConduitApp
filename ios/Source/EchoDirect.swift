import Darwin
import Foundation

// Connected UDP sockets filter packets by both address and port. Open both
// before announcing the station. All callbacks and commands run on main.
final class EchoDirect {
  private final class Port {
    let fd: Int32
    let sourceAddress: in_addr_t
    let reader: DispatchSourceRead
    init(address: String, local: UInt16, remote: UInt16, media: Bool, ready: @escaping () -> Void) throws {
      let sock = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
      guard sock >= 0 else { throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno)) }
      var owned = false
      defer { if !owned { _ = Darwin.close(sock) } }
      var endpoint = sockaddr_in()
      endpoint.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
      endpoint.sin_family = sa_family_t(AF_INET)
      endpoint.sin_port = local.bigEndian
      func apply(_ bindLocal: Bool) -> Int32 {
        let size = socklen_t(MemoryLayout<sockaddr_in>.size)
        return withUnsafePointer(to: &endpoint) { ptr in
          ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
            bindLocal ? Darwin.bind(sock, $0, size) : Darwin.connect(sock, $0, size)
          }
        }
      }
      guard fcntl(sock, F_SETFL, O_NONBLOCK) == 0, apply(true) == 0 else {
        throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno))
      }
      endpoint.sin_port = remote.bigEndian
      guard inet_pton(AF_INET, address, &endpoint.sin_addr) == 1 else { throw URLError(.badURL) }
      guard apply(false) == 0 else { throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno)) }
      var source = sockaddr_in()
      var length = socklen_t(MemoryLayout<sockaddr_in>.size)
      let status = withUnsafeMutablePointer(to: &source) { ptr in
        ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
          Darwin.getsockname(sock, $0, &length)
        }
      }
      guard status == 0 else { throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno)) }
      var enabled: Int32 = 1
      let optionSize = socklen_t(MemoryLayout<Int32>.size)
      _ = setsockopt(sock, SOL_SOCKET, SO_TIMESTAMP, &enabled, optionSize)
      _ = setsockopt(sock, SOL_SOCKET, SO_TIMESTAMP_MONOTONIC, &enabled, optionSize)
      sourceAddress = source.sin_addr.s_addr
      fd = sock
      reader = DispatchSource.makeReadSource(fileDescriptor: sock, queue: .main)
      reader.setEventHandler(handler: ready)
      reader.setCancelHandler { _ = Darwin.close(sock) }
      owned = true
      reader.resume()
    }
    deinit { reader.cancel() }
    func send(_ data: Bytes) -> Bool {
      data.withUnsafeBytes { Darwin.send(fd, $0.baseAddress, $0.count, 0) == $0.count }
    }
    // A queued BYE or refusal takes precedence over a later socket error.
    // At retirement there is no next reader callback. Match the two
    // batches allowed at PTT, without increasing the normal read budget.
    func retirementReports() -> [EchoPeer.Report] {
      let first = reports()
      guard !first.failed, !first.drained else { return first.packets }
      return first.packets + reports().packets
    }
    func emptyAfterBatch() -> Bool {
      var byte: UInt8 = 0
      return Darwin.recv(fd, &byte, 1, MSG_PEEK) < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)
    }
    func read(cutoff: UInt64? = nil, skip: ((Bytes) -> Void)? = nil)
      -> (packets: [EchoPeer.Report], failed: Bool, drained: Bool) {
      batch(media: true, cutoff: cutoff, skip: skip)
    }
    private var controlCutoff: UInt64?
    func markReturn() {
      controlCutoff = emptyAfterBatch() ? nil : mach_absolute_time()
    }
    func reports() -> (packets: [EchoPeer.Report], failed: Bool, drained: Bool) {
      let result = batch(media: false)
      if result.drained { controlCutoff = nil }
      return result
    }
    private func batch(media: Bool, cutoff: UInt64? = nil, skip: ((Bytes) -> Void)? = nil)
      -> (packets: [EchoPeer.Report], failed: Bool, drained: Bool) {
      var result = [EchoPeer.Report]()
      var buffer = Bytes(repeating: 0, count: 4097)
      var drained = false
      for _ in 0..<32 {
        var age: Int32 = 0
        var arrival: UInt64 = 0
        let n = buffer.withUnsafeMutableBytes {
          echo_read_datagram(fd, $0.baseAddress, $0.count, &age, &arrival)
        }
        if n < 0 {
          if errno == EAGAIN || errno == EWOULDBLOCK { drained = true; break }
          if errno == EINTR { continue }
          return (result, true, false)
        }
        guard n > 0 && n <= 4096 else { continue }
        // Control must still see delayed BYE and refusal packets. Old
        // media must not restart a speaker or extend the busy channel.
        if media && Int(age) >= LiveQueue.maxBacklogMS { continue }
        let bytes = Array(buffer.prefix(n))
        if let cutoff, arrival <= cutoff, let skip {
          // Missing timestamps are zero. Keep discarding until the socket
          // drains on systems without monotonic receive timestamps.
          skip(bytes)
        } else {
          // Still parse old datagrams for BYE. If timestamps are missing,
          // withhold positive confirmation until this queue drains.
          if !media, let controlCutoff, arrival <= controlCutoff { age = 50000 }
          result.append((bytes, Int(age)))
        }
      }
      #if targetEnvironment(simulator)
        if !result.isEmpty && CommandLine.arguments.contains("-failAfterControl") {
          return (result, true, false)
        }
      #endif
      return (result, false, drained)
    }
  }
  private let peer: EchoPeer
  private var proxy: EchoProxy?
  private var proxyReturn: ContinuousClock.Instant?
  private func markControlBoundary() {
    control?.markReturn()
    if proxy != nil { proxyReturn = .now }
  }
  func pathRestored() {
    markControlBoundary()
    peer.requireHeartbeat(after: now)
    pump()
  }
  func tunnel(_ proxy: EchoProxy, address: String) throws {
    try proxy.select(address)
    self.proxy = proxy
    proxy.media = { [weak self] control, data, arrived in
      guard let self else { return }
      let age = Int(arrived.duration(to: .now) / .milliseconds(1))
      if control {
        // The proxy records the first byte, including across partial reads.
        let beforeReturn = self.proxyReturn.map { arrived <= $0 } ?? false
        self.peer.reports([(data, beforeReturn ? 50000 : age)], at: self.now)
      } else {
        self.peer.receive(data, at: self.now, ageMS: age)
      }
      self.pump()
    }
    proxy.skippedVoice = { [weak self] packet in
      guard let self else { return }
      self.peer.skipQueuedVoice(packet, at: self.now)
      self.pump()
    }
    proxy.lost = { [weak self] in
      self?.peer.failed()
      self?.pump()
    }
    try checkStation()
    peer.start(now)
    pump()
  }
  #if targetEnvironment(simulator)
    var failLoopbackWrite: ((Bool) -> Bool)?
  #endif
  private func send(_ ctrl: Bool, _ bytes: Bytes) -> Bool {
    if let proxy { return proxy.send(ctrl, bytes) }
    #if targetEnvironment(simulator)
      if ctrl && peer.state == .calling && CommandLine.arguments.contains("-failDirectSend") {
        return false
      }
    #endif
    let sent = (ctrl ? control : audio)?.send(bytes) == true
    #if targetEnvironment(simulator)
      if sent && failLoopbackWrite?(ctrl) == true { return false }
    #endif
    return sent
  }
  private var audio: Port?
  var mediaSource: in_addr_t? { audio?.sourceAddress }
  private var control: Port?
  private let timer = DispatchSource.makeTimerSource(queue: .main)
  private var scheduled: Int?
  private var scheduledLeeway = 0
  // Transport deadlines must age during sleep even when the main queue
  // and its DispatchSourceTimer are suspended.
  private var origin = ContinuousClock.now
  private var now: Int { Int(origin.duration(to: .now) / .milliseconds(1)) }
  #if targetEnvironment(simulator)
    func simulateSleep(_ seconds: Int) {
      precondition(CommandLine.arguments.contains("-echoWake"))
      origin = origin.advanced(by: .seconds(-seconds))
    }
  #endif
  // The absolute peer deadline can be unchanged while the remaining
  // dispatch delay has shrunk. Re-arm once on wake, never per audio frame.
  @discardableResult func wake() -> Bool {
    rearmDeadline = true
    return processPending()
  }
  private var rearmDeadline = false
  private var pumping = false
  var event: ((EchoPeer.Event) -> Void)?
  // Opening UDP ports or configuring the tunnel can straddle suspension.
  // Only the first probe uses the directory deadline. Live calls use SDES.
  private let stationDeadline: ContinuousClock.Instant?
  private func checkStation() throws {
    if let stationDeadline, ContinuousClock.now >= stationDeadline { throw EchoError.timeout }
  }
  init(peer: EchoPeer, stationDeadline: ContinuousClock.Instant? = nil) {
    self.stationDeadline = stationDeadline
    self.peer = peer
    timer.setEventHandler { [weak self] in
      guard let self, self.scheduled != nil else { return }
      self.scheduled = nil
      self.processPending()
    }
    timer.activate()
  }
  func open(address: String, local: UInt16 = 5198, remote: UInt16 = 5198, fallback: Bool = false,
    loginSource: in_addr_t? = nil
  )
    throws
  {
    guard peer.state == .idle, local < 65535, remote < 65535 else { throw URLError(.badURL) }
    let media = try Port(address: address, local: local, remote: remote, media: true) { [weak self] in
      self?.processPending()
    }
    let signaling = try Port(address: address, local: local + 1, remote: remote + 1, media: false) { [weak self] in
      self?.processPending()
    }
    // A route change between connects can leave a working control path
    // and an unreachable voice port. Reject the pair before sending SDES.
    var source = signaling.sourceAddress
    #if targetEnvironment(simulator)
      if address == "127.0.0.1" && CommandLine.arguments.contains("-splitEchoRoute") {
        source ^= 1
      }
    #endif
    guard source != 0, source == media.sourceAddress else { throw URLError(.networkConnectionLost) }
    // Both sockets can move together after sign-in. If Network provided an
    // IPv4 source, verify it before publishing either port or sending SDES.
    if let loginSource, source != loginSource { throw URLError(.networkConnectionLost) }
    try checkStation()
    control = signaling
    audio = media
    peer.start(now, hasFallback: fallback)
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-fastProbe") && fallback {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { [weak self] in
          guard let self, self.peer.state == .calling else { return }
          self.processPending()
          if self.peer.state == .calling {
            self.peer.tick(self.now + 25001)
            self.pump()
          }
        }
      }
    #endif
    pump()
  }
  // A new talker or BYE may already be queued when the user confirms.
  func idleForRouteSwitch() -> Bool {
    processPending(verifyIdle: true) && peer.betweenBursts
  }
  func checkDeparture() {
    guard let control else { return }
    peer.reports(control.retirementReports(), at: now)
    pump()
  }
  // A touch can outrun the UDP dispatch source. Process queued BYE and
  // speech first. A full batch is inconclusive, so yield to the socket
  // handlers instead of looping on the main thread.
  func checkPress() -> Bool {
    rearmDeadline = true
    return processPending(verifyIdle: true) && peer.mayStart(at: now)
  }
  @discardableResult func processPending(verifyIdle: Bool = false) -> Bool {
    if let proxy {
      peer.tick(now)
      pump()
      return self.proxy === proxy && proxy.drained
    }
    guard let control, let audio else { return false }
    let batch = control.reports()
    var drained = batch.drained
    if batch.failed {
      peer.reports(batch.packets, at: now)
      peer.failed()
    } else if peer.state == .online || peer.state == .calling {
      let voice: (packets: [EchoPeer.Report], failed: Bool, drained: Bool)
      if let cutoff = interruptedThrough {
        let stamp = now
        voice = audio.read(cutoff: cutoff) { [peer] in peer.skipQueuedVoice($0, at: stamp) }
        if voice.drained || !voice.packets.isEmpty || audio.emptyAfterBatch() { interruptedThrough = nil }
      } else {
        voice = audio.read()
      }
      drained = drained && voice.drained
      var failed = voice.failed
      peer.reports(batch.packets, at: now, audio: voice.packets, verifyIdle: verifyIdle) {
        let final = control.reports()
        drained = drained && final.drained
        failed = failed || final.failed
        return final.packets
      }
      if failed { peer.failed() }
    }
    pump()
    return drained
  }
  private func writeFailed() {
    guard peer.state == .calling || peer.state == .online else { return }
    // Read at most two nonblocking batches on Direct. Proxy owns its TCP reader.
    peer.failed(pending: control?.retirementReports().map { $0.bytes } ?? [], at: now)
  }
  private func pump() {
    guard !pumping else { return }
    pumping = true
    defer { pumping = false }
    while true {
      let batch = peer.takeEvents()
      if batch.isEmpty { break }
      for item in batch {
        switch item {
        case .answered:
          guard peer.state == .online else { continue }
          // Also exclude buffered UDP and a partially read proxy report.
          if peer.awaitingHeartbeat { markControlBoundary() }
          event?(item)
        case .sendControl(let bytes):
          if !send(true, bytes) { writeFailed() }
        case .sendData(let bytes):
          if peer.state == .online && !send(false, bytes) { writeFailed() }
        case .endBurst:
          // A transport loss discards stale audio, but the delivered part
          // of the call still needs its boundary before recovery or failure.
          if peer.state != .closed { event?(item) }
        case .ended:
          if let control { peer.settleTimeout(control.retirementReports().map { $0.bytes }) }
          audio = nil
          control = nil
          proxy?.lost = nil
          proxy?.media = nil
          proxy?.skippedVoice = nil
          proxy = nil
          event?(item)
        default:
          if peer.state != .lost && peer.state != .closed { event?(item) }
        }
      }
    }
    let due = peer.deadline
    let leeway = peer.idleLeeway
    guard rearmDeadline || due != scheduled || leeway != scheduledLeeway else { return }
    rearmDeadline = false
    scheduledLeeway = leeway
    scheduled = due
    if let due {
      timer.schedule(
        deadline: .now() + .milliseconds(max(1, due - now)),
        leeway: .milliseconds(leeway))
    } else {
      timer.schedule(deadline: .distantFuture)
    }
  }
  // A press may arrive before the scheduled freshness callback on resume.
  private var proxyDrained: Bool { proxy?.drained ?? true }
  var canKey: Bool { peer.transmitting || (proxyDrained && peer.mayStart(at: now)) }
  func begin() -> Bool {
    // Another receive callback can run between the touch and first PCM.
    guard proxyDrained else { return false }
    let ok = peer.begin(now)
    pump()
    return ok && peer.transmitting
  }
  func speak(_ pcm: [Int16]) {
    peer.speak(pcm, at: now)
    pump()
  }
  func finish() {
    peer.finish(now)
    pump()
  }
  // Only overflow from the first bounded read needs the resume cutoff.
  // A later batch can contain both sides of the resume boundary.
  private var interruptedThrough: UInt64?
  private func skipVoiceBatch(_ packets: [Bytes], drained: Bool) {
    interruptedThrough = !drained && audio?.emptyAfterBatch() == false ? mach_absolute_time() : nil
    let stamp = now
    for packet in packets { peer.skipQueuedVoice(packet, at: stamp) }
  }
  func skipBufferedSpeech() {
    peer.skipBufferedSpeech()
    proxy?.markAudioResume()
    // Read only the media socket. Leave BYE and directory decisions on
    // their normal paths and keep the main queue work bounded per callback.
    if let audio {
      let batch = audio.read()
      skipVoiceBatch(batch.packets.map { $0.bytes }, drained: batch.drained)
      if batch.failed { writeFailed() }
    }
    pump()
  }
  func cancel() { peer.cancel() }
  func close() {
    peer.close()
    pump()
  }
  deinit { timer.cancel() }
}
