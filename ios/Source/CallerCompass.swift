import SwiftUI

struct BearingRequest: Equatable {
  let session: UUID
  let run: Int
  let call: String
  let origin: Maidenhead?
  let saved: Maidenhead?
  let lookup: Bool
  let seconds: Int
  var every = false
  var city: Maidenhead?
}

@MainActor final class CallerCompass: ObservableObject {
  @Published private(set) var display: Maidenhead?
  private(set) var current: BearingRequest?
  private var session: UUID?
  private var seen = [String:Int]()
  private var estimates = [String:Maidenhead]()
  private var retryService: ContinuousClock.Instant?
  private var failed = [String: ContinuousClock.Instant]()
  private var revision = 0
  // A timed compass card may disappear while the station is still speaking.
  func liveGrid(_ call: String, session: UUID) -> Maidenhead? {
    guard self.session == session, current?.call == call, current?.lookup == true else { return nil }
    return estimates[call]
  }
  func cityHint(_ call: String) -> Maidenhead? {
    if let hint = estimates[call], hint.city { return hint }
    return current?.call == call ? current?.city : nil
  }

  func show(
    _ request: BearingRequest?, fetch: (String) async throws -> Maidenhead? = CallerCompass.lookup
  ) async {
    guard !Task.isCancelled else { return }
    revision += 1
    let ticket = revision
    current = request
    display = nil
    guard let request else { return }
    if session != request.session {
      session = request.session
      seen.removeAll()
      estimates.removeAll()
    }
    let call = request.call
    if let run = seen[call], !request.every || run == request.run { return }
    var destination = request.saved ?? (request.lookup ? estimates[call] : nil)
    if destination == nil, request.lookup, call.wholeMatch(of: /[A-Z0-9]{3,15}/) != nil,
      call.contains(where: \.isNumber), call.contains(where: \.isLetter),
      retryService.map({ $0 <= .now }) ?? true,
      failed[call].map({ $0 <= .now }) ?? true
    {
      display = request.city
      do {
        destination = try await fetch(call)
      } catch {
        guard !Task.isCancelled, revision == ticket else { return }
        retryService = .now.advanced(by: .seconds(30))
      }
      guard !Task.isCancelled, revision == ticket else { return }
      if let destination { estimates[call] = destination } else if retryService.map({ $0 <= .now }) ?? true {
        failed = failed.filter { $0.value > .now }
        failed[call] = .now.advanced(by: .seconds(60))
      }
    }
    guard let destination = destination ?? request.city, !Task.isCancelled, revision == ticket else { return }
    seen[call] = request.run
    display = destination
    try? await Task.sleep(for: .seconds(max(1, min(15, request.seconds))))
    if revision == ticket { display = nil }
  }

  nonisolated private static let client: URLSession = {
    let config = URLSessionConfiguration.ephemeral
    config.timeoutIntervalForResource = 6
    config.urlCache = nil
    config.httpCookieStorage = nil
    return URLSession(configuration: config)
  }()
  nonisolated static func lookup(_ call: String) async throws -> Maidenhead? {
    guard let url = URL(string: "https://api.hamdb.org/v1/\(call.lowercased())/json/Relay") else {
      return nil
    }
    let (stream, response) = try await client.bytes(
      for: URLRequest(url: url), delegate: NoDirectoryRedirect())
    guard try LocationProvider.hasRecord(response, limit: 32768) else { return nil }
    var data = Data()
    for try await byte in stream {
      guard data.count < 32768 else { throw URLError(.dataLengthExceedsMaximum) }
      data.append(byte)
    }
    return Maidenhead.hamDB(data, call: call)
  }
}

private struct CallerGlobe: View {
  let grid: Maidenhead
  @State private var image: CGImage?

