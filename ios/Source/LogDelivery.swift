import Security
import SwiftUI

enum LogVault {
  static func query(_ service: LogService, _ call: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: "Conduit.Logbook." + service.rawValue,
      kSecAttrAccount as String: call,
    ]
  }
  static func get(_ service: LogService, _ call: String) -> LogAccount? {
    var q = query(service, call)
    q[kSecReturnData as String] = true
    var value: CFTypeRef?
    guard SecItemCopyMatching(q as CFDictionary, &value) == errSecSuccess, let data = value as? Data
    else { return nil }
    return try? JSONDecoder().decode(LogAccount.self, from: data)
  }
  static func store(
    _ account: LogAccount, _ service: LogService, _ call: String, missing: Bool = false
  ) -> Bool {
    guard !call.isEmpty, service.valid(account.key), service != .wrl || account.book != nil,
      let data = try? JSONEncoder().encode(account)
    else { return false }
    let q = query(service, call)
    let attrs: [String: Any] = [
      kSecValueData as String: data,
      kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
    ]
    let result = SecItemAdd(q.merging(attrs) { _, v in v } as CFDictionary, nil)
    if result == errSecDuplicateItem {
      return missing || SecItemUpdate(q as CFDictionary, attrs as CFDictionary) == errSecSuccess
    }
    return result == errSecSuccess
  }
  static func forget(_ service: LogService, _ call: String) -> Bool {
    SecItemDelete(query(service, call) as CFDictionary) == errSecSuccess
  }
}

extension LogAPI {
  static let live: LogAPI = {
    let config = URLSessionConfiguration.ephemeral
    config.httpCookieStorage = nil
    config.urlCache = nil
    config.urlCredentialStorage = nil
    config.timeoutIntervalForResource = 35
    let session = URLSession(configuration: config)
    return LogAPI { req in
      let (stream, res) = try await session.bytes(for: req, delegate: NoDirectoryRedirect())
      guard let http = res as? HTTPURLResponse else { throw LogProblem.response }
      var data = Data()
      for try await byte in stream {
        guard data.count < 2_097_152 else { throw LogProblem.response }
        data.append(byte)
      }
      return LogReply(
        code: http.statusCode, body: data,
        retry: Double(http.value(forHTTPHeaderField: "Retry-After") ?? "") ?? 60)
    }
  }()
}

@MainActor final class LogDelivery: ObservableObject {
  let api: LogAPI
  init(api: LogAPI = .live) { self.api = api }
  @Published var message = [LogService: String]()
  @Published var running = Set<LogService>()
  private var tasks = [LogService: Task<Void, Never>]()
  private var station = ""
  func activate(_ call: String, in library: Library) {
    if station != call {
      for task in tasks.values { task.cancel() }
      station = call
      message.removeAll()
    }
    guard !call.isEmpty else { return }
    for service in LogService.allCases {
      guard let a = LogVault.get(service, call), a.automatic else { continue }
      let pending = library.logs.contains {
        $0.stationCall == call && ($0.queue(service) == a.revision)
      }
      if service == .wrl,
        let attempt = UserDefaults.standard.object(forKey: "wrl.attempt." + a.revision.uuidString)
          as? Date, Date().timeIntervalSince(attempt) < (pending ? 300 : 3600)
      {
        continue
      }
      if pending || (service == .wrl && Date().timeIntervalSince(last(a) ?? .distantPast) > 3600) {
        start(service, a, call, library)
      }
    }
  }
  private func last(_ a: LogAccount) -> Date? {
    UserDefaults.standard.object(forKey: "wrl.last." + a.revision.uuidString) as? Date
  }
  enum HeardResult {
    case review, duplicate, saved(Contact)
  }

  func logHeard(_ contact: Contact, in library: Library) -> HeardResult {
    guard let owner = contact.stationCall, contact.eligible(for: owner),
          LogBand.options.contains(contact.band ?? "") else { return .review }
    if library.logs.contains(where: { $0.source != "Radio companion" && $0.covers(contact) }) {
      return .duplicate
    }
    // Promote a matching local draft without changing its timestamp or chosen band.
    let matches: (Contact) -> Bool = { $0.source != "Radio companion" && $0.covers(contact) }
    var row = library.suggestions.filter(matches).max(by: { $0.when < $1.when }) ?? contact
    if row.band == nil { row.band = contact.band }
    guard row.band == contact.band else { return .review }
    row.qrzStatus = "No upload recorded"
    let saved = save(row, in: library)
    library.suggestions.removeAll(where: matches)
    return .saved(saved)
  }

