import Foundation

// Android DataOutputStream writes UTF-16 code units as modified UTF-8.
private struct CopyWriter {
  var bytes = Data()
  mutating func number<T: FixedWidthInteger>(_ value: T) {
    withUnsafeBytes(of: value.bigEndian) { bytes.append(contentsOf: $0) }
  }
  mutating func int(_ value: Int) throws {
    guard let n = Int32(exactly: value) else { throw CopyError.invalid }
    number(n)
  }
  mutating func field(_ data: Data) throws {
    try int(data.count)
    bytes.append(data)
  }
  mutating func text(_ value: String) throws {
    var raw = Data()
    for unit in value.utf16 {
      switch unit {
      case 1...127: raw.append(UInt8(unit))
      case 0...2047:
        raw.append(192 | UInt8(unit >> 6))
        raw.append(128 | UInt8(unit & 63))
      default:
        raw.append(224 | UInt8(unit >> 12))
        raw.append(128 | UInt8((unit >> 6) & 63))
        raw.append(128 | UInt8(unit & 63))
      }
    }
    guard let size = UInt16(exactly: raw.count) else { throw CopyError.invalid }
    number(size)
    bytes.append(raw)
  }
}

extension Favorite {
  var transferCode: Int? {
    if let tag = RadioNetwork.tags.first(where: { $0.value == network })?.key,
       let n = Int(code.split(separator: " ").last ?? "") { return tag << 24 | n }
    if network == .m17 && code.hasSuffix("#PARROT") { return -5_900_001 }
    if network == .ref || network == .m17 {
      let m = network == .m17
      guard let letter = code.last?.asciiValue, (65...90).contains(letter),
        let n = Int(code.dropFirst(m ? 4 : 3).prefix(3), radix: m ? 36 : 10) else { return nil }
      let offset = m ? 1_000_000 : (code.hasPrefix("XRF") ? 100_000 : 0)
      return -offset - n * 100 - Int(letter - 64)
    }
    let bases: [RadioNetwork: Int] = [.ysf: 6, .p25: 7, .nxdn: 8, .iax: 10, .asl: 20, .node: 30, .echo: 40]
    guard let base = bases[network], let n = Int(code.drop(while: { !$0.isNumber })),
      (0...999_999_999).contains(n) else { return nil }
    return -base * 1_000_000 - n
  }
}

struct StationExport {
  let station: Station
  var logs: [Contact], favorites: [Favorite], selected: Favorite
  var grids: [String:String], estimates: [String:String], names: [String:String]
  var qrz: LogAccount?, wrl: LogAccount?
  private var secrets = [String:Data]()

  init(_ s: Station, book: Library) {
    station = s
    logs = book.logs.filter { $0.stationCall?.uppercased() == s.call && $0.call != s.call }
    favorites = book.favorites
    selected = book.selected
    grids = book.grids
    names = book.names
    let key = "globe." + s.call + ".estimates"
    estimates = (try? JSONDecoder().decode([String:String].self,
      from: UserDefaults.standard.data(forKey: key) ?? Data())) ?? [:]
  }

  mutating func loadDesktopBM() throws {
    guard let secret = Credentials.read(station, nil), !secret.isEmpty else { throw CopyError.closed }
    try addDMR("bm", Int(station.radioID) ?? 0, station.dmrHost, secret)
  }

  mutating func loadLogins() throws {
    let s = station, call = s.call
    qrz = LogVault.get(.qrz, call)
    wrl = LogVault.get(.wrl, call)
    guard let bm = Credentials.read(s, nil) else { throw CopyError.closed }
    try addDMR("bm", Int(s.radioID) ?? 0, s.dmrHost, bm)
    for network in RadioNetwork.allCases where network.homebrew {
      let profile = DMRProfile.load(network, s)
      if profile.valid, let id = Int(s.radioID + profile.suffix) {
        try addDMR(network.rawValue, id, network == .tgif ? profile.server : profile.endpoint, profile.key)
      }
    }
    if let secret = ASLLogin.read(call) { secrets["portal"] = Data(secret.utf8) }
    if let node = DedicatedNode.read(call) { secrets["node/" + node.number] = Data(node.password.utf8) }
    if let e = EchoLogin.read(call), e.valid {
      var out = CopyWriter()
      out.bytes.append(e.route == .direct ? 0 : e.route == .auto ? 1 : 2)
      let host = e.host.contains(":") ? "[\(e.host)]" : e.host
      try out.text(host.isEmpty ? "" : host + ":\(e.port)")
      for value in [e.password, e.token] {
        out.bytes.append(UInt8(value.utf8.count))
        out.bytes.append(contentsOf: value.utf8)
      }
      secrets["echo"] = out.bytes
    }
    for f in favorites where f.network == .iax {
      guard let code = f.transferCode else { continue }
      let node = IAXNode.load(String(-code - 10_000_000), call)
      guard node.valid else { continue }
      var out = CopyWriter()
      for v in [node.endpoint, node.user, node.ext, node.context] { try out.text(v) }
      out.bytes.append(contentsOf: node.password.utf8)
      secrets["iax/\(code)"] = out.bytes
    }
  }

  mutating func addDMR(_ network: String, _ id: Int, _ host: String, _ password: String) throws {
    guard !password.isEmpty else { return }
    var out = CopyWriter()
    try out.int(id)
    try out.field(Data(station.call.utf8))
    try out.field(Data(host.utf8))
    out.bytes.append(contentsOf: password.utf8)
    secrets["dmr/" + network] = out.bytes
  }