  nonisolated static func render(_ grid: Maidenhead) -> CGImage? {
    let mask = EarthView.coast
    guard !mask.isEmpty else { return nil }
    let n = 160
    let camera = GlobeCamera(latitude: grid.latitude, longitude: grid.longitude)
    var raster = GlobeRaster()
    let pixels = raster.render(camera, n, 2.0 / Double(n), mask, Date(), rotating: false)
    let bytes = pixels.withUnsafeBytes { Data($0) }
    guard let provider = CGDataProvider(data: bytes as CFData) else { return nil }
    return CGImage(width: n, height: n, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: n * 4,
      space: CGColorSpaceCreateDeviceRGB(),
      bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
      provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent)
  }

  var body: some View {
    ZStack {
      if let image {
        Image(decorative: image, scale: 1).resizable()
        Circle().stroke(.white.opacity(0.48), lineWidth: 1)
        Circle().fill(.orange).frame(width: 7, height: 7)
          .overlay(Circle().stroke(.white, lineWidth: 1.5)).shadow(radius: 1)
      } else {
        Image(systemName: "globe").resizable().foregroundStyle(.mint)
      }
    }.frame(width: 54, height: 54).accessibilityHidden(true)
      .task(id: grid.code) {
        image = nil
        let result = await Task.detached(priority: .userInitiated) { [grid] in Self.render(grid) }.value
        if !Task.isCancelled { image = result }
      }
  }
}

struct BearingCard: View {
  let label: String
  let from: Maidenhead?
  let to: Maidenhead
  var globe = false
  @AppStorage("bearingMiles") var miles = true
  var body: some View {
    let path = from.map { GridPath($0, to) }
    HStack(spacing: 14) {
      if globe { CallerGlobe(grid: to).id(to.code) } else {
      ZStack {
        Circle().stroke(.secondary.opacity(0.45), lineWidth: 1)
        ForEach(0..<24, id: \.self) { i in
          Capsule().fill(i == 0 ? Color.mint : Color.secondary)
            .frame(width: 1.5, height: i % 6 == 0 ? 6 : 3).offset(y: -23).rotationEffect(
              .degrees(Double(i) * 15))
        }
        if let angle = path?.heading {
          Image(systemName: "location.north.fill").font(.title2).rotationEffect(.degrees(angle))
        } else {
          Circle().frame(width: 8, height: 8)
        }
      }.frame(width: 54, height: 54).foregroundStyle(.mint).accessibilityHidden(true)
      }
      VStack(alignment: .leading, spacing: 4) {
        Text(label + " · " + to.mapLabel).font(.headline).lineLimit(2).minimumScaleFactor(0.75)
        Text(path?.summary(miles: miles) ?? "Approximate station location").font(.subheadline.monospacedDigit()).foregroundStyle(.mint)
      }
      Spacer(minLength: 0)
    }.accessibilityElement(children: .combine)
  }
}

