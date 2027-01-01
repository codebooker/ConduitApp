import SwiftUI
import UniformTypeIdentifiers

@main struct ConduitApp: App {
  init() {
    let prefs = UserDefaults.standard
    let legacy = ["p25Directory", "starNames", "ysfNames", "m17Names"]
    if legacy.contains(where: { prefs.object(forKey: $0) as? Bool == false }) {
      prefs.set(false, forKey: "dmrDirectory")
    }
    for key in legacy { prefs.removeObject(forKey: key) }
    ParrotReport.clearPreviousLaunch()
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-txBench") {
        DispatchQueue.global(qos: .userInitiated).async { TransmitBench.run() }
      }
      if CommandLine.arguments.contains("-sendFixture") {
        Task { await SceneCheck.sendFixture() }
      }
      if CommandLine.arguments.contains("-transferTest") {
        Task { await SceneCheck.transfer() }
      }
      if CommandLine.arguments.contains("-liveCheck") {
        Task {
          try? await Task.sleep(for: .seconds(1))
          await LiveSession.check()
        }
      }
      if CommandLine.arguments.contains("-bearingCheck") { Task { await CallerCompass.check() } }
      if CommandLine.arguments.contains("-check") { Checks.run() }
      if CommandLine.arguments.contains("-loop") { Loop.run() }
      if CommandLine.arguments.contains("-flapTest") { Loop.flap() }
      if CommandLine.arguments.contains("-reflectorAddresses") { ReflectorAddressCheck.run() }
      if CommandLine.arguments.contains("-dmrRoutes") { DMRRouteCheck.run() }
      if CommandLine.arguments.contains("-homebrewTest") { HomebrewCheck.run() }
      if CommandLine.arguments.contains("-voiceOnlyTest") { VoiceOnlyCheck.run() }
      if CommandLine.arguments.contains("-fusionTest") { FusionCheckLocal.run() }
      if CommandLine.arguments.contains("-nxdnTest") { NXDNChecks.run() }
      if CommandLine.arguments.contains("-directoryRace") { DirectoryProbe.run() }
      if CommandLine.arguments.contains("-p25Test") { P25Check.run() }
      if CommandLine.arguments.contains("-m17Test") { M17Check.run() }
      if CommandLine.arguments.contains("-iaxTest") { IAXCheck.run() }
      if CommandLine.arguments.contains("-echoLoop") { EchoChecks.loop() }
      if CommandLine.arguments.contains("-echoDirectory") { EchoChecks.directory() }
      if CommandLine.arguments.contains("-echoSession") { EchoChecks.testSession() }
    #endif
  }
  var body: some Scene {
    WindowGroup {
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-pickerPreview") {
          NavigationStack { AinaSettings(button: .pickerPreview()) }
        } else if CommandLine.arguments.contains("-timePreview") {
          Form {
            TalkSettings(listenOnly: .constant(true), flashWarning: .constant(true), locked: false)
            Section("PTT preview") {
              ForEach([12, 52, 74], id: \.self) { elapsed in
                TalkTime(
                  clock: TalkClock(
                    online: true, echo: false,
                    start: .now.advanced(by: .seconds(-elapsed))))
              }
            }
          }.preferredColorScheme(.dark)
        } else {
          if let test = RadioSpace.fixture {
            GeometryReader { window in
              // Rotate a tablet simulator to move the same live Desk between
              // the two test widths, without restarting the app.
              // Scripted folds must start expanded even on a narrow host.
              // Rotation tests continue to use the simulator window width.
              let narrow = test.width > window.size.width
                && !CommandLine.arguments.contains("-resizeDuringHold")
              Desk().preferredColorScheme(.dark)
                .frame(width: narrow ? 360 : test.width, height: test.height).clipped()
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
          } else {
            Desk().preferredColorScheme(.dark)
          }
        }
      #else
        Desk().preferredColorScheme(.dark)
      #endif
    }
  }
}
let mint = Color(red: 103/255, green: 239/255, blue: 195/255)
let card = Color(red: 20/255, green: 37/255, blue: 50/255)
private let base = Color(red: 9/255, green: 18/255, blue: 26/255)
let utc: DateFormatter = {
  let f = DateFormatter()
  f.timeZone = TimeZone(secondsFromGMT: 0)
  f.dateFormat = "HH:mm 'UTC'"
  return f
}()
enum Panel: String, Identifiable {
  case setup = "Station setup"
  case brandMeister = "BrandMeister DMR"
  case tune = "Direct Tune"
  case help = "Help"
  case contact = "Log contact"
  case add = "Add favorite"
  var id: String { rawValue }
}
struct Desk: View {
  @StateObject private var delivery = LogDelivery()
  @StateObject var radio = Console()
  @StateObject private var radioIDs = RadioDirectory()
  @StateObject private var activity = LiveSession()
  @AppStorage("liveCallerLookup") private var liveCallerLookup = true
  @AppStorage("radioActivity") private var showActivity = false
  @StateObject private var compass = CallerCompass()
  @AppStorage("callerGlobe") private var callerGlobe = false
  @AppStorage("callerEvery") private var callerEvery = false
  @AppStorage("bearingEnabled") private var bearingEnabled = false
  @AppStorage("bearingLookup") private var bearingLookup = true
  @AppStorage("bearingDuration") private var bearingDuration = 4
  @AppStorage("homeGrid") private var homeGrid = ""
  private var bearing: BearingRequest? {
    guard bearingEnabled, licensed, welcomed, phase == .active, page == 0, panel == nil,
      editing == nil, !receiving, radio.connected, !radio.paused, !radio.held,
      !radio.station.usesIAX, !radio.station.echoTest, !radio.ownCaller,
      callerGlobe || Maidenhead(homeGrid) != nil, let call = PreferredName.key(directory.call(radio.caller)),
      call != radio.station.call
    else { return nil }
    return BearingRequest(
      session: radio.connectionID, run: radio.callerRun, call: call, origin: Maidenhead(homeGrid),
      saved: book.grids[call].flatMap(Maidenhead.init), lookup: bearingLookup,
      seconds: bearingDuration, every: callerEvery, city: callerGlobe ? ((lookupEnabled ? directory.city(radio.caller) : nil)
        ?? CityMap.saved(radio.station.call, call)) : nil)
  }
  @StateObject private var nxNames = RadioDirectory()
  @AppStorage("nxdnDirectory") private var nxdnDirectory = true
  private var directory: RadioDirectory { radio.station.nxdn ? nxNames : radioIDs }
  @AppStorage("dmrDirectory") private var dmrDirectory = true
  private var lookupEnabled: Bool {
    radio.station.nxdn ? nxdnDirectory : (!radio.station.linearVoice && dmrDirectory)
  }
  @StateObject var book = Library()
  @AppStorage("licensed") var licensed = false
  @AppStorage("welcomed") var welcomed = false
  @AppStorage("m17Light") private var m17Light = false
  @AppStorage(TalkPermit.phoneKey) private var phoneTone: TalkPermit = .regular
  @AppStorage(TalkPermit.headsetKey) private var headsetTone: TalkPermit = .regular
  @AppStorage("outputRoute") private var outputRoute: AudioRoute = .phone
  @AppStorage("headsetReturn") private var headsetReturn = false
  @StateObject private var localWeather = TransmitWeather()
  @AppStorage("txClock") private var showLocalTime = false
  @AppStorage("txWeather") private var showTemperature = false
  @AppStorage("flashWarning") private var flashWarning = true
  @AppStorage("micCleanup") private var micCleanup = false
  @AppStorage("showReceiveStats") var showReceiveStats = true
  @AppStorage("keyboardPTT") private var savedKeyboardPTT = 0
  private var keyboardPTT: Int { KeyboardPTT.selection(savedKeyboardPTT) }
  private var keyboardChoice: Binding<Int> {
    Binding(get: { keyboardPTT }, set: { savedKeyboardPTT = KeyboardPTT.selection($0) })
  }
  @AppStorage("targetPeak") private var targetPeak = 0
  @AppStorage("levelReceived") var levelReceived = true
  @AppStorage("listenOnly") var listenOnly = true
  @AppStorage(AinaButton.lockedKey) private var lockedPTT = AinaButton.lockedDefault
  @State private var confirmPTT = false
  @State private var confirmProxy = false
  @State private var showingHeard = false
  @State private var heardSearch = ""
  @State private var showDetails = false
  @State private var showConnection = false
  @State private var detailSample = ReceiveSummary()
  @AppStorage("touchPTTMode") private var touchPTTMode = TouchPTTMode.initial(
    always: UserDefaults.standard.bool(forKey: "alwaysShowTouchPTT"))
  private var homeAvailable: Bool {
    page == 0 && panel == nil && editing == nil && !receiving && !confirmProxy && !confirmPTT
      && !showDetails && !showConnection && !showingHeard
  }
  @State private var checked = false
  @State private var page = 0
  @AppStorage("interfaceSize") private var interfaceSize = InterfaceSize.compact
  @Environment(\.dynamicTypeSize) private var systemSize
  @State private var panel: Panel?
  @State private var input = ""
  @State private var name = ""
  @State private var previewVoice = false
  @State private var calibrateOnSave = true
  @State private var startCalibration = false
  @State private var privacyOpen = false
  @State private var showingCredits = false
  @State private var settingsQuery = ""
  @State private var search = ""
  @State private var operatorCall = ""
  @State private var logReceipt: (id: UUID, caller: String, message: String)?
  @State private var error = ""
  @State private var network: RadioNetwork = .bm
  @State private var editing: RadioNetwork?
  @State private var summary = StationSummary()
  private var dmr: Bool { network != .ref }
  @State private var draft = Station()
  @State private var passwordEdited = false
  @State private var receiving = false
  @State private var loaded = false
  @Environment(\.scenePhase) var phase
  var locked: Bool { radio.held || radio.pending || (radio.connected && !radio.ready) }
  @State private var desktop = false
  @State private var category = "Station"
  private var navigation: Binding<Int> {
    Binding(get: { page }, set: { tab in
      if panel == .tune { panel = nil }
      page = tab
    })
  }
  @ViewBuilder var standardTabs: some View {
    if !licensed || !welcomed {
      welcome
    } else {
      let blocked = (radio.held && !radio.browsingWithTID) || radio.draining
      HStack(spacing: 0) {
        if desktop { StationRail(page: navigation).disabled(blocked) }
        VStack(spacing: 0) {
          Group {
            if panel == .tune { directTune } else {
              switch page {
              case 1: favorites
              case 2: logbook
              case 3: settings
              default: NavigationStack { home }.onDisappear { showingHeard = false }
              }
            }
          }.frame(maxWidth: .infinity, maxHeight: .infinity)
          if page != 0 && radio.browsingWithTID {
            transmitBanner
          }
          if !desktop { RadioTabs(page: navigation).disabled(blocked) }
        }
      }
      .background {
        // Measure the window, not the area above the software keyboard.
        Color.clear
          .onGeometryChange(for: Bool.self) { proxy in
            let size = proxy.size
            return UIDevice.current.userInterfaceIdiom == .pad && size.width >= 960
              && size.width > size.height && size.height >= 500
          } action: { desktop = $0 }
          .ignoresSafeArea(.keyboard)
      }
    }
  }
  var logo: some View {
    Image("Wordmark").resizable().scaledToFit().frame(maxWidth: 145).accessibilityLabel("Conduit")
  }
  var body: some View {
    let visible = phase == .active && homeAvailable
    let roster = DirectoryDemand.current(
      enabled: nxdnDirectory, visible: visible,
      connected: radio.connected && radio.station.nxdn)
    let caller = DirectoryDemand.current(
      enabled: lookupEnabled, visible: visible,
      connected: radio.connected && !radio.station.linearVoice && !radio.station.nxdn
        && !radio.station.parrot && !radio.station.m17Echo,
      id: radio.caller, byCall: !radio.station.dmr && !radio.station.p25)
    ZStack {
      base.ignoresSafeArea()
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-globePreview") {
          NavigationStack {
            let sample = [
              "N0ABC": "FN31", "N0XYZ": "CM87", "N1ABC": "EM10", "N1XYZ": "IO91", "N2ABC": "FJ26",
            ]
            GlobePage(
              book: book,
              logs: sample.keys.map {
                Contact(call: $0, destination: "Test", stationCall: "N0TEST")
              }, owner: "N0TEST", preview: sample)
          }
        } else if CommandLine.arguments.contains("-meterPreview") {
          VStack(spacing: 16) {
            ForEach([0, 0.00001, 0.01, 0.31, 0.36, 0.95, 1] as [Float], id: \.self) { peak in
              MeterSample(peak: peak)
            }
          }.foregroundStyle(.white).padding(.horizontal, 24)
        } else if CommandLine.arguments.contains("-recordingPreview") {
          RecordingNamePreview(book: book)
        } else if CommandLine.arguments.contains("-networkPreview") {
          NavigationStack { networkOptions.navigationTitle("DMR networks") }
        } else if CommandLine.arguments.contains("-supportPreview") {
          NavigationStack { Form { supportSection }.navigationTitle("Settings") }
        } else if CommandLine.arguments.contains("-helpPreview") {
          form(.help)
        } else if CommandLine.arguments.contains("-keyPreview") {
          NavigationStack { LearnPTTKey(selection: .constant(13)) }
        } else if CommandLine.arguments.contains("-deviceSyncPreview") {
          ReceiveSetup(radio: radio, book: book)
        } else if CommandLine.arguments.contains("-compassPreview") {
          NavigationStack { CompassSettings(book: book) }
        } else if CommandLine.arguments.contains("-gainPreview") {
          NavigationStack { TransmitLevels() }
        } else if CommandLine.arguments.contains("-comparisonPreview") {
          NavigationStack { OfflineVoiceTest(radio: radio) }
        } else if CommandLine.arguments.contains("-audioTestsPreview") {
          NavigationStack {
            AudioTests(radio: radio, tune: { _ in }).onAppear { radio.previewTiming() }
          }
        } else if CommandLine.arguments.contains("-settingsPreview") {
          settings
        } else {
          standardTabs.frame(width: radio.testWindowWidth)
        }
      #else
        standardTabs
      #endif
    }.tint(mint).dynamicTypeSize(interfaceSize.adjusted(systemSize))
      .fileExporter(
        isPresented: $exporting, document: exportFile, contentType: .commaSeparatedText,
        defaultFilename: "Conduit-logbook"
      ) { result in
        exportFile = nil
        if case .failure(let error) = result, (error as NSError).code != NSUserCancelledError {
          exportFailed = true
        }
      }
      .alert("Couldn’t export logbook", isPresented: $exportFailed) {
        Button("OK") {}
      } message: {
        Text("Your contacts are unchanged. Try another folder.")
      }
      .sheet(item: Binding<Panel?>(get: { panel == .tune ? nil : panel }, set: { if panel != .tune { panel = $0 } }), onDismiss: {
        if startCalibration { previewVoice = true }
        calibrateOnSave = true
      }) { p in
        form(p).safeAreaInset(edge: .bottom) {
          if radio.browsingWithTID { transmitBanner }
        }
      }
      .sheet(item: $editing) { n in
        if n == .echo {
          EchoSettings(radio)
        } else if n == .node {
          NodeSettings(radio)
        } else if n == .asl {
          ASLSettings(radio)
        } else if n == .iax {
          IAXSettings(radio)
        } else {
          NetworkSettings(n, radio: radio)
        }
      }
      .sheet(isPresented: $previewVoice, onDismiss: { startCalibration = false }) {
        NavigationStack {
          OfflineVoiceTest(radio: radio, calibrating: startCalibration).toolbar {
            ToolbarItem(placement: .confirmationAction) { Button("Done") { previewVoice = false } }
          }
        }
      }
      .sheet(isPresented: $privacyOpen) {
        NavigationStack {
          ScrollView {
            Text(verbatim: appPrivacyNotice).frame(maxWidth: 640, alignment: .leading).padding()
          }.navigationTitle("App privacy").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { privacyOpen = false } } }
        }
      }
      .sheet(isPresented: $receiving) {
        ReceiveSetup(radio: radio, book: book) { page = 0 }
      }
      .background(GlobePublisher(book: book, owner: radio.station.call, home: homeGrid))
      .onAppear {
        guard !loaded else { return }
        loaded = true
        let prefs = UserDefaults.standard
        radio.station.call = prefs.string(forKey: "call") ?? ""
        radio.station.nxdnID = prefs.string(forKey: "nx." + radio.station.call) ?? ""
        radio.station.radioID = prefs.string(forKey: "radioID") ?? ""
        radio.station.dmrHost = prefs.string(forKey: "host") ?? "3102.master.brandmeister.network"
        radio.station.secret = Credentials.load(radio.station)
        book.tune(book.selected, radio)
        #if targetEnvironment(simulator)
          if let i = CommandLine.arguments.firstIndex(of: "-layoutPage"),
            i+1 < CommandLine.arguments.count, let tab = Int(CommandLine.arguments[i+1]),
            (0...3).contains(tab) { page = tab }
          if CommandLine.arguments.contains("-radioLayoutPreview") {
            // A preview skips the live link that normally supplies this capability.
            radio.writable = !listenOnly
            radio.ready = true
            radio.connected = true
            radio.live = true
            if CommandLine.arguments.contains("-draftTest") && CommandLine.arguments.contains("-tabletMapPreview") {
              book.grids = ["N0ABC": "FN31", "N0XYZ": "EM10", "N1ABC": "CM87", "N1XYZ": "IO91", "N2ABC": "FJ26"]
              book.logs = book.grids.keys.sorted().map {
                Contact(call: $0, destination: "TG 91", stationCall: "N0XYZ")
              }
            }
            radio.previewCaller()
            radio.speaker = deviceName
            radio.mic = "Built-in mic"
          }
          if CommandLine.arguments.contains("-previewTune") {
            show(.tune)
            network = CommandLine.arguments.contains("-previewRef") ? .ref : .bm
          }
          if CommandLine.arguments.contains("-recordingsTab") { recordingsTab = true }
          if CommandLine.arguments.contains("-editFavorites") { editingFavorites = true }
          if CommandLine.arguments.contains("-compareCheck") {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { radio.checkComparison() }
          }
          if CommandLine.arguments.contains("-permitCheck") { DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { radio.checkPermit() } }
          if CommandLine.arguments.contains("-paceTest") { radio.checkPacing() }
          if CommandLine.arguments.contains("-handoffTest") { radio.checkHandoff() }
          if CommandLine.arguments.contains("-sceneTest") { SceneCheck.start(radio) }
          if CommandLine.arguments.contains("-recordCheck") { radio.checkRecording() }
        #endif
      }
      .onChange(of: radio.completedReply) { suggestContact() }
      .onOpenURL { url in
        guard licensed, welcomed, !radio.held, !radio.draining, !receiving, editing == nil,
          panel == nil, !showDetails, !showConnection, !confirmProxy, !confirmPTT,
          let choice = RadioShortcut(url: url)
        else { return }
        page = choice.rawValue
      }
      .onChange(of: showActivity && licensed && welcomed ? book.selected.label : nil, initial: true)
    { _, destination in
      activity.bind(radio, destination: destination, book: book, ids: radioIDs, nx: nxNames)
    }
      .task(id: phase == .active && licensed && welcomed && showLocalTime && showTemperature) {
        if phase == .active && licensed && welcomed && showLocalTime && showTemperature {
          await localWeather.run()
        }
      }
      .task(id: bearing) { await compass.show(radio.recentCaller ? bearing : nil) }
      .task(id: roster) { await nxNames.apply(roster) }
      .task(id: caller) { await radioIDs.apply(caller) }
      .task(id: licensed && welcomed && phase == .active ? radio.station.call : "") {
        if licensed && welcomed && phase == .active {
          delivery.activate(radio.station.call, in: book)
        }
      }
      .onChange(of: phase, initial: true) { _, p in
        radio.scene(p)
        if p == .active { radio.accessory.recoverSavedButton() }
        if p == .active && loaded { _ = restoreDMR() }
      }
      .onChange(
        of: licensed && welcomed && homeAvailable,
        initial: true
      ) {
        _, visible in
        radio.homeVisible = visible
        if visible && phase == .active { radio.accessory.recoverSavedButton() }
      }
      .onChange(of: licensed && welcomed && (phase != .background ||
        (lockedPTT && radio.keepTIDSubscription)), initial: true) { _, enabled in
        radio.accessory.setActive(enabled)
      }
      .onChange(of: licensed && welcomed && visible ? keyboardPTT : 0, initial: true) { _, key in
        radio.keyboard.configure(key)
      }
      .task(id: page == 3 && editing == nil && panel == nil && !receiving && phase == .active
        ? [radio.station.call, radio.station.radioID, radio.station.dmrHost] : []) {
        guard page == 3, editing == nil, panel == nil, !receiving, phase == .active else { return }
        let updated = await StationSummary.read(radio.station)
        if !Task.isCancelled { summary = updated }
      }
      .onChange(of: outputRoute) { _, value in radio.changeRoute(value) }
      .onChange(of: showReceiveStats, initial: true) { _, enabled in radio.statsEnabled = enabled }
      .onChange(of: listenOnly) { _, value in radio.listenPreferenceChanged(value) }
  }
  func action(_ title: String, _ primary: Bool = false, _ run: @escaping () -> Void) -> some View {
    Button(action: run) {
      Text(title).font(.headline).frame(maxWidth: .infinity, minHeight: 50).background(
        primary ? mint : card, in: RoundedRectangle(cornerRadius: 16)
      ).foregroundStyle(primary ? base : mint)
    }.buttonStyle(.plain)
  }
  var welcome: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: 19) {
        logo.padding(.vertical, 24)
        if !licensed {
          Text("Before you transmit").font(.largeTitle.bold())
          Text(
            "A repeater linked to your talkgroup or reflector can broadcast your voice over the air, even when you use only this device."
          )
          Text("Use only the operating privileges your amateur radio license allows.")
            .foregroundStyle(.orange).bold()
          Text("47 U.S.C. § 301 · 47 CFR §§ 97.5(a), 97.7").font(.footnote).foregroundStyle(
            .secondary)
          Toggle("I hold a valid amateur radio license", isOn: $checked)
          action("Continue", true) { licensed = true }.disabled(!checked).opacity(checked ? 1 : 0.4)
          Divider()
          Button("Try offline voice test") { previewVoice = true }
          Text("Hear how your voice sounds in each mode. No license or network connection needed for this test.")
            .font(.footnote).foregroundStyle(.secondary)
          Button("App privacy") { privacyOpen = true }
        } else {
          Text("Welcome to Conduit").font(.largeTitle.bold())
          Text(
            "Set up your call sign and the networks you use. You can also try a local voice check without connecting."
          )
          action("Start fresh", true) { show(.setup) }
          action("Transfer from another device") { receiving = true }
          action("Skip setup") { welcomed = true }
        }
      }.padding(24).frame(maxWidth: 590)
    }.frame(maxWidth: .infinity)
  }
  private func restoreDMR() -> Bool {
    guard !radio.connected, !radio.pending, !radio.held else { return true }
    var station = radio.station
    guard Credentials.restore(&station) else {
      radio.note = "Saved login unavailable. Unlock this device and tap Connect again."
      return false
    }
    if station.secret != radio.station.secret || station.profile?.key != radio.station.profile?.key {
      radio.station = station
    }
    return true
  }
  private func refreshDraftLogin() {
    passwordEdited = false
    var identity = draft
    identity.call = identity.call.uppercased().trimmingCharacters(in: .whitespaces)
    draft.secret = Credentials.load(identity)
  }
  func show(_ p: Panel) {
    editedID = nil
    reviewedDraft = nil
    input = ""
    name = ""
    error = ""
    network = book.selected.network
    draft = radio.station
    if p == .setup || p == .brandMeister { refreshDraftLogin() }
    if p == .contact { draftBand = LogBand.options.contains(contactBand) ? contactBand : "" }
    operatorCall = !radio.station.linearVoice ? directory.call(radio.caller) : ""
    panel = p
  }
  func choose(_ f: Favorite) {
    guard !locked else { return }
    let reconnect = radio.connected
    book.tune(f, radio)
    page = 0
    panel = nil
    if reconnect && !radio.connected && !radio.pending && restoreDMR() && radio.station.valid { radio.join() }
  }
  func step(_ delta: Int) {
    let a = book.favorites
    guard !a.isEmpty else { return }
    let i = a.firstIndex { $0.id == book.selected.id } ?? (delta > 0 ? -1 : 0)
    choose(a[(i + delta + a.count) % a.count])
  }
  func arrow(_ d: Int) -> some View {
    Button {
      step(d)
    } label: {
      Image(systemName: d > 0 ? "chevron.right" : "chevron.left").font(.title3.bold()).frame(
        width: 44, height: 54
      ).background(card, in: RoundedRectangle(cornerRadius: 14))
    }.disabled(locked || book.favorites.isEmpty).accessibilityLabel(
      d > 0 ? "Next favorite" : "Previous favorite")
  }
  private var routeSummary: String {
    let route = radio.ready ? radio.mic + "  ·  " + radio.speaker : radio.outputRoute.label
    if radio.connected && radio.ready && !radio.live && !radio.paused {
      return "Listen only  ·  " + route
    }
    return route
  }
  @ViewBuilder private var talkControl: some View {
      if radio.ready && (!radio.connected || radio.live) && !radio.pending {
        ScreenTalkArea(
          button: radio.accessory, keyboard: radio.keyboard,
          mode: touchPTTMode, active: radio.held || radio.draining || radio.checkingLink
        ) {
          ZStack {
            if let reason = radio.homeState.talkBlock {
              Label(reason, systemImage: "lock.fill")
                .font(.headline).foregroundStyle(.orange)
                .frame(maxWidth: .infinity, minHeight: 70)
                .background(card, in: RoundedRectangle(cornerRadius: 20))
            } else if radio.cuePending {
              Text("Get ready…").font(.title3.bold()).foregroundStyle(base)
                .frame(maxWidth: .infinity, minHeight: 70)
                .background(Color.orange, in: RoundedRectangle(cornerRadius: 20))
            } else if radio.held && !radio.draining {
              TalkTime(clock: radio.talkClock)
            } else {
              Text(
                radio.draining
                  ? "Finishing…"
                  : radio.connected ? "Hold to talk  ·  " + book.selected.title : "Hold to test"
              )
              .font(.title3.bold()).foregroundStyle(base).frame(maxWidth: .infinity, minHeight: 70)
              .background(radio.held ? Color.orange : mint, in: RoundedRectangle(cornerRadius: 20))
            }
          }
          .overlay(Hold(radio: radio))
        }
      }
  }
  @ScaledMetric(relativeTo: .body) private var dockWidth: CGFloat = 308
  private var playbackButtons: some View {
    HStack(spacing: 8) {
      action("Skip") { radio.silence(true) }
        .disabled(!radio.homeState.canSkip).opacity(radio.homeState.canSkip ? 1 : 0.55)
        .accessibilityHint("Silence this caller until the end of this transmission")
      action(radio.muted ? "Unmute" : "Mute") { radio.silence(false) }
        .disabled(radio.homeState.playbackLocked).opacity(radio.homeState.playbackLocked ? 0.55 : 1)
    }
  }
  private var transmitBanner: some View {
    HStack {
      Label(radio.homeState.pressActivity ?? "Preparing", systemImage: "mic.fill")
        .font(.subheadline.bold()).foregroundStyle(.orange)
      endPTTButton.frame(maxWidth: 150)
    }.padding(.horizontal)
  }
  private var endPTTButton: some View {
    Button { radio.endPTT() } label: {
      Text("End PTT").font(.headline).foregroundStyle(base)
        .frame(maxWidth: .infinity, minHeight: 50)
        .background(Color.orange, in: RoundedRectangle(cornerRadius: 16))
    }.buttonStyle(.plain)
      .accessibilityLabel("End PTT")
      .accessibilityHint("Stop transmitting and stay connected")
  }
  @ViewBuilder private var connectionControl: some View {
    if radio.held { endPTTButton } else { disconnectButton }
  }
  private var disconnectButton: some View {
    Button { radio.stop("Disconnected") } label: {
      Text("Disconnect").font(.headline).foregroundStyle(Color(red: 1, green: 0.71, blue: 0.66))
        .frame(maxWidth: .infinity, minHeight: 50)
        .background(Color(red: 0.2, green: 0.15, blue: 0.18), in: RoundedRectangle(cornerRadius: 16))
    }.buttonStyle(.plain).disabled(radio.held)
      .accessibilityHint("Disconnect from " + book.selected.title)
  }
  private func radioDock(short: Bool) -> some View {
    ViewThatFits(in: .horizontal) {
      HStack(spacing: 8) {
        playbackButtons
        connectionControl.frame(minWidth: short ? 98 : dockWidth * 0.39)
      }.lineLimit(1).minimumScaleFactor(0.7).frame(minWidth: short ? 236 : dockWidth)
      VStack(spacing: 6) { playbackButtons; connectionControl }
    }
  }
  private var deviceName: String { UIDevice.current.userInterfaceIdiom == .pad ? "iPad" : "iPhone" }
  private var stationHeader: some View {
    HStack(spacing: 10) {
      if desktop { Text("Home").font(.title2.bold()) } else { logo }
      Spacer()
      Button { showConnection = true } label: {
        Text(radio.homeState.badge).font(.caption.bold()).lineLimit(1).minimumScaleFactor(0.8).layoutPriority(1).foregroundStyle(mint).padding(8).background(
          mint.opacity(0.12), in: Capsule()).frame(minHeight: 44)
      }.disabled(radio.held || radio.draining).accessibilityHint("Show connection history")
      Button {
        show(.tune)
      } label: {
        RadioGlyph.tune.frame(width: 44, height: 44).contentShape(Rectangle())
      }.disabled(locked).accessibilityLabel("Direct Tune")
      Button("Help") { show(.help) }.frame(minWidth: 44, minHeight: 44).disabled(radio.held && !radio.browsingWithTID)
    }
  }
  @ViewBuilder private var receiver: some View {
    VStack(spacing: 6) {
      Text(book.selected.network.label + radio.networkSuffix)
        .font(.headline).foregroundStyle(mint).multilineTextAlignment(.center)
      HStack {
        arrow(-1)
        Button {
          page = 1
        } label: {
          Text(book.selected.label + " ▾").font(.title2.bold()).minimumScaleFactor(0.65)
            .lineLimit(1).frame(maxWidth: .infinity, minHeight: 54)
        }.foregroundStyle(.white)
        arrow(1)
      }
      Divider()
      if !radio.checkingLink && !radio.muted && !radio.skipping, let request = bearing, compass.current == request, let destination = compass.display
      {
        BearingCard(
          label: PreferredName.label(
            request.call, book.names, fallback: directory.label(radio.caller)),
          from: request.origin, to: destination, globe: callerGlobe)
      } else if radio.connected && radio.receivingCaller && !radio.station.linearVoice
        && !radio.station.echoTest && !radio.muted && !radio.skipping {
        let id = radio.liveCaller
        Text(PreferredName.label(directory.call(id), book.names, fallback: directory.label(id)))
          .font(.title3.bold()).multilineTextAlignment(.center)
      } else if let issue = radio.joinIssue, !radio.connected, !locked {
        DisclosureGroup {
          VStack(spacing: 6) {
            Text(issue.target).bold()
            Text(issue.advice)
            Button(issue.retry != nil ? "Direct Tune" : "Review " + issue.network.label + " settings") {
              guard !locked, !radio.connected, radio.joinIssue?.id == issue.id else { return }
              if let destination = issue.retry {
                show(.tune)
                network = destination.network
                input = destination.code
              } else { reviewLogin(issue.network) }
            }.frame(minHeight: 44).foregroundStyle(mint)
          }.multilineTextAlignment(.center).font(.subheadline).padding(.top, 6)
        } label: {
          Text(issue.problem.title).bold().foregroundStyle(.orange)
            .frame(maxWidth: .infinity, minHeight: 44)
        }.id(issue.id).tint(mint)
      } else {
        Text(radio.note).multilineTextAlignment(.center)
      }
      Text(routeSummary)
        .foregroundStyle(.secondary).font(.subheadline)
      AinaStatus(button: radio.accessory, radio: radio, lockedPTT: lockedPTT,
        listenOnly: listenOnly)
      KeyboardStatus(input: radio.keyboard)
      if radio.station.p25 {
        Button(radio.p25Noise ? "P25 noise reduction on" : "P25 noise reduction off") {
          radio.p25Noise.toggle()
        }.font(.subheadline.weight(.semibold)).foregroundStyle(mint)
          .accessibilityHint("Toggle speaker noise reduction for an audio report")
      }
      if showLocalTime && radio.homeState.transmitting {
        TransmitLocalLine(weather: localWeather)
      }
      VoiceMeter(meter: radio.meter, label: radio.homeState.meterLabel)
      if showReceiveStats && radio.connected {
        ReceiveReadout(stats: radio.rxStats) { sample in
          guard !radio.held else { return }
          detailSample = sample
          showDetails = true
        }.disabled(radio.held)
      }
    }.padding(13).background(
      LinearGradient(
        colors: [Color(red: 0.11, green: 0.21, blue: 0.27), card], startPoint: .top,
        endPoint: .bottom), in: RoundedRectangle(cornerRadius: 23))
    if radio.station.nxdn && radio.station.nxRadio.source == 0 {
      Text("NXDN · Listen only. Add an NXDN ID in Station setup to talk.").font(.footnote)
    }
    if radio.station.directDMR && radio.station.tg == radio.station.id {
      Text("That’s your DMR ID. Choose another contact.").font(.footnote)
    }
    if radio.station.m17Echo {
      Text("M17 Parrot · 10 seconds maximum. Release PTT to hear your voice.").font(
        .subheadline)
    } else if radio.station.parrot, let status = radio.watchStatus {
      VStack(spacing: 4) {
        Text(status).font(.subheadline)
        if radio.canReplayWatch {
          Button("Replay here") { radio.replayWatch() }
            .frame(minHeight: 44).accessibilityHint("Play the Watch echo on the current iPhone audio route without transmitting")
        }
      }
    } else if radio.station.parrot {
      Text(
        "Private echo test · 10 seconds maximum. BrandMeister plays your voice back after you release PTT."
      ).font(.subheadline)
    }
    if radio.connected {
      RecordingStatus(warningOnly: true, archive: radio.archive)
      if radio.offersEchoProxy {
        Button("No audio? Try proxy") { confirmProxy = true }
          .disabled(locked || radio.draining)

      }
      if radio.paused && !radio.mediaUnavailable {
        action("Resume audio") { radio.retryAudio() }
      }
      if radio.checkingLink && radio.live && !radio.held {
        Text("Waiting for a reply · PTT locked").font(.subheadline).foregroundStyle(
          .secondary)
      } else if radio.station.echoTest && listenOnly && radio.ready && radio.writable {
        if radio.live {
          Text("Mic enabled for Parrot only").font(.subheadline)
        } else {
          action("Enable mic for Parrot only") { radio.enableEchoMic() }
        }
      } else if listenOnly && radio.ready
        && (radio.writable || radio.station.echoTarget != nil)
      {
        action("Enable push to talk") { confirmPTT = true }
      } else if !radio.live || radio.paused || !radio.ready {
        Text(
          radio.paused
              ? "Audio paused"
              : !radio.ready
                ? "Preparing audio…"
                : radio.station.p25 && !radio.writable
                  ? "Monitor mode · Turn off Listen only and reconnect"
                  : "Receive-only connection"
        ).font(.subheadline)
          .foregroundStyle(.secondary)
      }
    }
    if !radio.connected { talkControl }
  }
  @ViewBuilder private func logAction() -> some View {
    if radio.connected {
      if !radio.caller.hasPrefix("*") && !radio.caller.isEmpty && !radio.station.parrot
        && !radio.station.m17Echo
        && !radio.ownCaller
      {
        let id = radio.caller
        let peer = directory.call(id)
        let canLog = !radio.station.linearVoice && PreferredName.key(peer) != nil
        let label = canLog ? "Log " + peer + (contactBand.isEmpty ? "" : "  ·  " + contactBand)
                           : "Log contact by call sign"
        let receipt = logReceipt?.caller == id ? logReceipt?.message : nil
        action(receipt ?? label) {
          guard radio.connected, radio.caller == id, !radio.ownCaller else { return }
          logCurrentCaller(id, peer: peer)
        }
        .task(id: logReceipt?.id) {
          guard let token = logReceipt?.id else { return }
          try? await Task.sleep(for: .seconds(3))
          if !Task.isCancelled && logReceipt?.id == token { logReceipt = nil }
        }
      }
    }
  }
  @ViewBuilder private func activity(wide: Bool) -> some View {
    if !desktop { logAction() }
    if desktop || !radio.heard.isEmpty {
      VStack(alignment: .leading, spacing: 6) {
        HStack {
          Text("RECENTLY HEARD   /   UTC").font(.caption).foregroundStyle(radioMuted)
          Spacer()
          Button("View all  ›") { showingHeard = true }
            .frame(minHeight: 44).accessibilityLabel("View all recently heard")
        }
        if radio.heard.isEmpty {
          Text("Stations will appear here as you hear them.").foregroundStyle(radioMuted).font(.callout)
        }
        ForEach(radio.heard.prefix(wide ? 10 : 3), id: \.self) { call in
          heardRow(call)
        }
      }.frame(maxWidth: .infinity, alignment: .leading)
    }
    if radio.recordedMode != nil && !radio.connected {
      VStack(alignment: .leading, spacing: 6) {
        Text("COMPARE VOICE CHECK").font(.caption).foregroundStyle(radioMuted)
        HStack(spacing: 6) {
          action("Original") { radio.replay(.original) }
          action("Filtered") { radio.replay(.filtered) }
          action("Radio") { radio.replay(.radio) }
        }
        Text("Same recording · Mic, before encoding, and after decoding")
          .font(.footnote).foregroundStyle(.secondary)
      }
    }
    if wide && !desktop && !radio.connected { quickFavorites }
  }
  @ViewBuilder private var quickFavorites: some View {
    if !book.favorites.isEmpty && !editingFavorites {
      VStack(alignment: .leading, spacing: 6) {
        Text("FAVORITES").font(.caption).foregroundStyle(radioMuted)
        ForEach(book.favorites.prefix(8)) { item in
          favoriteRow(item).padding(.horizontal, 12)
            .background(card, in: RoundedRectangle(cornerRadius: 12))
        }
      }
    }
  }
  @ViewBuilder private func stationControls(short: Bool) -> some View {
    if radio.connected {
      talkControl
      radioDock(short: short)
    } else if radio.pending {
      action("Cancel connection") { radio.stop("Disconnected") }.disabled(radio.held)
    } else {
      action(radio.station.call.isEmpty ? "Set call sign" : "Connect", true) {
        guard restoreDMR() else { return }
        if radio.station.valid {
          radio.join()
        } else if radio.station.echoTarget != nil && !radio.station.call.isEmpty {
          editing = .echo
        } else if radio.station.aslID != nil && !radio.station.call.isEmpty {
          editing = radio.station.registered ? .node : .asl
        } else if radio.station.iax != nil && !radio.station.call.isEmpty {
          editing = .iax
        } else if let profile = radio.station.profile, !radio.station.call.isEmpty,
          radio.station.id >= 1_000_000
        {
          editing = profile.network
        } else if radio.station.dmr && !radio.station.call.isEmpty {
          show(.brandMeister)
        } else {
          show(.setup)
        }
      }.disabled(
        radio.held || radio.playing
          || (radio.station.directDMR && radio.station.id == radio.station.tg))
    }
    HStack {
      Text(radio.station.call).bold().foregroundStyle(.white).layoutPriority(1)
        .accessibilityIdentifier("Station call sign")
      Spacer()
      if radio.connected { RecordingStatus(archive: radio.archive) }
      if page == 0 && phase == .active {
        TimelineView(.everyMinute) { Text(utc.string(from: $0.date)).accessibilityIdentifier("UTC clock") }
      }
    }.lineLimit(1).minimumScaleFactor(0.75).font(.subheadline.monospacedDigit()).foregroundStyle(.secondary)
  }
  private var mapCaller: String? {
    guard radio.connected, radio.receivingCaller, !radio.ownCaller, !radio.held,
          !radio.station.echoTest, !radio.muted, !radio.skipping else { return nil }
    return PreferredName.key(directory.call(radio.liveCaller))
  }
  private var mapHint: Maidenhead? {
    guard let call = mapCaller else { return nil }
    if bearingLookup, let grid = compass.liveGrid(call, session: radio.connectionID) { return grid }
    if compass.current?.call == call, let grid = compass.display { return grid }
    return (lookupEnabled ? directory.city(radio.liveCaller) : nil) ?? CityMap.saved(radio.station.call, call)
  }
  var home: some View {
    VStack(spacing: 6) {
      stationHeader.padding(.horizontal, 16).frame(maxWidth: 1100)
      HStack(spacing: 0) {
        GeometryReader { proxy in
          let space = RadioSpace(proxy, singleColumn: desktop)
          let panels = space.sideBySide
            ? AnyLayout(HStackLayout(alignment: .top, spacing: space.gap))
            : AnyLayout(VStackLayout(spacing: space.gap))
          panels {
            ScrollView {
              VStack(spacing: 6) {
                receiver
                if desktop {
                  if !radio.connected || proxy.size.height >= 550 { quickFavorites }
                } else if !space.separateActivity {
                  activity(wide: false)
                }
                if space.separateActivity && radio.connected { quickFavorites }
              }
            }.frame(width: space.leftWidth, height: space.topHeight)
            VStack(spacing: 6) {
              if space.separateActivity {
                ScrollView {
                  VStack(spacing: 6) { activity(wide: true) }
                }
              }
              if desktop { logAction() }
              stationControls(short: proxy.size.height < 340)
            }.frame(maxWidth: .infinity)
          }
          .padding(.horizontal, 16).padding(.bottom, 8)
          #if targetEnvironment(simulator)
            .onChange(of: space.sideBySide) { split in
              if radio.testWindowWidth != nil && radio.held { radio.testPanelChanges.append(split) }
            }
          #endif
          .frame(maxWidth: space.maximumWidth, maxHeight: .infinity)
          .frame(maxWidth: .infinity)
        }
        if desktop {
          GeometryReader { box in
            VStack(spacing: 12) {
              StationMap(book: book, owner: radio.station.call, homeCode: homeGrid,
                         caller: mapCaller, hint: mapHint)
                .id(radio.station.call)
                .frame(height: box.size.height * 0.57)
                .background(card, in: RoundedRectangle(cornerRadius: 18))
              ScrollView { VStack { activity(wide: true) }.padding(.horizontal, 12).padding(.bottom, 12) }
                .background(card, in: RoundedRectangle(cornerRadius: 18))
            }
          }.padding(.trailing, 16).padding(.bottom, 12)
        }
      }
    }.background(base)
      .navigationDestination(isPresented: $showingHeard) {
        VStack {
          RadioSearch(title: "Call sign, name or ID", text: $heardSearch).padding(.horizontal, 14)
          List(radio.heard.filter { id in
            heardSearch.isEmpty || id.localizedStandardContains(heardSearch)
              || PreferredName.label(directory.call(id), book.names, fallback: directory.label(id))
                .localizedStandardContains(heardSearch)
          }, id: \.self) { id in heardRow(id).listRowBackground(card) }
            .scrollContentBackground(.hidden)
        }.background(base).navigationTitle("Recently heard").navigationBarTitleDisplayMode(.inline)
      }
      .alert("Enable push to talk?", isPresented: $confirmPTT) {
        Button("Cancel", role: .cancel) {}
        Button("Enable PTT") {
          guard radio.connected, radio.ready, !locked else { return }
          listenOnly = false
        }
      } message: {
        Text(
          "Turn off Listen only for this and future connections. Hold the talk button to transmit. You can switch back in Settings → Push to talk."
        )
      }
      .alert("Switch to your EchoLink proxy?", isPresented: $confirmProxy) {
        Button("Cancel", role: .cancel) {}
        Button("Try proxy") { radio.tryEchoProxy() }
      } message: {
        Text(
          "The station may just be quiet. Conduit will disconnect and call the same station through your configured proxy. Your next connection will still use Automatic."
        )
      }
      .alert("Connection history", isPresented: $showConnection) {
        Button("OK") {}
      } message: {
        Text(([radio.buttonResult].compactMap { $0 } +
          [radio.radioEvents.isEmpty ? "No recent connection." : radio.radioEvents.joined(separator: "\n")])
          .joined(separator: "\n\n"))
      }
      .sheet(isPresented: $showDetails) {
        ReceiveSnapshot(sample: detailSample, ping: radio.dmrPingText)
      }
  }
  private func heardRow(_ id: String) -> some View {
    let call = directory.call(id)
    let label = PreferredName.label(call, book.names, fallback: directory.label(id))
    let heardName = book.names[call] ?? directory.firstName(id) ?? ""
    return HStack(spacing: 4) {
      Button {
        show(.contact)
        operatorCall = call
      } label: {
        HStack(spacing: 6) {
          Text(heardName.isEmpty ? call : call + "  ·  " + heardName).font(.callout.bold()).foregroundStyle(.white)
          Spacer(minLength: 2)
          if let stamp = radio.stamp(id) {
            Text(stamp.destination).font(.footnote)
            Text(String(utc.string(from: stamp.when).prefix(5))).monospacedDigit().font(.footnote)
          }
        }.foregroundStyle(radioMuted).frame(minHeight: 44).contentShape(Rectangle())
      }.buttonStyle(.plain)
      if book.selected.network == .bm, id != radio.station.radioID,
        let direct = Favorite.parse(id, network: .bmDirect)
      {
        Menu {
          Button("Direct Tune · " + id, systemImage: "person.wave.2") {
            show(.tune)
            network = .bmDirect
            input = id
          }
          if !book.favorites.contains(where: { $0.id == direct.id }) {
            Button("Save direct favorite", systemImage: "star") {
              show(.add)
              network = .bmDirect
              input = id
              name = call == id ? "" : call
            }
          }
        } label: {
          Image(systemName: "ellipsis.circle").frame(width: 44, height: 44).contentShape(
            Rectangle())
        }.disabled(locked).accessibilityLabel("BrandMeister Direct options for " + label)
      }
    }.padding(.leading, 10).padding(.trailing, 5)
      .background(card, in: RoundedRectangle(cornerRadius: 12))
  }

  @State private var editingFavorites = false
  @State private var editedID: String?
  @State private var removed: [(Int, Favorite)] = []
  private func removeFavorite(_ item: Favorite) {
    guard let index = book.favorites.firstIndex(where: { $0.id == item.id }) else { return }
    removed.append((index, book.favorites.remove(at: index)))
  }
  private func favoriteRow(_ item: Favorite) -> some View {
    let selected = item.id == book.selected.id
    return Button {
      if editingFavorites {
        show(.add)
        editedID = item.id
        name = item.name
        input = item.code
        network = item.network
      } else { choose(item) }
    } label: {
      HStack {
        VStack(alignment: .leading, spacing: 2) {
          Text(item.name.isEmpty ? item.title : item.name).font(.body.bold()).foregroundStyle(.white)
          Text(item.network.label + (item.name.isEmpty ? "" : "  ·  " + item.title))
            .font(.subheadline).foregroundStyle(Color(red: 0.71, green: 0.79, blue: 0.84))
        }
        Spacer()
        if selected { Text("Selected").font(.caption.bold()).foregroundStyle(mint) }
        else { Image(systemName: editingFavorites ? "pencil" : "chevron.right").foregroundStyle(mint) }
      }.frame(minHeight: 48).contentShape(Rectangle())
    }.buttonStyle(.plain).disabled(locked && !editingFavorites)
      .swipeActions {
        Button("Remove", role: .destructive) { removeFavorite(item) }
      }
      .listRowInsets(EdgeInsets(top: 3, leading: 12, bottom: 3, trailing: 12))
      .listRowBackground(selected ? Color(red: 19/255, green: 61/255, blue: 58/255) : card)
  }
  var favorites: some View {
    let term = search.trimmingCharacters(in: .whitespacesAndNewlines)
    let matches = book.favorites.filter {
      term.isEmpty || $0.network.label.localizedStandardContains(term) || $0.label.localizedStandardContains(term)
    }
    return VStack(spacing: 6) {
      HStack {
        Text(editingFavorites ? "Edit favorites" : "Favorites").font(.title2.bold()).accessibilityAddTraits(.isHeader)
        Spacer()
        Button(editingFavorites ? "Done" : "Edit") {
          search = ""
          editingFavorites.toggle()
        }.frame(minWidth: 68, minHeight: 48).font(.headline)
      }
      if !editingFavorites { RadioSearch(title: "Search favorites", text: $search) }
      if desktop && !editingFavorites && !matches.isEmpty {
        ScrollView {
          LazyVGrid(columns: [GridItem(.adaptive(minimum: 320), spacing: 12)], spacing: 12) {
            ForEach(matches) { item in
              favoriteRow(item).padding(12)
                .background(item.id == book.selected.id ? Color(red: 0.07, green: 0.24, blue: 0.23) : card,
                            in: RoundedRectangle(cornerRadius: 12))
            }
          }
        }.scrollDismissesKeyboard(.immediately)
      } else {
        List {
          if editingFavorites {
            ForEach(book.favorites) { item in favoriteRow(item) }
              .onMove { book.favorites.move(fromOffsets: $0, toOffset: $1) }
          } else {
            ForEach(matches) { item in favoriteRow(item) }
          }
          if matches.isEmpty {
            Text(book.favorites.isEmpty ? "No saved favorites. Tap Add favorite to start." : "No saved match. Tap Edit to add a favorite.")
              .foregroundStyle(.secondary).listRowBackground(base)
          }
        }.listStyle(.plain).scrollContentBackground(.hidden).scrollDismissesKeyboard(.immediately)
          .clipShape(RoundedRectangle(cornerRadius: 12))
      }
      if editingFavorites || book.favorites.isEmpty || !removed.isEmpty {
        HStack {
          action("＋ Add favorite") { show(.add) }
          if !removed.isEmpty {
            action("Undo") {
              guard let (index, item) = removed.popLast() else { return }
              if !book.favorites.contains(where: { $0.id == item.id }) {
                book.favorites.insert(item, at: min(index, book.favorites.count))
              }
            }.frame(width: 100).accessibilityLabel("Undo last favorite removal")
          }
        }
      }
    }.padding(.horizontal, 14).padding(.bottom, 4).background(base)
      .onDisappear { if page != 1 { editingFavorites = false; search = ""; removed = [] } }
  }
  @State private var exportFile: ContactFile?
  @State private var exporting = false
  @State private var exportFailed = false
  @State private var logQuery = ""
  @State private var logDay: Date?
  @State private var reviewedDraft: Contact?
  @AppStorage("logScope") private var logScope = LogScope.saved
  @AppStorage("suggestReplies") private var suggestReplies = false
  private func suggestContact() {
    guard suggestReplies, let stamp = radio.stamp(radio.caller),
      stamp.destination == radio.station.destination,
      (0...180).contains(Date().timeIntervalSince(stamp.when)),
      let peer = PreferredName.key(directory.call(radio.caller)),
      let owner = PreferredName.key(radio.station.call), owner != peer else { return }
    let row = Contact(call: peer, destination: stamp.destination, when: stamp.when,
                      stationCall: owner, band: contactBand, source: "Conduit " + deviceName)
    guard !book.logs.contains(where: { $0.covers(row) }),
      !book.suggestions.contains(where: { $0.covers(row) }) else { return }
    book.suggestions.insert(row, at: 0)
  }
  @State private var draftBand = ""
  @AppStorage("contactBand") private var contactBand = "70CM"

  @State private var recordingsTab = false
  @State private var recordingSearch = ""
  var logbook: some View {
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-logPreview") {
          return logPage([
            Contact(
              call: "N0XYZ", destination: "REF001 C", stationCall: "N0ABC", band: "70CM",
              source: "Conduit " + deviceName, qrzStatus: "Uploaded", wrlStatus: "Verified"),
            Contact(call: "N0ABC", destination: "P25 10200", stationCall: "W1AW", band: "70CM", source: "Conduit Android"),
            Contact(call: "N0DEF", destination: "M17-M17 C", stationCall: "W1AW", band: "", source: "Conduit " + deviceName),
          ])
      }
    #endif
    return logPage(book.logs)
  }
  private func logTab(_ title: String, recordings: Bool) -> some View {
    let selected = recordingsTab == recordings
    return Button { recordingsTab = recordings } label: {
      Text(title).font(.headline).foregroundStyle(selected ? mint : Color.secondary)
        .frame(maxWidth: .infinity, minHeight: 48).contentShape(Rectangle())
        .overlay(alignment: .bottom) {
          Rectangle().fill(selected ? mint : Color.secondary.opacity(0.4)).frame(height: selected ? 2 : 1)
        }
    }.buttonStyle(.plain).accessibilityAddTraits(selected ? .isSelected : [])
  }
  func logPage(_ logs: [Contact]) -> some View {
    NavigationStack {
      VStack(spacing: 6) {
        HStack(spacing: 12) {
          Text("Logbook").font(.title2.bold()).accessibilityAddTraits(.isHeader)
          Spacer()
          if !desktop || recordingsTab {
            NavigationLink("Globe") {
              GlobePage(book: book, logs: book.logs, owner: radio.station.call)
            }.frame(minWidth: 52, minHeight: 48).accessibilityLabel("Contact globe")
          }
          NavigationLink {
            recordingOptions
          } label: {
            Text("Log options").font(.subheadline.bold()).foregroundStyle(.white)
          }.frame(minHeight: 48)
        }.font(.headline).frame(minHeight: 48).padding(.horizontal, 14)
        HStack(spacing: 8) {
          logTab("Contacts", recordings: false)
          logTab("Recordings", recordings: true)
        }.padding(.horizontal, 14)
        if recordingsTab {
          RadioSearch(title: "Call sign, channel or transcript", text: $recordingSearch).padding(.horizontal, 14)
          RecordingList(ids: radioIDs, nx: nxNames, book: book, archive: radio.archive, radio: radio,
                        query: recordingSearch)
            .scrollContentBackground(.hidden).scrollDismissesKeyboard(.immediately)
        } else {
          ContactFilters(term: $logQuery, scope: $logScope, day: $logDay, canExport: !logs.isEmpty) {
            exportFile = ContactFile(logs)
            exporting = true
          }.padding(.horizontal, 14)
          HStack(spacing: 12) {
            contactRows(logs)
            if desktop {
              StationMap(book: book, owner: radio.station.call, homeCode: homeGrid,
                         caller: nil, hint: nil)
                .id(radio.station.call)
                .frame(maxWidth: .infinity)
                .background(card, in: RoundedRectangle(cornerRadius: 18))
                .padding(.trailing, 14).padding(.bottom, 12)
            }
          }
        }
      }.background(base).toolbar(.hidden, for: .navigationBar)
    }
  }
  private func contactRows(_ logs: [Contact]) -> some View {
    let term = logQuery.trimmingCharacters(in: .whitespacesAndNewlines)
    let drafts = book.suggestions.filter { $0.stationCall == radio.station.call }
    let ids = Set(drafts.map(\.id))
    let candidates = logScope == .saved ? logs : logScope == .drafts ? drafts : logs + drafts
    let matches = candidates.filter { row in
      if let logDay, !Contact.utcDay.isDate(logDay, inSameDayAs: row.when) { return false }
      if term.isEmpty { return true }
      let state = ids.contains(row.id) ? "Draft" : "Saved " + row.qrzLabel + " " + row.wrlLabel
      return [row.call, book.names[row.call] ?? "", row.channelLabel, state, row.band ?? ""]
        .contains { $0.localizedStandardContains(term) }
    }.sorted { $0.when > $1.when }
    return ScrollView {
      LazyVStack(spacing: 3) {
        HStack {
          Text("\(matches.count) " + (matches.count == 1 ? "contact" : "contacts") + "  ·  Newest first")
            .font(.footnote).foregroundStyle(radioMuted)
          Spacer()
          Button("Add") { show(.contact) }.frame(minWidth: 48, minHeight: 44)
        }
        AssignStation(book: book, owner: radio.station.call, rows: logs)
        ForEach(matches) { row in
          if ids.contains(row.id) {
            Button {
              show(.contact)
              reviewedDraft = row
              operatorCall = row.call
              draftBand = row.band ?? ""
            } label: {
              ContactCard(row: row, name: book.names[row.call], draft: true)
            }.buttonStyle(.plain)
          } else {
            NavigationLink {
              contactDetails(row)
            } label: {
              ContactCard(row: row, name: book.names[row.call], draft: false)
            }.buttonStyle(.plain)
          }
        }
        if matches.isEmpty {
          if !term.isEmpty || logDay != nil {
            Text("No matching contacts").foregroundStyle(radioMuted)
            Button("Clear search and date") { logDay = nil; logQuery = "" }
          } else if logScope == .drafts {
            Text(suggestReplies ? "No suggested contacts yet." : "Turn on suggested contacts in Log options, or tap Add to save a draft.").foregroundStyle(radioMuted)
          } else { Text("Tap Add to log your first contact.").foregroundStyle(radioMuted) }
        }
      }.padding(.horizontal, 14)
    }.scrollDismissesKeyboard(.interactively)
  }
  private func contactDetails(_ row: Contact) -> some View {
    List {
      LabeledContent("Contact", value: row.call)
      let current = book.logs.first { $0.id == row.id } ?? row
      if current.unassigned {
        AssignStation(book: book, owner: radio.station.call, rows: [current])
      } else {
        LabeledContent("My call sign", value: current.stationCall ?? "")
      }
      if PreferredName.key(row.call) != nil {
        NavigationLink {
          NameEditor(book: book, initial: row.call)
        } label: {
          LabeledContent("Preferred name", value: book.names[row.call] ?? "Add")
        }
        NavigationLink {
          GridEditor(book: book, initial: row.call)
        } label: {
          LabeledContent("Station grid", value: book.grids[row.call] ?? "Add")
        }
      }
      LabeledContent("Destination", value: row.destination)
      LabeledContent("Time (UTC)", value: row.when.ISO8601Format())
      if let band = current.band, !band.isEmpty { LabeledContent("Logbook band", value: LogBand.label(band)) }
      if let source = row.source { LabeledContent("Source", value: source) }
      if book.logs.contains(where: { $0.id == current.id }) {
        DigiContactView(row: current, call: radio.station.call, delivery: delivery, book: book)
      }
      if let wrl = current.wrlStatus { LabeledContent("World Radio League", value: wrl) }
      if let status = current.qrzStatus {
        LabeledContent("QRZ", value: status)
      }
    }.navigationTitle(row.call)
  }
  private func options<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
    ScrollView {
      VStack(spacing: 12, content: content).buttonStyle(.plain)
        .padding(.horizontal, 14).padding(.bottom, 16)
    }.background(base).navigationTitle(title).navigationBarTitleDisplayMode(.inline)
  }
  private func reviewLogin(_ n: RadioNetwork) {
    if n == .bm { show(.brandMeister) }
    else if radio.station.call.isEmpty || radio.station.id < 1_000_000 { show(.setup) }
    else { editing = n }
  }
  private var networkOptions: some View {
    options("DMR networks") {
      RadioGroup("Network logins") {
        ForEach(RadioNetwork.allCases.filter { $0 == .bm || $0.homebrew }) { n in
          Button {
            reviewLogin(n)
          } label: {
            RadioRow(n.label, summary.saved.contains(n) ? (n == .bm ? radio.station.dmrHost : "Login saved") : "Set up")
          }.disabled(locked || radio.connected)
        }
      }
      if locked || radio.connected {
        Text("Disconnect on Home to change network logins.").foregroundStyle(radioMuted)
      } else if radio.station.call.isEmpty || radio.station.id < 1_000_000 {
        Text("Save your call sign and DMR ID in Station setup first.").foregroundStyle(radioMuted)
      }
    }
  }
  private var keyOptions: some View {
    Form {
      if savedKeyboardPTT != keyboardPTT {
        Text("The saved key is unavailable. Keyboard PTT is off until you choose a key.").font(.footnote)
      }
      Picker("External PTT key", selection: keyboardChoice) {
        Text("Off").tag(0)
        ForEach(1...20, id: \.self) { n in Text("F\(n)").tag(n) }
      }.disabled(radio.held)
      NavigationLink("Identify my PTT key") { LearnPTTKey(selection: keyboardChoice) }.disabled(radio.held)
      Text("For wired or Bluetooth devices that send a keyboard function key. On Home, hold the key to talk and release to listen. Try Offline voice test first.").font(.footnote)
    }.navigationTitle("Keyboard PTT")
  }
  private var buttonOptions: some View {
    options("Push to talk") {
      RadioGroup("Controls") {
        RadioToggle(title: "Listen only", detail: "Keep the mic off unless you enable it for an echo test.", enabled: $listenOnly).disabled(locked)
        NavigationLink {
          options("On-screen PTT") {
            RadioGroup("Show the talk button") {
              ForEach(TouchPTTMode.allCases, id: \.self) { mode in
                Button { touchPTTMode = mode } label: {
                  HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                      Text(mode.rawValue).font(.callout.bold())
                      Text(mode.detail).font(.subheadline).foregroundStyle(radioMuted)
                    }
                    Spacer(minLength: 0)
                    Image(systemName: touchPTTMode == mode ? "checkmark.circle.fill" : "circle")
                      .foregroundStyle(touchPTTMode == mode ? mint : radioMuted)
                      .accessibilityHidden(true)
                  }
                  .multilineTextAlignment(.leading).padding(.horizontal, 12).padding(.vertical, 9)
                  .frame(minHeight: 49).contentShape(Rectangle())
                }
                .accessibilityLabel(mode.rawValue)
                .accessibilityValue(mode.detail)
                .accessibilityAddTraits(touchPTTMode == mode ? .isSelected : [])
              }
            }
          }
        } label: { RadioRow("On-screen PTT", touchPTTMode.rawValue) }
        NavigationLink { AinaSettings(button: radio.accessory) } label: {
          RadioRow("Bluetooth PTT", "TID-MIC or AINA Smart Button")
        }.disabled(radio.held)
        NavigationLink { keyOptions } label: {
          RadioRow("Keyboard PTT", keyboardPTT == 0 ? "Assign a PTT key" : "F\(keyboardPTT)")
        }
      }
      RadioGroup("While transmitting") {
        NavigationLink {
          options("Time & temperature") { TransmitLocalOptions(weather: localWeather) }
        } label: {
          RadioRow("Time & temperature", !showLocalTime ? "Off" : showTemperature ? "Local time and temperature" : "Local time")
        }
        NavigationLink {
          options("Transmit timer") {
            RadioGroup("One-minute reminder") {
              RadioToggle(title: "Flash time warning", detail: "The timer turns red after 50 seconds. You can keep talking past a minute.", enabled: $flashWarning)
            }
          }
        } label: { RadioRow("Transmit timer", "60 s reminder  ·  Auto stop at 180 s") }
      }
    }
  }
  private var soundOptions: some View {
    options("Sound") {
      RadioGroup("Microphone and speaker") {
        NavigationLink {
          options("Audio device") {
            RadioGroup("Choose one audio device") {
              ForEach(AudioRoute.allCases, id: \.self) { route in
                Button { outputRoute = route } label: { RadioRow(route.label, outputRoute == route ? "Selected" : "") }
                  .disabled(radio.held || radio.pending)
              }
            }
            if outputRoute == .headset {
              RadioGroup("Connection") {
                RadioToggle(title: "Resume when headset returns", detail: "Resume listening only when iOS selects the same headset. Press PTT again to talk.", enabled: $headsetReturn)
                  .onChange(of: headsetReturn) { _, enabled in if !enabled { radio.cancelHeadsetReturn() } }
              }
              Text("Select the headset in Control Center. Talking requires a headset microphone. If it disconnects, audio pauses and PTT locks.").foregroundStyle(radioMuted)
            }
          }
        } label: { RadioRow("Audio device", outputRoute.label) }
        NavigationLink { OfflineVoiceTest(radio: radio) } label: {
          RadioRow("Transmit EQ and mic test", "Adjust frequency and gain for three bands and compare modes offline")
        }.disabled(radio.connected || radio.pending || radio.held || radio.playing || radio.archive.playing != nil)
        NavigationLink { TransmitLevels() } label: { RadioRow("Transmit gain", "Adjust how loud you sound in each mode") }
        NavigationLink {
          options("Talk permit tone") {
            RadioGroup("Wait for the tone to finish before speaking") {
              ForEach(TalkPermit.allCases, id: \.self) { tone in
                Button {
                  if outputRoute == .headset { headsetTone = tone } else { phoneTone = tone }
                } label: { RadioRow(tone.rawValue, (outputRoute == .headset ? headsetTone : phoneTone) == tone ? "Selected" : "") }
                  .disabled(radio.held || radio.pending)
              }
            }
            Text("Each audio device has its own setting.").foregroundStyle(radioMuted)
          }
        } label: { RadioRow("Talk permit tone", (outputRoute == .headset ? headsetTone : phoneTone).rawValue) }
        RadioToggle(title: "Level incoming voices", detail: "Balance quiet and loud callers, even during a call. The meter shows the original level.",
          enabled: Binding(get: { levelReceived }, set: { enabled in
            levelReceived = enabled
            radio.applyReceiveLevel(enabled)
          }))
        if levelReceived {
          HStack {
            VStack(alignment: .leading) {
              Text("Target peak").font(.callout.bold())
              Text(targetPeak == 0 ? "Auto" : "\(targetPeak) dBFS").monospacedDigit().foregroundStyle(mint)
            }
            Spacer()
            Stepper("Target peak", value: Binding(
              get: { targetPeak == 0 ? -13 : targetPeak },
              set: { targetPeak = $0 }), in: -24 ... -6)
              .labelsHidden().accessibilityValue(targetPeak == 0 ? "Auto" : "\(targetPeak) dBFS")
            Button("Auto") { targetPeak = 0 }.disabled(targetPeak == 0)
              .frame(minWidth: 44, minHeight: 44)
          }.padding(.horizontal, 12).padding(.vertical, 6)
        }
        RadioToggle(title: "P25 noise reduction", detail: "Reduces background noise on incoming P25 calls. Tap the status on Home to turn it off for audio reports.", enabled: $radio.p25Noise)
        RadioToggle(title: "Lighter M17 voices", detail: "Reduce bass and soften sharp tones.", enabled: $m17Light)
        RadioToggle(title: "Reduce mic noise", detail: "Soften steady noise in longer pauses on your next press.", enabled: $micCleanup)
      }
      if radio.ready {
        RadioGroup("Connection") {
          Button { radio.stop("Audio stopped") } label: { RadioRow("Stop audio") }.disabled(locked || radio.connected)
        }
      }
    }
  }
  private var notifications: some View {
    options("Live Activity") {
      RadioGroup("Privacy") {
        RadioToggle(title: "Live Activity", detail: "Show the caller and destination on the Lock Screen, Dynamic Island and paired Apple Watch.", enabled: $showActivity)
        if showActivity {
          RadioToggle(title: "Look up callers while locked", detail: "With DMR or P25 lookup enabled, sends new caller IDs to RadioID.net while Conduit is in the background.", enabled: $liveCallerLookup)
        }
      }
      if showActivity, let issue = activity.issue { Text(issue).foregroundStyle(.orange) }
    }
  }
  private func stationRow(_ label: String, _ value: String) -> some View {
    Button { show(.setup) } label: {
      RadioRow(label, value.isEmpty ? "Set up" : value)
    }.disabled(locked || radio.connected)
  }
  private var recordingOptions: some View {
    RecordingSettings(ids: radioIDs, nx: nxNames, book: book, archive: radio.archive, radio: radio)
  }
  private func networkRow(_ title: String, _ type: RadioNetwork) -> some View {
    Button {
      if radio.station.call.isEmpty { show(.setup) }
      else { editing = type }
    } label: {
      RadioRow(title, networkDetail(type))
    }.disabled(locked || radio.connected)
  }
  private func networkDetail(_ type: RadioNetwork) -> String {
    switch type {
    case .iax: return "Node login"
    case .node: return summary.node.isEmpty ? "Set up node" : "Registered mode • " + summary.node
    case .echo, .asl:
      return (type == .echo ? summary.echo : summary.asl) ? "Login saved for " + radio.station.call : "Set up"
    default: return ""
    }
  }
  private var settingsFilter: SettingsFilter { SettingsFilter(settingsQuery) }
  private var stationGroup: some View {
    RadioGroup("Station") {
      if settingsFilter.matches("Call sign & radio IDs") {
        stationRow("Call sign & radio IDs", radio.station.call)
      }
      if settingsFilter.matches("Preferred names") {
        NavigationLink { PersonalContacts(book: book) } label: { RadioRow("Preferred names", "By call sign") }
      }
      if settingsFilter.matches("DMR networks") {
        NavigationLink { networkOptions.navigationTitle("DMR networks") } label: { RadioRow("DMR networks", summary.networkCount) }
      }
      if settingsFilter.matches("AllStarLink Node") {
        networkRow("AllStarLink Node", .node)
      }
      if settingsFilter.matches("AllStarLink AppAuth") {
        networkRow("AllStarLink AppAuth", .asl)
      }
      if settingsFilter.matches("EchoLink") {
        networkRow("EchoLink", .echo)
      }
      if settingsFilter.matches("IAX Direct") {
        networkRow("IAX Direct", .iax)
      }
    }
  }
  private var radioGroup: some View {
    RadioGroup("Radio") {
      if settingsFilter.matches("RadioID lookup") {
        RadioToggle(title: "RadioID lookup", detail: "Send DMR and P25 IDs or D-STAR, System Fusion and M17 call signs to RadioID.net for caller names.", enabled: $dmrDirectory)
      }
      if settingsFilter.matches("NXDN lookup") {
        RadioToggle(title: "NXDN lookup", detail: "Match IDs locally using the Pi-Star list.", enabled: $nxdnDirectory)
      }
      if settingsFilter.matches("Radio meter") {
        RadioToggle(title: "Radio meter", detail: "Audio level, packet loss, underruns and DMR ping", enabled: $showReceiveStats)
      }
      if settingsFilter.matches("Caller compass") {
        NavigationLink { CompassSettings(book: book) } label: {
          RadioRow("Caller compass", bearingEnabled ? (callerGlobe ? "Globe" : "Compass") + (callerEvery ? " · Every transmission" : " · First call") : "Off")
        }
      }
      if settingsFilter.matches("Sound") {
        NavigationLink { soundOptions.navigationTitle("Sound") } label: { RadioRow("Sound", outputRoute.label) }
      }
      if settingsFilter.matches("Push to talk") {
        NavigationLink { buttonOptions.navigationTitle("Push to talk") } label: {
          RadioRow("Push to talk", listenOnly ? "Listen only" : "Buttons and transmit timer")
        }
      }
      if settingsFilter.matches("Live Activity") {
        NavigationLink { notifications.navigationTitle("Live Activity") } label: {
          RadioRow("Live Activity")
        }
      }
    }
  }
  private var logGroup: some View {
    RadioGroup("Logbook") {
      if settingsFilter.matches("Recording & transcripts") {
        NavigationLink { recordingOptions } label: {
          RadioRow("Recording & transcripts", radio.archive.enabled ? "Recording on" : "Recording off")
        }
      }
      ForEach(LogService.allCases.filter { settingsFilter.matches($0.title) }) { service in
        NavigationLink {
          if service == .digi {
            DigiSettings(call: radio.station.call, delivery: delivery)
          } else {
            LogSettings(service: service, call: radio.station.call, delivery: delivery, library: book)
          }
        } label: { RadioRow(service.title) }
      }
      if settingsFilter.matches("Export logbook") {
        Button { exportFile = ContactFile(book.logs); exporting = true } label: {
          RadioRow("Export logbook", "CSV for spreadsheets")
        }.disabled(book.logs.isEmpty)
      }
    }
  }
  private var toolsGroup: some View {
    RadioGroup("Tools") {
      if !settingsQuery.isEmpty && settingsFilter.matches("Interface size") {
        NavigationLink { sizeOptions } label: { RadioRow("Interface size", interfaceSize.rawValue) }
      }
      if settingsFilter.matches("Guided setup") {
        NavigationLink {
          Form {
            Section("Station") {
              Button("Station setup") { show(.setup) }.disabled(locked || radio.connected)
              NavigationLink("DMR networks") { networkOptions.navigationTitle("DMR networks") }
            }
            Section("Radio") {
              NavigationLink("Caller compass") { CompassSettings(book: book) }
              NavigationLink("Sound") { soundOptions.navigationTitle("Sound") }
              NavigationLink("Push to talk") { buttonOptions.navigationTitle("Push to talk") }
            }
          }.navigationTitle("Guided setup").navigationBarTitleDisplayMode(.inline)
        } label: { RadioRow("Guided setup", "Station, networks, location and sound") }
      }
      if settingsFilter.matches("Device sync") {
        Button { receiving = true } label: {
          RadioRow("Device sync", radio.ready ? "Disconnect and stop audio first" : "Set up your other device over Wi-Fi")
        }.disabled(locked || radio.ready || radio.connected)
      }
      if settingsFilter.matches("Audio tests") {
        NavigationLink {
          AudioTests(radio: radio, tune: choose)
        } label: { RadioRow("Audio tests", "Offline and network echo tests") }
      }
    }
  }
  private var sizeOptions: some View {
    Form {
      Section("Text and controls") {
        ForEach(InterfaceSize.allCases, id: \.self) { size in
          Button { interfaceSize = size } label: {
            HStack {
              Text(size.rawValue)
              Spacer()
              if interfaceSize == size { Image(systemName: "checkmark") }
            }
          }.accessibilityAddTraits(interfaceSize == size ? .isSelected : [])
        }
      }
      Text("Compact follows your system text size. Large and Extra large increase smaller text in Conduit without changing your system settings.")
    }.navigationTitle("Interface size").navigationBarTitleDisplayMode(.inline)
  }
  private func showsSection(_ section: String) -> Bool {
    settingsFilter.includes(section) && (!desktop || !settingsQuery.isEmpty || category == section)
  }
  var settings: some View {
    NavigationStack {
      VStack(spacing: 0) {
        HStack {
          Text("Settings").font(.title2.bold()).accessibilityAddTraits(.isHeader)
          Spacer()
          NavigationLink("Interface size") { sizeOptions }.font(.callout.bold()).frame(minWidth: 128, minHeight: 50)
        }.padding(.horizontal, 14)
        HStack(spacing: 10) {
          Image(systemName: "magnifyingglass").foregroundStyle(radioMuted).accessibilityHidden(true)
          TextField("Search settings", text: $settingsQuery)
            .autocorrectionDisabled().textInputAutocapitalization(.never).submitLabel(.search)
            .accessibilityLabel("Search settings")
          if !settingsQuery.isEmpty {
            Button { settingsQuery = "" } label: {
              Image(systemName: "xmark.circle.fill").frame(width: 44, height: 44)
            }.accessibilityLabel("Clear search")
          }
        }.padding(.leading, 12).frame(minHeight: 44)
          .background(card, in: RoundedRectangle(cornerRadius: 11))
          .padding(.horizontal, 14).padding(.bottom, 10)
        HStack(alignment: .top, spacing: 0) {
          if desktop && settingsQuery.isEmpty {
            ScrollView {
              VStack(spacing: 6) {
                ForEach(["Station", "Radio", "Logbook", "Tools", "Support"], id: \.self) { section in
                  Button { category = section } label: {
                    Text(section).font(.headline).padding(.horizontal, 14)
                      .frame(maxWidth: .infinity, minHeight: 50, alignment: .leading)
                      .foregroundStyle(category == section ? mint : .white)
                      .background(category == section ? card : .clear, in: RoundedRectangle(cornerRadius: 12))
                  }.accessibilityAddTraits(category == section ? .isSelected : [])
                }
              }
            }.frame(width: 174).padding(.leading, 14)
          }
          ScrollView {
            VStack(spacing: 12) {
              if settingsFilter.empty {
                Text("No matching settings").foregroundStyle(radioMuted).padding(.vertical)
              }
              if showsSection("Station") { stationGroup }
              if showsSection("Radio") { radioGroup }
              if showsSection("Logbook") { logGroup }
              if showsSection("Tools") { toolsGroup }
              if showsSection("Support") { supportSection }
            }.buttonStyle(.plain).padding(.horizontal, 14).padding(.bottom, 16)
          }.frame(maxWidth: .infinity).id(desktop && settingsQuery.isEmpty ? category : "").scrollDismissesKeyboard(.interactively)
        }
      }.background(base).toolbar(.hidden, for: .navigationBar)
    }
  }
  private var supportSection: some View {
    RadioGroup("Support") {
      if settingsFilter.matches("Help") {
        Button { show(.help) } label: { RadioRow("Help", "Setup and troubleshooting") }
      }
      if settingsFilter.matches("Join Conduit Discord") {
        SwiftUI.Link(destination: URL(string: "https://discord.gg/qA8uEFPEtJ")!) {
          RadioRow("Join Conduit Discord", "Ask questions, report a bug or get help from the community.")
        }
      }
      if settingsFilter.matches("App privacy") {
        Button { privacyOpen = true } label: {
          RadioRow("App privacy", "Audio, location and connected services")
        }
      }
      if settingsFilter.matches("Third-party notices") {
        Button { showingCredits = true } label: {
          RadioRow("Third-party notices", "Software licenses and data credits")
        }.sheet(isPresented: $showingCredits) {
          NavigationStack {
            ScrollView {
              let url = Bundle.main.url(forResource: "ThirdPartyNotices", withExtension: "txt")
              let notices = url.flatMap { try? String(contentsOf: $0, encoding: .utf8) }
              LazyVStack(alignment: .leading, spacing: 12) {
                ForEach(Array((notices ?? "Could not load notices.").components(separatedBy: "\n\n").enumerated()), id: \.offset) { part in
                  Text(verbatim: part.element).font(.callout).textSelection(.enabled)
                }
              }.padding()
            }.navigationTitle("Third-party notices").navigationBarTitleDisplayMode(.inline)
              .toolbar { ToolbarItem(placement: .confirmationAction) {
                Button("Done") { showingCredits = false }
              } }
          }
        }
      }
      if settingsFilter.matches("Conduit") {
        LabeledContent("Conduit", value: (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
            as? String ?? "") + " · " + deviceName).padding(12)
      }
    }
  }
  func form(_ p: Panel) -> some View {
    NavigationStack {
      Form {
        if p == .setup || p == .brandMeister {
          Section("Operator") {
            TextField("Call sign", text: $draft.call).textInputAutocapitalization(.characters)
          }
          .onChange(of: draft.call) { _, value in
            refreshDraftLogin()
            draft.nxdnID =
              UserDefaults.standard.string(
                forKey: "nx." + value.uppercased().trimmingCharacters(in: .whitespaces)) ?? ""
          }
          .onChange(of: draft.radioID) { _, _ in refreshDraftLogin() }
          Section("DMR & P25 radio ID") {
            TextField("7-digit DMR ID", text: $draft.radioID).keyboardType(.numberPad)
          }
          if p == .setup {
            Section("NXDN") {
              TextField("NXDN ID", text: $draft.nxdnID).keyboardType(.numberPad)
              Text(
                "Leave blank to listen. To transmit, enter the separate NXDN ID assigned to your call sign."
              ).font(.footnote)
            }
          }
          if p == .brandMeister || !welcomed || radio.station.call.isEmpty {
            Section("BrandMeister DMR") {
              BrandMeisterMasterPicker(host: $draft.dmrHost)
              SecureField("Hotspot security password", text: Binding(
                get: { draft.secret },
                set: { draft.secret = $0; passwordEdited = true }
              ))
              Text(
                "Use the hotspot security password for your DMR ID. It’s saved in this device’s Keychain for the selected call sign, ID and master."
              ).font(.footnote)
            }
            .onChange(of: draft.dmrHost) { _, _ in refreshDraftLogin() }
          }
          if !welcomed && p == .setup {
            Section {
              Toggle("Set mic level after saving", isOn: $calibrateOnSave)
            } footer: {
              Text("Speak for five seconds offline to set all modes near −15 dBFS. Skip to keep the default −12 dB gain. You can also do this later in Audio tests.")
            }
          }
        } else if p == .add {
          Picker("Network", selection: $network) {
            ForEach(RadioNetwork.allCases) { n in Text(n.label).tag(n) }
          }
          if network == .bmDirect {
            TextField("Contact’s seven-digit DMR ID", text: $input).keyboardType(.numberPad)
            if let match = Favorite.parse(input, network: .bmDirect) {
              let id = String(match.code.dropFirst(7))
              if directory.call(id) != id {
                LabeledContent("Contact", value: directory.label(id))
              }
            }
            Text(
              "Calls one DMR ID through BrandMeister. Both stations must be reachable. Direct calls are not encrypted."
            ).font(.footnote)
          } else {
            TextField(
              network == .echo
                ? "Node, call sign or conference"
                : network == .node || network == .asl || network == .iax
                  ? "Node number"
                  : network == .m17
                    ? "Reflector and module, e.g. M17-M17 C"
                    : network == .ysf
                      ? "YSF reflector number"
                      : network == .nxdn || network == .p25 || dmr
                        ? "Talkgroup number" : "Reflector and module, e.g. 001C", text: $input
            )
            .textInputAutocapitalization(.characters)
          }
          if network == .node {
            Text(
              "Enter the destination node. Connect registers your own dedicated node with AllStarLink. For portal access, choose AllStarLink · WT."
            ).font(.footnote)
          }
          if network == .asl {
            Text(
              "Web Transceiver uses your AllStarLink portal login. Choose a node that allows AppAuth."
            ).font(.footnote)
          }
          if network == .echo {
            Button("EchoLink test server") { input = "*ECHOTEST*" }
            Text(
              "Direct uses UDP ports 5198 and 5199. For restricted networks, choose a trusted proxy in Settings. The EchoLink password and voice travel unencrypted."
            ).font(.footnote)
          }
          if network == .iax {
            Text(
              "Tune to a node, then tap Connect to enter its operator-provided login. Edit a tuned node in Settings."
            ).font(.footnote)
          }
          if network == .m17 {
            NavigationLink("Browse M17 reflectors") { M17Picker(input: $input) }
            Button("M17 echo test · Parrot") { input = "M17-M17 A #PARROT" }
            Text("M17 uses your call sign. Echo tests are limited to 10 seconds.").font(.footnote)
            SwiftUI.Link("Reflector data · DVRef", destination: URL(string: "https://dvref.com/")!)
            SwiftUI.Link(
              "CC BY 4.0 · Filtered M17 host list",
              destination: URL(string: "https://creativecommons.org/licenses/by/4.0/")!)
          }
          if network == .nxdn {
            Text(
              "Enter an NXDN talkgroup from 1 to 65535. Conduit checks the Pi-Star reflector list when you connect."
            ).font(.footnote)
            if radio.station.nxRadio.source == 0 {
              Text("Listen only until you add an NXDN ID in Station setup.").font(.footnote)
            }
          }
          if network == .p25 {
            Text(
              "Enter a P25 talkgroup from 1 to 65535, such as 10200. Uses the DMR ID in Station setup."
            ).font(.footnote)
          }
          if network == .ysf {
            Button("YSF echo test · 22022") { input = "22022" }
            Text(
              "Classic YSF reflectors in DN mode. Connect looks up the number in the Pi-Star directory. Other users may hear echo tests."
            ).font(.footnote)
          }
          if network.homebrew {
            Text("Choose a talkgroup on this network. Connecting does not key up the group.").font(
              .footnote)
          }
          if p == .add { TextField("Name (optional)", text: $name) }
        } else if p == .contact {
          TextField("Call sign", text: $operatorCall).textInputAutocapitalization(.characters)
          LabeledContent("Destination", value: reviewedDraft?.destination ?? draft.destination)
          if let row = reviewedDraft { LabeledContent("Time", value: row.logStamp) }
          BandPicker(title: "Logbook band", band: $draftBand)
          Text(
            "This choice applies to this contact only. For internet contacts, the band is a placeholder."
          )
          Button("Save draft on this device") { storeContact(draftOnly: true) }
          if let row = reviewedDraft {
            Button("Discard draft", role: .destructive) {
              book.suggestions.removeAll { $0.id == row.id }
              panel = nil
            }
          }
        } else {
          HelpGuide()
        }
        if !error.isEmpty { Text(error).foregroundStyle(.orange) }
      }.scrollContentBackground(p == .help ? .hidden : .automatic)
        .background(p == .help ? base : Color.clear)
        .autocorrectionDisabled().navigationTitle(p == .add && editedID != nil ? "Edit favorite" : p.rawValue).navigationBarTitleDisplayMode(.inline)
        .toolbar {
          ToolbarItem(placement: .cancellationAction) {
            Button(p == .help ? "Done" : "Cancel") { panel = nil }
          }
          if p != .help {
            ToolbarItem(placement: .confirmationAction) {
              Button("Save") { save(p) }
            }
          }
        }
    }.tint(mint)
  }
  private func logCurrentCaller(_ id: String, peer: String) {
    let station = radio.station
    guard !station.linearVoice, !station.parrot, !station.m17Echo,
          let call = PreferredName.key(peer), let stamp = radio.stamp(id),
          stamp.destination == station.destination else {
      show(.contact)
      if PreferredName.key(operatorCall) == nil { operatorCall = "" }
      return
    }
    let row = Contact(call: call, destination: stamp.destination, when: stamp.when,
                      stationCall: station.call, band: contactBand, source: "Conduit " + deviceName)
    switch delivery.logHeard(row, in: book) {
    case .review:
      show(.contact)
    case .duplicate:
      logReceipt = (UUID(), id, "Already logged  ·  " + call)
    case .saved(let saved):
      rememberLocation(saved)
      if logScope == .drafts { logScope = .saved }
      var parts = ["Logged " + call]
      if saved.qrzLabel != "Saved" { parts.append(saved.qrzLabel) }
      if saved.wrlQueue != nil || saved.wrlStatus != nil { parts.append(saved.wrlLabel) }
      if saved.digiQueue != nil { parts.append("DigiQSL queued") }
      logReceipt = (UUID(), id, parts.joined(separator: "  ·  "))
    }
  }

  private func rememberLocation(_ row: Contact) {
    guard let owner = row.stationCall, owner == radio.station.call else { return }
    let received = directory.call(radio.caller) == row.call && lookupEnabled ? directory.city(radio.caller) : nil
    CityMap.remember(received ?? compass.cityHint(row.call), owner: owner, call: row.call)
  }

  private func storeContact(draftOnly: Bool) {
    guard let call = PreferredName.key(operatorCall) else {
      error = "Enter the operator’s call sign."
      return
    }
    var row = reviewedDraft ?? Contact(call: call, destination: draft.destination,
                                        stationCall: draft.call, source: "Conduit " + deviceName)
    row.call = call
    row.band = draftBand
    if draftOnly {
      book.suggestions.removeAll { $0.id == row.id }
      book.suggestions.insert(row, at: 0)
      logScope = .drafts
    } else {
      row.qrzStatus = "No upload recorded"
      delivery.save(row, in: book)
      rememberLocation(row)
      book.suggestions.removeAll { $0.id == row.id || $0.covers(row) }
      if logScope == .drafts { logScope = .saved }
    }
    panel = nil
  }
  func save(_ p: Panel) {
    switch p {
    case .setup, .brandMeister:
      draft.call = draft.call.uppercased().trimmingCharacters(in: .whitespaces)
      guard draft.call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil,
        draft.call.contains(where: { $0.isNumber }), draft.call.contains(where: { $0.isLetter })
      else {
        error = "Check your call sign."
        return
      }
      guard draft.nxdnID.isEmpty || NXDN.number(draft.nxdnID) != 0 else {
        error = "Use an NXDN ID from 1 to 65534 or leave it blank to listen."
        return
      }
      guard draft.radioID.isEmpty || (1_000_000...9_999_999).contains(draft.id) else {
        error = "Use a seven-digit DMR ID."
        return
      }
      if (p == .brandMeister || !welcomed || radio.station.call.isEmpty),
        draft.dmrHost.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        error = "Select a master server or enter a custom hostname."
        return
      }
      guard draft.secret.isEmpty || (!draft.radioID.isEmpty && !draft.dmrHost.isEmpty) else {
        error = "Enter your DMR ID and master first."
        return
      }
      if passwordEdited {
        guard Credentials.save(draft) else {
          error = "Cannot save the login. Unlock your device and try again."
          return
        }
      } else {
        // Saving unrelated station settings must never delete an unreadable password.
        guard let existing = Credentials.read(draft, nil) else {
          error = "Saved login unavailable. Unlock this device and try again."
          return
        }
        draft.secret = existing
      }
      draft.loadProfile(book.selected.network)
      if let node = draft.iax { draft.iax = IAXNode.load(node.number, draft.call) }
      radio.station = draft
      let prefs = UserDefaults.standard
      prefs.set(draft.call, forKey: "call")
      prefs.set(draft.nxdnID, forKey: "nx." + draft.call)
      prefs.set(draft.radioID, forKey: "radioID")
      prefs.set(draft.dmrHost, forKey: "host")
      if !welcomed && draft.radioID.isEmpty { choose(Favorite.defaults[2]) }
      startCalibration = !welcomed && calibrateOnSave && p == .setup
      welcomed = true
    case .add, .tune:
      if network == .bmDirect {
        guard let direct = Favorite.parse(input, network: network) else {
          error = "Enter a seven-digit DMR ID."
          return
        }
        guard direct.code != "Direct " + radio.station.radioID else {
          error = "That’s your DMR ID. Choose another contact."
          return
        }
      }
      guard var f = Favorite.parse(input, network: network) else {
        error =
          network == .echo
          ? "Enter a call sign, conference or node number."
          : network == .node || network == .asl
            ? "Enter an AllStarLink node number of four to seven digits."
            : network == .iax
              ? "Enter a node number of up to seven digits."
              : network == .m17
                ? "Choose an M17 reflector and module."
                : network == .nxdn
                  ? "Enter an NXDN talkgroup from 1 to 65535."
                  : network == .p25
                    ? "Enter a P25 talkgroup from 1 to 65535."
                    : network == .ysf
                      ? "Enter a YSF reflector number of up to five digits."
                      : dmr
                        ? "Enter a valid talkgroup number."
                        : "Enter a reflector and module, such as REF001 C or XRF001 C."
        return
      }
      if network == .node
        && DedicatedNode.read(radio.station.call)?.number == String(f.code.dropFirst(5))
      {
        error = "Choose a destination other than your own node."
        return
      }
      if network == .m17 && M17Site.find(f.code) == nil {
        error = "This module is not listed. Choose Browse M17 reflectors."
        return
      }
      if p == .add {
        f.name = name
        if editedID != f.id, book.favorites.contains(where: { $0.id == f.id }) {
          error = "That destination is already saved."
          return
        }
        if let editedID, let index = book.favorites.firstIndex(where: { $0.id == editedID }) {
          book.favorites[index] = f
        } else { book.favorites.append(f) }
        removed.removeAll { $0.1.id == f.id }
        if book.selected.id == f.id { book.selected = f }
      } else {
        choose(book.favorites.first { $0.id == f.id } ?? f)
      }
    case .contact:
      storeContact(draftOnly: false)
      return
    case .help: break
    }
    panel = nil
  }
}
enum TouchPTTMode: String, CaseIterable {
  case auto = "Auto", always = "Always show", hide = "Hide"

