import Foundation
import Network

struct EchoAccount: Codable, Equatable {
  enum Route: String, Codable, CaseIterable {
    case direct = "Direct"
    case auto = "Automatic"
    case proxy = "Proxy"
  }
  var password: String
  var route: Route = .direct
  var host = ""
  var port: UInt16 = 8100
  var token = ""
  static func printable(_ value: String, _ max: Int) -> Bool {
    (1...max).contains(value.utf8.count) && value.utf8.allSatisfy { 32...126 ~= $0 }
  }
  var valid: Bool {
    guard Self.printable(password, 128) else { return false }
    if route == .direct { return host.isEmpty && token.isEmpty }
    guard !host.isEmpty, port > 0, Self.printable(token, 255), host.utf8.count <= 253 else {
      return false
    }
    if IPv6Address(host) != nil && !host.contains("%") { return true }
    return host.split(separator: ".", omittingEmptySubsequences: false).allSatisfy {
      $0.wholeMatch(of: /[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?/) != nil
    }
  }
}

extension EchoAccount {
  static func imported(_ bytes: [UInt8]) -> Self? {
    guard bytes.count >= 6, bytes[0] <= 2 else { return nil }
    let hostLength = Int(bytes[1]) * 256 + Int(bytes[2])
    let cursor = 3 + hostLength
    guard cursor + 2 <= bytes.count,
      let endpoint = String(bytes: bytes[3..<cursor], encoding: .ascii)
    else { return nil }
    let end = cursor + 1 + Int(bytes[cursor])
    guard end < bytes.count, end + 1 + Int(bytes[end]) == bytes.count,
      let password = String(bytes: bytes[(cursor + 1)..<end], encoding: .ascii),
      let token = String(bytes: bytes.dropFirst(end + 1), encoding: .ascii)
    else { return nil }
    var account = Self(
      password: password, route: [.direct, .auto, .proxy][Int(bytes[0])], token: token)
    if endpoint.hasPrefix("[") {
      guard let close = endpoint.firstIndex(of: "]") else { return nil }
      account.host = String(endpoint.dropFirst().prefix(while: { $0 != "]" }))
      guard IPv6Address(account.host) != nil else { return nil }
      let rest = endpoint[endpoint.index(after: close)...]
      if !rest.isEmpty {
        guard rest.first == ":", let number = UInt16(rest.dropFirst()) else { return nil }
        account.port = number
      }
    } else {
      let parts = endpoint.split(separator: ":", omittingEmptySubsequences: false)
      guard parts.count <= 2 else { return nil }
      account.host = String(parts.first ?? "")
      if parts.count == 2 {
        guard let number = UInt16(parts[1]) else { return nil }
        account.port = number
      }
    }
    guard account.route != .direct || endpoint.isEmpty else { return nil }
    return account.valid ? account : nil
  }
}