struct CompassSettings: View {
  @ObservedObject var book: Library
  @AppStorage("callerGlobe") var globe = false
  @AppStorage("callerEvery") var every = false
  @AppStorage("bearingEnabled") var enabled = false
  @AppStorage("homeGrid") var home = ""
  @AppStorage("bearingLookup") var lookup = true
  @AppStorage("bearingMiles") var miles = true
  @AppStorage("bearingDuration") var duration = 4
  var body: some View {
    Form {
      Section {
        Toggle("Show caller location", isOn: $enabled)
        Picker("Display", selection: $globe) {
          Text("Compass").tag(false)
          Text("Globe").tag(true)
        }.pickerStyle(.segmented)
        Toggle("Every transmission", isOn: $every)
        Text(every ? "Show each time a station speaks." : "Show once per station on each connection.")
          .font(.footnote).foregroundStyle(.secondary)
        NavigationLink {
          GridEditor(book: book, initial: nil)
        } label: {
          LabeledContent("My grid", value: Maidenhead(home)?.code ?? "Set grid")
        }
        GPSGridButton()
        Picker("Distance", selection: $miles) {
          Text("Miles").tag(true)
          Text("Kilometers").tag(false)
        }
        Stepper("Show for \(duration) seconds", value: $duration, in: 2...15)
      } footer: {
        Text(
          "The dot marks the center of the caller’s grid. Set your own grid for compass direction and approximate distance."
        )
      }
      Section {
        Toggle("HamDB lookup", isOn: $lookup)
      } footer: {
        Text(
          "While Home is visible and caller location is on, send heard call signs to HamDB for missing grids. Directory locations are approximate. Saved grids take priority."
        )
      }
      Section("Preview") {
        BearingCard(
          label: "Example", from: Maidenhead(home) ?? Maidenhead("EL98")!, to: Maidenhead("IO91")!, globe: globe)
        if Maidenhead(home) == nil {
          Text("Sample route from EL98 to IO91").font(.footnote).foregroundStyle(.secondary)
        }
      }
      Section("Station grids") {
        NavigationLink {
          GridEditor(book: book, initial: "")
        } label: {
          Label("Add station grid", systemImage: "plus")
        }
        ForEach(book.grids.keys.sorted(), id: \.self) { call in
          NavigationLink {
            GridEditor(book: book, initial: call)
          } label: {
            LabeledContent(call, value: book.grids[call] ?? "")
          }
        }
      }
    }.navigationTitle("Caller compass").navigationBarTitleDisplayMode(.inline)
  }
}

struct GridEditor: View {
  @ObservedObject var book: Library
  let initial: String?
  @State private var call = ""
  @State private var grid = ""
  @AppStorage("homeGrid") var home = ""
  @Environment(\.dismiss) var dismiss
  var body: some View {
    Form {
      Section {
        if initial == "" { TextField("Call sign", text: $call) }
        if initial == nil { GPSGridButton { grid = $0 } }
        TextField("Grid, e.g. FN31 or FN31PR", text: $grid)
      } footer: {
        Text("Use a four or six character Maidenhead locator.")
      }
      .textInputAutocapitalization(.characters).autocorrectionDisabled()
      let key = PreferredName.key(call)
      let locator = Maidenhead(grid)
      if let key, initial == "", let old = book.grids[key] {
        Text("This replaces \(key)’s saved grid \(old).")
      }
      Button("Save grid") {
        guard let locator else { return }
        if initial == nil { home = locator.code } else if let key { book.grids[key] = locator.code }
        dismiss()
      }.disabled(locator == nil || (initial != nil && key == nil))
      if initial == nil ? !home.isEmpty : (initial.flatMap { book.grids[$0] } != nil) {
        Button("Remove grid", role: .destructive) {
          if let initial { book.grids[initial] = nil } else { home = "" }
          dismiss()
        }
      }
    }.navigationTitle(initial == nil ? "My grid" : initial == "" ? "Station grid" : initial ?? "")
      .navigationBarTitleDisplayMode(.inline)
      .onAppear {
        call = initial ?? ""
        grid = initial.map { book.grids[$0] ?? "" } ?? home
      }
  }
}

