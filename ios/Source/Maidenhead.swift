import Foundation

struct Maidenhead: Equatable {
  var city = false
  var mapLabel: String { city ? "City estimate" : code }
  let code: String
  let latitude, longitude: Double
  init?(_ input: String) {
    let raw = input.trimmingCharacters(in: .whitespacesAndNewlines)
    guard raw.wholeMatch(of: /[A-Ra-r]{2}[0-9]{2}([A-Xa-x]{2})?/) != nil else { return nil }
    code = raw.uppercased()
    let b = code.utf8.map { Double($0) }
    longitude = -180 + 20 * (b[0] - 65) + 2 * (b[2] - 48) + (b.count == 4 ? 1 : (b[4] - 64.5) / 12)
    latitude = -90 + 10 * (b[1] - 65) + (b[3] - 48) + (b.count == 4 ? 0.5 : (b[5] - 64.5) / 24)
  }
  init?(latitude: Double, longitude: Double, precise: Bool = true) {
    guard (-90...90).contains(latitude), (-180...180).contains(longitude) else { return nil }
    let x = min(4319, Int((longitude + 180) * 12))
    let y = min(4319, Int((latitude + 90) * 24))
    let bytes = [65 + x / 240, 65 + y / 240, 48 + x / 24 % 10, 48 + y / 24 % 10,
                 65 + x % 24, 65 + y % 24]
    self.init(String(decoding: bytes.prefix(precise ? 6 : 4).map { UInt8($0) }, as: UTF8.self))
  }
  func improves(_ existing: String?) -> Bool {
    guard let old = existing.flatMap(Maidenhead.init) else { return true }
    return code.count > old.code.count
  }
  static func hamDB(_ data: Data, call: String) -> Self? {
    guard data.count <= 32768,
      let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let db = root["hamdb"] as? [String: Any],
      let messages = db["messages"] as? [String: Any], messages["status"] as? String == "OK",
      let record = db["callsign"] as? [String: Any],
      (record["call"] as? String)?.uppercased() == call
    else { return nil }
    return Self(record["grid"] as? String ?? "") ?? CityMap.shared?.find(record, field: "addr2")
  }
}

struct GridPath: Equatable {
  let heading: Double?
  let distance: Double
  let sameArea: Bool
  init(_ from: Maidenhead, _ to: Maidenhead) {
    let x = from.latitude * .pi / 180
    let y = to.latitude * .pi / 180
    let d = (to.longitude - from.longitude) * .pi / 180
    let east = sin(d) * cos(y)
    let north = cos(x) * sin(y) - sin(x) * cos(y) * cos(d)
    let length = hypot(east, north)
    distance = 6371 * atan2(length, sin(x) * sin(y) + cos(x) * cos(y) * cos(d))
    sameArea = from.code.hasPrefix(to.code) || to.code.hasPrefix(from.code)
    heading =
      sameArea || length < 1e-10
      ? nil : (atan2(east, north) * 180 / .pi + 360).truncatingRemainder(dividingBy: 360)
  }
  func summary(miles: Bool) -> String {
    if sameArea { return "Same grid area" }
    let amount = Int((distance * (miles ? 0.621371 : 1)).rounded())
    let range = "≈\(amount.formatted()) " + (miles ? "mi" : "km")
    guard let heading else { return range }
    let point = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"][Int((heading + 22.5) / 45) % 8]
    return "\(Int(heading.rounded())%360)° \(point)  ·  " + range
  }
}
