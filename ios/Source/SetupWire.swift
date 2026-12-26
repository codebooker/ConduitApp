import CryptoKit
import Foundation
import Network

enum CopyError: Error { case invalid, closed }
struct Ticket {
  let ip: IPv4Address, port: UInt16, salt: Data, pin: Data, call: String
  let toWindows: Bool
  init(_ code: String, existing: String, toWindows: Bool = false) throws {
    self.toWindows = toWindows
    let f = code.components(separatedBy: ":")
    guard code.utf8.count < 200, f.count == 6, f[0] == (toWindows ? "CONDUIT3" : "CONDUIT2"), let addr = IPv4Address(f[1]),
      String(describing: addr) == f[1], let p = UInt16(f[2]), p >= 1024,
      f[5].wholeMatch(of: /[A-Z0-9]{3,7}/) != nil, f[5].contains(where: { $0.isNumber }),
      f[5].contains(where: { $0.isLetter }), existing.isEmpty || existing == f[5]
    else { throw CopyError.invalid }
    let a = addr.rawValue
    guard a[0] == 10 || (a[0] == 172 && (16...31).contains(a[1])) || (a[0] == 192 && a[1] == 168)
    else { throw CopyError.invalid }
    func decode(_ s: String) throws -> Data {
      guard s.wholeMatch(of: /[A-Za-z0-9_-]{43}/) != nil,
        let d = Data(
          base64Encoded: s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(
            of: "_", with: "/") + "="), d.count == 32
      else { throw CopyError.invalid }
      return d
    }
    ip = addr
    port = p
    salt = try decode(f[3])
    pin = try decode(f[4])
    call = f[5]
  }
}
final class SetupWire: Sendable {
  private let link: NWConnection
  private let ticket: Ticket
  init(_ t: Ticket) {
    ticket = t
    let params = NWParameters.tcp
    #if os(macOS) && TEST_COPY
      link = NWConnection(host: .ipv4(.loopback), port: .init(rawValue: t.port)!, using: params)
    #else
      params.requiredInterfaceType = .wifi
      link = NWConnection(host: .ipv4(t.ip), port: .init(rawValue: t.port)!, using: params)
    #endif
  }
  #if targetEnvironment(simulator)
    init(testPeer t: Ticket) {
      ticket = t
      link = NWConnection(host: .ipv4(.loopback), port: .init(rawValue: t.port)!, using: .tcp)
    }
  #endif
  func owns(_ peer: NWConnection) -> Bool { link === peer }
  func cancel() { link.cancel() }
  private func send(_ data: Data) async throws {
    try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
      link.send(
        content: data,
        completion: .contentProcessed { error in
          if let error { c.resume(throwing: error) } else { c.resume() }
        })
    }
  }
  private func read(_ n: Int) async throws -> Data {
    try await withCheckedThrowingContinuation { c in
      link.receive(minimumIncompleteLength: n, maximumLength: n) { data, _, _, _ in
        guard let data, data.count == n else {
          c.resume(throwing: CopyError.closed)
          return
        }
        c.resume(returning: Data(data))
      }
    }
  }
  init(accepted: NWConnection, ticket: Ticket) {
    link = accepted
    self.ticket = ticket
  }

  private func authenticate(_ pair: P256.KeyAgreement.PrivateKey, sender: Bool) async throws -> (String, SymmetricKey) {
    let queue = DispatchQueue(label: "Conduit.setup")
    link.start(queue: queue)
    queue.asyncAfter(deadline: .now() + 95) { [weak self] in self?.cancel() }

    let mine = pair.publicKey.derRepresentation
    try await send(Data([0, UInt8(mine.count)]) + mine)
    guard try await read(2) == Data([0, UInt8(mine.count)]) else { throw CopyError.invalid }
    let remote = try await read(mine.count)
    let host = sender && !ticket.toWindows
    guard !ticket.toWindows || sender, remote != mine, Data(SHA256.hash(data: host ? mine : remote)) == ticket.pin else {
      throw CopyError.invalid
    }
    let other = try P256.KeyAgreement.PublicKey(derRepresentation: remote)
    let shared = try pair.sharedSecretFromKeyAgreement(with: other)
    let call = ticket.call
    let domain = ticket.toWindows ? "Conduit3" : "Conduit2"
    let context = Data("\(domain)/\(call)/".utf8) + (host ? mine + remote : remote + mine)
    func derive(_ name: String) -> SymmetricKey {
      shared.hkdfDerivedSymmetricKey(
        using: SHA256.self, salt: ticket.salt, sharedInfo: context + Data(name.utf8),
        outputByteCount: 32)
    }
    try await send(derive(sender ? "sender" : "receiver").withUnsafeBytes { Data($0) })
    guard try await SymmetricKey(data: read(32)) == derive(sender ? "receiver" : "sender") else {
      throw CopyError.invalid
    }
    let digits = derive("compare").withUnsafeBytes {
      Int($0.loadUnaligned(as: UInt32.self).bigEndian) & 0x7fff_ffff
    }
    return (String(format: "%06d", digits % 1_000_000), derive("payload"))
  }

  func transmit(pair: P256.KeyAgreement.PrivateKey,
                approvedPayload: @MainActor (String) async throws -> Data) async throws {
    defer { cancel() }
    let (digits, key) = try await authenticate(pair, sender: true)
    let theirs = try await read(32)
    let ours = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
    try await send(ours)
    func aad(_ step: Int) -> Data { Data("Conduit1/\(step)/\(ticket.call)".utf8) + ours + theirs }
    func ack(_ step: Int) async throws {
      let nonce = try await read(12)
      guard try await read(4) == Data([0,0,0,16]) else { throw CopyError.invalid }
      let box = try await AES.GCM.SealedBox(combined: nonce + read(16))
      _ = try AES.GCM.open(box, using: key, authenticating: aad(step))
    }
    try await ack(0)
    let payload = try await approvedPayload(digits)
    try Task.checkCancellation()
    guard (1...4_194_304).contains(payload.count) else { throw CopyError.invalid }
    let box = try AES.GCM.seal(payload, using: key, authenticating: aad(1))
    let length = withUnsafeBytes(of: UInt32(payload.count + 16).bigEndian) { Data($0) }
    try await send(Data(box.nonce) + length + box.ciphertext + box.tag)
    try await ack(2)
  }

  func receive(compare: @escaping @MainActor (String) -> Void) async throws -> StationImport {
    defer { cancel() }
    let (digits, key) = try await authenticate(P256.KeyAgreement.PrivateKey(), sender: false)
    await compare(digits)
    let call = ticket.call
    let ours = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
    try await send(ours)
    let theirs = try await read(32)
    func aad(_ step: Int) -> Data { Data("Conduit1/\(step)/\(call)".utf8) + theirs + ours }
    func ack(_ step: Int) async throws {
      let box = try AES.GCM.seal(Data(), using: key, authenticating: aad(step))
      try await send(Data(box.nonce) + Data([0, 0, 0, 16]) + box.tag)
    }
    try await ack(0)
    let nonce = try await read(12)
    let length = try await read(4).reduce(0) { $0 * 256 + Int($1) }
    guard (17...4_194_320).contains(length) else { throw CopyError.invalid }
    let box = try await AES.GCM.SealedBox(combined: nonce + read(length))
    let payload = try AES.GCM.open(box, using: key, authenticating: aad(1))
    let copy = try StationImport(payload, call: call)
    try await ack(2)
    return copy
  }
}
