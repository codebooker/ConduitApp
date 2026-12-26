import SwiftUI
import CryptoKit
import Network
import LocalAuthentication
import CoreImage.CIFilterBuiltins

@MainActor final class SendSetup: ObservableObject {
  enum Step { case home, confirm, unlocking, waiting, code(UIImage), compare(String), sending, sent, failed }
  @Published private(set) var step = Step.home
  private var auth: LAContext?
  private var listener: NWListener?
  private var channel: SetupWire?
  private var timer: Task<Void, Never>?
  private var approval: CheckedContinuation<Void, Error>?

  func reset(_ next: Step = .home) {
    timer?.cancel()
    auth?.invalidate()
    auth = nil
    listener?.cancel()
    listener = nil
    channel?.cancel()
    channel = nil
    approval?.resume(throwing: CopyError.closed)
    approval = nil
    step = next
  }

  func confirm() { reset(.confirm) }
  func approve() {
    guard case .compare = step, UIApplication.shared.applicationState == .active else { return }
    step = .sending
    approval?.resume()
    approval = nil
  }

  private func expire(after seconds: Int) {
    timer?.cancel()
    timer = Task { [weak self] in
      do { try await Task.sleep(for: .seconds(seconds)) } catch { return }
      self?.reset(.failed)
    }
  }

  private static func address() throws -> IPv4Address {
    var list: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&list) == 0, let list else { throw CopyError.closed }
    defer { freeifaddrs(list) }
    for p in sequence(first: list, next: { $0.pointee.ifa_next }) {
      guard String(cString: p.pointee.ifa_name) == "en0",
        let a = p.pointee.ifa_addr, a.pointee.sa_family == AF_INET else { continue }
      let ip = a.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
      if let address = IPv4Address(withUnsafeBytes(of: ip) { Data($0) }) { return address }
    }
    throw CopyError.closed
  }

  func unlock(call: String, windows: Ticket? = nil, export: @escaping @MainActor () throws -> Data) async {
    guard case .confirm = step else { return }
    let context = LAContext()
    auth = context
    step = .unlocking
    do {
      let ok = try await context.evaluatePolicy(.deviceOwnerAuthentication,
        localizedReason: windows != nil ? "Send your setup and selected logins to your computer." : "Copy your Conduit setup and saved logins to your other device.")
      guard auth === context else { return }
      guard ok else { throw CopyError.closed }
      if let windows {
        guard windows.toWindows, windows.call == call else { throw CopyError.invalid }
        step = .waiting
        expire(after: 85)
        let wire = SetupWire(windows)
        channel = wire
        try await transmit(wire, pair: P256.KeyAgreement.PrivateKey(), export: export)
        return
      }
      let address = try Self.address()
      let params = NWParameters.tcp
      params.requiredInterfaceType = .wifi
      params.requiredLocalEndpoint = .hostPort(host: .ipv4(address), port: .any)
      try listen(NWListener(using: params), address: address, call: call, export: export)
    } catch { if auth === context { reset(.failed) } }
  }

  #if targetEnvironment(simulator)
  private var testTicket: URL?
  func test(_ url: URL, export: @escaping @MainActor () throws -> Data) throws {
    let params = NWParameters.tcp
    params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
    testTicket = url
    try listen(NWListener(using: params), address: IPv4Address("192.168.1.2")!, call: "N0ABC", export: export)
  }
  #endif

  private func transmit(_ wire: SetupWire, pair: P256.KeyAgreement.PrivateKey,
                        export: @escaping @MainActor () throws -> Data) async throws {
    try await wire.transmit(pair: pair) { digits in
      guard self.channel === wire else { throw CopyError.closed }
      try await withCheckedThrowingContinuation { continuation in
        self.approval = continuation
        self.step = .compare(digits)
      }
      guard self.channel === wire, UIApplication.shared.applicationState == .active
      else { throw CopyError.closed }
      return try export()
    }
    if channel === wire { reset(.sent) }
  }

  private func listen(_ server: NWListener, address: IPv4Address, call: String,
                      export: @escaping @MainActor () throws -> Data) throws {
    step = .waiting
    listener = server
    expire(after: 120)
    let pair = P256.KeyAgreement.PrivateKey()
    let salt = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
    server.stateUpdateHandler = { [weak self, weak server] state in
      Task { @MainActor in
        guard let self, let server, self.listener === server else { return }
        switch state {
        case .ready:
          guard let port = server.port else { self.reset(.failed); return }
          do {
            let code = try Self.code(address, port.rawValue, pair, salt, call)
            let filter = CIFilter.qrCodeGenerator()
            filter.message = Data(code.utf8)
            guard let image = filter.outputImage,
              let cg = CIContext().createCGImage(image, from: image.extent)
            else { throw CopyError.invalid }
            self.step = .code(UIImage(cgImage: cg))
            #if targetEnvironment(simulator)
            if let file = self.testTicket { try Data(code.utf8).write(to: file, options: .atomic) }
            #endif
          } catch { self.reset(.failed) }
        case .failed: self.reset(.failed)
        default: break
        }
      }
    }
    server.newConnectionHandler = { [weak self, weak server] peer in
      Task { @MainActor in
        guard let self, let server, self.listener === server, case .code = self.step,
          let port = server.port, UIApplication.shared.applicationState == .active
        else { peer.cancel(); return }
        self.listener = nil
        server.cancel()
        self.step = .waiting
        self.expire(after: 85)
        do {
          let code = try Self.code(address, port.rawValue, pair, salt, call)
          let wire = SetupWire(accepted: peer, ticket: try Ticket(code, existing: call))
          self.channel = wire
          try await self.transmit(wire, pair: pair, export: export)
        } catch {
          peer.cancel()
          if self.channel != nil && self.channel?.owns(peer) == true { self.reset(.failed) }
        }
      }
    }
    server.start(queue: .main)
  }

  static func code(_ ip: IPv4Address, _ port: UInt16, _ pair: P256.KeyAgreement.PrivateKey,
                   _ salt: Data, _ call: String) throws -> String {
    func encode(_ d: Data) -> String {
      d.base64EncodedString().replacingOccurrences(of: "+", with: "-")
        .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
    let pin = Data(SHA256.hash(data: pair.publicKey.derRepresentation))
    let value = "CONDUIT2:\(ip):\(port):\(encode(salt)):\(encode(pin)):\(call)"
    _ = try Ticket(value, existing: call)
    return value
  }
}
