import ActivityKit
import Combine
import SwiftUI

struct RadioSnapshot: Equatable {
  let destination: String
  let status: String
  let transmitting: Bool
  let foreground: Bool
  var action: String?
  var muted = false
  var detail: String?
}

@MainActor final class LiveSession: ObservableObject {
  @Published private(set) var issue: String?
  private var activity: Activity<RadioActivity>?
  private var last: RadioActivity.ContentState?
  private var work: Task<Void, Never>?
  private var dismissed = false
  private var initialized = false
  private let wrist = WristBridge()
  private static weak var current: LiveSession?
  private weak var receiver: Console?
  private var observation: AnyCancellable?
  private var destination: String?
  private weak var source: Console?

  // The Lock Screen can outlive SwiftUI rendering. Observe only changes that
  // affect the controls, never the meters or individual voice frames.
  private weak var lookupDirectory: RadioDirectory?
  private var resolve: ((String) -> String)?
  private var updates: AnyCancellable?
  private var lookup: Task<Void, Never>?
  func bind(
    _ radio: Console, destination: String?, book: Library? = nil,
    ids: RadioDirectory? = nil, nx: RadioDirectory? = nil
  ) {
    wrist.respond = { [weak self] request in
      guard let self, let radio = self.source else { return }
      if request.permitted(current: radio.listeningAction, muted: radio.muted) {
        radio.silence(false)
      }
      self.refresh()
    }
    wrist.parrot = { [weak self] request, reply in
      guard let radio = self?.source else { reply(Data()); return }
      radio.watchParrot(request, reply: reply)
    }
    wrist.slice = { [weak radio] in radio?.watchSlice($0) ?? false }
    wrist.submitEcho = { [weak radio] in radio?.submitWatchEcho($0) ?? Data() }
    wrist.fetchEcho = { [weak radio] in radio?.fetchWatchEcho($0) ?? Data() }
    wrist.fetchAudio = { [weak radio] in radio?.fetchWatchAudio($0, offset: $1) ?? Data() }
    wrist.fetchPacked = { [weak radio] in radio?.fetchPackedEcho($0) ?? Data() }
    wrist.echoStatus = { [weak radio] in radio?.watchPlayback($0, $1) }
    wrist.lost = { [weak radio] in radio?.watchLost() }
    wrist.start()
    updates = nil
    resolve = nil
    lookup?.cancel()
    lookupID = ""
    if destination != nil, let book, let ids, let nx {
      resolve = { [weak radio] id in
        let directory = radio?.station.nxdn == true ? nx : ids
        let call = directory.call(id)
        return PreferredName.label(call, book.names, fallback: directory.label(id))
      }
      updates = ids.objectWillChange.merge(with: nx.objectWillChange, book.objectWillChange)
        .receive(on: DispatchQueue.main).sink { [weak self] in self?.refresh() }
      lookupDirectory = ids
    } else {
      lookupDirectory = nil
    }
    self.destination = destination
    if destination == nil {
      observation = nil
      source = nil
      apply(nil)
      return
    }
    if source !== radio {
      source = radio
      let transitions = [
        radio.$connected, radio.$pending, radio.$ready, radio.$paused, radio.$skipping,
        radio.$homeVisible, radio.$live, radio.$checkingLink, radio.$held, radio.$voiceStarted, radio.$cuePending, radio.$draining, radio.$muted, radio.$foreground,
      ]
      observation = Publishers.MergeMany(transitions.map { $0.removeDuplicates().dropFirst() })
        .map { _ in () }
        .merge(with: radio.$activityPause.removeDuplicates().dropFirst().map { _ in () })
        .merge(with: radio.$linkProgress.removeDuplicates().dropFirst().map { _ in () })
        .merge(with: radio.$liveCaller.removeDuplicates().dropFirst().map { _ in () })
        .merge(with: radio.$watchStatus.removeDuplicates().dropFirst().map { _ in () })
        .merge(with: radio.$listeningRevision.dropFirst().map { _ in () })
        // @Published emits before assignment. Read the final state on the next main queue turn.
        .receive(on: DispatchQueue.main)
        .sink { [weak self] in self?.refresh() }
    }
    refresh()
  }

