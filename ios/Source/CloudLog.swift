import Foundation

enum LogService: String, Codable, CaseIterable, Identifiable {
  case qrz, wrl, digi
  var id: String { rawValue }
  var title: String { self == .digi ? "DigiQSL" : self == .qrz ? "QRZ Logbook" : "World Radio League Logbook" }
  func valid(_ key: String) -> Bool {
    if self == .digi { return key.wholeMatch(of: /[A-Za-z0-9._~+\/=\-]{12,1200}/) != nil }
    return self == .qrz
      ? key.wholeMatch(of: /[A-Za-z0-9-]{12,100}/) != nil
      : key.wholeMatch(of: /wrl_live_[A-Za-z0-9._~+\/=\-]{3,1191}/) != nil
  }
}
struct LogAccount: Codable {
  var key: String
  var book: UUID?
  var name = ""
  var sentReport: String?
  var voiceReport: String { sentReport ?? "59" }
  static let reports = (1...5).reversed().flatMap { r in (1...9).reversed().map { s in String(r) + String(s) } }
  func digiRecord(_ adif: String) -> String {
    let sentReport = voiceReport
    guard Self.reports.contains(sentReport), adif.hasSuffix("<EOR>") else { return adif }
    return String(adif.dropLast(5)) + "<RST_SENT:2>" + sentReport + "<EOR>"
  }
  var cards: Bool?
  var automatic = false
  var revision = UUID()
}
struct WRLBook: Codable, Identifiable {
  let id: UUID
  let name: String
  let isLocked: Bool?
}
enum LogProblem: String, Error {
  case access = "Check the API key and logbook access."
  case invalid = "Check the station, contact and destination."
  case band = "A band is required for upload."
  case response = "Incomplete response. Check the online logbook."
  case limited = "Rate limit reached. Try again later."
  case conflict = "Possible duplicate. Check the online entry."
  case changed = "Logbook settings changed."
  case storage = "Could not save delivery status."
}
extension Contact {
  var needsDigiBand: Bool {
    guard let band else { return true }
    return band.isEmpty || !LogBand.options.contains(band)
  }
  mutating func fillDigiBand(_ choice: String) {
    guard needsDigiBand, !choice.isEmpty, LogBand.options.contains(choice) else { return }
    band = choice
    if digiStatus == LogProblem.band.rawValue { digiStatus = nil }
  }
  var logMode: String { LogCSV.mode(destination) }
  func eligible(for station: String) -> Bool {
    stationCall == station && PreferredName.key(station) == station
      && PreferredName.key(call) == call && call != station && !destination.isEmpty
      && destination.utf8.count <= 128 && !logMode.isEmpty
      && destination.rangeOfCharacter(from: .controlCharacters) == nil
      && when.timeIntervalSince1970 > 0 && when.timeIntervalSince1970 < 253_402_300_800
  }
  func sameQSO(_ other: Contact) -> Bool {
    call == other.call && stationCall == other.stationCall && destination == other.destination
      && floor(when.timeIntervalSince1970) == floor(other.when.timeIntervalSince1970)
      && (source == "Radio companion") == (other.source == "Radio companion")
  }
  func adif(_ station: String) throws -> String {
    guard eligible(for: station) else { throw LogProblem.invalid }
    guard let band, !band.isEmpty, LogBand.options.contains(band) else { throw LogProblem.band }
    let utc = DateFormatter()
    utc.locale = Locale(identifier: "en_US_POSIX")
    utc.calendar = Calendar(identifier: .gregorian)
    utc.timeZone = TimeZone(secondsFromGMT: 0)
    utc.dateFormat = "yyyyMMddHHmmss"
    let stamp = utc.string(from: when)
    var fields = [
      ("CALL", call), ("STATION_CALLSIGN", station), ("QSO_DATE", String(stamp.prefix(8))),
      ("TIME_ON", String(stamp.suffix(6))), ("MODE", "DIGITALVOICE"),
    ]
    if ["DMR", "DSTAR", "C4FM", "M17"].contains(logMode) { fields.append(("SUBMODE", logMode)) }
    fields.append(("BAND", band))
    let target = String(destination.map { $0.isASCII && $0 != "<" && $0 != ">" ? $0 : "-" })
    let label: String
    if target.wholeMatch(of: /(?:REF|XRF|DCS)[0-9]{3} ?[A-Z]/) != nil {
      label = "D-Star " + target.replacingOccurrences(of: " ", with: "")
    } else if target.hasPrefix("TG ") {
      label = "BM " + target
    } else if target.hasPrefix("EL ") {
      label = "EchoLink " + target.dropFirst(3)
    } else if let match = target.wholeMatch(of: /(TGIF|FreeDMR|System X|ADN) ([0-9]+)/) {
      label = "\(match.1) TG \(match.2)"
    } else {
      label = target
    }
    let mode = logMode == "DMR" && !label.hasPrefix("DMR ") ? "DMR " : ""
    let note = source == "Radio companion"
      ? "Radio companion - " + target : "Conduit Radio App | " + mode + label
    fields.append(("COMMENT", note))
    return fields.map { "<\($0.0):\($0.1.utf8.count)>\($0.1)" }.joined() + "<EOR>"
  }
}
struct WRLRow: Codable {
  static let prefix = "Conduit internet contact. 70cm / 440 MHz are placeholders, no local RF. "
  static let title = "Conduit Radio App | "
  // Restore the saved destination exactly so the sync key survives a round trip.
  static func label(_ target: String) -> String {
    if target.wholeMatch(of: /(?:REF|XRF|DCS)[0-9]{3} [A-Z]/) != nil {
      return "D-Star " + target.replacingOccurrences(of: " ", with: "")
    }
    if target.hasPrefix("TG ") { return "DMR BM " + target }
    if target.wholeMatch(of: /(?:TGIF|FreeDMR|System X|ADN|Direct|Private|PC|BrandMeister) .+/) != nil {
      return "DMR " + target
    }
    return target
  }
  static func destination(_ label: String) -> String {
    if let match = label.wholeMatch(of: /D-Star ((?:REF|XRF|DCS)[0-9]{3})([A-Z])/) {
      return "\(match.1) \(match.2)"
    }
    if label.hasPrefix("DMR BM TG ") { return String(label.dropFirst(7)) }
    if label.wholeMatch(of: /DMR (?:TGIF|FreeDMR|System X|ADN|Direct|Private|PC|BrandMeister) .+/) != nil {
      return String(label.dropFirst(4))
    }
    return label
  }
  var programId: String?
  let logbookId: UUID
  let stationCallsign: String
  let call: String
  let timestamp: String
  let mode: String
  var notes: String?
  var band: String?
  var freq: Double?
  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    logbookId = try c.decode(UUID.self, forKey: .logbookId)
    stationCallsign = try c.decodeIfPresent(String.self, forKey: .stationCallsign) ?? ""
    call = try c.decode(String.self, forKey: .call)
    timestamp = try c.decode(String.self, forKey: .timestamp)
    mode = try c.decode(String.self, forKey: .mode)
    notes = try c.decodeIfPresent(String.self, forKey: .notes)
    freq =
      (try? c.decode(Double.self, forKey: .freq))
      ?? (try? c.decode(String.self, forKey: .freq)).flatMap(Double.init)
    band = try? c.decode(String.self, forKey: .band)
    programId = try? c.decode(String.self, forKey: .programId)
  }
  init(_ row: Contact, station: String, book: UUID) throws {
    guard row.eligible(for: station), row.source != "Radio companion" else {
      throw LogProblem.invalid
    }
    programId = "Conduit"
    logbookId = book
    stationCallsign = station
    call = row.call
    timestamp = row.when.ISO8601Format(Date.ISO8601FormatStyle(includingFractionalSeconds: true))
    mode = row.logMode
    notes = Self.title + Self.label(row.destination) + " | " + row.id.uuidString.lowercased()
    band = "70cm"
    freq = 440
  }
  var date: Date? {
    (try? Date(timestamp, strategy: .iso8601))
      ?? (try? Date(timestamp, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true)))
  }
  func contact(station: String, book: UUID) -> Contact? {
    guard stationCallsign == station, logbookId == book, let date, let notes else { return nil }
    let target: String
    let token: String
    if notes.hasPrefix(Self.title) {
      let tail = notes.dropFirst(Self.title.count)
      guard let split = tail.range(of: " | ", options: .backwards) else { return nil }
      token = String(tail[split.upperBound...])
      target = Self.destination(String(tail[..<split.lowerBound]))
    } else if notes.hasPrefix(Self.prefix) {
      let parts = notes.dropFirst(Self.prefix.count).split(separator: " ", maxSplits: 1)
      guard parts.count == 2 else { return nil }
      token = String(parts[0])
      target = String(parts[1])
    } else { return nil }
    guard let id = UUID(uuidString: token) else { return nil }
    let item = Contact(
      id: id, call: call, destination: target, when: date, stationCall: station,
      band: "70CM",
      source: "World Radio League", wrlStatus: "Verified")
    return item.eligible(for: station) ? item : nil
  }
  func nearby(_ row: Contact) -> Bool {
    guard let date, call.uppercased() == row.call, stationCallsign.uppercased() == row.stationCall
    else { return false }
    let normalized = mode.uppercased().filter { $0 != "-" && $0 != " " }
    return floor(date.timeIntervalSince1970 / 60) == floor(row.when.timeIntervalSince1970 / 60)
      && ["DIGITALVOICE", row.logMode.uppercased()].contains(normalized)
  }
}

