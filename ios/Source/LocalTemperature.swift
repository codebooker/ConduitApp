import Foundation

struct LocalTemperature: Decodable {
  struct Reading: Decodable {
    let temperature_2m: Double
    let time: TimeInterval
  }
  let current: Reading
  let timezone: String

  static func area(_ lat: Double, _ lon: Double) -> String? {
    guard abs(lat) <= 90, abs(lon) <= 180 else { return nil }
    return String(format: "latitude=%.2f&longitude=%.2f", locale: Locale(identifier: "en_US_POSIX"), lat, lon)
  }
  func fresh(at date: Date) -> Bool {
    (-100...70).contains(current.temperature_2m)
      && (-120...2400).contains(date.timeIntervalSince1970 - current.time)
  }
  func degrees(fahrenheit: Bool) -> String {
    let c = current.temperature_2m
    return String(Int(floor((fahrenheit ? c * 1.8 + 32 : c) + 0.5))) + (fahrenheit ? "°F" : "°C")
  }
}
