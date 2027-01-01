import AVFoundation
import SwiftUI
import VisionKit

struct SetupScanner: UIViewControllerRepresentable {
  let scanned: (String) -> Void
  let failed: () -> Void
  class Handler: NSObject, DataScannerViewControllerDelegate {
    let view: SetupScanner
    var done = false
    init(_ view: SetupScanner) { self.view = view }
    func dataScanner(
      _ scanner: DataScannerViewController, didAdd items: [RecognizedItem],
      allItems: [RecognizedItem]
    ) {
      guard !done else { return }
      for item in items {
        if case .barcode(let barcode) = item, let text = barcode.payloadStringValue {
          done = true
          scanner.stopScanning()
          view.scanned(text)
          break
        }
      }
    }
    func dataScanner(
      _ scanner: DataScannerViewController,
      becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable
    ) { view.failed() }
  }
  func makeCoordinator() -> Handler { Handler(self) }
  func makeUIViewController(context: Context) -> DataScannerViewController {
    let vc = DataScannerViewController(
      recognizedDataTypes: [.barcode(symbologies: [.qr])], isHighlightingEnabled: true)
    vc.delegate = context.coordinator
    DispatchQueue.main.async { do { try vc.startScanning() } catch { failed() } }
    return vc
  }
  func updateUIViewController(_ vc: DataScannerViewController, context: Context) {}
  static func dismantleUIViewController(_ vc: DataScannerViewController, coordinator: Handler) {
    vc.stopScanning()
    vc.delegate = nil
  }
}