  static func initial(always: Bool) -> Self { always ? .always : .auto }
  var detail: String {
    switch self {
    case .auto: return "Hide when Bluetooth PTT is ready or a PTT key has been pressed and released on Home."
    case .always: return "Keep the talk button alongside physical controls."
    case .hide: return "Use physical buttons only, even if the accessory disconnects."
    }
  }
  func visible(active: Bool, aina: Bool, keyboard: Bool) -> Bool {
    active || self == .always || (self == .auto && !aina && !keyboard)
  }
}

// Keep the overlay mounted throughout a screen press, including when a
// Bluetooth device finishes pairing. Hardware transmissions still show time.
struct ScreenTalkArea<Content: View>: View {
  @ObservedObject var button: AinaButton
  @ObservedObject var keyboard: KeyboardPTT
  let mode: TouchPTTMode
  let active: Bool
  @ViewBuilder let content: () -> Content

  var body: some View {
    if mode.visible(active: active, aina: button.ready, keyboard: keyboard.verified) {
      content()
    }
  }
}

struct Hold: UIViewRepresentable {
  let radio: Console
  var offlineOnly = false
  func makeUIView(context: Context) -> UIButton { Self.control(radio, offlineOnly: offlineOnly) }
  private final class TalkButton: UIButton {
    var onDetach: (() -> Void)?
    var onDown: ((Double) -> Void)?
    @objc func pressed(_ sender: UIButton, event: UIEvent?) {
      guard window != nil else { return }
      onDown?(event?.timestamp ?? ProcessInfo.processInfo.systemUptime)
    }
    override func willMove(toWindow newWindow: UIWindow?) {
      if window != nil && newWindow !== window { onDetach?() }
      super.willMove(toWindow: newWindow)
    }
    override func didMoveToWindow() {
      super.didMoveToWindow()
      // The Home scroll view must not insert a gesture delay before PTT.
      guard window != nil else { return }
      var parent = superview
      while let view = parent {
        if let scroll = view as? UIScrollView {
          scroll.delaysContentTouches = false
          break
        }
        parent = view.superview
      }
    }
  }
  static func control(_ radio: Console, offlineOnly: Bool = false) -> UIButton {
    let v = TalkButton()
    v.isExclusiveTouch = true
    let id = UUID()
    v.onDetach = { [weak radio] in radio?.endTouch(id, cancelled: true) }
    v.onDown = { radio.beginTouch(id, offlineOnly: offlineOnly, received: $0) }
    v.addTarget(v, action: #selector(TalkButton.pressed(_:event:)), for: .touchDown)
    v.addAction(
      UIAction { _ in radio.endTouch(id, cancelled: false) },
      for: [.touchUpInside, .touchUpOutside, .touchDragExit])
    v.addAction(UIAction { _ in radio.endTouch(id, cancelled: true) }, for: .touchCancel)
    return v
  }
  func updateUIView(_ uiView: UIButton, context: Context) {
    configure(uiView)
  }
  func configure(_ uiView: UIButton) {
    uiView.isEnabled = radio.controlEnabled && (!offlineOnly || !radio.connected)
    uiView.accessibilityLabel =
      radio.homeState.talkBlock ?? (radio.connected ? "Hold to transmit" : "Hold for local voice check")
  }
}

private struct TalkSettings: View {
  @Binding var listenOnly: Bool
  @Binding var flashWarning: Bool
  let locked: Bool
  var body: some View {
    Section("Push to talk") {
      Toggle("Listen only", isOn: $listenOnly).disabled(locked)
      Text("Turn off Listen only to enable PTT on connections that allow it.").font(.footnote)
      Toggle("Flash time warning", isOn: $flashWarning)
      Text(
        "The timer turns red after 50 seconds. You can keep talking past a minute. Live PTT stops at three minutes."
      ).font(.footnote)
    }
  }
}

struct BandPicker: View {
  let title: String
  @Binding var band: String
  var body: some View {
    Picker(title, selection: $band) {
      ForEach(LogBand.options, id: \.self) { code in Text(LogBand.label(code)).tag(code) }
    }
  }
}

private struct ReceiveReadout: View {
  @ObservedObject var stats: ReceiveStats
  let present: (ReceiveSummary) -> Void
  var body: some View {
    let value = stats.display
    Button { present(stats.running) } label: {
      HStack(spacing: 5) {
        Text(value.lossText)
          .foregroundStyle(value.filledSamples > 0 || value.estimated > 0 ? Color.orange : radioMuted)
        Spacer(minLength: 2)
        Text(value.blocks == 0 ? "Stats  ›" : "Underruns   \(value.underruns)  ›")
          .foregroundStyle(value.underruns > 0 ? Color.orange : radioMuted)
      }.font(.footnote.monospacedDigit()).frame(minHeight: 24).contentShape(Rectangle())
    }.buttonStyle(.plain).accessibilityLabel("Receive snapshot")
      .accessibilityValue(value.lossText + ", estimated underruns \(value.underruns)")
  }
}

private struct ReceiveSnapshot: View {
  let sample: ReceiveSummary
  let ping: String?
  @Environment(\.dismiss) private var dismiss
  private func row(_ title: String, _ value: String) -> some View {
    LabeledContent(title, value: value).monospacedDigit().listRowBackground(card)
  }
  var body: some View {
    NavigationStack {
      List {
        if let ping { row("DMR server ping", ping) }
        if sample.blocks == 0 {
          Text("The meter starts with your first call.").listRowBackground(card)
        } else {
          Section("Audio levels") {
            row(sample.active ? "Received so far" : "Last transmission", String(format: "%.1f s", sample.seconds))
            if sample.power.samples > 0 {
              row("RX peak before gain", ReceivedPower.label(sample.power.peakDB))
              if let before = sample.playback.before {
                row("Average RX", ReceivedPower.label(before))
                if sample.levelingEnabled == true {
                  row("After leveling", ReceivedPower.label(sample.playback.after))
                } else { row("Auto leveling", "Off") }
              } else {
                row("Average RX including pauses", ReceivedPower.label(sample.power.rmsDB))
              }
              row("Full-scale samples", "\(sample.power.fullScaleSamples) of \(sample.power.samples)")
              if sample.power.samples < sample.blocks * 160 - sample.filledSamples {
                Text("Levels cover part of this call.").listRowBackground(card)
              }
            } else { Text("No decoded audio to measure.").listRowBackground(card) }
          }
          Section("Reception") {
            if let counts = sample.packetCounts {
              row("Received packets", String(counts.received))
              row("Missing packets", String(counts.missing))
              row("Estimated loss", sample.gapLabel)
            } else if sample.unit == .frames {
              row("Received voice frames", String(sample.blocks - sample.filled))
              row("Missing voice frames", String(sample.filled))
              if sample.estimated > 0 { row("Additional estimated frames", String(sample.estimated)) }
              row("Estimated frame loss", sample.gapLabel)
            } else { row("Packet loss", "Unavailable") }
            row("Audio filled", "\(sample.filledMS) ms")
            Text(sample.gapReport).font(.footnote).foregroundStyle(radioMuted).listRowBackground(card)
          }
          Section("Playback") {
            if let ms = sample.startupMS {
              row("Startup buffer target", "\(ms) ms")
              if let padding = sample.paddingMS {
                row("Wait added at start", "\(padding) ms")
              }
              row("Estimated underruns", String(sample.underruns))
              row("Peak late refill", "\(sample.maxLateMS) ms")
              row("Local queue resets", String(sample.queueResets))
              Text("Time spent waiting for packets or playing earlier speech can shorten the wait at the start. An underrun means audio arrived over 5 ms after the queue ran out, even if no packets were lost.")
                .font(.footnote).foregroundStyle(radioMuted).listRowBackground(card)
            } else { Text("No local playback measured.").listRowBackground(card) }
          }
        }
      }.scrollContentBackground(.hidden).background(base)
        .navigationTitle("Receive snapshot").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
    }.tint(mint)
  }
}
private struct VoiceMeter: View {
  @ObservedObject var meter: AudioMeter
  let label: String
  var body: some View {
    let lit = meter.segments
    return HStack(spacing: 3) {
      Text("MIC").hidden().overlay {
        Text(label).foregroundStyle(mint).fixedSize()
      }.bold().fixedSize()
      ForEach(0..<20, id: \.self) { i in
        RoundedRectangle(cornerRadius: 2).fill(
          i < lit
            ? (i == 19 ? Color.red : i >= 18 ? Color.orange : mint) : Color.white.opacity(0.15)
        ).frame(height: 12)
      }
      // Monospaced digits alone still reflow the bars at -10, -9 and zero.
      Text("-100 dBFS").hidden().overlay(alignment: .trailing) {
        Text(meter.wholeDecibels.map { "\($0) dBFS" } ?? "— dBFS").fixedSize()
      }.monospacedDigit().fixedSize()
    }.font(.caption)
  }
}

#if targetEnvironment(simulator)
  private struct MeterSample: View {
    let peak: Float
    @StateObject private var meter = AudioMeter()
    var body: some View {
      VoiceMeter(meter: meter, label: peak == 1 ? "TX" : peak == 0 ? "MIC" : "RX")
        .task {
          while !Task.isCancelled {
            meter.sample(peak)
            try? await Task.sleep(for: .milliseconds(100))
          }
        }
    }
  }
#endif

extension Desk {
  private var tuneHint: (String, String) {
    switch network {
    case .ref: return ("REF030 C or XRF001 C", "Enter 30C for REF030 C. XRF is listen only.")
    case .bmDirect: return ("DMR ID", "Enter a seven-digit DMR ID. Direct calls are not encrypted.")
    case .echo: return ("Node, call sign or conference", "EchoLink sends your password and voice unencrypted.")
    case .iax: return ("Node number", "Enter the node’s login when you connect.")
    case .node: return ("Node number", "Connect registers your dedicated AllStarLink node.")
    case .asl: return ("Node number", "Uses your AllStarLink Web Transceiver login.")
    case .m17: return ("M17-M17 C", "Reflector and module, such as M17-M17 C")
    case .ysf: return ("Reflector number", "System Fusion supports DN voice.")
    case .nxdn: return ("Talkgroup number", "Talkgroup number, such as 31313")
    case .p25: return ("Talkgroup number", "Talkgroup number, such as 10200")
    default: return ("Talkgroup number", "Talkgroup number, such as 31801")
    }
  }

