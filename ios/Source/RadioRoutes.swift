import Darwin
import Foundation

// An operator-supplied Direct hostname can legitimately resolve to LAN
// addresses. Only consider the latest system results for this exact host.
struct RadioRoutes {
  private var endpoint: String?
  mutating func bind(_ host: String, port: UInt16) {
    let key = "\(host.lowercased()):\(port)"
    guard endpoint != key else { return }
    endpoint = key
    preferred = nil
    silent.removeAll()
  }
  private var preferred: String?
  private var silent = [String]()
  mutating func answered(_ address: String) {
    preferred = address
    silent.removeAll()
  }
  mutating func missed(_ address: String) {
    if preferred == address { preferred = nil }
    silent.removeAll { $0 == address }
    silent.append(address)
    if silent.count > 7 { silent.removeFirst() }
  }
  mutating func moved() { silent.removeAll() }

  func hasAlternate(_ addresses: [String], after selected: String) -> Bool {
    addresses.contains { $0 != selected && !silent.contains($0) }
  }
  func select(_ addresses: [String]) -> String? {
    if let preferred, addresses.contains(preferred) { return preferred }
    let fresh = addresses.filter { !silent.contains($0) }
    if let last = silent.last,
      let other = fresh.first(where: { $0.contains(":") != last.contains(":") })
    {
      return other
    }
    return fresh.first ?? silent.first(where: addresses.contains)
  }

  // Blocking resolver work runs off the main queue. Preserve scoped IPv6
  // addresses and the system's initial choice of address family.
  static func resolve(_ host: String, tcp: Bool = false) -> [String] {
    var hints = addrinfo()
    hints.ai_family = AF_UNSPEC
    hints.ai_socktype = tcp ? SOCK_STREAM : SOCK_DGRAM
    hints.ai_protocol = tcp ? IPPROTO_TCP : IPPROTO_UDP
    var head: UnsafeMutablePointer<addrinfo>?
    guard getaddrinfo(host, nil, &hints, &head) == 0, let first = head else { return [] }
    defer { freeaddrinfo(first) }
    var result = [String]()
    var cursor = head
    while let record = cursor?.pointee {
      cursor = record.ai_next
      guard record.ai_family == AF_INET || record.ai_family == AF_INET6 else { continue }
      var name = [CChar](repeating: 0, count: Int(NI_MAXHOST))
      guard
        getnameinfo(
          record.ai_addr, record.ai_addrlen, &name, socklen_t(name.count), nil, 0, NI_NUMERICHOST)
          == 0
      else { continue }
      let address = String(cString: name)
      if !result.contains(address) { result.append(address) }
    }
    return result
  }
}