struct ReceiveSetup: View {
  @ObservedObject var radio: Console
  @ObservedObject var book: Library
  var imported: () -> Void = {}
  @StateObject private var sender = SendSetup()
  @Environment(\.dismiss) var dismiss
  @Environment(\.scenePhase) var phase
  @AppStorage("welcomed") var welcomed = false
  @AppStorage("listenOnly") var listenOnly = true
  @State private var ticket: Ticket?
  @State private var copy: StationImport?
  @State private var wire: SetupWire?
  @State private var digits = ""
  @State private var error = ""
  @State private var scanning = false
  @State private var scanForWindows = false
  @State private var windowsTarget: Ticket?
  @State private var includeWindowsBooks = false
  @State private var includeDesktopBM = false
  @State private var done = false
  @State private var sendQRZ = false
  @State private var syncWRL = false
  @State private var copyGains = false
  @State private var copyHeadset = false
  @State private var trustProxy = false
  @State private var importNode = false
  @State private var preferences = [String:Bool]()
  @State private var existingLogin = false
  var body: some View {
    NavigationStack {
      Form {
        if done {
          Section("Transfer complete") {
            Text("Your station is ready. Listen only is on. You can connect from Home.")
            Button("Go to Home") { imported(); dismiss() }
          }
        } else if let copy {
          Section("Review transfer") {
            LabeledContent("Call sign", value: copy.call)
            if !copy.nxID.isEmpty { LabeledContent("NXDN ID", value: copy.nxID) }
            if !copy.id.isEmpty { LabeledContent("DMR ID", value: copy.id) }
            if !copy.password.isEmpty {
              Text(copy.host)
              Text(
                existingLogin
                  ? "Keep existing BrandMeister login" : "Save BrandMeister login in Keychain")
            }
            ForEach(copy.profiles, id: \.network) { profile in
              if hasProfile(profile, station(copy)) {
                Text("Keep existing \(profile.network.label) login")
              } else {
                LabeledContent(profile.network.label, value: "Suffix " + profile.suffix)
                Text(profile.endpoint).font(.footnote)
              }
            }
            if !copy.profiles.isEmpty {
              Text(
                "Check each master before saving. Use different suffixes if both devices will connect at the same time."
              ).font(.footnote)
            }
            if let node = copy.dedicated {
              if DedicatedNode.read(copy.call) != nil {
                LabeledContent("Registered node", value: "Keep existing")
              } else {
                Toggle("Reserve node " + node.number + " for this device", isOn: $importNode)
                Text(
                  "Leave this off if the node is in use elsewhere. Connecting from both devices can interrupt service."
                ).font(.footnote)
              }
            }
            if let account = copy.echoAccount {
              let exists = EchoLogin.read(copy.call) != nil
              LabeledContent(
                "EchoLink · " + account.route.rawValue,
                value: exists ? "Keep existing" : "Add login")
              if !exists && account.route != .direct {
                Text(account.host + " · " + String(account.port)).privacySensitive()
                Text(
                  "This proxy can read your EchoLink password and hear calls. Leave this off to skip the EchoLink login."
                ).font(.footnote)
                Toggle("I trust this proxy", isOn: $trustProxy)
              } else if !exists {
                Text(
                  "EchoLink sends your password and voice without encryption. Use a trusted network."
                ).font(.footnote)
              }
            }
            if copy.portal != nil {
              LabeledContent(
                "AllStarLink · WT",
                value: ASLLogin.read(copy.call) == nil ? "Add login" : "Keep existing")
            }
            ForEach(copy.direct, id: \.number) { node in
              LabeledContent("IAX " + node.number, value: node.endpoint)
                .privacySensitive()
            }
            if !copy.direct.isEmpty {
              Text("Check each IAX server. Existing node logins stay on this device.").font(
                .footnote)
            }
            LabeledContent("New favorites", value: String(newFavorites(copy).count))
            LabeledContent("New contacts", value: String(newLogs(copy).count))
            if copy.gains.isEmpty && copy.levelReceived != nil {
              Text("This setup includes default sound and display settings. Finishing replaces those preferences on this device. Existing favorites stay saved.").font(.footnote)
            }
            if let grid = copy.homeGrid {
              LabeledContent("Home grid", value: grid)
            }
            if let band = copy.defaultBand {
              LabeledContent("Default logbook band", value: LogBand.label(band))
            }
            if !copy.grids.isEmpty || !copy.estimates.isEmpty {
              LabeledContent(
                "Station grids",
                value: "\(copy.grids.count) saved · \(copy.estimates.count) estimated")
            }
            if !copy.names.isEmpty {
              LabeledContent(
                "New preferred names",
                value: String(copy.names.keys.filter { book.names[$0] == nil }.count))
              Text("Names already saved on this device stay as they are.").font(.footnote)
            }
            if let f = copy.selected {
              LabeledContent("Tune offline", value: f.network.label + " · " + f.title)
            }
            Text(
              "Existing entries stay on this device. \(copy.skipped) unsupported favorites or accounts skipped. New contacts include band, source and QRZ status when available."
            ).font(.footnote)
          }
          if copy.headsetOnly && radio.outputRoute != .headset {
            Section("Bluetooth audio") {
              Toggle("Use Headset only", isOn: $copyHeadset)
              Text(
                copyHeadset
                  ? "Pair your headset in Settings. Audio pauses if the headset disconnects. Set up the PTT button separately."
                  : "Keep this device’s audio settings. Calls may play through the built-in speaker."
              ).font(.footnote)
            }
          }
          if copy.levelReceived != nil {
            Section("Sound and timer") {
              if let level = copy.levelReceived {
                LabeledContent("Level incoming voices", value: level ? "On" : "Off")
              }
              if let light = copy.lightM17 {
                LabeledContent("Lighter M17 voices", value: light ? "On" : "Off")
              }
              if let flash = copy.flashWarning {
                LabeledContent("Flash time warning", value: flash ? "On" : "Off")
              }
              if !copy.gains.isEmpty {
                Toggle("Copy transmit gains", isOn: $copyGains)
                DisclosureGroup("Compare microphone levels") {
                  ForEach(TransmitGain.allCases, id: \.self) { mode in
                    if let db = copy.gains[mode] {
                      LabeledContent(mode.rawValue, value: "\(mode.db) → \(db) dB")
                    }
                  }
                }
                Text(
                  "The left value is this device. The right value is the sending device. Leave this off to keep your microphone levels. Speaker volume stays unchanged."
                ).font(.footnote)
              }
            }
          }
          if !copy.optionalSettings.isEmpty {
            Section("Recording, lookups and notifications") {
              ForEach(copy.optionalSettings, id: \.0) { key, label, value in
                Toggle(label, isOn: Binding(get: { preferences[key] ?? value },
                  set: { preferences[key] = $0 }))
              }
              Text("Online lookups send call signs or IDs to directories. Only record with permission. Download the transcription model separately.").font(.footnote)
            }
          }
          if copy.qrz != nil || copy.wrl != nil {
            Section("Logbook accounts") {
              if copy.qrz != nil {
                if LogVault.get(.qrz, copy.call) != nil {
                  Text("Keeping this device’s QRZ settings")
                } else {
                  Toggle("QRZ · Send on Log caller", isOn: $sendQRZ)
                }
              }
              if let w = copy.wrl {
                if LogVault.get(.wrl, copy.call) != nil {
                  Text("Keeping this device’s WRL settings")
                } else {
                  Toggle("WRL · Automatic sync · " + w.name, isOn: $syncWRL)
                }
              }
              Text(
                "Missing logins will be saved. Only new manual saves are sent. WRL also checks for Conduit contacts on return. Internet entries use a placeholder band, with 440 MHz on WRL."
              ).font(.footnote)
            }
          }
          Button("Finish transfer") { save(copy) }
        } else if wire != nil {
          if digits.isEmpty {
            ProgressView("Connecting over Wi-Fi…")
          } else {
            Section("Compare on both devices") {
              Text(digits).font(.largeTitle.monospacedDigit().bold()).privacySensitive()
              Text(
                "Approve on the sending device only if these numbers match. Otherwise cancel on both devices.")
            }
          }
        } else if let ticket {
          Section("Receive \(ticket.call)") {
            Text("Only continue if this is your own station.")
            Button("Compare numbers") { start(ticket) }
          }
        } else if scanning {
          SetupScanner(
            scanned: { text in
              scanning = false
              do {
                let scanned = try Ticket(text, existing: radio.station.call, toWindows: scanForWindows)
                if scanForWindows {
                  guard welcomed, scanned.call == radio.station.call else { throw CopyError.invalid }
                  windowsTarget = scanned
                  sender.confirm()
                } else { ticket = scanned }
              } catch {
                self.error = "Scan a new Conduit setup QR for your own call sign."
              }
            },
            failed: {
              scanning = false
              error = "Camera unavailable. Check camera access in Settings."
            }
          ).frame(height: 320)
        } else {
          VStack(alignment: .leading, spacing: 14) {
            sendPage
          }.listRowBackground(Color.clear)
            .listRowInsets(EdgeInsets(top: 14, leading: 12, bottom: 14, trailing: 12))
        }
        if !error.isEmpty { Text(error).foregroundStyle(.orange) }
      }.navigationTitle("Device sync").navigationBarTitleDisplayMode(.inline)
        .opacity(phase == .active ? 1 : 0)
        .toolbar {
          ToolbarItem(placement: .cancellationAction) {
            Button("Done") { clear(); dismiss() }
          }
        }
    }.onDisappear { clear() }.onChange(of: phase) { _, p in
      if p == .background {
        clear()
        dismiss()
      }
    }
  }