  private func tuneLabel(_ title: String) -> some View {
    Text(title).font(.headline).multilineTextAlignment(.center).foregroundStyle(mint)
      .padding(.horizontal, 12).frame(maxWidth: .infinity, minHeight: 50)
      .background(card, in: RoundedRectangle(cornerRadius: 15)).contentShape(Rectangle())
  }

  private func browseTune(_ mode: RadioNetwork, _ title: String) -> some View {
    let selection = Binding<String>(get: { input }, set: { network = mode; input = $0 })
    return NavigationLink {
      if mode == .m17 {
        M17Picker(input: selection)
      } else {
        TuneBrowser(mode: mode) { selection.wrappedValue = $0 }
      }
    } label: { tuneLabel("Browse " + title) }
  }

  private var directTune: some View {
    let destination = Favorite.parse(input, network: network)
    let action = radio.connected ? "Switch" : "Select"
    return NavigationStack {
      VStack(spacing: 8) {
        HStack(spacing: 14) {
          Button { panel = nil } label: {
            Text("Cancel").font(.headline).foregroundStyle(mint).padding(.horizontal, 20)
              .frame(minHeight: 50).background(card, in: RoundedRectangle(cornerRadius: 15))
          }
          Text("Direct Tune").font(.title2.bold()).accessibilityAddTraits(.isHeader)
          Spacer()
        }
        ScrollView {
          VStack(alignment: .leading, spacing: 8) {
            TextField(tuneHint.0, text: $input, prompt: Text(tuneHint.0).foregroundColor(radioMuted))
              .accessibilityLabel("Destination").textInputAutocapitalization(.characters)
              .autocorrectionDisabled().frame(minHeight: 44).padding(.horizontal, 4)
              .overlay(alignment: .bottom) { Rectangle().fill(mint).frame(height: 2) }
              .submitLabel(.go).onSubmit { if !locked { save(.tune) } }
            Menu {
              Picker("Network", selection: $network) {
                ForEach(RadioNetwork.allCases) { mode in Text(mode.label).tag(mode) }
              }
            } label: { tuneLabel((network == .ref ? "D-STAR" : network.label) + "  ▾") }
              .accessibilityLabel("Network").accessibilityValue(network.label)
            Text(error.isEmpty ? destination?.title ?? tuneHint.1 : error)
              .foregroundStyle(error.isEmpty ? radioMuted : Color.orange).font(.callout.bold()).padding(.top, 5)
            tuneChoices
            if !radio.connected { Text("Tap Connect on the radio screen after selecting.").font(.callout) }
          }.foregroundStyle(radioMuted)
        }.scrollDismissesKeyboard(.interactively)
        Button { save(.tune) } label: {
          Text(action + (destination.map { " · " + $0.title } ?? ""))
            .font(.headline).foregroundStyle(base).frame(maxWidth: .infinity, minHeight: 54)
            .background(mint, in: RoundedRectangle(cornerRadius: 15)).contentShape(Rectangle())
        }.disabled(locked).opacity(locked ? 0.5 : 1)
      }.buttonStyle(.plain).padding(.horizontal, 15).padding(.vertical, 6)
        .background(base.ignoresSafeArea()).toolbar(.hidden, for: .navigationBar)
        .onChange(of: input) { error = "" }.onChange(of: network) { error = "" }
    }
  }