struct LogReply {
  let code: Int
  let body: Data
  var retry: TimeInterval = 60
}
actor LogAPI {
  typealias Transport = (URLRequest) async throws -> LogReply
  let send: Transport
  private let paced: Bool
  private var next: Date = .distantPast
  private var limited: [LogService: Date] = [:]
  init(paced: Bool = true, send: @escaping Transport) {
    self.paced = paced
    self.send = send
  }
  private func request(_ req: URLRequest, _ service: LogService) async throws -> LogReply {
    while true {
      try Task.checkCancellation()
      guard limited[service, default: .distantPast] <= Date() else { throw LogProblem.limited }
      if service != .wrl || !paced { break }
      let delay = next.timeIntervalSinceNow
      if delay <= 0 {
        next = Date().addingTimeInterval(req.httpBody == nil ? 1.5 : 3)
        break
      }
      try await Task.sleep(for: .seconds(min(3, delay)))
    }
    let reply = try await send(req)
    if reply.code == 429 {
      limited[service] = Date().addingTimeInterval(max(60, reply.retry))
      throw LogProblem.limited
    }
    if [401, 403].contains(reply.code) { throw LogProblem.access }
    return reply
  }
  private func escape(_ s: String) -> String {
    s.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? ""
  }
  func qrz(_ key: String, adif: String? = nil) async throws {
    guard LogService.qrz.valid(key) else { throw LogProblem.access }
    var req = URLRequest(url: URL(string: "https://logbook.qrz.com/api")!)
    req.httpMethod = "POST"
    req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
    req.setValue("Conduit-iPhone/0.166 (W3PTT, conduitradio.app)", forHTTPHeaderField: "User-Agent")
    let action = adif.map { "INSERT&ADIF=" + escape($0) } ?? "STATUS"
    req.httpBody = Data(("KEY=" + escape(key) + "&ACTION=" + action).utf8)
    let result = try await request(req, .qrz)
    guard result.code == 200 else { throw LogProblem.response }
    var fields = [String: String]()
    for pair in String(decoding: result.body, as: UTF8.self).split(whereSeparator: {
      $0 == "&" || $0.isNewline
    }) {
      let parts = pair.split(separator: "=", maxSplits: 1)
      if parts.count == 2 { fields[String(parts[0])] = String(parts[1]).removingPercentEncoding }
    }
    if fields["RESULT"] == "AUTH" { throw LogProblem.access }
    guard fields["RESULT"] == "OK", adif == nil || fields["COUNT"] == "1" else {
      throw LogProblem.response
    }
  }
  private func wrl(_ key: String, _ endpoint: String, _ payload: Data? = nil) async throws
    -> LogReply
  {
    guard LogService.wrl.valid(key),
      let url = URL(string: "https://api.worldradioleague.com/v1/" + endpoint)
    else { throw LogProblem.access }
    var req = URLRequest(url: url)
    req.setValue("Bearer " + key, forHTTPHeaderField: "Authorization")
    req.setValue("application/json", forHTTPHeaderField: "Accept")
    if let payload {
      req.httpMethod = "POST"
      req.httpBody = payload
      req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    }
    let reply = try await request(req, .wrl)
    guard reply.code == 200 && payload == nil || payload != nil && [201, 409].contains(reply.code)
    else { throw LogProblem.response }
    return reply
  }
  struct Envelope<T: Decodable>: Decodable { let data: T }
  struct Meta: Decodable { let nextCursor: String? }
  struct Page<T: Decodable>: Decodable {
    let data: [T]
    let meta: Meta
  }
  private func pages<T: Decodable>(_ key: String, _ path: String) async throws -> [T] {
    var items = [T]()
    var seen = Set<String>()
    var suffix = ""
    for _ in 0..<100 {
      let result = try await wrl(key, path + suffix)
      let page = try JSONDecoder().decode(Page<T>.self, from: result.body)
      guard page.data.count <= 100 else { throw LogProblem.response }
      items += page.data
      guard let cursor = page.meta.nextCursor, !cursor.isEmpty else { return items }
      guard cursor.utf8.count < 4096, seen.insert(cursor).inserted else {
        throw LogProblem.response
      }
      suffix = "&cursor=" + escape(cursor)
    }
    throw LogProblem.response
  }
  func books(_ key: String) async throws -> [WRLBook] {
    struct Me: Decodable { let environment: String }
    let result = try await wrl(key, "me")
    guard try JSONDecoder().decode(Envelope<Me>.self, from: result.body).data.environment == "live"
    else { throw LogProblem.access }
    let rows: [WRLBook] = try await pages(key, "logbooks?limit=100")
    return rows.filter { $0.isLocked != true }
  }
  func read(_ account: LogAccount, since: Date?) async throws -> [WRLRow] {
    guard let book = account.book else { throw LogProblem.access }
    let filter = since.map { "&since=" + escape($0.addingTimeInterval(-900).ISO8601Format()) } ?? ""
    let rows: [WRLRow] = try await pages(
      account.key, "contacts?limit=100&logbookId=" + book.uuidString.lowercased() + filter)
    guard rows.allSatisfy({ $0.logbookId == book && $0.date != nil }) else {
      throw LogProblem.response
    }
    return rows
  }
  func put(_ row: Contact, station: String, account: LogAccount) async throws {
    guard let book = account.book else { throw LogProblem.access }
    let payload = try JSONEncoder().encode(WRLRow(row, station: station, book: book))
    var reply = try await wrl(account.key, "contacts", payload)
    if reply.code == 409 {
      struct Duplicate: Decodable {
        struct Detail: Decodable {
          let code: String
          let existingContactId: UUID
        }
        let error: Detail
      }
      let detail = try JSONDecoder().decode(Duplicate.self, from: reply.body).error
      guard detail.code == "DUPLICATE_CONTACT" else { throw LogProblem.conflict }
      reply = try await wrl(
        account.key, "contacts/" + detail.existingContactId.uuidString.lowercased())
    }
    let remote = try JSONDecoder().decode(Envelope<WRLRow>.self, from: reply.body).data
    guard let match = remote.contact(station: station, book: book), row.sameQSO(match) else {
      throw LogProblem.conflict
    }
  }
}

