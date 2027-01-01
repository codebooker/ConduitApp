import Foundation
import Security

enum RadioNetwork: String, CaseIterable, Identifiable, Codable {
  case bm, bmDirect, tgif, freedmr, systemx, adn, ref, ysf, p25, nxdn, m17, iax, asl, node, echo
  var id: String { rawValue }
  var label: String {
    switch self {
    case .bm: return "BrandMeister DMR"
    case .bmDirect: return "BrandMeister Direct"
    case .echo: return "EchoLink"
    case .node: return "AllStarLink · Node"
    case .asl: return "AllStarLink · WT"
    case .iax: return "IAX Direct"
    case .m17: return "M17"
    case .nxdn: return "NXDN"
    case .p25: return "P25"
    case .ysf: return "System Fusion · YSF"
    case .ref: return "D-STAR REF / XRF"
    case .tgif: return "TGIF"
    case .freedmr: return "FreeDMR"
    case .systemx: return "System X"
    case .adn: return "ADN"
    }
  }
  var homebrew: Bool {
    self != .echo && self != .node && self != .asl && self != .iax && self != .m17 && self != .nxdn
      && self != .p25
      && self != .ysf
      && self != .ref
      && self != .bm && self != .bmDirect
  }
  static let tags: [Int: RadioNetwork] = [
    0: .bm, 1: .bmDirect, 2: .tgif, 3: .freedmr, 4: .systemx, 5: .adn,
  ]
  var defaultHost: String {
    switch self {
    case .tgif: return "tgif.network"
    case .freedmr: return "usasoutheast.net"
    case .systemx: return "dmr.freestar.network"
    default: return ""
    }
  }
}
struct DMRProfile {
  let network: RadioNetwork
  var server: String
  var port: String
  var suffix: String
  var key: String
  var endpoint: String { server.contains(":") ? "[\(server)]:\(port)" : server + ":" + port }
  var valid: Bool {
    guard network.homebrew, !key.isEmpty, key.utf8.count <= 1024,
      suffix.wholeMatch(of: /[0-9]{2}/) != nil,
      let n = UInt16(port), n > 0, String(n) == port,
      !server.isEmpty, server.count <= 253,
      RadioEndpoint.ipv6(server) || server.split(separator: ".", omittingEmptySubsequences: false).allSatisfy({
        !$0.isEmpty && $0.count <= 63 && $0.first != "-" && $0.last != "-"
          && $0.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-") }
      })
    else { return false }
    return network != .tgif || (server == network.defaultHost && n == 62031)
  }
}
struct Favorite: Codable, Identifiable, Equatable {
  let code: String
  var name: String
  var service: RadioNetwork?
  var network: RadioNetwork { service ?? (dmr ? .bm : .ref) }
  var id: String { network.homebrew ? network.rawValue + "-" + code : code }
  var dmr: Bool {
    !code.hasPrefix("EL ") && !code.hasPrefix("NODE ") && !code.hasPrefix("ASL ")
      && !code.hasPrefix("IAX ")
      && !code.hasPrefix("M17-")
      && !code.hasPrefix("NXDN ") && !code.hasPrefix("P25 ")
      && !code.hasPrefix("REF") && !code.hasPrefix("XRF")
      && !code.hasPrefix("YSF")
  }
  var title: String {
    if network == .bmDirect { return code }
    if network == .echo { return "EchoLink " + code.dropFirst(3) }
    if network == .m17 { return code.hasSuffix("#PARROT") ? "M17 Parrot" : code }
    if network == .node || network == .asl || network == .iax || network == .nxdn || network == .p25
    {
      return code
    }
    if network == .ysf { return "YSF " + code.suffix(5) }
    return code == "9990" && network == .bm
      ? "Private Parrot 9990"
      : dmr ? "TG " + code : String(code.prefix(6)) + " " + String(code.suffix(1))
  }
  var label: String { name.isEmpty ? title : name + "  ·  " + title }
  static let defaults = [
    Favorite(code: "91", name: "Worldwide"), Favorite(code: "3100", name: "USA"),
    Favorite(code: "REF001C", name: ""), Favorite(code: "REF030C", name: ""),
  ]
  static func parse(_ raw: String, network: RadioNetwork) -> Favorite? {
    if network == .bmDirect {
      let number = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        .replacingOccurrences(of: "^DIRECT +", with: "", options: .regularExpression)
      guard number.wholeMatch(of: /[1-9][0-9]{6}/) != nil else { return nil }
      return Favorite(code: "Direct " + number, name: "", service: .bmDirect)
    }
    if network == .echo {
      let n = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased().replacingOccurrences(
        of: "^EL +", with: "", options: .regularExpression)
      let numeric = n.wholeMatch(of: /[1-9][0-9]{0,8}/) != nil
      guard
        numeric
          || (n.utf8.count <= 15 && n.contains(where: { $0.isLetter })
            && n.wholeMatch(of: /(?:[A-Z0-9][A-Z0-9\/]{1,11}(?:-[LR])?|\*[A-Z0-9_-]{1,13}\*)/)
              != nil)
      else { return nil }
      return Favorite(code: "EL " + n, name: "", service: .echo)
    }
    if network == .node {
      let n = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased().replacingOccurrences(
        of: "^NODE *", with: "", options: .regularExpression)
      guard n.wholeMatch(of: /[1-9][0-9]{3,6}/) != nil else { return nil }
      return Favorite(code: "NODE " + n, name: "", service: .node)
    }
    if network == .asl {
      let n = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased().replacingOccurrences(
        of: "^(ASL|WT) *", with: "", options: .regularExpression)
      guard n.wholeMatch(of: /[1-9][0-9]{3,6}/) != nil else { return nil }
      return Favorite(code: "ASL " + n, name: "", service: .asl)
    }
    if network == .iax {
      let n = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased().replacingOccurrences(
        of: "^IAX +", with: "", options: .regularExpression)
      guard n.wholeMatch(of: /[1-9][0-9]{0,6}/) != nil else { return nil }
      return Favorite(code: "IAX " + n, name: "", service: .iax)
    }
    if network == .m17 {
      var token = raw.uppercased().filter { !$0.isWhitespace }
      if token.hasPrefix("M17-") { token = String(token.dropFirst(4)) }
      if token == "M17A#PARROT" {
        return Favorite(code: "M17-M17 A#PARROT", name: "", service: .m17)
      }
      guard token.wholeMatch(of: /[A-Z0-9]{3}[A-Z]/) != nil else { return nil }
      return Favorite(
        code: "M17-" + token.prefix(3) + " " + token.suffix(1), name: "", service: .m17)
    }
    if network == .p25 || network == .nxdn {
      let rawID = raw.uppercased().replacingOccurrences(
        of: "^(" + network.label + " *)?(TG *)?", with: "", options: .regularExpression
      ).trimmingCharacters(in: .whitespacesAndNewlines)
      guard rawID.wholeMatch(of: /[1-9][0-9]{0,4}/) != nil, UInt16(rawID) != nil else { return nil }
      return Favorite(code: network.label + " " + rawID, name: "", service: network)
    }
    if network == .ysf {
      var id = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
      if id.hasPrefix("YSF") { id = String(id.dropFirst(3)).trimmingCharacters(in: .whitespaces) }
      guard id.wholeMatch(of: /[0-9]{1,5}/) != nil, let number = Int(id) else { return nil }
      return Favorite(code: String(format: "YSF%05d", number), name: "", service: .ysf)
    }
    guard var item = parse(raw, dmr: network != .ref) else { return nil }
    if network.homebrew { item.service = network }
    return item
  }
  static func parse(_ raw: String, dmr: Bool) -> Favorite? {
    let text = raw.uppercased().filter { !$0.isWhitespace }
    if dmr {
      let digits = text.hasPrefix("TG") ? String(text.dropFirst(2)) : text
      guard let number = Int(digits), (1...16_777_215).contains(number) else {
        return nil
      }
      return Favorite(code: String(number), name: "")
    }
    let prefix = text.hasPrefix("XRF") ? "XRF" : "REF"
    let base = text.hasPrefix(prefix) ? String(text.dropFirst(3)) : text
    guard let module = base.last, module.isASCII, module.isLetter,
      let number = Int(base.dropLast()), (1...999).contains(number)
    else { return nil }
    return Favorite(code: prefix + String(format: "%03d", number) + String(module), name: "")
  }
}
enum LogBand {
  static let options = [
    "70CM", "2M", "", "1.25M", "6M", "10M", "23CM", "33CM", "13CM", "4M", "12M", "15M", "17M",
    "20M", "30M", "40M", "60M", "80M", "160M", "9CM", "6CM", "3CM", "1.25CM", "6MM", "4MM", "2.5MM",
    "2MM", "1MM", "630M", "2190M",
  ]
  static func label(_ band: String) -> String {
    guard !band.isEmpty else { return "No RF band" }
    guard options.contains(band) else { return band }
    let units =
      band.hasSuffix("CM") ? "centimeters" : band.hasSuffix("MM") ? "millimeters" : "meters"
    let n = String(band.dropLast(units == "meters" ? 1 : 2))
    return n + " " + (n == "1" ? String(units.dropLast()) : units)
  }
}
struct Contact: Codable, Identifiable {
  var id = UUID()
  var call: String
  var destination: String
  var when = Date()
  // Absent in legacy records. Never substitute the currently signed-in operator.
  var stationCall: String?
  var unassigned: Bool { stationCall?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty != false }
  static func assigning(_ ids: Set<UUID>, to owner: String, in rows: [Contact]) -> [Contact] {
    guard let station = PreferredName.key(owner) else { return rows }
    return rows.map { row in
      guard row.unassigned, ids.contains(row.id) else { return row }
      var result = row
      result.stationCall = station
      return result
    }
  }
  var band: String?
  var source: String?
  var qrzStatus: String?
  var wrlStatus: String?
  var qrzQueue: UUID?
  var wrlQueue: UUID?
  var digiQueue: UUID?
  var digiStatus: String?
  var digiSendID: String?
  func covers(_ other: Contact) -> Bool {
    call == other.call && stationCall == other.stationCall && destination == other.destination
      && abs(when.timeIntervalSince(other.when)) < 600
  }
}
final class Library: ObservableObject {
  private static func load<T: Decodable>(_ key: String, _ fallback: T) -> T {
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-draftTest") { return fallback }
    #endif
    guard let data = UserDefaults.standard.data(forKey: key) else { return fallback }
    return (try? JSONDecoder().decode(T.self, from: data)) ?? fallback
  }
  private func save<T: Encodable>(_ key: String, _ value: T) {
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-draftTest") { return }
    #endif
    if let data = try? JSONEncoder().encode(value) { UserDefaults.standard.set(data, forKey: key) }
  }
  @Published var favorites = load("favorites", Favorite.defaults) {
    didSet { save("favorites", favorites) }
  }
  @Published var grids = load("stationGrids", [String: String]()) {
    didSet { save("stationGrids", grids) }
  }
  @Published var names = load("preferredNames", [String: String]()) {
    didSet { save("preferredNames", names) }
  }
  // Drafts stay out of delivery, globe, export and device transfers.
  @Published var suggestions = load("localDrafts", [Contact]()) {
    didSet { save("localDrafts", suggestions) }
  }
  @Published var logs = load("contacts", [Contact]()) { didSet { save("contacts", logs) } }
  @Published var selected = load("destination", Favorite.defaults[0]) {
    didSet { save("destination", selected) }
  }
  func tune(_ f: Favorite, _ radio: Console) {
    guard !radio.held, !radio.pending else { return }
    if f.network == .bmDirect || f.network == .bm, radio.retargetBrandMeister(f.code) {
      selected = f
      return
    }
    if radio.ready { radio.stop("Destination changed. Tap Connect.") }
    selected = f
    radio.station.dmr = f.dmr
    radio.station.loadProfile(f.network)
    radio.station.echoTarget = f.network == .echo ? String(f.code.dropFirst(3)) : nil
    radio.station.registered = f.network == .node
    radio.station.aslID =
      f.network == .node
      ? String(f.code.dropFirst(5)) : f.network == .asl ? String(f.code.dropFirst(4)) : nil
    radio.station.iax =
      f.network == .iax ? IAXNode.load(String(f.code.dropFirst(4)), radio.station.call) : nil
    radio.station.m17Code = f.network == .m17 ? f.code : nil
    radio.station.nxdnGroup = f.network == .nxdn ? String(f.code.dropFirst(5)) : nil
    radio.station.p25ID = f.network == .p25 ? String(f.code.dropFirst(4)) : nil
    radio.station.fusionID = f.network == .ysf ? String(f.code.suffix(5)) : nil
    if f.network == .echo || f.network == .node || f.network == .asl || f.network == .iax
      || f.network == .m17
      || f.network == .ysf
      || f.network == .nxdn || f.network == .p25
    {
      radio.station.reflector = f.code
      radio.station.starHost = ""
    } else if f.dmr {
      radio.station.group = f.code
    } else {
      radio.station.reflector = String(f.code.prefix(6))
      radio.station.module = String(f.code.suffix(1))
      radio.station.starHost = radio.station.xrf ? "" : radio.station.reflector.lowercased() + ".dstargateway.org"
    }
    radio.caller = ""
    radio.heard = []
  }
}
enum Credentials {
  static func item(_ station: Station, profile: DMRProfile? = nil) -> [String: Any] {
    if let profile {
      return [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "Conduit.Homebrew",
        kSecAttrAccount as String: profile.account(station),
      ]
    }
    return [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: "Conduit.BrandMeister",
      kSecAttrAccount as String: station.call + "@" + station.dmrHost.lowercased() + "#"
        + station.radioID,
    ]
  }
  static func load(_ s: Station, profile: DMRProfile? = nil) -> String {
    read(s, profile) ?? ""
  }
  // A missing entry is editable. A locked or unavailable Keychain is not.
  static func read(_ s: Station, _ profile: DMRProfile?) -> String? {
    var q = item(s, profile: profile)
    q[kSecReturnData as String] = true
    var result: CFTypeRef?
    let status = SecItemCopyMatching(q as CFDictionary, &result)
    if status == errSecItemNotFound { return "" }
    guard status == errSecSuccess, let bytes = result as? Data else { return nil }
    return String(data: bytes, encoding: .utf8)
  }
  static func restore(_ s: inout Station,
                      lookup: (Station, DMRProfile?) -> String? = read) -> Bool {
    guard s.dmr, !s.call.isEmpty, (1_000_000...9_999_999).contains(s.id) else { return true }
    if var profile = s.profile {
      guard profile.key.isEmpty else { return true }
      guard let key = lookup(s, profile) else { return false }
      if !key.isEmpty { profile.key = key; s.profile = profile }
    } else if s.secret.isEmpty {
      guard let key = lookup(s, nil) else { return false }
      if !key.isEmpty { s.secret = key }
    }
    return true
  }
  static func addMissing(_ s: Station, profile: DMRProfile? = nil) -> Bool {
    var q = item(s, profile: profile)
    q[kSecValueData as String] = Data((profile?.key ?? s.secret).utf8)
    q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
    return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
  }
  static func save(_ s: Station, profile: DMRProfile? = nil) -> Bool {
    var q = item(s, profile: profile)
    let secret = profile?.key ?? s.secret
    if secret.isEmpty {
      let status = SecItemDelete(q as CFDictionary)
      return status == errSecSuccess || status == errSecItemNotFound
    }
    let values =
      [
        kSecValueData as String: Data(secret.utf8),
        kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
      ] as [String: Any]
    let status = SecItemUpdate(q as CFDictionary, values as CFDictionary)
    if status != errSecItemNotFound { return status == errSecSuccess }
    q.merge(values) { _, v in v }
    return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
  }
}