  private func action(_ label: String, _ run: @escaping () -> Void) -> some View {
    Button(action: run) {
      Text(label).font(.headline).foregroundStyle(mint)
        .frame(maxWidth: .infinity, minHeight: 50)
        .background(card, in: RoundedRectangle(cornerRadius: 16))
    }.buttonStyle(.plain)
  }

  @ViewBuilder private var sendPage: some View {
    switch sender.step {
    case .home:
      Text("Set up another device").font(.title3.bold())
      Text("Connect both of your devices to the same private Wi-Fi. Keep Conduit open on both.")
      if welcomed && !radio.station.call.isEmpty {
        action("Send to another device") { error = ""; windowsTarget = nil; sender.confirm() }
        action("Send to Mac or Windows") { scan(toWindows: true) }
      } else {
        Text("On your original device, open Settings → Tools → Device sync. Choose Send to another device and unlock to show the QR code.")
      }
      action("Receive from another device") { scan() }
      Text("On your Mac or PC, choose Receive from phone or Send to phone. Scan the code here.").font(.callout)
      Text("On the new device, scan the QR code and review the transfer before saving. Recordings, transcripts, hardware buttons and permissions stay on each device.").font(.callout).foregroundStyle(.secondary)
    case .confirm:
      let call = radio.station.call
      Text("Copy " + call + " to your other device?").font(.title3.bold())
      if windowsTarget != nil {
        Text("Send contacts, grids, favorites and radio IDs to your own computer. Include the hotspot password only if the computer lists BrandMeister in Device sync.")
        Toggle("Include BrandMeister hotspot password", isOn: $includeDesktopBM)
        Toggle("Include QRZ and WRL keys", isOn: $includeWindowsBooks)
      } else {
        Text("Includes saved logins, contacts for this call sign, radio IDs, favorites, home grid and supported preferences. Your original device stays unchanged.")
        Text("Only use your own devices. Compare the six digits before sending. WRL transfers only with automatic sync enabled.")
      }
      if windowsTarget == nil && TransmitGain.allCases.contains(where: { $0.db < -12 }) {
        Text("Levels below −12 dB will be offered at −12 dB. Review them before applying.").foregroundStyle(.orange)
      }
      if book.favorites.contains(where: { $0.transferCode == nil }) {
        Text("Favorites without a compatible numeric destination will be skipped.").foregroundStyle(.orange)
      }
      action(windowsTarget == nil ? "Unlock and show QR" : "Unlock and compare") {
        let pc = windowsTarget
        let sendBooks = pc != nil && includeWindowsBooks
        let sendBM = pc != nil && includeDesktopBM
        Task {
          await sender.unlock(call: call, windows: pc) {
            guard radio.station.call == call, !radio.ready, !radio.pending, !radio.held, !radio.connected
            else { throw CopyError.closed }
            var copy = StationExport(radio.station, book: book)
            if pc == nil { try copy.loadLogins() }
            if sendBM { try copy.loadDesktopBM() }
            if sendBooks {
              copy.qrz = LogVault.get(.qrz, call)
              copy.wrl = LogVault.get(.wrl, call)
            }
            return try copy.encode(toWindows: pc != nil, includeWindowsBooks: sendBooks, includeDesktopBM: sendBM)
          }
        }
      }
      action("Cancel") { sender.reset() }
    case .unlocking, .waiting:
      ProgressView("Preparing secure transfer…")
      action("Cancel") { sender.reset() }
    case .code(let image):
      Text("Scan on your other device").font(.title3.bold())
      Image(uiImage: image).interpolation(.none).resizable().scaledToFit()
        .padding(22).background(.white).frame(maxWidth: 330).frame(maxWidth: .infinity)
        .privacySensitive().accessibilityLabel("Private setup QR code")
      Text("Choose Receive from another device on your other device. This code expires in two minutes.")
      action("Cancel") { sender.reset() }
    case .compare(let value):
      Text("Compare on both devices").font(.title3.bold())
      Text(value).font(.largeTitle.monospacedDigit().bold()).privacySensitive()
      Text("Cancel if the six digits differ or you didn’t start this transfer.")
      action(windowsTarget == nil ? "Numbers match · Send logins" : ((includeDesktopBM || includeWindowsBooks) ? "Numbers match · Send setup and logins" : "Numbers match · Send setup")) { sender.approve() }
      action("Cancel") { sender.reset() }
    case .sending: ProgressView("Sending setup…")
    case .sent:
      Text("Setup sent").font(.title3.bold())
      Text("Review and finish the transfer on your other device.")
      action("Done") { dismiss() }
    case .failed:
      Text("Transfer stopped. Check your screen lock, Wi-Fi and Local Network permission, then try a fresh code.")
      action("Back to Device sync") { sender.reset() }
    }
  }

