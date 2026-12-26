import SwiftUI

struct GlobePage: View {
  @ObservedObject var book: Library
  let calls: [String]
  let owner: String
  @AppStorage("homeGrid") private var homeCode = ""
  @AppStorage("bearingMiles") private var miles = true
  @AppStorage private var lookup: Bool
  @AppStorage private var cityLookup: Bool
  @AppStorage private var cityCache: Data
  @State private var cities = [String:String]()
  @AppStorage private var cache: Data
  @Environment(\.scenePhase) private var phase
  @Environment(\.accessibilityReduceMotion) private var reduce
  @State private var camera = GlobeCamera()
  @State private var rotating = false
  @State private var selected: String?
  @State private var presented = false
  @State private var estimates = [String: String]()
  @State private var checking: String?
  @State private var upgrades = Set<String>()
  @State private var attempted = Set<String>()
  @State private var paused = Set<LocationProvider>()
  private func retryMissing() {
    attempted.removeAll()
    paused.removeAll()
    retry += 1
    browsing = false
  }
  @State private var retry = 0
  @State private var browsing = false
  @State private var nearby = Set<String>()
  @State private var query = ""
  @State private var settings = false
  @State private var clock = 0
  private let preview: [String: String]
  init(book: Library, logs: [Contact], owner: String, preview: [String: String] = [:]) {
    self.book = book
    self.owner = owner
    self.preview = preview
    let key = "globe." + owner.uppercased()
    _cityLookup = AppStorage(wrappedValue: false, key + ".cityLookup")
    _cityCache = AppStorage(wrappedValue: Data(), key + ".cities")
    _lookup = AppStorage(wrappedValue: false, key + ".lookup")
    _cache = AppStorage(wrappedValue: Data(), key + ".estimates")
    calls = Set(
      logs.compactMap { row -> String? in
        guard !owner.isEmpty, row.stationCall?.uppercased() == owner.uppercased(),
          let key = PreferredName.key(row.call), key != owner.uppercased()
        else { return nil }
        return key
      }
    ).sorted()
  }
  private var home: Maidenhead? { Maidenhead(preview.isEmpty ? homeCode : "EL98") }
  private func grid(_ call: String) -> Maidenhead? {
    if let grid = (preview[call] ?? book.grids[call] ?? estimates[call]).flatMap(Maidenhead.init) { return grid }
    guard preview.isEmpty, var hint = cities[call].flatMap(Maidenhead.init) else { return nil }
    hint.city = true
    return hint
  }
  @State private var pins = [GlobePin]()
  private func refreshPins() {
    pins = calls.compactMap { call in grid(call).map { GlobePin(id: call, grid: $0) } }
  }
  private func focus(_ grid: Maidenhead?) {
    rotating = false
    if let grid {
      camera.latitude = grid.latitude
      camera.longitude = grid.longitude
    }
  }
  private func choose(_ id: String) {
    selected = id
    focus(grid(id))
  }
  private var active: Bool { presented && phase == .active && !browsing && !settings }
  private var online: Bool { active && (lookup || cityLookup) && preview.isEmpty }
  private var coarse: [String] {
    calls.filter {
      book.grids[$0] == nil && estimates[$0]?.count == 4
        && $0.wholeMatch(of: /[A-Z0-9]{3,15}/) != nil
    }
  }
  private func locate() async {
    guard online else { return }
    defer { checking = nil }
    for call in calls {
      guard !Task.isCancelled, online else { return }
      guard book.grids[call] == nil, call.wholeMatch(of: /[A-Z0-9]{3,15}/) != nil else { continue }
      for radio in [false, true] {
        let source: LocationProvider = radio ? .radioID : .hamDB
        if paused.contains(source) { continue }
        let key = radio ? "city." + call : call
        if radio {
          guard cityLookup, grid(call) == nil, !attempted.contains(key) else { continue }
        } else {
          guard lookup, upgrades.contains(call) || (!attempted.contains(key) && estimates[call] == nil)
          else { continue }
        }
        guard !Task.isCancelled, online else { return }
        checking = call
        let result: Maidenhead?
        do {
          result = radio ? try await RadioDirectory.cityForCall(call) : try await CallerCompass.lookup(call)
        } catch {
          guard !Task.isCancelled, online else { return }
          paused.insert(source)
          result = nil
        }
        guard !Task.isCancelled, online, radio ? cityLookup : lookup else { return }
        attempted.insert(key)
        if !radio { upgrades.remove(call) }
        if let result, book.grids[call] == nil {
          if result.city && estimates[call] == nil {
            cities[call] = result.code
            if let data = try? JSONEncoder().encode(cities) { cityCache = data }
          } else if !result.city && result.improves(estimates[call]) {
            estimates[call] = result.code
            if let encoded = try? JSONEncoder().encode(estimates) { cache = encoded }
          }
        }
        do { try await Task.sleep(for: .seconds(1)) } catch { return }
      }
    }
  }
  private var orderedStations: [String] {
    var missing = [String]()
    var mapped = [String]()
    for call in calls where nearby.isEmpty || nearby.contains(call) {
      let location = grid(call)
      let label = PreferredName.label(call, book.names) + " " + (location?.mapLabel ?? "")
      if !query.isEmpty && !label.localizedStandardContains(query) { continue }
      if location == nil { missing.append(call) } else { mapped.append(call) }
    }
    return missing + mapped
  }
  private var visibleCount: Int {
    pins.filter { camera.visible($0.grid.latitude, $0.grid.longitude) }.count
  }
  private var lookupKey: [String] { online ? calls + [String(retry)] : [] }
  private var hasUnassigned: Bool { preview.isEmpty && book.logs.contains { $0.unassigned } }
  @ViewBuilder private var mappingStatus: some View {
    if hasUnassigned {
      AssignStation(book: book, owner: owner, rows: book.logs)
    } else if !lookup && !cityLookup && pins.count < calls.count {
      Button("Find missing locations") { settings = true }.buttonStyle(.bordered)
    }
    if let checking {
      Text("Looking up \(checking)…").font(.caption)
    } else if !paused.isEmpty {
      let service = paused.count == 2 ? "Lookups" : paused.first?.rawValue ?? "Lookup"
      Button(service + " paused · Retry") { retryMissing() }.font(.subheadline)
    } else if pins.count < calls.count && (lookup || cityLookup) {
      Button("\(calls.count - pins.count) missing grids · Review") { browsing = true }.font(
        .subheadline)
    }
  }
  @ViewBuilder private var selectedStation: some View {
      if let selected, let destination = grid(selected) {
        NavigationLink {
          GridEditor(book: book, initial: selected)
        } label: {
          let label = PreferredName.label(selected, book.names)
          if let home {
            BearingCard(label: label, from: home, to: destination)
          } else {
            Text(label + " · " + destination.mapLabel)
          }
          Image(systemName: "chevron.right")
        }
        Text(destination.city ? "Approximate city center" : book.grids[selected] == nil ? "Approximate grid" : "Saved station grid").font(.caption)
          .foregroundStyle(.secondary)
      } else {
        Text(
          pins.isEmpty
            ? "Add a grid or choose a lookup service in Globe settings."
            : "Drag to turn · Pinch to see grids · Tap a pin"
        )
        .font(.subheadline).multilineTextAlignment(.center)
        HStack {
          Label("Contact", systemImage: "circle.fill").foregroundStyle(.orange)
          if home != nil { Label("My grid", systemImage: "circle.fill").foregroundStyle(.cyan) }
        }.font(.caption)
      }
  }
  private var globeContent: some View {
    VStack(spacing: 8) {
      HStack {
        VStack(alignment: .leading) {
          Text("\(pins.count) of \(calls.count) stations mapped").font(.subheadline.bold())
          if !pins.isEmpty {
            Text(
              "\(visibleCount) in view"
            )
            .font(.caption).foregroundStyle(.secondary)
          }
        }
        Spacer()
        Button("Stations") { browsing = true }
      }
      GlobeSurface(
        camera: $camera, rotating: $rotating, minuteTick: clock, pins: pins, home: home,
        selected: selected,
        pick: { hits in
          if hits.count == 1 { choose(hits[0]) }
          else if !hits.isEmpty {
            rotating = false
            nearby = Set(hits)
            query = ""
            browsing = true
          }
        }
      )
      .aspectRatio(1, contentMode: .fit)
      .accessibilityLabel("Contact globe. Use Stations to browse contacts.")
      .accessibilityValue("Zoom \(Int(camera.zoom)) times")
      HStack(spacing: 22) {
        Button {
          rotating.toggle()
        } label: {
          Image(systemName: rotating ? "pause.fill" : "play.fill")
        }.accessibilityLabel(rotating ? "Pause rotation" : "Rotate")
        Button {
          rotating = false
          camera.zoom = max(1, camera.zoom / 2)
        } label: {
          Image(systemName: "minus")
        }.disabled(camera.zoom <= 1).accessibilityLabel("Zoom out")
        Button {
          camera = GlobeCamera()
          focus(home ?? pins.first?.grid)
          selected = nil
        } label: {
          Image(systemName: "scope")
        }.accessibilityLabel("Recenter")
        Button {
          rotating = false
          camera.zoom = min(32, camera.zoom * 2)
        } label: {
          Image(systemName: "plus")
        }.disabled(camera.zoom >= 32).accessibilityLabel("Zoom in")
      }.font(.title3).buttonStyle(.bordered)
      selectedStation
      mappingStatus
      Spacer(minLength: 0)
    }.padding(.horizontal).background(Color(red: 0.025, green: 0.065, blue: 0.10))
      .navigationTitle("Contact globe").navigationBarTitleDisplayMode(.inline)
      .toolbar { Button("Globe settings", systemImage: "slider.horizontal.3") { settings = true } }
      .sheet(isPresented: $browsing, onDismiss: { nearby.removeAll() }) { stations }
      .sheet(isPresented: $settings) { options }
  }
  var body: some View {
    globeContent
      .onAppear {
        cities = (try? JSONDecoder().decode([String:String].self, from: cityCache)) ?? [:]
        estimates = (try? JSONDecoder().decode([String: String].self, from: cache)) ?? [:]
        refreshPins()
        if !presented {
          focus(home ?? pins.first?.grid)
          rotating = !reduce && !ProcessInfo.processInfo.isLowPowerModeEnabled
        }
        presented = true
      }.onDisappear { presented = false }
      .onChange(of: calls) { refreshPins() }
      .onChange(of: book.grids) { refreshPins() }
      .onChange(of: estimates) { refreshPins() }
      .onChange(of: cities) { refreshPins() }
      .onChange(of: reduce) { if reduce { rotating = false } }
      .onReceive(NotificationCenter.default.publisher(for: .NSProcessInfoPowerStateDidChange)) {
        _ in
        if ProcessInfo.processInfo.isLowPowerModeEnabled { rotating = false }
      }
      .task(id: lookupKey) { await locate() }
      .task(id: active ? (rotating ? 2 : 1) : 0) {
        guard active else { return }
        var last = ProcessInfo.processInfo.systemUptime
        while !Task.isCancelled {
          do { try await Task.sleep(for: .milliseconds(rotating ? 100 : 60000)) } catch { return }
          let now = ProcessInfo.processInfo.systemUptime
          if rotating {
            camera.longitude = (camera.longitude + min(0.2, now - last) * 2).remainder(
              dividingBy: 360)
          } else {
            clock &+= 1
          }
          last = now
        }
      }
  }
  private var stations: some View {
    NavigationStack {
      List {
        if nearby.isEmpty && calls.count > pins.count {
          Section("Missing grids") {
            Text(
              "No saved location for \(calls.count - pins.count) stations. Tap a call sign to enter a known grid. Try RadioID city lookup if HamDB has no grid."
            )
            .font(.footnote)
            if (lookup || cityLookup) && preview.isEmpty {
              Button("Retry missing grids") { retryMissing() }
            }
          }
        }
        Section("Stations · tap a mapped call to center the globe") {
          ForEach(orderedStations, id: \.self) { call in
            if let grid = grid(call) {
              Button {
                choose(call)
                browsing = false
              } label: {
                LabeledContent(PreferredName.label(call, book.names), value: grid.mapLabel)
              }
            } else {
              NavigationLink {
                GridEditor(book: book, initial: call)
              } label: {
                LabeledContent(PreferredName.label(call, book.names), value: "Add grid")
              }
            }
          }
        }
      }.navigationTitle(nearby.isEmpty ? "Stations" : "Nearby stations").searchable(text: $query, prompt: "Call sign, name or grid")
        .toolbar { Button("Done") { browsing = false } }
    }
  }
  private var options: some View {
    NavigationStack {
      Form {
        Section {
          Toggle("HamDB lookup", isOn: $lookup).onChange(of: lookup) { _, enabled in
            paused.remove(.hamDB)
            if !enabled { upgrades.removeAll() }
          }
        } footer: {
          Text(
            "Send saved call signs with missing grids to HamDB while this globe is open. This device keeps all six characters when available, or four otherwise. A station may have been operating elsewhere."
          )
        }
        Section {
          Toggle("RadioID city lookup", isOn: $cityLookup).onChange(of: cityLookup) { paused.remove(.radioID) }
        } footer: {
          Text("Send remaining unmapped call signs to RadioID while this globe is open. City estimates use GeoNames (CC BY 4.0). A saved grid always takes priority.")
        }
        if lookup && !coarse.isEmpty {
          Section {
            Button("Check for six-character grids (\(coarse.count))") {
              paused.remove(.hamDB)
              upgrades = Set(coarse)
              settings = false
            }
          } footer: {
            Text(
              "Checks four-character estimates once. If HamDB has no finer grid, the current pin stays in place. Saved grids are never changed."
            )
          }
        }
        Button("Clear estimates", role: .destructive) {
          upgrades.removeAll()
          attempted.removeAll()
          paused.removeAll()
          lookup = false
          estimates = [:]
          cache = Data()
          cityLookup = false
          cities = [:]
          cityCache = Data()
        }.disabled(estimates.isEmpty && cities.isEmpty)
        NavigationLink {
          GridEditor(book: book, initial: nil)
        } label: {
          LabeledContent("My grid", value: home?.code ?? "Set grid")
        }
        Text("Land data from Natural Earth").font(.footnote).foregroundStyle(.secondary)
      }.navigationTitle("Globe settings").navigationBarTitleDisplayMode(.inline)
        .toolbar { Button("Done") { settings = false } }
    }
  }
}