  private var lookupID = ""
  private var wasForeground = true
  private func refresh() {
    guard let radio = source, let destination,
      radio.connected || (radio.pending && radio.hasRadioLink)
    else {
      apply(nil)
      return
    }
    let home = radio.homeState
    let active = home.showsLiveCaller && radio.liveCaller != "Unknown"
    let id = active ? radio.liveCaller : ""
    let label = active ? (resolve?(id) ?? id) : destination
    if lookupID != id || radio.foreground != wasForeground {
      lookupID = id
      wasForeground = radio.foreground
      lookup?.cancel()
      let prefs = UserDefaults.standard
      if active, !radio.foreground, label == id, let directory = lookupDirectory,
        radio.station.dmr || radio.station.p25, !radio.station.parrot,
        prefs.object(forKey: "liveCallerLookup") as? Bool ?? true,
        prefs.object(forKey: radio.station.p25 ? "p25Directory" : "dmrDirectory") as? Bool ?? true
      {
        lookup = Task { await directory.update(id, enabled: true) }
      }
    }
    let status = home.activityStatus(reconnecting: activity != nil, audio: radio.activityPause)
    let detail = home.activityDetail(audio: radio.activityPause)
    wrist.share(WristState(channel: destination, caller: active ? label : "", status: status, detail: detail,
                           muted: radio.muted, action: radio.listeningAction, parrotReady: radio.canWatchParrot,
                           replay: radio.watchReplay, packedEcho: radio.station.parrot, liveEcho: radio.station.parrot,
                           earlyPlayback: radio.station.parrot,
                           levelEcho: radio.station.parrot ? radio.levelIncoming : nil,
                           levelReplay: radio.watchReplay == nil ? nil : radio.levelWatchReplay))
    apply(
      RadioSnapshot(
        destination: label, status: status, transmitting: home.transmitting,
        foreground: radio.foreground && radio.connected, action: radio.listeningAction,
        muted: radio.muted, detail: detail), radio: radio)
  }

  static func setMute(_ action: String, muted: Bool) {
    guard let session = current, session.activity?.activityState == .active,
      let radio = session.receiver, session.last?.action == action,
      radio.listeningAction == action, radio.muted != muted
    else { return }
    radio.silence(false)
    session.refresh()
  }
  private func apply(_ snapshot: RadioSnapshot?, radio: Console? = nil) {
    if !initialized {
      initialized = true
      for old in Activity<RadioActivity>.activities {
        Task { await old.end(nil, dismissalPolicy: .immediate) }
      }
    }
    guard let snapshot else {
      wrist.share(WristState(activityDisabled: destination == nil
        && !UserDefaults.standard.bool(forKey: "radioActivity")))
      receiver = nil
      if Self.current === self { Self.current = nil }
      issue = nil
      last = nil
      dismissed = false
      if let active = activity {
        activity = nil
        let pending = work
        work = nil
        // Stopping audio can suspend the app before ActivityKit removes the card.
        let task = UIApplication.shared.beginBackgroundTask(withName: "End radio activity")
        Task {
          defer { if task != .invalid { UIApplication.shared.endBackgroundTask(task) } }
          await pending?.value
          await active.end(nil, dismissalPolicy: .immediate)
        }
      }
      return
    }
    if let activity, activity.activityState == .dismissed || activity.activityState == .ended {
      dismissed = true
      self.activity = nil
    }
    guard !dismissed else { return }
    let state = RadioActivity.ContentState(
      destination: snapshot.destination, status: snapshot.status,
      transmitting: snapshot.transmitting, started: last?.started ?? Date(),
      action: snapshot.action, muted: snapshot.muted, detail: snapshot.detail)
    let content = ActivityContent(state: state, staleDate: state.refreshDeadline)
    if let activity {
      guard last != state else { return }
      let previous = work
      work = Task {
        await previous?.value
        await activity.update(content)
      }
    } else {
      guard snapshot.foreground else { return }
      guard ActivityAuthorizationInfo().areActivitiesEnabled else {
        issue = "Allow Live Activities for Conduit in Settings."
        return
      }
      do {
        activity = try Activity.request(
          attributes: RadioActivity(), content: content, pushType: nil)
        issue = nil
      } catch {
        issue = "Couldn’t start a Live Activity. Check Settings and reconnect."
        return
      }
    }
    Self.current = self
    receiver = radio
    last = state
  }
}

