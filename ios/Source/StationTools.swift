import CoreLocation
import SwiftUI

struct AssignStation: View {
  @ObservedObject var book: Library
  let owner: String
  let rows: [Contact]
  @State private var pending: Set<UUID> = []
  @State private var confirm = false
  var body: some View {
    let missing = rows.filter(\.unassigned)
    if !missing.isEmpty {
      if let station = PreferredName.key(owner) {
        Button {
          pending = Set(missing.map(\.id))
          confirm = true
        } label: {
          Label(missing.count == 1 ? "Set my call sign to \(station) for this contact"
            : "Assign \(missing.count) older contacts to \(station)", systemImage: "person.crop.circle.badge.checkmark")
        }
        .alert("Were you operating as \(station)?", isPresented: $confirm) {
          Button("Cancel", role: .cancel) {}
          Button("Assign to \(station)") {
            book.logs = Contact.assigning(pending, to: station, in: book.logs)
          }
        } message: {
          Text("Only the \(pending.count) selected entries missing your call sign will change. If you used several call signs, open each contact separately. Nothing is uploaded.")
        }
      } else {
        Text("Set your call sign in Station setup to assign older contacts.")
      }
    }
  }
}

@MainActor private final class GridFix: NSObject, ObservableObject, @preconcurrency CLLocationManagerDelegate {
  @Published var waiting = false
  @Published var note = ""
  private var manager: CLLocationManager?
  private var apply: ((String) -> Void)?
  private var requested = false

  func start(_ completion: @escaping (String) -> Void) {
    guard !waiting else { return }
    let service = CLLocationManager()
    manager = service
    apply = completion
    note = ""
    waiting = true
    service.desiredAccuracy = kCLLocationAccuracyHundredMeters
    service.delegate = self
    locationManagerDidChangeAuthorization(service)
  }

  func cancel() {
    manager?.delegate = nil
    manager?.stopUpdatingLocation()
    manager = nil
    requested = false
    waiting = false
    apply = nil
  }

  func locationManagerDidChangeAuthorization(_ service: CLLocationManager) {
    guard service === manager else { return }
    switch service.authorizationStatus {
    case .notDetermined:
      if !requested { requested = true; service.requestWhenInUseAuthorization() }
    case .authorizedAlways, .authorizedWhenInUse:
      guard note.isEmpty else { return }
      note = "Finding your grid…"
      service.requestLocation()
    default:
      note = "Allow location in Settings → Conduit or enter your grid manually."
      cancel()
    }
  }

  func locationManager(_ service: CLLocationManager, didUpdateLocations fixes: [CLLocation]) {
    guard service === manager else { return }
    defer { cancel() }
    guard let fix = fixes.last, abs(fix.timestamp.timeIntervalSinceNow) < 120,
      (0...50000).contains(fix.horizontalAccuracy),
      let grid = Maidenhead(latitude: fix.coordinate.latitude, longitude: fix.coordinate.longitude,
        precise: fix.horizontalAccuracy <= 1000 && service.accuracyAuthorization == .fullAccuracy)
    else {
      note = "No recent location. Try again or enter your grid."
      return
    }
    note = "Current grid · " + grid.code
    apply?(grid.code)
  }

  func locationManager(_ service: CLLocationManager, didFailWithError error: Error) {
    guard service === manager else { return }
    note = "Location unavailable. Try again or enter your grid."
    cancel()
  }
}

struct GPSGridButton: View {
  @StateObject private var fix = GridFix()
  @AppStorage("homeGrid") private var home = ""
  var fill: ((String) -> Void)? = nil
  var body: some View {
    Button {
      fix.start { value in
        if let fill { fill(value) } else { home = value }
      }
    } label: {
      Label("Use current location", systemImage: "location.fill")
    }.disabled(fix.waiting).onDisappear { fix.cancel() }
    if !fix.note.isEmpty { Text(fix.note).font(.footnote).foregroundStyle(.secondary) }
  }
}
