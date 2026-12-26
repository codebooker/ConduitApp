import Network

// Compare only like address families. A missing gateway list, reordered
// entries or dual-stack setup settling does not establish a router change.
struct WiFiRoute {
  enum Family { case ipv4, ipv6 }

  static func family(of endpoint: NWEndpoint?) -> Family? {
    guard case .hostPort(let host, _)? = endpoint else { return nil }
    switch host {
    case .ipv4: return .ipv4
    case .ipv6: return .ipv6
    default: return nil
    }
  }

  private var v4 = Set<IPv4Address>()
  private var v6 = Set<IPv6Address>()

  func hasGateway(for family: Family?) -> Bool {
    (family != .ipv6 && !v4.isEmpty) || (family != .ipv4 && !v6.isEmpty)
  }

  // Compare against the socket's original router, even after a cellular hop.
  // Unknown means no family has usable gateway data in both snapshots.
  func matches(_ other: Self, family: Family? = nil) -> Bool? {
    let four = family != .ipv6 && !v4.isEmpty && !other.v4.isEmpty
    let six = family != .ipv4 && !v6.isEmpty && !other.v6.isEmpty
    guard four || six else { return nil }
    return !(four && v4.isDisjoint(with: other.v4) || six && v6.isDisjoint(with: other.v6))
  }

  mutating func moved(_ available: Bool, _ kind: NWInterface.InterfaceType?,
                      _ gateways: [NWEndpoint], family: Family? = nil, original: Self? = nil) -> Bool {
    guard available, kind == nil || kind == .wifi else {
      self = WiFiRoute()
      return false
    }
    guard kind == .wifi else { return false }
    var a = Set<IPv4Address>(), b = Set<IPv6Address>()
    for case .hostPort(let host, _) in gateways {
      switch host {
      // Unspecified addresses contain no router identity. Ignore them
      // even in a mixed list so they cannot mask a real replacement.
      case .ipv4(let ip) where ip.rawValue.contains(where: { $0 != 0 }): a.insert(ip)
      case .ipv6(let ip) where ip.rawValue.contains(where: { $0 != 0 }): b.insert(ip)
      default: break
      }
    }
    // Once the socket is established, a change in the other family
    // alone cannot displace it. Preserve its baseline on partial updates.
    let changed = (family != .ipv6 && !a.isEmpty && !v4.isEmpty && a.isDisjoint(with: v4))
      || (family != .ipv4 && !b.isEmpty && !v6.isEmpty && b.isDisjoint(with: v6))
    // A -> A+B -> B is a replacement. An overlap does not establish
    // that the original socket ever used the newly advertised router.
    func baseline<T>(_ old: Set<T>, _ next: Set<T>, _ origin: Set<T>?) -> Set<T> {
      // During speech the original socket still owns the call. Check its
      // router before narrowing the list against any intermediate path.
      if let origin, !origin.isDisjoint(with: next) { return origin.intersection(next) }
      if changed { return next }
      if next.isEmpty { return old }
      let shared = old.intersection(next)
      return shared.isEmpty ? next : shared
    }
    v4 = baseline(v4, a, family == .ipv6 ? nil : original?.v4)
    v6 = baseline(v6, b, family == .ipv4 ? nil : original?.v6)
    return changed
  }

  #if targetEnvironment(simulator)
    static var unspecified: [NWEndpoint] {
      [.hostPort(host: "0.0.0.0", port: .any), .hostPort(host: "::", port: .any)]
    }
    static func fixture(_ n: Int) -> [NWEndpoint] {
      [.hostPort(host: .ipv4(IPv4Address("192.0.2.\(n)")!), port: .any),
       .hostPort(host: .ipv6(IPv6Address("2001:db8::\(n)")!), port: .any)]
    }
  #endif
}
