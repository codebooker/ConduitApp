import Foundation

// One outbound call. Drive from a serial owner using monotonic milliseconds.
// Hand off events only after each transition has finished to avoid reentrancy.
final class EchoPeer {
  enum State { case idle, calling, online, refused, left, unanswered, expired, lost, closed }
  enum Event: Equatable {
    case sendControl(Bytes)
    case sendData(Bytes)
    case answered, heartbeat
    case freshnessChanged(Bool)
    case audio([Int16], missing: Int, ageMS: Int)
    case endBurst, ended
  }
  private(set) var state: State = .idle
  private let hello: Bytes
  private let target: String
  private let direct: Bool
  private var listenOnly: Bool
  func skipBufferedSpeech() {
    // Consume the opening and gaps without ending the active talker.
    // Keep the next sequence number so late copies cannot play on resume.
    var skipped: EchoVoice?
    queue.drain(.max) { packet, _ in skipped = packet }
    if let skipped { tailPacket = skipped }
    events.removeAll {
      if case .audio = $0 { return true }
      return false
    }
    if decoder != nil { decoder = InternetVoice() }
  }
  // Advance the sequence past audio still in the transport at resume.
  // A duplicate or a gap behind that point must not produce playback.
  func skipQueuedVoice(_ data: Bytes, at now: Int) {
    guard state == .online, now < receiveExpiry, encoder == nil, let frame = EchoVoice(data)
    else { return }
    // Resume can run before the tail timer. Retire the old sequence
    // space before consuming a different speaker's interrupted opener.
    if decoder != nil && now >= tail { endBurst() }
    if decoder == nil && now < tail + 160 && frame == tailPacket { return }
    var last: EchoVoice?
    if queue.accept(frame, at: now, direct: direct, { packet, _ in last = packet }) {
      queue.drain(.max) { packet, _ in last = packet }
      if let last { tailPacket = last }
      if decoder == nil { decoder = InternetVoice() }
      tail = now + tailMS
    }
  }
  func setListenOnly(_ value: Bool) {
    listenOnly = value
    if value { cancel() }
  }
  private var info: Bytes?
  private var queue = EchoPlayout()
  private var decoder: InternetVoice?
  private var encoder: InternetVoice?
  private var tailPacket: EchoVoice?
  private let tailMS = 320
  private var tail = 0, expires = 0, keep = 0
  private var samples = [Int16]()
  private var sequence: UInt16 = 0
  private var events = [Event]()
  // Two missing 10-second reports plus five seconds for jitter. The
  // control reports alone unlock PTT. Speech can only defer retirement.
  private var freshUntil = 0
  private var stale = false
  private var setupClock: RadioDeadline.SetupClock?
  private var confirmAfter: Int?
  var awaitingHeartbeat: Bool { confirmAfter != nil }
  func requireHeartbeat(after now: Int) {
    guard state == .online else { return }
    confirmAfter = now
    setStale(true)
  }
  private func setStale(_ value: Bool) {
    guard stale != value else { return }
    stale = value
    events.append(.freshnessChanged(value))
  }
  func mayStart(at now: Int) -> Bool { canKey && now < freshUntil }
  var canKey: Bool { !stale && state == .online && !listenOnly && decoder == nil && encoder == nil }
  var receiving: Bool { state == .online && decoder != nil }
  var transmitting: Bool { encoder != nil }
  // A keyed encoder buffers four PCM blocks before emitting a voice packet.
  private(set) var voiceStarted = false
  var betweenBursts: Bool { state == .online && decoder == nil && encoder == nil }
  private var active: Bool { state == .calling || state == .online }
  // Even the first accepted packet gets its normal 320 ms playout window.
  // A lone opener can protect speech, but cannot make a late heartbeat
  // eligible to renew the session before a second packet confirms the turn.
  private var continuing = false
  private var receiveExpiry: Int {
    decoder != nil ? max(expires, tail) : expires
  }
  var idleLeeway: Int {
    guard state == .online, decoder == nil, encoder == nil else { return 0 }
    let limit = stale ? expires : min(expires, freshUntil)
    return min(150, max(0, limit - keep))
  }
  var deadline: Int? {
    guard active else { return nil }
    return min(
      keep, receiveExpiry, state == .online && !stale ? freshUntil : Int.max,
      decoder == nil ? Int.max : tail, queue.deadline ?? Int.max)
  }
  init?(local: String, name: String, target: String, direct: Bool, listenOnly: Bool = true) {
    guard let station = EchoControl.station(local),
      let hello = EchoControl.hello(station, name: name),
      let remote = EchoControl.station(target)
    else { return nil }
    self.hello = hello
    self.target = remote
    self.direct = direct
    self.listenOnly = listenOnly
    if direct { info = Array(("oNDATA\r" + station + "\0").utf8) }
  }
  func takeEvents() -> [Event] {
    defer { events = [] }
    return events
  }
  func start(_ now: Int, hasFallback: Bool = false, setup: RadioDeadline.SetupClock = .init()) {
    guard state == .idle else { return }
    state = .calling
    setupClock = setup
    keep = now + 10000
    expires = now + (hasFallback ? 25000 : 50000)
    events.append(.sendControl(hello))
  }
  private func playback(at now: Int) -> EchoPlayout.Sink {
    { frame, missing in self.play(frame, missing, at: now) }
  }
  private func play(_ frame: EchoVoice, _ missing: Int, at now: Int) {
    guard let pcm = decoder?.decode(frame.payload, as: .gsm) else { return }
    // The TCP proxy can forward duplicate UDP packets from the peer.
    tailPacket = frame
    // Advance the GSM predictor in sequence even if waiting for a repair
    // spent the last of this packet's budget. Never play its expired PCM.
    guard now - frame.arrivedMS < LiveQueue.maxBacklogMS else { return }
    events.append(.audio(pcm, missing: missing, ageMS: now - frame.arrivedMS))
  }
  private func endBurst(drainAt now: Int? = nil) {
    guard decoder != nil else { return }
    if let now { queue.end(playback(at: now)) } else { queue = EchoPlayout() }
    decoder = nil
    continuing = false
    events.append(.endBurst)
  }
  private func retire(_ outcome: State, at now: Int? = nil) {
    guard active else { return }
    state = outcome
    cancel()
    events.removeAll { event in
      switch event {
      case .sendControl, .sendData, .answered, .heartbeat, .freshnessChanged: return true
      default: return false
      }
    }
    endBurst(drainAt: outcome == .left || outcome == .expired ? now : nil)
    events.append(.ended)
  }
  func close() {
    let goodbye = state == .online
    retire(.closed)
    if goodbye { events.insert(.sendControl(EchoControl.goodbye), at: 0) }
  }
  func failed(pending: [Bytes] = [], at now: Int? = nil) {
    guard active else { return }
    // A failed write can beat the control socket's read callback. Only a
    // complete departure can change the outcome. Never renew from this batch.
    retire(hasDeparture(pending) ? (state == .calling ? .refused : .left) : .lost, at: now)
  }
  private func hasDeparture(_ packets: [Bytes]) -> Bool {
    packets.contains { packet in
      guard let msg = EchoControl.parse(packet) else { return false }
      return msg.bye && (msg.call == nil || msg.call == target)
    }
  }
  // A goodbye can arrive between the timer's last read and socket teardown.
  // Refine the existing end event without reopening the session.
  func settleTimeout(_ pending: @autoclosure () -> [Bytes]) {
    guard state == .unanswered || state == .expired, hasDeparture(pending()) else { return }
    state = state == .unanswered ? .refused : .left
  }
  // A delayed timer or BYE must not flush an expired opener or gap
  // from the reorder queue after a long stall.
  private func discardExpiredVoice(_ now: Int) {
    if decoder != nil && now - tail >= LiveQueue.maxBacklogMS - tailMS {
      endBurst()
    }
  }
  func tick(_ now: Int) {
    discardExpiredVoice(now)
    guard active else { return }
    if now >= receiveExpiry {
      retire(state == .calling ? .unanswered : .expired, at: now)
      return
    }
    if state == .online && now >= freshUntil { setStale(true) }
    if state == .online, let packet = info {
      events.append(.sendData(packet))
      info = nil
    }
    if decoder != nil {
      if now >= tail { endBurst(drainAt: now) } else { queue.drain(now, playback(at: now)) }
    }
    if decoder == nil && now >= tail + 160 { tailPacket = nil }
    if now >= keep {
      events.append(.sendControl(hello))
      keep = now + 10000
    }
  }
  typealias Report = (bytes: Bytes, ageMS: Int)
  private func applyControl(_ packets: [Report], at now: Int) {
    discardExpiredVoice(now)
    for (packet, age) in packets where active {
      guard let msg = EchoControl.parse(packet), msg.call == nil || msg.call == target else {
        continue
      }
      if msg.bye {
        retire(state == .calling ? .refused : .left, at: now)
        return
      }
      // A late heartbeat cannot revive the session. Still honor a BYE
      // behind it in this UDP batch before tick can start proxy fallback.
      guard now < expires || (continuing && now < receiveExpiry) else { continue }
      // A delayed report may still establish reception. Only its
      // remaining lifetime can enable PTT. Never regress a newer report.
      guard age >= 0, age < 50000 else { continue }
      let arrived = now - age
      if state == .online && arrived + 25000 < freshUntil { continue }
      expires = arrived + 50000
      freshUntil = arrived + 25000
      // Preserve the session and playout while waiting. A queued report
      // or the completion of a split proxy SDES cannot release the hold.
      if let confirmAfter, arrived <= confirmAfter { continue }
      confirmAfter = nil
      if state == .online { setStale(now >= freshUntil) }
      events.append(.heartbeat)
      if state == .calling {
        state = .online
        events.append(.answered)
        // Notify Home after the answer so it can display the hold. Arm
        // before processing another SDES from the same receive batch.
        if setupClock?.slept() == true {
          requireHeartbeat(after: now)
        } else {
          setStale(now >= freshUntil)
        }
        setupClock = nil
      }
    }
  }
  func control(_ packets: [Bytes], at now: Int, audio: [Bytes] = [], verifyIdle: Bool = false,
               finalControl: () -> [Bytes] = { [] }) {
    reports(packets.map { ($0, 0) }, at: now, audio: audio.map { ($0, 0) }, verifyIdle: verifyIdle) {
      finalControl().map { ($0, 0) }
    }
  }
  func reports(_ packets: [Report], at now: Int, audio: [Report] = [], verifyIdle: Bool = false,
               finalControl: () -> [Report] = { [] }) {
    applyControl(packets, at: now)
    // A BYE can land on the separate Direct socket during the voice read.
    // Check once before accepting speech, approving PTT or changing routes.
    // Process timely heartbeats too. The same expiry check applies to both reads.
    if direct && active && (verifyIdle || !audio.isEmpty || now >= receiveExpiry) {
      applyControl(finalControl(), at: now)
    }
    guard active else { return }
    if gapDue(now) {
      receiveDue(audio.compactMap { voice($0.bytes, at: now, ageMS: $0.ageMS) }, at: now)
    } else {
      tick(now)
      for data in audio { receive(data.bytes, at: now, ageMS: data.ageMS) }
    }
  }
  private func gapDue(_ now: Int) -> Bool {
    state == .online && encoder == nil && decoder != nil && now < tail
      && now < receiveExpiry && queue.gapDue(now)
  }
  private func receiveDue(_ frames: [EchoVoice], at now: Int) {
    var remaining = frames
    if queue.repairDue(&remaining, at: now, playback(at: now)) {
      continuing = true
      tail = now + tailMS
    }
    tick(now)
    for frame in remaining { acceptVoice(frame, at: now) }
  }
  private func voice(_ data: Bytes, at now: Int, ageMS: Int) -> EchoVoice? {
    guard state == .online, encoder == nil, (0..<LiveQueue.maxBacklogMS).contains(ageMS) else { return nil }
    return EchoVoice(data, arrivedMS: now - ageMS)
  }
  func receive(_ data: Bytes, at now: Int, ageMS: Int = 0) {
    let packet = voice(data, at: now, ageMS: ageMS)
    if let frame = packet, gapDue(now) {
      receiveDue([frame], at: now)
      return
    }
    tick(now)
    if let packet { acceptVoice(packet, at: now) }
  }
  private func acceptVoice(_ frame: EchoVoice, at now: Int) {
    guard state == .online, encoder == nil else { return }
    if decoder == nil {
      guard frame != tailPacket else { return }
      decoder = InternetVoice()
    }
    if queue.accept(frame, at: now, direct: direct, playback(at: now)) {
      continuing = now < tail
      tail = now + tailMS
    }
  }
  func begin(_ now: Int) -> Bool {
    tick(now)
    guard mayStart(at: now) else { return false }
    encoder = InternetVoice()
    return true
  }
  private func emit() {
    guard let codec = encoder, let frame = EchoVoice(sequence: sequence, pcm: samples, codec: codec)
    else {
      failed()
      return
    }
    events.append(.sendData(frame.wire))
    voiceStarted = true
    sequence &+= 1
    samples.removeAll(keepingCapacity: true)
  }
  func speak(_ pcm: [Int16], at now: Int) {
    tick(now)
    guard encoder != nil, pcm.count == 160 else { return }
    samples += pcm
    if samples.count == 640 { emit() }
  }
  func finish(_ now: Int) {
    tick(now)
    if encoder != nil && !samples.isEmpty {
      samples += Array(repeating: 0, count: 640 - samples.count)
      emit()
    }
    cancel()
  }
  func cancel() {
    samples.removeAll()
    encoder = nil
    voiceStarted = false
  }
}