  @ViewBuilder private var tuneChoices: some View {
    let all = network == .ref && input.isEmpty
    if network == .bm { browseTune(.bm, "BrandMeister talkgroups") }
    if all || network == .m17 { browseTune(.m17, "M17 reflectors") }
    if all || network == .ysf { browseTune(.ysf, "YSF reflectors") }
    if all || network == .p25 { browseTune(.p25, "P25 talkgroups") }
    if all || network == .nxdn { browseTune(.nxdn, "NXDN talkgroups") }
    if all { Text("Tap the mode to change networks without retyping the destination.") }
    if network == .ref && input.uppercased().trimmingCharacters(in: .whitespaces).hasPrefix("XRF") {
      Text("XRF · Listen only")
    }
    if network == .nxdn && radio.station.nxRadio.source == 0 {
      Text("Listen only. Add your NXDN ID in Settings to transmit.")
    }
    if network == .bmDirect, let f = Favorite.parse(input, network: network) {
      let id = String(f.code.dropFirst(7))
      if directory.call(id) != id { Text(directory.label(id)) }
    }
    if network == .echo {
      Button { input = "*ECHOTEST*" } label: { tuneLabel("EchoLink test server") }
    }
    if network == .m17 {
      Button { input = "M17-M17 A #PARROT" } label: { tuneLabel("M17 echo test · Parrot") }
      Text("Echo tests are limited to 10 seconds.")
      Text("[Reflector data · DVRef](https://dvref.com/) · [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) · Filtered M17 host list").font(.footnote)
    }
    if network == .ysf {
      Button { input = "22022" } label: { tuneLabel("YSF echo test · 22022") }
      Text("Other users may hear echo tests.")
    }
  }
}
