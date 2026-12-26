import WatchConnectivity

// Immediate messages only. Only explicit private Parrot requests carry audio.
final class WristBridge: NSObject, WCSessionDelegate {
  private var state = WristState()
  private var started = false
  var lost: (() -> Void)?
  var slice: ((WristSlice) -> Bool)?
  var submitEcho: ((WristParrot) -> Data)?
  var fetchEcho: ((String) -> Data)?
  var fetchAudio: ((String, UInt8) -> Data)?
  var fetchPacked: ((String) -> Data)?
  var echoStatus: ((String, WristReturn.Status) -> Void)?
  func echoResponse(_ data: Data) -> Data? {
    if data.starts(with: WristPlayout.prefix) {
      guard let (token, offset) = WristReturn.parse(data, prefix: WristPlayout.prefix), offset < 180 else { return Data() }
      return fetchAudio?(token, offset) ?? Data()
    }
    if data.starts(with: WristSlice.prefix) {
      guard let part = WristSlice(data), slice?(part) == true else { return Data() }
      return WristEcho.pending
    }
    if data.starts(with: WristReturn.packed) {
      guard let (token, index) = WristReturn.parse(data, prefix: WristReturn.packed), index == 0 else { return Data() }
      return fetchPacked?(token) ?? Data()
    }
    if data.starts(with: WristReturn.prefix) {
      guard let (token, index) = WristReturn.parse(data, prefix: WristReturn.prefix),
        index <= 4 else { return Data() }
      return WristReturn.part(fetchEcho?(token) ?? Data(), index)
    }
    if data.starts(with: WristReturn.receipt) {
      if let (token, code) = WristReturn.parse(data, prefix: WristReturn.receipt),
        let status = WristReturn.Status(rawValue: code) { echoStatus?(token, status) }
      return Data()
    }
    if data.starts(with: WristEcho.fetch) {
      guard let action = WristEcho.token(data) else { return Data() }
      return fetchEcho?(action) ?? Data()
    }
    guard data.starts(with: WristEcho.submit) else { return nil }
    guard let request = WristParrot(Data(data.dropFirst(WristEcho.submit.count))) else { return Data() }
    return submitEcho?(request) ?? Data()
  }
  var parrot: ((WristParrot, @escaping (Data) -> Void) -> Void)?
  var respond: ((WristState.Request) -> Void)?

  func start() {
    guard !started, WCSession.isSupported() else { return }
    started = true
    WCSession.default.delegate = self
    WCSession.default.activate()
  }

  func share(_ value: WristState) {
    guard state.update(value), started else { return }
    let session = WCSession.default
    guard session.activationState == .activated, session.isPaired, session.isWatchAppInstalled,
      session.isReachable, let data = try? JSONEncoder().encode(state)
    else { return }
    session.sendMessageData(data, replyHandler: nil, errorHandler: { _ in })
  }

  func session(_ session: WCSession, didReceiveMessageData data: Data,
               replyHandler: @escaping (Data) -> Void) {
    if let packet = WristProbe.response(data, at: ProcessInfo.processInfo.systemUptime) {
      replyHandler(packet)
      return
    }
    if data.count == 831 && data.starts(with: Data("Conduit-test-1".utf8)) {
      replyHandler(data)
      return
    }
    DispatchQueue.main.async {
      if data.starts(with: WristPlayout.prefix) || data.starts(with: WristSlice.prefix) || data.starts(with: WristEcho.submit) || data.starts(with: WristEcho.fetch)
        || data.starts(with: WristReturn.packed) || data.starts(with: WristReturn.prefix) || data.starts(with: WristReturn.receipt) {
        guard session.isReachable, session.activationState == .activated else { replyHandler(Data()); return }
        replyHandler(self.echoResponse(data) ?? Data())
        return
      }
      if data.starts(with: WristParrot.prefix) {
        guard session.isReachable, session.activationState == .activated, let request = WristParrot(data), let parrot = self.parrot else { replyHandler(Data()); return }
        parrot(request, replyHandler)
        return
      }
      guard data.count <= 512, let request = try? JSONDecoder().decode(WristState.Request.self, from: data)
      else { replyHandler(Data()); return }
      self.respond?(request)
      replyHandler((try? JSONEncoder().encode(self.state)) ?? Data())
    }
  }
  func session(_ session: WCSession, activationDidCompleteWith state: WCSessionActivationState, error: Error?) {}
  func sessionReachabilityDidChange(_ session: WCSession) {
    if !session.isReachable { DispatchQueue.main.async { self.lost?() } }
  }
  func sessionDidBecomeInactive(_ session: WCSession) {
    DispatchQueue.main.async { self.lost?() }
  }
  func sessionDidDeactivate(_ session: WCSession) { session.activate() }
}
