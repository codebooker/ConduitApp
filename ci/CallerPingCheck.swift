import Foundation

@main struct CallerPingCheck {
  @MainActor static func main() async {
    for term in ["temperature", "weather", "local time"] {
      precondition(SettingsFilter(term).includes("Radio") && SettingsFilter(term).matches("Push to talk"))
    }
    precondition(LocalTemperature.area(12.346, -70.124) == "latitude=12.35&longitude=-70.12")
    precondition(LocalTemperature.area(91, 0) == nil)
    let sample = Data(#"{"current":{"temperature_2m":20,"time":10000},"timezone":"America/New_York"}"#.utf8)
    let estimate = try! JSONDecoder().decode(LocalTemperature.self, from: sample)
    precondition(estimate.degrees(fahrenheit: true) == "68°F" && estimate.degrees(fahrenheit: false) == "20°C")
    precondition(estimate.fresh(at: Date(timeIntervalSince1970: 10030)))
    precondition(!estimate.fresh(at: Date(timeIntervalSince1970: 12401)))
    precondition(!estimate.fresh(at: Date(timeIntervalSince1970: 9879)))
    for term in ["call sign", "DMR ID", "P25 radio ID", "NXDN ID", "callsign"] {
      let filter = SettingsFilter(term)
      precondition(filter.includes("Station") && filter.matches("Call sign & radio IDs"))
    }
    precondition(SettingsFilter("BrandMeister master").matches("DMR networks"))
    precondition(SettingsFilter("HamDB").matches("Caller compass"))
    precondition(SettingsFilter("IAX node").matches("IAX Direct"))
    precondition(SettingsFilter("radio notifications").matches("Live Activity"))
    precondition(SettingsFilter("Favorites").empty)
    print("PASS station settings search")
    var ping = RadioDeadline.ServerPing()
    let base: UInt64 = 50_000_000_000
    let ms: UInt64 = 1_000_000
    let waiting = "Waiting for reply"
    ping.replied(base)
    precondition(ping.text(at: base) == waiting)
    ping.sent(base, replacing: false)
    ping.replied(base + 42 * ms)
    ping.replied(base + 100 * ms)
    precondition(ping.text(at: base + 100 * ms) == "42 ms")
    ping.sent(base + 200 * ms, replacing: true)
    ping.replied(base + 250 * ms)
    precondition(ping.text(at: base + 260 * ms) == "42 ms")
    precondition(ping.text(at: base + 12000 * ms) == waiting)
    ping.sent(base, replacing: false)
    ping.replied(base - 1)
    precondition(ping.text(at: base + 12000 * ms) == waiting)
    ping.sent(base, replacing: false)
    ping.replied(base + 1)
    precondition(ping.text(at: base + ms) == "<1 ms")

    let response = Data(#"{"results":[{"id":1234567,"callsign":"N0ABC","fname":"Alex"}]}"#.utf8)
    precondition(DirectoryEntry.parse(response, id: "N0XYZ") == nil)
    precondition(DirectoryEntry.parse(response, id: "1234567")?.label == "Alex · N0ABC")
    let ids = RadioDirectory(fetch: { url, key in
      precondition(url.absoluteString == "https://radioid.net/api/users?callsign=N0ABC")
      return DirectoryEntry.parse(response, id: key)
    })
    for value in ["1234567", "Unknown", "N0ABC&foo", "N0ABC?"] {
      precondition(DirectoryDemand.current(enabled: true, visible: true, connected: true,
                                            id: value, byCall: true) == .idle)
    }
    await ids.apply(.current(enabled: true, visible: true, connected: true, id: "N0ABC", byCall: true))
    precondition(ids.label("N0ABC") == "Alex · N0ABC")
    await ids.apply(.off)
    precondition(ids.label("N0ABC") == "N0ABC")
    print("PASS DMR server timing, exact caller matches and disabling lookups")
  }
}