extension LogAPI {
  private func digi(_ key: String, path: String, body: [String: Any]? = nil) async throws -> [String: Any] {
    guard LogService.digi.valid(key), let url = URL(string: "https://digiqsl.com/api/v1/" + path)
    else { throw LogProblem.access }
    var req = URLRequest(url: url)
    req.setValue("Bearer " + key, forHTTPHeaderField: "Authorization")
    req.setValue("application/json", forHTTPHeaderField: "Accept")
    if let body {
      req.httpMethod = "POST"
      req.setValue("application/json", forHTTPHeaderField: "Content-Type")
      req.httpBody = try JSONSerialization.data(withJSONObject: body)
    }
    let reply = try await request(req, .digi)
    guard (200..<300).contains(reply.code),
          let json = try JSONSerialization.jsonObject(with: reply.body) as? [String: Any],
          json["success"] as? Bool == true, let data = json["data"] as? [String: Any]
    else { throw LogProblem.response }
    return data
  }
  func checkDigi(_ key: String, call: String) async throws {
    let data = try await digi(key, path: "me")
    guard !call.isEmpty, (data["callsign"] as? String)?.uppercased() == call else { throw LogProblem.access }
  }
  func digiContact(_ key: String, adif: String, card: Bool, id: String?) async throws -> (label: String, id: String?) {
    if let id {
      var path = "sends"
      var label = "Status unavailable"
      for _ in 0..<10 {
        let data = try await digi(key, path: path)
        guard let rows = data["sends"] as? [[String: Any]] else { throw LogProblem.response }
        for row in rows where row["sendId"] as? String == id {
          switch row["state"] as? String {
          case "sent": label = "Card sent"
          case "failed": label = "Card failed"
          case "withdrawn": label = "Card withdrawn"
          case "queued": label = "Card queued"
          default: throw LogProblem.response
          }
        }
        guard !rows.isEmpty, let cursor = data["nextCursor"] as? String, !cursor.isEmpty else { break }
        path = "sends?cursor=" + escape(cursor)
      }
      guard label != "Status unavailable" else { throw LogProblem.response }
      return (label, id)
    }
    let data = try await digi(key, path: "qsos", body: ["adif": adif, "send": card])
    guard let rows = data["results"] as? [[String: Any]], rows.count == 1, let row = rows.first,
          let status = row["status"] as? String else { throw LogProblem.response }
    if status == "rejected" { throw LogProblem.invalid }
    guard ["created", "duplicate"].contains(status), let qso = row["qsoId"] as? String, !qso.isEmpty
    else { throw LogProblem.response }
    guard card else { return ("Logged", nil) }
    guard let send = row["send"] as? [String: Any] else { throw LogProblem.response }
    if send["status"] as? String == "queued", let id = send["sendId"] as? String, !id.isEmpty {
      return ("Card queued", id)
    }
    guard send["status"] as? String == "refused" else { throw LogProblem.response }
    switch send["reason"] as? String {
    case "noEmail": return ("Logged · no email on file", nil)
    case "already_sent", "not_unsent": return ("Logged · already handled", nil)
    case "no_own_background", "own_picture_missing", "card_not_saved", "OWN_BACKGROUND_REQUIRED", "CARD_REVIEW_REQUIRED":
      return ("Logged · check card design", nil)
    case "limit", "QSL_DAILY_QUOTA_EXCEEDED": return ("Logged · card limit reached", nil)
    case "c18.send.card_needs": return ("Logged · missing contact field (check RST)", nil)
    case "c18.send.missing_fields": return ("Logged · missing card field (check RST)", nil)
    case "c18.send.missing_details": return ("Logged · missing card details", nil)
    case "c18.send.card_power": return ("Logged · check station power", nil)
    case "no_station": return ("Logged · set up a sender station", nil)
    case "skip": return ("Logged · contact skipped by DigiQSL", nil)
    case "suppressed": return ("Logged · email suppressed", nil)
    case "noMailServer": return ("Logged · no recipient mail server", nil)
    case "c18.send.no_mail_domain": return ("Logged · missing email domain", nil)
    case "c18.email_format_invalid": return ("Logged · invalid email address", nil)
    case "DESIGN_LOCKED": return ("Logged · design unavailable on this plan", nil)
    case "DESIGN_UNAVAILABLE": return ("Logged · design unavailable", nil)
    case "paused": return ("Logged · sending paused after bounces", nil)
    case "failed": return ("Logged · send failed", nil)
    case "c18.send.submit_failed": return ("Logged · submission failed", nil)
    case "c18.send.queue_failed": return ("Logged · queue failed", nil)
    case "c18.send.to_yourself": return ("Logged · cannot send to yourself", nil)
    case "c18.send.placeholder_callsign": return ("Logged · placeholder call sign", nil)
    case "request_cap": return ("Logged · request limit reached", nil)
    case "same_card": return ("Logged · card covered by another entry", nil)
    default: return ("Logged · check card in DigiQSL", nil)
    }
  }
}