#if targetEnvironment(simulator)
  extension CallerCompass {
    static func check() async {
      let model = CallerCompass()
      let row = Data(#"{"results":[{"id":1234567,"callsign":"LA1ABC","city":"Oslo","country":"Norway"}]}"#.utf8)
      let hint = DirectoryEntry.parse(row, id: "1234567")?.city
      precondition(hint?.mapLabel == "City estimate" && hint?.code == Maidenhead(latitude: 59.91273, longitude: 10.74609)?.code)
      precondition(CityMap.shared?.find(["city":"Springfield","country":"USA"]) == nil)
      precondition(CityMap.shared?.find(["city":"Portland","state":"Oregon","country":"USA"])?.code.hasPrefix("CN85") == true)
      precondition(CityMap.shared?.find(["state":"Oslo","country":"Norway"]) == nil)
      let ham = Data(#"{"hamdb":{"messages":{"status":"OK"},"callsign":{"call":"LA1ABC","addr2":"Oslo","country":"Norway"}}}"#.utf8)
      precondition(Maidenhead.hamDB(ham,call:"LA1ABC") == hint)
      precondition(Maidenhead.hamDB(ham,call:"LA2ABC") == nil)
      let pin = BearingRequest(session: UUID(),run: 1,call: "LA1ABC",origin: nil,saved: nil,lookup: true,seconds: 1,city: hint)
      let upgrade = Task { @MainActor in
        await model.show(pin) { _ in
          try await Task.sleep(for: .milliseconds(250))
          return Maidenhead("JO59AX")
        }
      }
      try? await Task.sleep(for: .milliseconds(90))
      precondition(model.display == hint && CallerGlobe.render(hint!) != nil)
      try? await Task.sleep(for: .milliseconds(300))
      precondition(model.display?.mapLabel == "JO59AX")
      upgrade.cancel()
      await upgrade.value
      precondition(model.liveGrid(pin.call, session: pin.session)?.code == "JO59AX")
      precondition(model.liveGrid(pin.call, session: UUID()) == nil)
      var session = UUID()
      func make(_ call: String, _ grid: String? = nil, lookup: Bool = true) -> BearingRequest {
        BearingRequest(
          session: session, run: 1, call: call, origin: Maidenhead("EL98")!,
          saved: grid.flatMap(Maidenhead.init), lookup: lookup, seconds: 1)
      }
      let never: (String) async throws -> Maidenhead? = { _ in fatalError("unexpected lookup") }
      let outage = CallerCompass()
      await outage.show(make("N1ABC")) { _ in throw URLError(.notConnectedToInternet) }
      await outage.show(make("N2ABC"), fetch: never)
      outage.retryService = .now
      var retries = 0
      await outage.show(make("N1ABC")) { _ in retries += 1; return nil }
      precondition(retries == 1)
      await model.show(make("N0ABC", lookup: false), fetch: never)
      await model.show(make("N0ABC/P"), fetch: never)
      var attempts = 0
      await model.show(make("N0XYZ")) { _ in
        attempts += 1
        return nil
      }
      await model.show(make("N0XYZ"), fetch: never)
      precondition(attempts == 1 && model.display == nil)
      let old = Task { @MainActor in
        await model.show(make("N0ABC")) { _ in
          try await Task.sleep(for: .milliseconds(180))
          return Maidenhead("FN31")
        }
      }
      try? await Task.sleep(for: .milliseconds(50))
      let saved = make("N0XYZ", "IO91")
      let next = Task { @MainActor in await model.show(saved, fetch: never) }
      await old.value
      precondition(model.current == saved && model.display?.code == "IO91")
      await next.value
      precondition(model.display == nil)
      await model.show(make("N0XYZ"), fetch: never)
      let repeatCall = BearingRequest(session: session, run: 2, call: "N0XYZ", origin: nil,
        saved: Maidenhead("IO91"), lookup: false, seconds: 1, every: true)
      let again = Task { @MainActor in await model.show(repeatCall, fetch: never) }
      try? await Task.sleep(for: .milliseconds(100))
      precondition(model.display?.code == "IO91")
      again.cancel()
      await again.value
      await model.show(repeatCall, fetch: never)
      precondition(model.display == nil && CallerGlobe.render(Maidenhead("IO91")!) != nil)
      session = UUID()
      let rejoin = Task { @MainActor in
        await model.show(make("N0ABC")) { _ in Maidenhead("FN31") }
      }
      try? await Task.sleep(for: .milliseconds(100))
      precondition(model.display?.code == "FN31")
      await model.show(nil, fetch: never)
      rejoin.cancel()
      await rejoin.value
      precondition(model.display == nil)
      try! "PASS".write(
        to: URL.documentsDirectory.appendingPathComponent("bearing-check.txt"), atomically: true,
        encoding: .utf8)
    }
  }
#endif