  func encode(_ prefs: UserDefaults = .standard, toWindows: Bool = false, includeWindowsBooks: Bool = false, includeDesktopBM: Bool = false) throws -> Data {
    func clean(_ value: String, fallback: String) -> String {
      let result = String(value.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) })
      return result.isEmpty || result.utf16.count > 96 ? fallback : result
    }
    let call = station.call
    var out = CopyWriter()
    try out.text(call)
    guard logs.count <= 30000 else { throw CopyError.invalid }
    try out.int(logs.count)
    for row in logs {
      try out.text(row.id.uuidString.lowercased())
      try out.text(row.call)
      try out.text(clean(row.destination, fallback: "Conduit"))
      try out.text(row.band ?? "")
      out.number(Int64((row.when.timeIntervalSince1970 * 1000).rounded()))
      out.bytes.append(row.source == "Radio companion" ? 1 : 0)
      switch row.qrzStatus {
      case "Uploaded": out.bytes.append(1)
      case "Marked in QRZ by operator": out.bytes.append(2)
      case nil, "No upload recorded": out.bytes.append(0)
      default: out.bytes.append(3)
      }
    }
    let peers = Set(logs.map(\.call))
    for map in [grids, estimates, names] {
      let rows = map.filter { peers.contains($0.key) && PreferredName.key($0.key) != nil && $0.value.utf16.count <= 64 }
      try out.int(rows.count)
      for (key,value) in rows { try out.text(key); try out.text(value) }
    }
    var seen = Set<Int>()
    var rows = [(Int,Favorite)]()
    for f in favorites {
      if let n = f.transferCode, seen.insert(n).inserted { rows.append((n,f)) }
    }
    if rows.isEmpty, let code = selected.transferCode { rows.append((code,selected)) }
    guard rows.count <= 1000, let first = rows.first else { throw CopyError.invalid }
    try out.int(rows.count)
    try out.int(Int(station.radioID) ?? 0)
    try out.int(Int(station.nxdnID) ?? 0)
    try out.int(rows.first(where: { $0.1.id == selected.id })?.0 ?? first.0)
    for (code,f) in rows {
      try out.int(code)
      try out.text(clean(f.name, fallback: f.title))
    }
    func bit(_ key: String, _ fallback: Bool = false) -> Int {
      (prefs.object(forKey: key) as? Bool ?? fallback) ? 1 : 0
    }
    let duration = prefs.integer(forKey: "bearingDuration")
    let settings = [bit("levelReceived", true),bit("m17Light"),0,bit("flashWarning",true),
      180,100,bit("bearingMiles",true),bit("showReceiveStats",true),bit("bearingEnabled"),
      [2,4,8].contains(duration) ? duration : 4,1,0,0,1,0]
    for n in settings { try out.int(n) }
    try out.int(0x47414931)
    try out.int(0)
    try out.int(TransmitGain.android.count)
    for (name,mode) in TransmitGain.android {
      try out.text(name)
      try out.int(max(-12,mode.level(in: prefs)))
    }
    try out.int(0x50524631)
    try out.text(prefs.string(forKey: "contactBand") ?? "70CM")
    try out.text(prefs.string(forKey: "homeGrid") ?? "")
    try out.int(0)
    var flags = 4 | (!toWindows && qrz?.automatic == true ? 1 : 0)
    for (shift,key) in [1:"globe."+call+".lookup",3:"dmrDirectory",4:"dmrDirectory",5:"dmrDirectory",6:"dmrDirectory",7:"bearingLookup",
                        9:"listenOnly",10:"radioActivity",14:"recordReceived",15:"autoWords"] {
      flags |= bit(key, shift == 9 || (3...7).contains(shift)) << shift
    }
    if prefs.string(forKey: "outputRoute") == AudioRoute.headset.rawValue { flags |= 1 << 22 }
    for headset in [false,true] {
      let tone = TalkPermit.selected(headset: headset, defaults: prefs)
      flags |= (tone == .regular ? 0 : tone == .motorola ? 1 : 2) << (headset ? 20 : 18)
    }
    try out.int(flags)
    var envelope = CopyWriter()
    try envelope.field(out.bytes)
    // Desktop radio credentials are individually opt-in, even for a populated copy.
    var slots = toWindows ? [:] : secrets
    if toWindows && includeDesktopBM {
      guard let login = secrets["dmr/bm"] else { throw CopyError.closed }
      slots["dmr/bm"] = login
    }
    if let qrz, !toWindows || includeWindowsBooks { slots["qrz"] = Data(qrz.key.utf8) }
    if let wrl, (toWindows ? includeWindowsBooks : wrl.automatic), let id = wrl.book {
      slots["wrl/" + id.uuidString.lowercased()] = Data(wrl.key.utf8)
    }
    guard slots.count <= 128 else { throw CopyError.invalid }
    for (slot,bytes) in slots {
      try envelope.text(slot)
      if slot.hasPrefix("wrl/") { try envelope.text(clean(wrl?.name ?? "", fallback: "WRL logbook")) }
      try envelope.field(bytes)
    }
    try envelope.text("")
    let check = try StationImport(envelope.bytes, call: call)
    guard envelope.bytes.count <= 4_194_304, check.skipped == 0 else { throw CopyError.invalid }
    return envelope.bytes
  }
}
