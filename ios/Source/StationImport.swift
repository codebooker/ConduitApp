import Foundation

// Java DataOutputStream, including surrogate pairs in modified UTF-8 labels.
private struct Reader {
  let bytes: Data
  var offset = 0
  var left: Int { bytes.count - offset }
  mutating func take(_ n: Int) throws -> Data {
    guard n >= 0, n <= left else { throw CopyError.invalid }
    defer { offset += n }
    return bytes.subdata(in: offset..<offset + n)
  }
  mutating func number<T: FixedWidthInteger>(_ type: T.Type) throws -> T {
    try take(MemoryLayout<T>.size).withUnsafeBytes { $0.loadUnaligned(as: T.self).bigEndian }
  }
  mutating func count(_ max: Int) throws -> Int {
    let n = Int(try number(Int32.self))
    guard (0...max).contains(n) else { throw CopyError.invalid }
    return n
  }
  mutating func text() throws -> String {
    let n = Int(try number(UInt16.self))
    let raw = try take(n)
    if let s = String(data: raw, encoding: .utf8) { return s }
    var units = [UInt16]()
    var it = raw.makeIterator()
    func next() throws -> UInt16 {
      guard let x = it.next(), x & 192 == 128 else { throw CopyError.invalid }
      return UInt16(x & 63)
    }
    while let b = it.next() {
      switch b {
      case 0...127: units.append(UInt16(b))
      case 192...223: units.append(try UInt16(b & 31) << 6 | next())
      case 224...239: units.append(try UInt16(b & 15) << 12 | next() << 6 | next())
      default: throw CopyError.invalid
      }
    }
    return String(decoding: units, as: UTF16.self)
  }
  mutating func field(_ max: Int) throws -> String {
    let n = try count(max)
    guard let s = String(data: try take(n), encoding: .ascii) else { throw CopyError.invalid }
    return s
  }
}
struct StationImport {
  let call: String
  var nxID = ""
  var id = "", host = "", password = ""
  var contacts = [Contact](), favorites = [Favorite]()
  var profiles = [DMRProfile]()
  var direct = [IAXNode]()
  var echoAccount: EchoAccount?
  var portal: String?
  var dedicated: DedicatedNode?
  var grids = [String: String](), estimates = [String: String]()
  var names = [String: String]()
  var homeGrid: String?
  var qrz: LogAccount?, wrl: LogAccount?
  var qrzAuto = false
  private(set) var headsetOnly = false
  var defaultBand: String?
  var levelReceived: Bool?
  var lightM17: Bool?
  var permitFlags: Int32?
  var flashWarning: Bool?
  private(set) var display = [String:Int]()
  var optionalSettings: [(String, String, Bool)] {
    guard let flags = permitFlags else { return [] }
    let mapping: [(Int,String,String)] = [
      (1,"globe." + call + ".lookup","HamDB for saved contacts"),
      (3,"dmrDirectory","DMR caller lookup"), (4,"starNames","D-STAR first names"),
      (5,"ysfNames","System Fusion first names"), (6,"m17Names","M17 first names"), (7,"bearingLookup","HamDB for callers"),
      (10,"radioActivity","Live Activity"), (14,"recordReceived","Record received calls"),
      (15,"autoWords","Automatic transcripts")
    ]
    return mapping.map { ($0.1, $0.2, (flags & (1 << $0.0)) != 0) }
  }
  private(set) var gains = [TransmitGain: Int]()
  func applySound(copyGains: Bool, to defaults: UserDefaults = .standard) {
    if let levelReceived { defaults.set(levelReceived, forKey: "levelReceived") }
    if let permitFlags {
      defaults.set(TalkPermit.imported(permitFlags, headset: false).rawValue, forKey: TalkPermit.phoneKey)
      defaults.set(TalkPermit.imported(permitFlags, headset: true).rawValue, forKey: TalkPermit.headsetKey)
    }
    if let lightM17 { defaults.set(lightM17, forKey: "m17Light") }
    if let flashWarning { defaults.set(flashWarning, forKey: "flashWarning") }
    if copyGains {
      for (mode, db) in gains { defaults.set(db, forKey: mode.key) }
    }
  }
  var selected: Favorite?
  var skipped = 0
  init(_ data: Data, call: String) throws {
    self.call = call
    var envelope = Reader(bytes: data)
    let length = try envelope.count(4_194_304)
    var r = Reader(bytes: try envelope.take(length))
    guard try r.text() == call else { throw CopyError.invalid }
    var ids = Set<UUID>()
    for _ in 0..<(try r.count(30000)) {
      guard let uuid = UUID(uuidString: try r.text()) else { throw CopyError.invalid }
      let peer = try r.text()
      let target = try r.text()
      let band = try r.text()
      let time = try r.number(Int64.self)
      let source = try r.number(UInt8.self)
      let status = try r.number(UInt8.self)
      let states = ["No upload recorded", "Uploaded", "Marked in QRZ by operator", "Check QRZ"]
      guard source <= 1, status < states.count, band.utf8.count <= 32, peer.count <= 15,
        target.count <= 128, time > 0, time < 253_402_300_800_000
      else {
        throw CopyError.invalid
      }
      if ids.insert(uuid).inserted {
        contacts.append(
          Contact(
            id: uuid, call: peer, destination: target,
            when: Date(timeIntervalSince1970: Double(time) / 1000), stationCall: call, band: band,
            source: source == 1 ? "Radio companion" : "Conduit Android",
            qrzStatus: states[Int(status)]))
      }
    }
    let peers = Set(contacts.map(\.call))
    for index in 0..<3 {
      for _ in 0..<(try r.count(30000)) {
        let raw = try r.text()
        let value = try r.text()
        if index < 2, let key = PreferredName.key(raw), peers.contains(key),
          let grid = Maidenhead(value)
        {
          if index == 0 {
            grids[key] = grid.code
          } else if grids[key] == nil {
            estimates[key] = grid.code
          }
        }
        if index == 2, let call = PreferredName.key(raw), peers.contains(call),
          let name = PreferredName.clean(value)
        {
          guard names[call] == nil else { throw CopyError.invalid }
          names[call] = name
        }
      }
    }
    let size = try r.count(1000)
    if size > 0 {
      let number = try r.count(16_777_215)
      if (1_000_000...9_999_999).contains(number) { id = String(number) }
      let nx = try r.count(65534)
      if nx > 0 { nxID = String(nx) }
      let active = try r.number(Int32.self)
      for _ in 0..<size {
        let code = Int(try r.number(Int32.self))
        let label = try r.text()
        guard label.count <= 96, label.rangeOfCharacter(from: .controlCharacters) == nil else {
          throw CopyError.invalid
        }
        var favorite: Favorite?
        if code > 0, let network = RadioNetwork.tags[code >> 24] {
          favorite = Favorite.parse(String(code & 0xffffff), network: network)
        } else if (-1_039_999_999 ... -40_000_001).contains(code) {
          favorite = Favorite.parse(String(-code - 40_000_000), network: .echo)
        } else if (-39_999_999 ... -30_001_000).contains(code) {
          favorite = Favorite.parse(String(-code - 30_000_000), network: .node)
        } else if (-29_999_999 ... -20_001_000).contains(code) {
          favorite = Favorite.parse(String(-code - 20_000_000), network: .asl)
        } else if (-19_999_999 ... -10_000_001).contains(code) {
          favorite = Favorite.parse(String(-code - 10_000_000), network: .iax)
        } else if code == -5_900_001 {
          favorite = Favorite.parse("M17-M17 A#PARROT", network: .m17)
        } else if (-5_665_526 ... -1_000_001).contains(code), (1...26).contains(-code % 100) {
          let ref = ("00" + String((-code - 1_000_000) / 100, radix: 36, uppercase: true)).suffix(3)
          favorite = Favorite.parse(
            String(ref) + String(UnicodeScalar(64 - code % 100)!), network: .m17)
        } else if (-8_065_535 ... -8_000_001).contains(code) {
          favorite = Favorite.parse(String(-code - 8_000_000), network: .nxdn)
        } else if (-7_065_535 ... -7_000_001).contains(code) {
          favorite = Favorite.parse(String(-code - 7_000_000), network: .p25)
        } else if (-6_099_999 ... -6_000_000).contains(code) {
          favorite = Favorite.parse(String(-code - 6_000_000), network: .ysf)
        } else if (-199926 ... -101).contains(code), (1...26).contains(-code % 100) {
          favorite = Favorite.parse(
            (code <= -100000 ? "XRF" : "REF") + String((-code % 100000) / 100) + String(UnicodeScalar(64 - code % 100)!), dmr: false)
        }
        guard var f = favorite, f.network != .bmDirect || f.code != "Direct " + id else {
          skipped += 1
          continue
        }
        f.name = label == f.title ? "" : label
        favorites.append(f)
        if code == active { selected = f }
      }
      if r.left > 0 { levelReceived = try r.count(1) == 1 }
      if r.left > 0 {
        lightM17 = try r.count(1) == 1
        _ = try r.count(2)  // Android favorite announcements
        flashWarning = try r.count(1) == 1
        // Remaining fixed fields through journal/dprs in StationCopy.settings.
        for index in 0..<11 {
          let value = Int(try r.number(Int32.self))
          if index == 5, [2,4,8].contains(value) { display["bearingDuration"] = value }
          if let key = [2:"bearingMiles",3:"showReceiveStats",4:"bearingEnabled"][index],
             value == 0 || value == 1 { display[key] = value }
        }
        if r.left >= 4, try r.number(Int32.self) == 0x4741_4931 {
          _ = try r.number(Int32.self)  // Never copy handset speaker boost.
          var seen = Set<String>()
          for _ in 0..<(try r.count(64)) {
            let name = try r.text()
            let db = Int(try r.number(Int32.self))
            guard seen.insert(name).inserted else { throw CopyError.invalid }
            guard let mode = TransmitGain.android[name] else { continue }
            guard TransmitGain.steps.contains(db) else { throw CopyError.invalid }
            gains[mode] = db
          }
          guard gains.count == TransmitGain.allCases.count else { throw CopyError.invalid }
          if r.left >= 4, try r.number(Int32.self) == 0x5052_4631 {
            let band = try r.text()
            if LogBand.options.contains(band) { defaultBand = band }
            if r.left >= 2 { homeGrid = Maidenhead(try r.text())?.code }
            if r.left >= 8 {
              _ = try r.number(Int32.self)
              let flags = try r.number(Int32.self)
              permitFlags = flags
              qrzAuto = flags & 1 != 0
              // Android PRF1 bit 22 is a call headset using local controls
              // (bit 2). Older transfers carry no headset preference.
              if flags & (1 << 22) != 0 {
                guard flags & 4 != 0 else { throw CopyError.invalid }
                headsetOnly = true
              }
            }
          }
        }
      }
    }
    // The rest of this length-delimited section contains Android-only preferences.
    var seen = Set<String>()
    while true {
      let slot = try envelope.text()
      if slot.isEmpty { break }
      guard seen.count < 128, seen.insert(slot).inserted else { throw CopyError.invalid }
      let bookName = slot.hasPrefix("wrl/") ? try envelope.text() : ""
      let size = try envelope.count(4096)
      var login = Reader(bytes: try envelope.take(size))
      if slot == "qrz" || slot.hasPrefix("wrl/") {
        let service: LogService = slot == "qrz" ? .qrz : .wrl
        guard let key = String(data: try login.take(login.left), encoding: .utf8),
          service.valid(key)
        else {
          skipped += 1
          continue
        }
        if service == .qrz {
          qrz = LogAccount(key: key, automatic: qrzAuto)
        } else {
          guard wrl == nil, let uuid = UUID(uuidString: String(slot.dropFirst(4))) else {
            throw CopyError.invalid
          }
          wrl = LogAccount(
            key: key, book: uuid, name: String(bookName.prefix(120)), automatic: true)
        }
        continue
      }
      if slot.hasPrefix("node/") {
        guard dedicated == nil,
          let password = String(data: try login.take(login.left), encoding: .utf8)
        else { throw CopyError.invalid }
        let item = DedicatedNode(number: String(slot.dropFirst(5)), password: password)
        guard item.valid else {
          skipped += 1
          continue
        }
        dedicated = item
        continue
      }
      if slot == "echo" {
        echoAccount = EchoAccount.imported(Array(try login.take(login.left)))
        if echoAccount == nil { skipped += 1 }
        continue
      }
      if slot == "portal" {
        guard let secret = String(data: try login.take(login.left), encoding: .utf8),
          (1...64).contains(secret.unicodeScalars.count)
        else {
          skipped += 1
          continue
        }
        portal = secret
        continue
      }
      if slot.wholeMatch(of: /iax\/-1[0-9]{7}/) != nil, let tag = Int(slot.dropFirst(5)),
        tag > 10_000_000
      {
        let endpoint = IAXNode.splitEndpoint(try login.text())
        let user = try login.text()
        let ext = try login.text()
        let context = try login.text()
        guard let endpoint, (1...255).contains(login.left),
          let secret = String(data: try login.take(login.left), encoding: .utf8)
        else {
          skipped += 1
          continue
        }
        let node = IAXNode(
          number: String(tag - 10_000_000), host: endpoint.host,
          port: endpoint.port, user: user, ext: ext, context: context,
          password: secret)
        guard node.valid else {
          skipped += 1
          continue
        }
        direct.append(node)
        continue
      }
      if let network = RadioNetwork.allCases.first(where: {
        $0.homebrew && slot == "dmr/" + $0.rawValue
      }) {
        let endpoint = try login.count(999_999_999)
        guard endpoint >= 100_000_000, try login.field(7) == call else { throw CopyError.invalid }
        let address = try login.field(260).lowercased()
        guard let server = RadioEndpoint.splitEndpoint(address, defaultPort: "62031"), id.isEmpty || id == String(endpoint / 100),
          (1...1024).contains(login.left),
          let secret = String(data: try login.take(login.left), encoding: .utf8)
        else {
          skipped += 1
          continue
        }
        let profile = DMRProfile(
          network: network, server: server.host, port: server.port,
          suffix: String(format: "%02d", endpoint % 100), key: secret)
        guard profile.valid else {
          skipped += 1
          continue
        }
        id = String(endpoint / 100)
        profiles.append(profile)
        continue
      }
      guard slot == "dmr/bm" else {
        skipped += 1
        continue
      }
      let number = try login.count(9_999_999)
      guard number >= 1_000_000, try login.field(7) == call else { throw CopyError.invalid }
      let server = try login.field(255).lowercased()
      guard id.isEmpty || id == String(number),
        server.wholeMatch(of: /[0-9]{3,5}\.master\.brandmeister\.network/) != nil,
        (1...1024).contains(login.left),
        let secret = String(data: try login.take(login.left), encoding: .utf8)
      else {
        skipped += 1
        continue
      }
      id = String(number)
      host = server
      password = secret
    }
    guard envelope.left == 0 else { throw CopyError.invalid }
  }
}
