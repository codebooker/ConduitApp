import SwiftUI
import CoreLocation

@MainActor final class TransmitWeather: NSObject, ObservableObject, @preconcurrency CLLocationManagerDelegate {
  @Published private(set) var reading: LocalTemperature?
  @Published private(set) var status = "Locating…"
  @Published private(set) var denied = false
  private var manager: CLLocationManager?
  private var fetch: Task<Void, Never>?
  private var area = ""
  private var lastFix = Date.distantPast
  private var nextCheck = Date.distantPast
  private var locating = false
  private var timeout: Task<Void, Never>?

  func run() async {
    let service = CLLocationManager()
    manager = service
    service.desiredAccuracy = kCLLocationAccuracyKilometer
    service.delegate = self
    defer {
      if service === manager {
        service.delegate = nil
        service.stopUpdatingLocation()
        manager = nil
        clear()
      }
    }
    locationManagerDidChangeAuthorization(service)
    while !Task.isCancelled && manager === service {
      do { try await Task.sleep(for: .seconds(120)) } catch { return }
      locate(service)
    }
  }
  private func clear() {
    fetch?.cancel()
    fetch = nil
    timeout?.cancel()
    locating = false
    area = ""
    reading = nil
    nextCheck = .distantPast
    lastFix = .distantPast
    status = "Locating…"
  }
  func locationManagerDidChangeAuthorization(_ service: CLLocationManager) {
    guard manager === service else { return }
    denied = false
    switch service.authorizationStatus {
    case .notDetermined: service.requestWhenInUseAuthorization()
    case .authorizedWhenInUse, .authorizedAlways: locate(service)
    default:
      clear()
      denied = true
      status = "Allow location"
    }
  }
  private func locate(_ service: CLLocationManager) {
    guard manager === service, !locating,
          [.authorizedAlways, .authorizedWhenInUse].contains(service.authorizationStatus) else { return }
    locating = true
    if reading == nil { status = "Locating…" }
    service.requestLocation()
    timeout?.cancel()
    timeout = Task { [weak self] in
      do { try await Task.sleep(for: .seconds(20)) } catch { return }
      guard let self, self.manager === service, self.locating else { return }
      service.stopUpdatingLocation()
      self.unavailable()
    }
  }
  private func unavailable() {
    timeout?.cancel()
    locating = false
    if Date().timeIntervalSince(lastFix) > 300 { clear() }
    status = "Location unavailable"
  }
  func locationManager(_ service: CLLocationManager, didFailWithError error: Error) {
    guard service === manager, locating else { return }
    unavailable()
  }
  func locationManager(_ service: CLLocationManager, didUpdateLocations fixes: [CLLocation]) {
    guard service === manager, locating else { return }
    guard let fix = fixes.last, (0...50000).contains(fix.horizontalAccuracy),
          abs(fix.timestamp.timeIntervalSinceNow) < 300,
          let region = LocalTemperature.area(fix.coordinate.latitude, fix.coordinate.longitude)
    else { unavailable(); return }
    timeout?.cancel()
    locating = false
    lastFix = fix.timestamp
    if region != area {
      fetch?.cancel()
      reading = nil
      area = region
    } else if Date() < nextCheck, reading?.fresh(at: Date()) == true { return }
    nextCheck = Date().addingTimeInterval(900)
    status = "Checking weather…"
    fetch = Task {
      do {
        let value = try await Self.download(region)
        guard !Task.isCancelled, service === manager, area == region else { return }
        reading = value
        status = "Weather unavailable"
      } catch {
        guard !Task.isCancelled, service === manager, area == region else { return }
        nextCheck = .distantPast
        status = "Weather unavailable"
      }
    }
  }
  nonisolated private static func download(_ region: String) async throws -> LocalTemperature {
    let config = URLSessionConfiguration.ephemeral
    config.urlCache = nil
    config.httpCookieStorage = nil
    config.urlCredentialStorage = nil
    config.timeoutIntervalForResource = 10
    let session = URLSession(configuration: config)
    defer { session.invalidateAndCancel() }
    let url = URL(string: "https://api.open-meteo.com/v1/forecast?" + region
      + "&current=temperature_2m&timeformat=unixtime&timezone=auto")!
    let (bytes, response) = try await session.bytes(from: url, delegate: NoDirectoryRedirect())
    guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
    var data = Data()
    for try await byte in bytes {
      guard data.count < 65536 else { throw URLError(.dataLengthExceedsMaximum) }
      data.append(byte)
    }
    let value = try JSONDecoder().decode(LocalTemperature.self, from: data)
    guard value.fresh(at: Date()) else { throw URLError(.badServerResponse) }
    return value
  }
}

struct TransmitLocalLine: View {
  @ObservedObject var weather: TransmitWeather
  @AppStorage("txF") private var fahrenheit = true
  @AppStorage("txWeather") private var temperature = false
  var body: some View {
    TimelineView(.everyMinute) { context in
      let value = temperature && weather.reading?.fresh(at: context.date) == true ? weather.reading : nil
      let zone = value.flatMap { TimeZone(identifier: $0.timezone) } ?? .autoupdatingCurrent
      let clock = context.date.formatted(Date.FormatStyle(date: .omitted, time: .shortened, timeZone: zone))
      Text("Local  " + clock + (temperature ? "  ·  " + (value?.degrees(fahrenheit: fahrenheit) ?? weather.status) : ""))
        .font(.subheadline.weight(.semibold)).monospacedDigit().foregroundStyle(mint)
        .multilineTextAlignment(.center).accessibilityIdentifier("transmit.localTime")
    }
  }
}

struct TransmitLocalOptions: View {
  @ObservedObject var weather: TransmitWeather
  @AppStorage("txClock") private var clock = false
  @AppStorage("txWeather") private var temperature = false
  @AppStorage("txF") private var fahrenheit = true
  var body: some View {
    RadioGroup("While transmitting") {
      RadioToggle(title: "Local time", detail: "Show the time above the TX meter.", enabled: Binding(
        get: { clock }, set: { clock = $0; if !$0 { temperature = false } }))
      if clock {
        RadioToggle(title: "Local temperature", detail: "Send approximate coordinates to Open-Meteo while Conduit is open.", enabled: $temperature)
        TransmitLocalLine(weather: weather).frame(maxWidth: .infinity).padding()
        if temperature && weather.denied {
          SwiftUI.Link("Open location settings", destination: URL(string: UIApplication.openSettingsURLString)!).padding()
        }
      }
    }
    if clock && temperature {
      RadioGroup("Temperature") {
        Picker("Temperature unit", selection: $fahrenheit) {
          Text("Fahrenheit °F").tag(true)
          Text("Celsius °C").tag(false)
        }.pickerStyle(.segmented).padding()
        SwiftUI.Link("Weather by Open-Meteo · CC BY 4.0", destination: URL(string: "https://open-meteo.com/")!)
          .font(.footnote).padding(.bottom, 14)
      }
    }
  }
}