#if targetEnvironment(simulator)
  extension LiveSession {
    private static func checkSwitch() async {
      let reason = "BrandMeister didn’t confirm the talkgroup. Tap Connect to try again."
      for code in ["3100", "Direct 1987654", "9990"] {
        let station = Station(dmr: true, radioID: "1234567", group: code)
        let issue = Console.JoinIssue(attempted: station, reason: reason)!
        if station.parrot {
          precondition(issue.retry == nil && !issue.advice.contains("Direct Tune"))
        } else {
          let retry = issue.retry!
          precondition(retry.network == (station.directDMR ? .bmDirect : .bm))
          precondition(retry.code == code && Favorite.parse(retry.code, network: retry.network) == retry)
        }
      }
      let live = LiveSession()
      let radio = Console()
      precondition(UserDefaults.standard.bool(forKey: "listenOnly"))
      radio.station = Station(
        dmr: true, call: "N0ABC", dmrHost: "127.0.0.1", starHost: "127.0.0.1",
        reflector: "REF001", radioID: "1234567", group: "91", secret: "fixture")
      func until(_ name: String, _ predicate: () -> Bool) async -> Bool {
        for _ in 0..<(CommandLine.arguments.contains("-lostSubscription") ? 850 : 120) {
          if predicate() { return true }
          try? await Task.sleep(for: .milliseconds(30))
        }
        SceneCheck.report("Missing " + name + " " + (live.issue ?? radio.note))
        return false
      }
      live.bind(radio, destination: "TG 91")
      radio.join()
      guard await until("initial activity", { live.activity?.content.state.action != nil }),
        let active = live.activity, let old = active.content.state.action
      else { return }
      let start = active.content.state.started
      precondition(radio.retargetBrandMeister("3100"))
      live.bind(radio, destination: "TG 3100")
      guard
        await until(
          "pending",
          {
            let state = active.content.state
            return state.destination == "TG 3100" && state.status == "Reconnecting"
              && state.action == nil && state.pendingLink && active.content.staleDate != nil
          })
      else { return }
      SceneCheck.report("switching")
      if CommandLine.arguments.contains("-lostSubscription") {
        guard await until("joining", {
          active.content.state.status == "Joining" && active.content.state.action == nil
            && active.content.staleDate != nil && !radio.connected
        }) else { return }
        SceneCheck.report("joining")
        if CommandLine.arguments.contains("-noConfirmation") {
          guard await until("expired", {
            live.activity == nil && !radio.pending && !radio.connected && !radio.hasRadioLink
              && radio.note.contains("didn’t confirm") && radio.listeningAction == nil
              && radio.joinIssue?.problem == .destination && radio.joinIssue?.network == .bm
              && radio.joinIssue?.target == "BrandMeister TG 3100"
              && radio.joinIssue?.retry?.network == .bm && radio.joinIssue?.retry?.code == "3100"
              && (active.activityState == .ended || active.activityState == .dismissed)
          }) else { return }
          SceneCheck.report("expired")
          return
        }
      }
      guard
        await until(
          "new controls",
          {
            let state = active.content.state
            return state.status == "Listening" && state.action != nil
              && state.action == radio.listeningAction
          })
      else { return }
      precondition(live.activity?.id == active.id && active.content.state.started == start)
      precondition(!active.content.state.pendingLink && active.content.staleDate == nil)
      live.wrist.respond?(.init(action: old, mute: true))
      precondition(!radio.muted)
      _ = try! await SetListeningMute(old, muted: true).perform()
      precondition(!radio.muted)
      _ = try! await SetListeningMute(active.content.state.action!, muted: true).perform()
      guard await until("new mute", { active.content.state.muted && radio.muted }) else { return }
      live.wrist.respond?(.init(action: old, mute: false))
      precondition(radio.muted)
      live.wrist.respond?(.init(action: radio.listeningAction, mute: false))
      guard await until("Watch unmute", { !active.content.state.muted && !radio.muted })
      else { return }
      radio.stop("Done")
      guard
        await until(
          "ended", { active.activityState == .ended || active.activityState == .dismissed })
      else { return }
      SceneCheck.report("passed")
    }
    private static func watchEcho() async {
      let radio = Console()
      precondition(CommandLine.arguments.contains("-syntheticInput"))
      let live = LiveSession()
      radio.station = Station(dmr: true, call: "N0ABC", dmrHost: "127.0.0.1",
        radioID: "1234567", group: "9990", secret: "fixture")
      live.bind(radio, destination: "Parrot")
      radio.join()
      for _ in 0..<80 where !radio.connected { try? await Task.sleep(for: .milliseconds(50)) }
      precondition(!radio.canWatchParrot)
      radio.enableEchoMic()
      guard radio.canWatchParrot, let initial = radio.listeningAction else {
        SceneCheck.report("blocked " + radio.note); return
      }
      let samples = (0..<24000).map { Int16(($0 * 367) % 14000 - 7000) }
      if CommandLine.arguments.contains("-phoneEcho") {
        let before = radio.foregroundFrames
        await radio.phoneEchoFixture(samples)
        for _ in 0..<520 {
          if radio.foregroundFrames - before >= 156 { break }
          try? await Task.sleep(for: .milliseconds(50))
        }
        precondition(!radio.held && radio.foregroundFrames - before >= 156)
        radio.stop("Done")
        SceneCheck.report("passed")
        return
      }
      let pcm = samples.withUnsafeBytes { Data($0) }
      radio.scene(.inactive)
      radio.scene(.active)
      guard let refreshed = radio.listeningAction, refreshed != initial else {
        SceneCheck.report("Old request still valid after locking")
        radio.stop("Done")
        return
      }
      radio.homeVisible = false
      radio.homeVisible = true
      guard let token = radio.listeningAction, refreshed != token else {
        SceneCheck.report("Old request still valid after leaving Home")
        radio.stop("Done")
        return
      }
      let request = WristParrot(action: token, pcm: pcm)
      var rejected = 0
      func reject(_ test: WristParrot) {
        live.wrist.parrot?(test) { data in precondition(data.isEmpty); rejected += 1 }
      }
      reject(WristParrot(action: UUID().uuidString, pcm: pcm))
      reject(WristParrot(action: token, date: Date().addingTimeInterval(-6), pcm: pcm))
      reject(WristParrot(action: token, pcm: Data()))
      radio.station.group = "91"
      reject(request)
      radio.station.group = "9990"
      precondition(rejected == 4 && !radio.held)
      let submit = WristEcho.submission(request)
      let query = WristEcho.query(token)
      let streaming = CommandLine.arguments.contains("-streamWatch")
      func slice(_ index: UInt8) -> Data {
        let start = Int(index) * WristSlice.width
        return WristSlice.packet(token, index, Data(pcm.dropFirst(start).prefix(WristSlice.width)))
      }
      if streaming {
        precondition(live.wrist.echoResponse(slice(1)) == Data() && !radio.held)
        precondition(live.wrist.echoResponse(slice(0)) == WristEcho.pending)
        precondition(live.wrist.echoResponse(slice(0)) == Data())
        precondition(live.wrist.echoResponse(slice(3)) == Data())
        let midStall = CommandLine.arguments.contains("-midStall")
        if midStall || CommandLine.arguments.contains("-sliceStop") || CommandLine.arguments.contains("-sliceStall") {
          if midStall { precondition(live.wrist.echoResponse(slice(1)) == WristEcho.pending) }
          try? await Task.sleep(for: .milliseconds(630))
          if CommandLine.arguments.contains("-sliceStop") {
            let stop = WristSlice.packet(token, WristSlice.stop, Data())
            precondition(live.wrist.echoResponse(stop) == WristEcho.pending)
          } else {
            try? await Task.sleep(for: .milliseconds(midStall ? 1450 : 870))
          }
          precondition(!radio.held && !radio.draining)
          precondition(live.wrist.echoResponse(slice(midStall ? 2 : 1)) == Data())
          precondition(live.wrist.echoResponse(slice(0)) == Data() && !radio.held)
          radio.stop("Done")
          SceneCheck.report("cancelled")
          return
        }
        for index: UInt8 in 1...4 {
          let delay = CommandLine.arguments.contains("-sliceJitter") ? [0, 1080, 240, 890, 260][Int(index)] : 600
          try? await Task.sleep(for: .milliseconds(delay))
          precondition(radio.held)
          precondition(live.wrist.echoResponse(slice(index)) == WristEcho.pending)
        }
      } else {
        precondition(live.wrist.echoResponse(submit) == WristEcho.pending)
      }
      precondition(live.wrist.echoResponse(submit) == Data())
      precondition(live.wrist.echoResponse(WristEcho.query(initial)) == Data())
      precondition(live.wrist.echoResponse(query) == WristEcho.pending && radio.held)
      reject(request)
      precondition(rejected == 5)
      let wristSleep = CommandLine.arguments.contains("-wristSleep")
      if wristSleep {
        try? await Task.sleep(for: .milliseconds(1890))
        _ = live.wrist.echoResponse(WristReturn.report(token, .inactive))
        live.wrist.lost?()
        precondition(!radio.held && !radio.draining && live.wrist.echoResponse(query) == WristEcho.pending)
        precondition(live.wrist.echoResponse(submit) == Data() && !radio.held)
      }
      if CommandLine.arguments.contains("-watchCancel") {
        try? await Task.sleep(for: .milliseconds(550))
        if CommandLine.arguments.contains("-watchLost") { live.wrist.lost?() }
        else { radio.scene(.inactive) }
        let expected = CommandLine.arguments.contains("-watchLost") ? WristEcho.pending : Data()
        precondition(!radio.held && !radio.draining && live.wrist.echoResponse(query) == expected)
        radio.scene(.active)
        reject(request)
        precondition(rejected == 6)
        try? await Task.sleep(for: .milliseconds(650))
        precondition(radio.connected && !radio.held && !radio.draining)
        radio.stop("Done")
        SceneCheck.report("cancelled")
        return
      }
      let reconnect = CommandLine.arguments.contains("-echoHandoff")
      let afterEcho = CommandLine.arguments.contains("-afterEcho")
      if reconnect && !afterEcho {
        for _ in 0..<100 where radio.held { try? await Task.sleep(for: .milliseconds(50)) }
        precondition(!radio.held && live.wrist.echoResponse(query) == WristEcho.pending)
      }
      if reconnect {
        if afterEcho {
          for _ in 0..<200 {
            if live.wrist.echoResponse(query) != WristEcho.pending { break }
            try? await Task.sleep(for: .milliseconds(50))
          }
          precondition((live.wrist.echoResponse(query)?.count ?? 0) >= 46080)
        }
        await radio.interruptParrotFixture()
        precondition(live.wrist.echoResponse(query) == Data())
        radio.enableEchoMic()
        precondition(radio.canWatchParrot)
        let stale = WristParrot(action: token, pcm: pcm)
        precondition(live.wrist.echoResponse(WristEcho.submission(stale)) == Data() && !radio.held)
        radio.stop("Done")
        SceneCheck.report("reconnected")
        return
      }
      var preview = WristPlayout()
      var early = false
      var repaired = false
      for _ in 0..<600 {
        if streaming && !preview.finished {
          let packet = live.wrist.echoResponse(preview.request(token))!
          if packet != WristEcho.pending {
            let piece = preview.accept(packet)!
            repaired = repaired || !piece.packed
            if live.wrist.echoResponse(query) == WristEcho.pending { early = true }
          }
        }
        if live.wrist.echoResponse(query) != WristEcho.pending && (!streaming || preview.finished) { break }
        try? await Task.sleep(for: .milliseconds(50))
      }
      let result = live.wrist.echoResponse(query)
      guard let result, result.count >= (wristSleep ? 26000 : 46080), result.contains(where: { $0 != 0 }),
        !radio.held, radio.listeningAction != token else {
        SceneCheck.report("failed " + radio.note + " bytes " + String(result?.count ?? 0)); return
      }
      if streaming {
        precondition(early && preview.finished && Int(preview.offset) * 320 == result.count)
        precondition(repaired == CommandLine.arguments.contains("-echoGap"))
        precondition(live.wrist.echoResponse(WristPlayout().request(initial)) == Data())
      }
      // Keep the socket open for duplicate traffic immediately after END.
      try? await Task.sleep(for: .milliseconds(300))
      precondition(live.wrist.echoResponse(query) == result && !radio.held)
      var returned = WristReturn()
      while returned.pcm.count < result.count {
        let read = WristReturn.request(token, returned.index)
        guard let part = live.wrist.echoResponse(read) else { preconditionFailure() }
        precondition(part.count <= WristReturn.width + 2 && returned.append(part) != .invalid)
      }
      precondition(returned.pcm == result && radio.canReplayWatch && radio.watchReplay == token)
      let compressed = WristReturn.compressed(token)
      if CommandLine.arguments.contains("-echoGap") {
        precondition(live.wrist.echoResponse(compressed) == Data() && result.count == 52 * 960)
      } else {
        precondition(live.wrist.echoResponse(compressed)?.count == result.count / 320 * 9)
      }
      precondition(live.wrist.echoResponse(WristReturn.compressed(initial)) == Data() && !radio.held)
      _ = live.wrist.echoResponse(WristReturn.report(initial, .finished))
      precondition(radio.watchStatus == "Echo ready for Watch")
      for status in [WristReturn.Status.received, .playing, .finished] {
        _ = live.wrist.echoResponse(WristReturn.report(token, status))
      }
      precondition(radio.watchStatus == "Watch playback finished")
      radio.muted = true
      precondition(!radio.canReplayWatch)
      radio.muted = false
      radio.replayWatch()
      precondition(!radio.held && radio.canReplayWatch)
      radio.stop("Done")
      precondition(live.wrist.echoResponse(query) == Data())
      precondition(!radio.canReplayWatch && radio.watchStatus == nil && radio.watchReplay == nil)
      precondition(live.wrist.echoResponse(compressed) == Data())
      SceneCheck.report("passed")
    }
    private static func checkLoginRecovery() {
      var station = Station(dmr: true, call: "N0ABC", dmrHost: "127.0.0.1",
                            radioID: "1234567", group: "9990")
      precondition(!Credentials.restore(&station) { _, _ in nil })
      precondition(!station.valid)
      precondition(Credentials.restore(&station) { _, _ in "" })
      precondition(!station.valid)
      precondition(Credentials.restore(&station) { current, profile in
        precondition(profile == nil && current.dmrHost == "127.0.0.1")
        return "fixture"
      })
      precondition(station.valid)
      precondition(Credentials.restore(&station) { _, _ in preconditionFailure() })
      for network in RadioNetwork.allCases where network.homebrew {
        station.profile = DMRProfile(network: network, server: network.defaultHost.isEmpty ? "127.0.0.1" : network.defaultHost,
          port: "62031", suffix: "01", key: "")
        precondition(!Credentials.restore(&station) { _, _ in nil })
        precondition(!station.valid)
        precondition(Credentials.restore(&station) { _, profile in
          precondition(profile?.network == network)
          return "profile-fixture"
        })
        precondition(station.valid && station.secret == "fixture")
      }
      station.dmr = false
      precondition(Credentials.restore(&station) { _, _ in preconditionFailure() })
    }
    static func check() async {
      checkLoginRecovery()
      if CommandLine.arguments.contains("-watchEcho") {
        await watchEcho()
        return
      }
      if CommandLine.arguments.contains("-switchActivity") {
        await checkSwitch()
        return
      }
      let live = LiveSession()
      let marker = URL.documentsDirectory.appendingPathComponent("live-check.txt")
      func report(_ text: String) { try! text.write(to: marker, atomically: true, encoding: .utf8) }
      for choice in RadioShortcut.allCases {
        precondition(RadioShortcut(url: choice.url) == choice)
      }
      for bad in [
        "conduitradio://radio?tx=1", "conduitradio://talk", "conduitradio://radio/connect",
      ] {
        precondition(RadioShortcut(url: URL(string: bad)!) == nil)
      }
      let radio = Console()
      radio.ready = true
      radio.connected = true
      let book = Library()
      let ids = RadioDirectory(fetch: { _, _ in DirectoryEntry(call: "N0ABC", name: "Ahmed") })
      let nx = RadioDirectory()
      live.bind(radio, destination: "Test · 3100", book: book, ids: ids, nx: nx)
      guard let activity = live.activity else {
        report(live.issue ?? "no activity")
        return
      }
      live.bind(radio, destination: "Test · 3100", book: book, ids: ids, nx: nx)
      precondition(live.work == nil)
      func request(_ key: String, _ mute: Bool) async {
        _ = try! await SetListeningMute(key, muted: mute).perform()
      }
      func waitFor(_ status: String) async -> Bool {
        for _ in 0..<50 {
          if activity.content.state.status == status
            && activity.content.state.action == radio.listeningAction
          {
            return true
          }
          try? await Task.sleep(for: .milliseconds(100))
        }
        report("Expected " + status + ", got " + activity.content.state.status)
        return false
      }
      radio.incomingSpeaker("7654321")
      guard await waitFor("Receiving") else { return }
      precondition(activity.content.state.destination == "7654321")
      precondition(activity.content.state.speakerSymbol == "speaker.wave.2.fill")
      await ids.update("7654321", enabled: true)
      let expected = PreferredName.label("N0ABC", book.names, fallback: "Ahmed · N0ABC")
      for _ in 0..<60 {
        if activity.content.state.destination == expected { break }
        radio.incomingSpeaker("7654321")
        try? await Task.sleep(for: .milliseconds(30))
      }
      guard activity.content.state.destination == expected else {
        report("Missing caller update")
        return
      }
      radio.incomingSpeaker("N0XYZ")
      for _ in 0..<40 {
        if activity.content.state.destination == "N0XYZ" { break }
        try? await Task.sleep(for: .milliseconds(10))
      }
      precondition(activity.content.state.destination == "N0XYZ")
      guard await waitFor("Listening") else { return }
      precondition(activity.content.state.destination == "Test · 3100")
      await request(UUID().uuidString, true)
      precondition(!radio.muted)
      let before = radio.listeningAction!
      radio.scene(.inactive)
      radio.ready = false
      guard await waitFor("Starting audio") else { return }
      await request(before, true)
      precondition(!radio.muted)
      radio.ready = true
      guard await waitFor("Listening") else { return }
      await request(before, true)
      precondition(!radio.muted)
      // Simulate a complete short press between two deliveries. No microphone or network.
      let beforePress = radio.listeningAction!
      radio.held = true
      precondition(radio.listeningAction == nil)
      radio.held = false
      live.wrist.respond?(.init(action: beforePress, mute: true))
      guard !radio.muted, radio.listeningAction != beforePress else {
        report("Delayed Watch mute crossed a PTT boundary")
        return
      }
      await request(beforePress, true)
      precondition(!radio.muted)
      guard await waitFor("Listening") else { return }
      let wristToken = radio.listeningAction!
      live.wrist.respond?(.init(action: before, mute: true))
      precondition(!radio.muted && !radio.held)
      live.wrist.respond?(.init(action: wristToken, mute: true))
      precondition(radio.muted && !radio.held)
      live.wrist.respond?(.init(action: wristToken, mute: false))
      precondition(radio.muted)
      live.wrist.respond?(.init(action: radio.listeningAction, mute: false))
      precondition(!radio.muted && !radio.held)
      let token = radio.listeningAction!
      await request(token, true)
      await request(token, false)
      precondition(radio.muted && !radio.held)
      await live.work?.value
      for _ in 0..<40 {
        if activity.content.state.status == "Muted" { break }
        try? await Task.sleep(for: .milliseconds(100))
      }
      guard live.activity?.id == activity.id && activity.content.state.status == "Muted"
        && activity.content.state.speakerSymbol == "speaker.slash.fill" else {
        report(
          "update failed: " + activity.content.state.status + " "
            + String(describing: activity.activityState))
        live.apply(nil)
        return
      }
      await request(radio.listeningAction!, false)
      precondition(!radio.muted && !radio.held)
      await request(token, true)
      precondition(!radio.muted)
      let stale = radio.listeningAction!
      radio.connected = false
      for _ in 0..<40 {
        if live.activity == nil { break }
        try? await Task.sleep(for: .milliseconds(50))
      }
      precondition(live.activity == nil)
      await request(stale, true)
      precondition(!radio.muted)
      for _ in 0..<50 {
        if activity.activityState == .ended || activity.activityState == .dismissed {
          report("PASS")
          return
        }
        try? await Task.sleep(for: .milliseconds(100))
      }
      report("end failed")
    }
  }
#endif
