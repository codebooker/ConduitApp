import Foundation

@main struct DigiCheck {
  static func main() async throws {
    var legacy = Contact(call: "N0ABC", destination: "M17-M17 C", stationCall: "K1XYZ", wrlStatus: "Verified", digiStatus: LogProblem.band.rawValue)
    precondition(legacy.needsDigiBand)
    legacy.fillDigiBand("invalid")
    precondition(legacy.needsDigiBand)
    legacy.fillDigiBand("70CM")
    legacy.fillDigiBand("2M")
    let record = try legacy.adif("K1XYZ")
    precondition(record.contains("<BAND:4>70CM") && record.contains("<SUBMODE:3>M17"))
    precondition(legacy.wrlStatus == "Verified" && legacy.digiStatus == nil)
    let token = String(repeating: "test", count: 16)
    var account = LogAccount(key: token)
    let previous = try JSONDecoder().decode(LogAccount.self, from: JSONEncoder().encode(account))
    precondition(previous.digiRecord("<EOR>") == "<RST_SENT:2>59<EOR>")
    account.sentReport = ""
    let blank = try JSONDecoder().decode(LogAccount.self, from: JSONEncoder().encode(account))
    precondition(blank.digiRecord("<EOR>") == "<EOR>")
    account.sentReport = "57"
    precondition(account.digiRecord("<EOR>") == "<RST_SENT:2>57<EOR>")
    let api = LogAPI(paced: false) { req in
      precondition(req.url?.host == "digiqsl.com")
      precondition(req.value(forHTTPHeaderField: "Authorization") == "Bearer " + token)
      var data: [String: Any]
      switch req.url?.path {
      case "/api/v1/me":
        precondition(req.httpBody == nil)
        data = ["callsign": "N0ABC"]
      case "/api/v1/qsos":
        let body = try JSONSerialization.jsonObject(with: req.httpBody!) as! [String: Any]
        precondition(req.httpMethod == "POST" && body.count == 2)
        var row: [String: Any] = ["qsoId": "1", "status": "duplicate"]
        if body["send"] as! Bool {
          if body["adif"] as? String == "missing" {
            row["send"] = ["status": "refused", "reason": "c18.send.card_needs"]
          } else if body["adif"] as? String == "refused" {
            row["send"] = ["status": "refused", "reason": "noEmail"]
          } else { row["send"] = ["status": "queued", "sendId": "demo"] }
        }
        data = ["results": [row]]
      case "/api/v1/sends":
        precondition(req.httpBody == nil)
        data = ["sends": [["sendId": "demo", "state": "sent"]]]
      default: fatalError()
      }
      return LogReply(code: 200, body: try JSONSerialization.data(withJSONObject: ["success":true, "data":data]))
    }
    try await api.checkDigi(token, call: "N0ABC")
    do { try await api.checkDigi(token, call: "N0XYZ"); fatalError() } catch LogProblem.access {}
    let plain = try await api.digiContact(token, adif: "test", card: false, id: nil)
    precondition(plain.label == "Logged" && plain.id == nil)
    let refused = try await api.digiContact(token, adif: "refused", card: true, id: nil)
    precondition(refused.label == "Logged · no email on file" && refused.id == nil)
    let missing = try await api.digiContact(token, adif: "missing", card: true, id: nil)
    precondition(missing.label.contains("check RST"))
    let queued = try await api.digiContact(token, adif: "test", card: true, id: nil)
    precondition(queued.label == "Card queued" && queued.id == "demo")
    let refreshed = try await api.digiContact(token, adif: "test", card: false, id: queued.id)
    precondition(refreshed.label == "Card sent")
    print("PASS Swift DigiQSL account, log only, duplicate, refusal, queued and sent")
  }
}
