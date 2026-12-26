import Foundation
import Network

enum RadioEndpoint {
  // Android stores IPv6 as [address]:port. Network.framework takes
  // the host and port separately. Never guess a port from the last hextet.
  static func ipv6(_ host: String) -> Bool {
    guard host.utf8.count <= 39, host.wholeMatch(of: /[0-9a-fA-F:]+/) != nil,
      let ip = IPv6Address(host) else { return false }
    let bytes = ip.rawValue
    return bytes.contains { $0 != 0 } && bytes[0] != 255
      && !(bytes[0] == 254 && bytes[1] & 192 == 128)
      && !(bytes.prefix(10).allSatisfy { $0 == 0 } && bytes[10] == 255 && bytes[11] == 255)
  }
  static func splitEndpoint(_ text: String, defaultPort: String) -> (host: String, port: String)? {
    if text.hasPrefix("[") {
      guard let end = text.firstIndex(of: "]") else { return nil }
      let host = String(text[text.index(after: text.startIndex)..<end])
      let suffix = text[text.index(after: end)...]
      guard ipv6(host), suffix.isEmpty || suffix.first == ":" else { return nil }
      let port = suffix.isEmpty ? defaultPort : String(suffix.dropFirst())
      guard port.wholeMatch(of: /[1-9][0-9]{0,4}/) != nil, UInt16(port) != nil else { return nil }
      return (host, port)
    }
    let parts = text.components(separatedBy: ":")
    guard parts.count <= 2 else { return nil }
    return (parts[0], parts.count == 2 ? parts[1] : defaultPort)
  }
}

struct IAXNode: Codable {
  var number: String, host = "", port = "4569", user = "", ext = "s", context = "", password = ""
  static func splitEndpoint(_ text: String) -> (host: String, port: String)? {
    RadioEndpoint.splitEndpoint(text, defaultPort: "4569")
  }
  var endpoint: String { host.contains(":") ? "[\(host)]:\(port)" : host + ":" + port }
  var valid: Bool { validEndpoint && (1...255).contains(password.utf8.count) }
  var validEndpoint: Bool {
    number.wholeMatch(of: /[1-9][0-9]{0,6}/) != nil && host.utf8.count <= 253
      && (host.wholeMatch(of: /[a-zA-Z0-9.-]+/) != nil || RadioEndpoint.ipv6(host)) && (UInt16(port) ?? 0) > 0
      && user.wholeMatch(of: /[a-zA-Z0-9_.@-]{1,80}/) != nil
      && ext.wholeMatch(of: /[a-zA-Z0-9_.-]{1,64}/) != nil
      && context.wholeMatch(of: /[a-zA-Z0-9_.-]{0,64}/) != nil

  }
}