  private func scan(toWindows: Bool = false) {
    windowsTarget = nil
    scanForWindows = toWindows
    includeWindowsBooks = false
    includeDesktopBM = false
    Task {
      error = ""
      guard DataScannerViewController.isSupported,
        await AVCaptureDevice.requestAccess(for: .video),
        DataScannerViewController.isAvailable
      else {
        error = "Camera unavailable. Allow camera access in Settings."
        return
      }
      scanning = true
    }
  }
  func clear() {
    windowsTarget = nil
    sender.reset()
    preferences.removeAll()
    wire?.cancel()
    wire = nil
    digits = ""
    copy = nil
    copyGains = false
    copyHeadset = false
    trustProxy = false
    importNode = false
    ticket = nil
    scanning = false
  }
  func start(_ t: Ticket) {
    let channel = SetupWire(t)
    wire = channel
    ticket = nil
    Task {
      do {
        let result = try await channel.receive { value in if wire === channel { digits = value } }
        guard wire === channel else { return }
        wire = nil
        digits = ""
        existingLogin = !Credentials.load(station(result)).isEmpty
        sendQRZ = result.qrz?.automatic ?? false
        syncWRL = result.wrl?.automatic ?? false
        copyHeadset = result.headsetOnly
        copy = result
      } catch {
        guard wire === channel else { return }
        clear()
        self.error =
          "Transfer interrupted. Check Local Network access, stay on the same Wi-Fi and scan a fresh code."
      }
    }
  }
  func newFavorites(_ item: StationImport) -> [Favorite] {
    var ids = Set(book.favorites.map(\.id))
    return item.favorites.filter { ids.insert($0.id).inserted }
  }
  func newLogs(_ item: StationImport) -> [Contact] {
    var ids = Set(book.logs.map(\.id))
    return item.contacts.filter { ids.insert($0.id).inserted }
  }
  func station(_ item: StationImport) -> Station {
    var s = radio.station
    s.call = item.call
    if !item.nxID.isEmpty { s.nxdnID = item.nxID }
    if !item.id.isEmpty { s.radioID = item.id }
    if !item.host.isEmpty { s.dmrHost = item.host }
    s.secret = Credentials.load(s)
    return s
  }
  func hasProfile(_ profile: DMRProfile, _ station: Station) -> Bool {
    UserDefaults.standard.array(forKey: DMRProfile.prefix(profile.network, station)) != nil
  }
  func save(_ item: StationImport) {
    guard !radio.ready, !radio.pending, !radio.held, !radio.connected else {
      error = "Disconnect and stop audio before transferring."
      return
    }
    var s = station(item)
    if s.secret.isEmpty && !item.password.isEmpty {
      s.secret = item.password
      guard !existingLogin, Credentials.addMissing(s) else {
        error = "Couldn’t add this login to Keychain. Unlock and try again."
        return
      }
    }
    for profile in item.profiles where !hasProfile(profile, s) {
      if Credentials.load(s, profile: profile).isEmpty
        && !Credentials.addMissing(s, profile: profile)
      {
        error =
          "Couldn’t add \(profile.network.label). Earlier logins may be saved. Unlock and retry."
        return
      }
      UserDefaults.standard.set(
        [profile.server, profile.port, profile.suffix],
        forKey: DMRProfile.prefix(profile.network, s))
    }
    if importNode, let node = item.dedicated, !node.save(item.call, onlyMissing: true) {
      error = "Couldn’t add the assigned node. Earlier logins may be saved. Unlock and retry."
      return
    }
    if let secret = item.echoAccount, secret.route == .direct || trustProxy,
      !EchoLogin.save(item.call, secret, missingOnly: true)
    {
      error = "Couldn’t save the EchoLink password. Earlier logins may be saved. Unlock and retry."
      return
    }
    if let portal = item.portal, !ASLLogin.save(item.call, portal, missingOnly: true) {
      error = "Couldn’t add AllStarLink. Earlier logins may be saved. Unlock and retry."
      return
    }
    for node in item.direct {
      guard node.save(s.call, onlyMissing: true) else {
        error =
          "Couldn’t add IAX " + node.number + ". Earlier logins may be saved. Unlock and retry."
        return
      }
    }
    for service in [LogService.qrz, .wrl] {
      guard var a = (service == .qrz ? item.qrz : item.wrl) else { continue }
      a.automatic = service == .qrz ? sendQRZ : syncWRL
      guard LogVault.store(a, service, item.call, missing: true) else {
        error = "Couldn’t save " + service.title + " to Keychain."
        return
      }
    }
    item.applySound(copyGains: copyGains)
    listenOnly = true
    radio.station = s
    let prefs = UserDefaults.standard
    for (key, value) in item.display {
      if key == "bearingDuration" { prefs.set(value, forKey: key) }
      else { prefs.set(value == 1, forKey: key) }
    }
    for (key, _, value) in item.optionalSettings {
      prefs.set(preferences[key] ?? value, forKey: key)
    }
    if item.headsetOnly && copyHeadset {
      prefs.set(AudioRoute.headset.rawValue, forKey: "outputRoute")
      radio.changeRoute(.headset)
    }
    if let grid = item.homeGrid { prefs.set(grid, forKey: "homeGrid") }
    if let band = item.defaultBand { prefs.set(band, forKey: "contactBand") }
    prefs.set(s.call, forKey: "call")
    prefs.set(s.nxdnID, forKey: "nx." + s.call)
    prefs.set(s.radioID, forKey: "radioID")
    prefs.set(s.dmrHost, forKey: "host")
    let favorites = newFavorites(item)
    let logs = newLogs(item)
    book.grids = book.grids.merging(item.grids) { current, _ in current }
    if !item.estimates.isEmpty {
      let key = "globe." + item.call.uppercased() + ".estimates"
      let existing =
        (try? JSONDecoder().decode([String: String].self, from: prefs.data(forKey: key) ?? Data()))
        ?? [:]
      let merged = existing.merging(item.estimates) { current, incoming in
        Maidenhead(incoming)?.improves(current) == true ? incoming : current
      }
      if let data = try? JSONEncoder().encode(merged) { prefs.set(data, forKey: key) }
    }
    book.names = PreferredName.merged(book.names, item.names)
    book.favorites += favorites
    book.logs = (book.logs + logs).sorted { $0.when > $1.when }
    let f = item.selected ?? book.selected
    book.tune(book.favorites.first { $0.id == f.id } ?? f, radio)
    clear()
    error = ""
    welcomed = true
    done = true
  }
}