  @discardableResult
  func save(_ contact: Contact, in library: Library) -> Contact {
    var row = contact
    let call = row.stationCall ?? ""
    var requests = [LogService: LogAccount]()
    for s in LogService.allCases {
      guard !call.isEmpty, let a = LogVault.get(s, call), a.automatic else { continue }
      if !row.eligible(for: call) {
        row.status(s, "Check contact details")
        continue
      }
      if s != .wrl && (try? row.adif(call)) == nil {
        row.status(s, LogProblem.band.rawValue)
        continue
      }
      if library.logs.contains(where: { $0.sameQSO(row) }) {
        row.status(s, LogProblem.conflict.rawValue)
        continue
      }
      row.status(s, "Waiting to send", queue: a.revision)
      requests[s] = a
    }
    library.logs.insert(row, at: 0)
    for (s, a) in requests { start(s, a, call, library) }
    return row
  }
  private func deliverDigi(_ row: Contact, _ account: LogAccount, _ call: String,
                           _ library: Library, card: Bool) async {
    guard !Task.isCancelled, let index = library.logs.firstIndex(where: { $0.id == row.id && $0.sameQSO(row) }),
          library.logs[index].digiSendID == row.digiSendID,
          LogVault.get(.digi, call)?.revision == account.revision else { return }
    if row.digiSendID == nil {
      library.logs[index].status(.digi, "Check DigiQSL before retrying")
    }
    do {
      let adif = try row.digiSendID == nil ? account.digiRecord(row.adif(call)) : ""
      let result = try await api.digiContact(account.key, adif: adif, card: card, id: row.digiSendID)
      if let i = library.logs.firstIndex(where: { $0.id == row.id && $0.sameQSO(row) }) {
        library.logs[i].status(.digi, result.label)
        library.logs[i].digiSendID = result.id
      }
      message[.digi] = result.label
    } catch {
      let label = row.digiSendID != nil ? "No card update yet" : (error as? LogProblem ?? .response).rawValue
      message[.digi] = label
      if row.digiSendID == nil, let i = library.logs.firstIndex(where: { $0.id == row.id }) {
        library.logs[i].status(.digi, label)
      }
    }
  }
  func manualDigi(_ row: Contact, _ library: Library, card: Bool) {
    guard let call = row.stationCall, call == station, let a = LogVault.get(.digi, call),
          row.digiQueue != a.revision, running.insert(.digi).inserted else { return }
    tasks[.digi] = Task {
      await deliverDigi(row, a, call, library, card: card)
      running.remove(.digi)
      tasks[.digi] = nil
      if a.automatic && library.logs.contains(where: { $0.digiQueue == a.revision }) {
        start(.digi, a, call, library)
      }
    }
  }
  func start(_ service: LogService, _ a: LogAccount, _ call: String, _ library: Library) {
    guard running.insert(service).inserted else { return }
    message[service] = "Checking…"
    tasks[service] = Task {
      defer {
        running.remove(service)
        tasks[service] = nil
      }
      func check() throws {
        guard !Task.isCancelled, LogVault.get(service, call)?.revision == a.revision else {
          throw LogProblem.changed
        }
      }
      func pending() -> [Contact] {
        guard a.automatic else { return [] }
        return library.logs.filter { $0.stationCall == call && $0.queue(service) == a.revision }
      }
      func update(_ row: Contact, _ text: String) {
        if let i = library.logs.firstIndex(where: { $0.id == row.id && $0.sameQSO(row) }) {
          library.logs[i].status(service, text)
        }
      }
      do {
        repeat {
          try check()
          let batch = pending()
          if service == .wrl {
            guard let book = a.book else { throw LogProblem.access }
            let now = Date()
            let fullKey = "wrl.full." + a.revision.uuidString
            let full = UserDefaults.standard.object(forKey: fullKey) as? Date ?? .distantPast
            UserDefaults.standard.set(now, forKey: "wrl.attempt." + a.revision.uuidString)
            var since = now.timeIntervalSince(full) > 604800 ? nil : last(a)
            if let previous = since { since = min(previous, batch.map(\.when).min() ?? previous) }
            let remote = try await api.read(a, since: since)
            try check()
            let imported = remote.compactMap { $0.contact(station: call, book: book) }
            var merged = library.logs
            for item in imported {
              if let index = merged.firstIndex(where: { $0.sameQSO(item) }) {
                merged[index].status(.wrl, "Verified")
              } else if !merged.contains(where: { $0.id == item.id }) {
                merged.append(item)
              }
            }
            library.logs = merged.sorted { $0.when > $1.when }
            if since == nil { UserDefaults.standard.set(now, forKey: fullKey) }
            UserDefaults.standard.set(now, forKey: "wrl.last." + a.revision.uuidString)
            for row in batch {
              try check()
              if imported.contains(where: { $0.sameQSO(row) }) { continue }
              if imported.contains(where: { $0.id == row.id })
                || remote.contains(where: { $0.nearby(row) })
              {
                update(row, LogProblem.conflict.rawValue)
                message[service] = LogProblem.conflict.rawValue
                continue
              }
              update(row, "Check WRL before retrying")
              try await api.put(row, station: call, account: a)
              update(row, "Verified")
            }
          } else if service == .digi {
            for row in batch {
              try check()
              await deliverDigi(row, a, call, library, card: a.cards == true)
            }
          } else {
            for row in batch {
              try check()
              let adif = try row.adif(call)
              update(row, "Check QRZ before retrying")
              try await api.qrz(a.key, adif: adif)
              update(row, "Uploaded")
            }
          }
        } while !pending().isEmpty
        if message[service] == "Checking…" { message[service] = "Up to date" }
      } catch { message[service] = (error as? LogProblem ?? .response).rawValue }
    }
  }
}
extension Contact {
  func queue(_ s: LogService) -> UUID? { s == .digi ? digiQueue : s == .qrz ? qrzQueue : wrlQueue }
  mutating func status(_ s: LogService, _ value: String, queue: UUID? = nil) {
    if s == .digi {
      digiStatus = value
      digiQueue = queue
    } else if s == .qrz {
      qrzStatus = value
      qrzQueue = queue
    } else {
      wrlStatus = value
      wrlQueue = queue
    }
  }
}
