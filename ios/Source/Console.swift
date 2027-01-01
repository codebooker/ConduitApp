import AVFoundation
import SwiftUI
import UIKit

private extension Station {
  var receiveUnit: ReceiveSummary.Unit {
    if usesIAX { return .iax }
    if nxdn { return .unavailable }
    if p25 { return .frames }
    return .packets(echoTarget == nil ? framesPerPacket : 4)
  }
}

final class Console: ObservableObject {
  let archive = Recordings()
  var ownCaller: Bool { station.p25 && caller == station.radioID }
  @Published private(set) var outputRoute =
    AudioRoute(rawValue: UserDefaults.standard.string(forKey: "outputRoute") ?? "") ?? .phone
  func changeRoute(_ route: AudioRoute) {
    guard !held, !pending, outputRoute != route else { return }
    archive.stop()
    headset = HeadsetReturn()
    outputRoute = route
    if link != nil {
      if !paused { pauseAudio() }
      if !interrupted { resumeAudio() }
    } else if ready {
      stop("Audio changed. Start a new voice check.")
    }
  }
  @Published var station = Station() {
    didSet { if joinIssue != nil { joinIssue = nil } }
  }
  @Published var ready = false {
    didSet {
      if oldValue != ready { keyboard.invalidatePending() }
      if !ready && oldValue { listeningRevision = UUID() }
    }
  }
  @Published var live = false {
    didSet { if oldValue != live { keyboard.invalidatePending() } }
  }
  @Published private(set) var checkingLink = false {
    didSet {
      if oldValue != checkingLink { keyboard.invalidatePending() }
      if checkingLink && !oldValue { listeningRevision = UUID() }
    }
  }
  @Published private(set) var draining = false {
    didSet { if oldValue != draining { keyboard.invalidatePending() } }
  }
  @Published private(set) var completedReply = 0
  private var sent = 0
  @Published private(set) var voiceStarted = false
  private var nextBurst: TimeInterval = 0
  private var pressTiming: PressTiming?
  private(set) var recentTimings = RecentPressTimings()
  @Published private(set) var lastTiming: PressTiming? {
    didSet { if let lastTiming { recentTimings.add(lastTiming) } }
  }
  @Published private(set) var cuePending = false
  private var cueTimeout: Timer?
  private var capturing = false
  private var captureEngine: AVAudioEngine?
  // Prepare the selected headset while Home is active. iOS can refuse a new
  // input engine once locked. No audio tap exists between presses.
  @Published private(set) var standbyInput: AVAudioEngine?
  private var inputPrepared: Bool {
    #if targetEnvironment(simulator)
      if testingButton && station.host == "127.0.0.1" {
        return !testingLockedStream || (standbyInput != nil && simulatedStandby)
      }
    #endif
    return standbyInput?.isRunning == true
  }
  #if targetEnvironment(simulator)
    private var simulatedStandby = true
  #endif
  // Keep only an already armed, uninterrupted headset through a short
  // network retry. Repeated retry callbacks must not buy more mic time.
  private var standbyUntil: ContinuousClock.Instant?
  private var standbyTimer: Timer?
  private func clearStandbyDeadline() {
    standbyTimer?.invalidate()
    standbyTimer = nil
    standbyUntil = nil
  }
  private var sameStandbyRoute: Bool {
    lockedButtonSession && !foreground && (homeVisible || holdingTID) && ready && receiveOnly
      && !paused && !interrupted && !mediaUnavailable && !muted && !listenOnly
      && parkedMic != nil && outputRoute == .headset && accessory.isTID && accessory.ready
      && engine.isRunning && inputPrepared && confirmedTIDRoute
  }
  private func retainStandbyForRetry() {
    guard standbyInput != nil else { return }
    guard pending && sameStandbyRoute else { stopStandby(); return }
    guard standbyUntil == nil else { return }
    let end = ContinuousClock.now.advanced(by: .seconds(15))
    standbyUntil = end
    standbyTimer = RadioDeadline.after(15) { [weak self] in
      guard let self, self.standbyUntil == end else { return }
      self.stopStandby()
      self.event("Network unavailable · locked mic stopped")
    }
  }
  private func finishStandbyRetry(now: ContinuousClock.Instant = .now) {
    guard let end = standbyUntil else { return }
    clearStandbyDeadline()
    guard now < end, writable, sameStandbyRoute else {
      stopStandby()
      event("Check TID-MIC on Home before locking")
      return
    }
    event("TID-MIC ready · press again to talk")
  }
  func stopStandby() {
    clearStandbyDeadline()
    guard let input = standbyInput else { return }
    lockedButtonSession = false
    standbyInput = nil
    if parkedMic != nil { mic = "Mic off" }
    if captureEngine === input {
      cancel()
    } else {
      input.stop()
    }
  }
  var canPrepareInput: Bool {
    accessory.canPrepareTID && !appInactive && !playing && archive.playing == nil
      && AinaButton.lockedEnabled
      && lockedPTTBlocker(parked: false) == nil
  }
  func startStandby() {
    guard standbyInput == nil, canPrepareInput else { return }
    let input = AVAudioEngine()
    #if targetEnvironment(simulator)
      if testingLockedStream && testingButton && station.host == "127.0.0.1" {
        standbyInput = input
        return
      }
    #endif
    let f = input.inputNode.outputFormat(forBus: 0)
    guard f.sampleRate >= 8000, f.channelCount > 0 else {
      note = "Check TID-MIC input and try again."
      return
    }
    do { try input.start() } catch {
      input.stop()
      note = "Couldn’t start TID-MIC. Check microphone access and reconnect."
      return
    }
    guard input.isRunning, canPrepareInput else {
      input.stop()
      note = "Audio changed. Check the headset and try again."
      return
    }
    standbyInput = input
    event("TID-MIC input active · waiting for PTT")
  }
  private var parkedMic: String? { didSet { if parkedMic == nil { lockedButtonSession = false } } }
  // Keep the most recent background attempt across unlock and radio
  // reconnect. Only stages and time, never audio or peripheral identifiers.
  private enum ButtonStage: String {
    case waiting = "Ready · no button press yet"
    case neutral = "Tap and release TID-MIC once before talking"
    case blocked = "Open Home and check headset audio"
    case notArmed = "Return to Home and wait for Ready for locked PTT"
    case listen = "Listen only is on"
    case muted = "Muted"
    case link = "Waiting for network"
    case busy = "Channel busy"
    case playback = "Playback in progress"
    case pressed = "Button press received"
    case short = "Released before the tone finished"
    case tone = "Permit tone interrupted"
    case mic = "Microphone could not start"
    case noInput = "No microphone samples"
    case silent = "Mic supplied only silent samples"
    case stalled = "Microphone stopped responding"
    case input = "Mic input received"
    case brief = "Released before voice was ready"
    case sent = "Audio passed to radio connection"
    case stopped = "Transmission interrupted"
    case complete = "PTT released · audio passed to connection"
    case route = "Audio route changed"
    case lost = "Button connection lost"
  }
  private var buttonStage: ButtonStage?
  private var buttonTime = Date.distantPast
  var buttonResult: String? {
    guard let buttonStage else { return nil }
    let stamp = buttonTime.formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute().second())
    return "TID-MIC · " + stamp + "\n" + buttonStage.rawValue
  }
  private var trackingButton = false
  private var buttonHasSignal = false
  private func reportButton(_ stage: ButtonStage) {
    buttonStage = stage
    buttonTime = .now
    if trackingButton && station.parrot {
      switch stage {
      case .short: link?.parrotReport?.count("earlyRelease")
      case .tone: link?.parrotReport?.count("toneTimeout")
      case .mic: link?.parrotReport?.count("micUnavailable")
      case .noInput: link?.parrotReport?.count("noSamples")
      case .stalled: link?.parrotReport?.count("micStalled")
      case .input: link?.parrotReport?.count("firstSamples")
      case .busy: link?.parrotReport?.count("busy")
      case .route: link?.parrotReport?.count("routeChanged")
      case .lost: link?.parrotReport?.count("buttonLost")
      case .stopped: link?.parrotReport?.count("cancelled")
      case .silent: link?.parrotReport?.count("silentInput")
      case .complete: link?.parrotReport?.count("released")
      default: break
      }
    }
  }
  @Published private(set) var lockedButtonSession = false
  private var needsForegroundAfterRouteChange = false
  private var lockedButtonReady: Bool {
    connected && writable && !pending && standbyUntil == nil && sameStandbyRoute
      && (!checkingLink || (held && buttonOwnsPress && !cuePending && link?.holdingOnViablePath == true))
  }
  private func canPress(button: Bool) -> Bool {
    controlEnabled || (button && lockedButtonReady)
  }
  // Check the same live ports on Home and again after parking the mic.
  // A matching label alone cannot distinguish two routes with different UIDs.
  private var confirmedTIDRoute: Bool {
    let route = session.currentRoute
    guard signature(of: route) == path else { return false }
    #if targetEnvironment(simulator)
      if testingButton && station.host == "127.0.0.1" {
        return headset.canKeepDuplex(.init(output: "test-output", mic: "test-input"))
      }
    #endif
    guard let input = route.inputs.first, let output = route.outputs.first,
      AudioRoute.tidPair(input: input.portName, output: output.portName),
      outputRoute.accepts(route, uid: input.uid) else { return false }
    return headset.canKeepDuplex(.init(output: output.uid, mic: input.uid))
  }
  private func lockedPTTBlocker(parked: Bool) -> String? {
    if listenOnly { return "Listen only blocks locked PTT" }
    if outputRoute != .headset { return "Select Headset only" }
    if muted { return "Unmute for locked PTT" }
    guard homeVisible, connected, writable, ready, !held, !pending, !paused,
      !interrupted, !mediaUnavailable, !checkingLink, !needsForegroundAfterRouteChange,
      !draining, !capturing, captureEngine == nil, engine.isRunning,
      parked ? (!foreground && receiveOnly && parkedMic != nil) : (foreground && live && !receiveOnly)
    else { return "Locked PTT unavailable" }
    return confirmedTIDRoute ? nil : "Check TID-MIC audio"
  }
  var lockedPTTHint: String {
    if let reason = lockedPTTBlocker(parked: false) { return reason }
    if accessory.awaitingInitialRelease { return "Tap and release PTT once" }
    return inputPrepared ? "Ready for locked PTT" : "Preparing TID-MIC"
  }
  private func armLockedButton() {
    guard AinaButton.lockedEnabled, accessory.isTID else { return }
    reportButton(listenOnly ? .listen : muted ? .muted : checkingLink ? .link : .blocked)
    guard accessory.canPrepareTID else { event("TID-MIC not ready at lock"); return }
    if let reason = lockedPTTBlocker(parked: true) {
      event(reason)
      return
    }
    guard inputPrepared else {
      stopStandby()
      reportButton(.notArmed)
      event("Check TID-MIC on Home before locking")
      return
    }
    reportButton(accessory.ready ? .waiting : .neutral)
    event(accessory.ready ? "TID-MIC ready in background" : "TID-MIC waiting for first release")
    lockedButtonSession = true
  }
  private static let captureGap: TimeInterval = 0.7
  private var inputDue: ContinuousClock.Instant?
  private var captureClock = CaptureClock()
  #if targetEnvironment(simulator)
    private var beforeCaptureStop: (() -> Void)?
  #endif
  private func stopCapture() {
    #if targetEnvironment(simulator)
      let check = beforeCaptureStop
      beforeCaptureStop = nil
      check?()
    #endif
    if let peaks = currentPeaks, peaks.input > 0 || peaks.output > 0 { lastPeaks = peaks }
    currentPeaks = nil
    if cuePending {
      cuePending = false
      cueTimeout?.invalidate()
      cueTimeout = nil
      player.stop()
    }
    inputDue = nil
    captureClock = CaptureClock()
    deadline?.invalidate()
    deadline = nil
    if capturing { (captureEngine ?? engine).inputNode.removeTap(onBus: 0) }
    if captureEngine !== standbyInput { captureEngine?.stop() }
    captureEngine = nil
    capturing = false
  }
  private var micChain = VoiceChain()
  private var transmitScale: Float = 1
  private var currentPeaks: TransmitPeaks?
  @Published private(set) var lastPeaks: TransmitPeaks?
  private(set) var talkClock = TalkClock(online: false, echo: false)
  @Published var held = false {
    // A delayed Watch or Lock Screen action must not mute the reply
    // after a short press, even if no UI update ran during the press.
    didSet {
      // Reject keyboard starts queued before or during another hold.
      // An accepted key still owns its release through the normal path.
      if held != oldValue { keyboard.invalidatePending() }
      if held && !oldValue { listeningRevision = UUID() }
      if !held && voiceStarted { voiceStarted = false }
    }
  }
  var networkSuffix: String {
    guard connected, let detail = link?.networkDetail else { return "" }
    return " · " + detail
  }
  @Published var connected = false {
    didSet {
      if oldValue != connected { keyboard.invalidatePending() }
      if !connected && oldValue {
        retainStandbyForRetry()
        listeningRevision = UUID()
        // A pending retry keeps the verified button subscription. The press
        // itself is cancelled by awaiting() and cannot resume on login.
        if !pending { lockedButtonSession = false }
      }
    }
  }
  // Only fixed labels and local times, kept in memory until the next login.
  private(set) var radioEvents = [String]()
  private func event(_ label: String) {
    let stamp = Date.now.formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute().second())
    radioEvents = Array(radioEvents.suffix(7)) + [stamp + "  " + label]
  }
  @Published private(set) var linkProgress: String?
  @Published var pending = false {
    didSet {
      if pending != oldValue { keyboard.invalidatePending() }
      if !pending { linkProgress = nil }
    }
  }
  @Published var mic = "Not checked"
  @Published var speaker = "Not checked"
  struct JoinIssue: Identifiable {
    let id = UUID()
    let network: RadioNetwork
    let target: String
    let problem: DMRJoinIssue
    let retry: Favorite?
    let advice: String

    init?(attempted: Station, reason: String) {
      guard attempted.dmr, let issue = DMRJoinIssue(
        reason: reason, homebrew: attempted.profile?.network.label)
      else { return nil }
      network = attempted.profile?.network ?? .bm
      target = (attempted.profile == nil ? "BrandMeister " : "") + attempted.destination
      problem = issue
      // Keep the station credentials out of the review. Never offer the
      // private echo service as an editable public talkgroup.
      retry = issue == .destination && !attempted.parrot
        ? Favorite.parse(attempted.group, network: attempted.directDMR ? .bmDirect : network) : nil
      advice = issue == .destination && retry == nil
        ? "Check your BrandMeister settings and tap Connect again." : issue.advice
    }
  }
  @Published private(set) var joinIssue: JoinIssue?
  @Published var note = "Disconnected" {
    didSet { if joinIssue != nil { joinIssue = nil } }
  }
  let accessory = AinaButton()
  let keyboard = KeyboardPTT()
  private enum PressOwner { case screen, aina, keyboard, watch }
  private var owner = PressOwner.screen
  private var buttonOwnsPress: Bool { owner == .aina }
  #if targetEnvironment(simulator)
    func previewTiming() {
      var peaks = TransmitPeaks(mode: .dmr, gain: -12, online: true)
      peaks.observeInput([-0.81, 0.3])
      peaks.observeOutput(0.17)
      lastPeaks = peaks
      if CommandLine.arguments.contains("-recentPresses") {
        for start in [0.0, 0.5] {
          lastTiming = PressTiming(start: start, mode: "DMR", headset: false, online: true, tone: .regular,
            requested: start + 0.011, finished: start + 0.115, firstInput: start + 0.175,
            firstPacket: start + 0.215)
        }
      }
      lastTiming = PressTiming(start: 1, mode: "DMR", headset: false, online: true, tone: .regular,
        requested: 1.013, finished: 1.112, firstInput: 1.161, firstPacket: 1.207)
    }
    func checkComparison() {
      precondition(link == nil && !connected)
      prepare(playbackOnly: true)
      precondition(ready && engine.isRunning)
      originalPlayer = AVAudioPlayerNode()
      engine.attach(originalPlayer)
      engine.connect(originalPlayer, to: engine.mainMixerNode, format: nativeFormat)
      originalPlayer.volume = 0
      player.volume = 0
      let savedStation = station
      for mode in [TransmitGain.dmr, .star, .m17, .nxdn] {
        comparisonOpen = mode == .nxdn
        clearRecording()
        precondition(original.isEmpty && filtered.isEmpty && processed.isEmpty)
        codec = Codec(mode == .dmr, m17: mode == .m17)
        processor = Speech(rate: 48000)
        transmitScale = TransmitGain.scale(-12)
        currentPeaks = TransmitPeaks(mode: mode, gain: -12, online: false)
        held = true
        talkClock = TalkClock(online: false, echo: false)
        let fixture = (0..<48017).map { Float(sin(Double($0) * 0.03)) * 0.45 }
        for n in stride(from: 0, to: fixture.count, by: 1024) {
          process(Array(fixture[n..<min(n + 1024, fixture.count)]), arrived: ProcessInfo.processInfo.systemUptime)
        }
        up()
        precondition(original == fixture && filtered.count == 51 * 160)
        if comparisonOpen {
          precondition(comparison == .original && processed.isEmpty && clip.isEmpty)
          precondition(note == "Original mic · 48000 Hz")
          let gains = VoiceComparison.allCases.compactMap { $0.mode?.db }
          precondition(gains.count == 10 && VoiceComparison.allCases.count == 12)
          // The local DN, DMR and NXDN previews share the same voice
          // codec. Switching to Codec2 in between must not leak state.
          precondition(filteredReference == "NXDN · -12 dB gain")
          for db in [-24, -9, 0, 6] {
            let expected = TransmitGain.apply(comparisonPCM, scale: TransmitGain.scale(db))
              .map { Float($0) / 32768 }
            for choice in VoiceComparison.allCases where choice.mode != nil {
              precondition(choice.pair(comparisonPCM, db: db)?.filtered == expected, choice.rawValue)
            }
          }
          let phrase = comparisonPCM + comparisonPCM
          let eq = VoiceEQ(bass: -3, mid: 2, high: 4)
          guard case let .level(db, _) = VoiceChain.measure(phrase, input: 0.45, eq: eq) else {
            preconditionFailure("Calibration rejected sample")
          }
          var chain = VoiceChain(eq, protect: true)
          let expected = stride(from: 0, to: phrase.count, by: 160).flatMap { offset in
            chain.apply(Array(phrase[offset..<offset+160]), scale: TransmitGain.scale(db))
          }
          precondition(expected.allSatisfy { abs(Float($0)) <= VoiceChain.ceiling })
          for choice in VoiceComparison.allCases where choice.mode != nil {
            let pair = choice.pair(phrase, db: db, eq: eq, protect: true)
            precondition(pair?.filtered == expected.map { Float($0) / 32768 }, choice.rawValue)
          }
          let dmrReference = VoiceComparison.dmr.render(comparisonPCM, db: -12)!
          for choice in VoiceComparison.allCases where choice.mode != nil {
            let audio = choice.render(comparisonPCM, db: -12)!
            precondition(audio.count == (choice == .m17Low ? 8960 : 8800))
            precondition(audio.contains { abs($0) > 0.001 }, choice.rawValue)
            if choice == .fusion || choice == .nxdn {
              precondition(audio == dmrReference, choice.rawValue)
            }
            if choice == .m17 || choice == .m17Low {
              precondition(!audio.prefix(dmrReference.count).elementsEqual(dmrReference), choice.rawValue)
            }
          }
          // At high gain the offline M17 1600 output must apply the
          // speaker peak limit to both halves of every packet.
          let loud = (0..<3200).map { Int16(18000 * sin(Double($0) * 0.18)) }
          let preview = VoiceComparison.m17Low.render(loud, db: 6)!
          precondition(preview.count == 3840)
          for half in 0...1 {
            let peaks = stride(from: half * 160, to: preview.count, by: 320)
              .map { start in preview[start..<start + 160].map { abs($0) }.max()! }
            precondition(peaks.max()! > 7500.0 / 32768 && peaks.max()! <= 13500.0 / 32768)
          }
          let savedLight = UserDefaults.standard.bool(forKey: "m17Light")
          for rate in [VoiceComparison.m17, .m17Low] {
            let standard = rate.render(comparisonPCM, db: -12, lighter: false)!
            let light = rate.render(comparisonPCM, db: -12, lighter: true)!
            precondition(standard.count == light.count && standard != light)
            precondition(rate.render(comparisonPCM, db: -12) == (savedLight ? light : standard))
          }
          precondition(UserDefaults.standard.bool(forKey: "m17Light") == savedLight)
          compare(.m17Low, lighter: true)
          compare(.m17Low, lighter: false)
          compare(.original)
          precondition(comparison == .original && comparisonTask == nil)
          precondition(gains == VoiceComparison.allCases.compactMap { $0.mode?.db })
          precondition(!connected && link == nil)
          compare(.dmr)
          precondition(comparison == .dmr && comparisonTask != nil)
          let task = comparisonTask
          Task { @MainActor in
            await task?.value
            precondition(self.player.isPlaying && self.comparison == .dmr)
            precondition(self.station.destination == savedStation.destination && self.link == nil)
            self.compare(.filtered)
            precondition(self.note == "Filtered · DMR · " + String(TransmitGain.dmr.db) + " dB gain")
            precondition(self.filtered == TransmitGain.apply(self.comparisonPCM,
              scale: TransmitGain.scale(TransmitGain.dmr.db)).map { Float($0) / 32768 })
            self.endComparison()
            precondition(self.filteredReference == nil)
            precondition(!self.playing && !self.ready && self.comparisonPCM.isEmpty)
            precondition(self.original.isEmpty && self.filtered.isEmpty && self.processed.isEmpty)
            SceneCheck.report("comparison passed")
          }
          return
        }
        precondition(processed.count == 55 * 160)
        precondition(lastPeaks?.mode == mode && lastPeaks!.output < 0.178)
        precondition(processed.contains { abs($0) > 0.001 })
        for stage in [VoiceStage.original, .filtered, .radio] {
          replay(stage)
          precondition(playing && originalPlayer.isPlaying == (stage == .original))
          precondition(player.isPlaying == (stage != .original))
        }
      }
      preconditionFailure("Missing comparison screen check")
    }
    private var simulatedStarts = 0
    func checkPermit() {
      precondition(!connected && link == nil)
      prepare(playbackOnly: true)
      precondition(ready && engine.isRunning)
      receiveOnly = false
      homeVisible = true
      let now = ProcessInfo.processInfo.systemUptime
      lastActivity = now - 0.55
      for source in [PressOwner.aina, .keyboard, .screen] {
        note = ""
        if source == .screen { beginTouch(UUID(), offlineOnly: false, received: now - 0.3) }
        else { hardware(.press, from: source, received: now - 0.3) }
        precondition(!held && !cuePending && simulatedStarts == 0)
        precondition(note == "Channel was busy. Release and press again.", note)
      }
      lastActivity = -.infinity
      let prefs = UserDefaults.standard
      let original = prefs.object(forKey: TalkPermit.phoneKey)
      prefs.set(TalkPermit.motorola.rawValue, forKey: TalkPermit.phoneKey)
      meter.sample(0.23)
      meter.sample(0.95)
      precondition(meter.wholeDecibels == -13 && meter.scheduled)
      screenPressed()
      precondition(held && cuePending && !capturing)
      precondition(meter.wholeDecibels == nil && !meter.scheduled)
      let first = serial
      screenReleased()
      precondition(!held && !cuePending && simulatedStarts == 0)
      screenPressed()
      applicationActivity(false)
      precondition(!held && !cuePending && simulatedStarts == 0)
      applicationActivity(true)
      screenPressed()
      permitFinished(first)
      precondition(held && cuePending && simulatedStarts == 0)
      var expected = 1
      var start = ProcessInfo.processInfo.systemUptime
      _ = Timer.scheduledTimer(withTimeInterval: 0.01, repeats: true) { [weak self] timer in
        guard let self else { timer.invalidate(); return }
        let elapsed = ProcessInfo.processInfo.systemUptime - start
        precondition(elapsed < 1.5 && self.held && !self.capturing && self.sent == 0, self.note)
        if self.cuePending {
          precondition(self.simulatedStarts == expected - 1)
          return
        }
        precondition(self.simulatedStarts == expected && elapsed >= (expected == 1 ? 0.14 : 0.045))
        self.screenReleased()
        if expected == 1 {
          expected += 1
          prefs.set(TalkPermit.regular.rawValue, forKey: TalkPermit.phoneKey)
          start = ProcessInfo.processInfo.systemUptime
          self.screenPressed()
          precondition(self.cuePending)
          return
        }
        prefs.set(TalkPermit.none.rawValue, forKey: TalkPermit.phoneKey)
        self.screenPressed()
        precondition(!self.cuePending && self.simulatedStarts == 3)
        self.screenReleased()
        prefs.set(original, forKey: TalkPermit.phoneKey)
        timer.invalidate()
        self.stop("Done")
        SceneCheck.report("permit passed")
      }
    }
    private var testingButton = false
    private var testingLockedStream = false
    @Published var testWindowWidth: CGFloat?
    var testPanelChanges = [Bool]()
    private var deferTestInput = false
  #endif
  func buttonEvent(_ edge: AinaMask.Edge) { hardware(edge, from: .aina) }
  private func hardware(_ edge: AinaMask.Edge, from source: PressOwner,
                        received: Double = ProcessInfo.processInfo.systemUptime) {
    switch edge {
    case .press:
      // A new down from the same input supersedes any unsent tail.
      // Consume it even during a lock transition. Require another up/down
      // so the old transmission cannot restart on a repeated report.
      if held && draining && owner == source {
        cancel()
        note = "Release PTT and press again."
        return
      }
      // The inactive transition may preserve an existing hold but must
      // not grant a new one before lock or unlock has completed.
      guard !sceneInactive else { return }
      let background = !foreground && source == .aina && accessory.isTID
      if background && !held {
        // A press can arrive before the audio route notification. Require
        // a fresh foreground check even if the headset switches back.
        if lockedButtonSession && !confirmedTIDRoute {
          disarmChangedHeadset()
          return
        }
        // A stale link blocks down() below. Still let a locked press
        // revalidate the session without arming or queuing a transmission.
        if connected && station.echoTarget == nil { link?.checkOnWake() }
        if needsForegroundAfterRouteChange { reportButton(.route) }
        else if muted { reportButton(.muted) }
        else if listenOnly { reportButton(.listen) }
        else if checkingLink || !connected { reportButton(.link) }
        else if standbyInput == nil && !inputPrepared { reportButton(.notArmed) }
        else if !lockedButtonReady { reportButton(.blocked) }
        else if playing || archive.playing != nil { reportButton(.playback) }
        else { reportButton(.pressed) }
        event(lockedButtonReady ? "Background PTT pressed" : "Background PTT unavailable")
      }
      guard homeVisible, foreground || (source == .aina && lockedButtonReady), !held, !playing, archive.playing == nil else { return }
      trackingButton = background
      buttonHasSignal = false
      down(buttonPress: source == .aina, pressed: received)
      if held { owner = source }
      else {
        if trackingButton && buttonStage == .pressed { reportButton(.blocked) }
        trackingButton = false
      }
    case .release:
      if owner == source { up() }
    case .lost:
      // Stopping a standby capture can cancel the press and reset its owner.
      // Remember who was transmitting so the reason survives that cleanup.
      let interruptedPress = owner == source && held
      if source == .aina {
        let wasLocked = lockedButtonSession || trackingButton
        if wasLocked { reportButton(.lost) }
        stopStandby()
        lockedButtonSession = false
      }
      if interruptedPress {
        if owner == source && held { cancel() }
        note =
          source == .keyboard
          ? "Keyboard disconnected. Press again when ready."
          : "Button connection interrupted. Check Bluetooth PTT before speaking."
      }
    case .none: break
    }
  }
  private var comparisonOpen = false
  private var comparisonPCM = [Int16]()
  private var filteredMode: TransmitGain?
  private var filteredReference: String?
  private var comparisonTask: Task<Void, Never>?
  @Published private(set) var comparison: VoiceComparison?

  func prepareComparison() {
    guard link == nil, !connected, !joining, !pending, !held, !live, archive.playing == nil else { return }
    comparisonOpen = true
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-comparisonPreview") {
        ready = true
        recordedMode = true
        note = "Ready for another voice check."
        return
      }
    #endif
    if !ready || receiveOnly { prepare() }
  }
  func comparisonPressed() {
    guard comparisonOpen, link == nil, !connected, !joining, !pending, ready, !live else { return }
    down()
  }
  func endComparison() {
    guard comparisonOpen else { return }
    comparisonOpen = false
    if link == nil && !connected && !joining { stop("Offline voice test closed.") }
  }
  // SwiftUI can replace a button before UIKit delivers its final event.
  // Only the control that actually keyed this hold can finish it.
  private var touchOwner: UUID?
  func beginTouch(_ id: UUID, offlineOnly: Bool, received: Double) {
    guard !held else { return }
    if offlineOnly { comparisonPressed() } else if homeVisible { down(pressed: received) }
    if held && owner == .screen { touchOwner = id }
  }
  func endTouch(_ id: UUID, cancelled: Bool) {
    guard touchOwner == id else { return }
    touchOwner = nil
    if cancelled { screenCancelled() } else { screenReleased() }
  }
  func screenPressed() {
    guard homeVisible else { return }
    down()
  }
  func screenReleased() {
    if owner == .screen { up() }
  }
  func screenCancelled() {
    // UIKit can cancel a tracking touch before the scene becomes inactive.
    // Never drain pending mic data or interrupt an independent BLE press.
    guard held, owner == .screen, !draining else { return }
    cancel()
    note = connected ? "Listening" : "Voice check cancelled."
  }
  let meter = AudioMeter()
  let rxStats = ReceiveStats()
  var statsEnabled = true {
    didSet { rxStats.visible = meter.visible && statsEnabled }
  }
  private var startNewReading = true
  // Only an existing BLE hold can follow a tab or sheet. The physical
  // release remains subscribed independently of the Home touch control.
  private var holdingTID: Bool {
    held && buttonOwnsPress && accessory.isTID && connected
  }
  var browsingWithTID: Bool { holdingTID && foreground && !appInactive }
  // Keep the release subscription through a menu and screen lock. A
  // subscription alone never authorizes a new press or opens the mic.
  var keepTIDSubscription: Bool {
    accessory.isTID && (connected || (pending && lockedButtonSession))
  }
  @Published var homeVisible = true {
    didSet {
      if oldValue != homeVisible { keyboard.invalidatePending() }
      meter.visible = homeVisible && foreground
      rxStats.visible = meter.visible && statsEnabled
      if oldValue && !homeVisible && station.parrot { listeningRevision = UUID() }
      guard !homeVisible, !holdingTID else { return }
      stopStandby()
      if held {
        cancel()
        note = connected ? "Listening" : "Voice check cancelled."
      }
    }
  }
  @Published var playing = false
  private let session = AVAudioSession.sharedInstance()
  private var engine = AVAudioEngine(), player = AVAudioPlayerNode()
  private let format = AVAudioFormat(standardFormatWithSampleRate: 8000, channels: 1)!
  private var path = "", codec = Codec(false)
  var dmrPingText: String? { connected ? link?.dmrPingText : nil }
  private var link: Link? {
    didSet { if link !== oldValue { lockedButtonSession = false } }
  }
  // A count limit alone cannot catch a stalled main queue. Keep the tap
  // arrival time of the first sample in each unsent live frame.
  // Count time asleep even after physical release stops the button
  // watchdog. Keep awake-time measurements for the audio engine separate.
  private var lastSentSince: ContinuousClock.Instant?
  private var partialSince: ContinuousClock.Instant?
  private struct LiveFrame {
    let audio: Bytes
    let arrived: ContinuousClock.Instant
    init(_ audio: Bytes, since: ContinuousClock.Instant? = nil) {
      self.audio = audio
      arrived = since ?? .now
    }
  }
  private var queue = [LiveFrame]()
  private var samples = [Float](), clip = [Bytes]()
  private var serial = 0, generation = 0
  private var processor = Speech(rate: 48000)
  private var original = [Float](), filtered = [Float](), processed = [Float]()
  private var originalPlayer = AVAudioPlayerNode()
  private var nativeFormat = AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 1)!
  @Published var recordedMode: Bool?
  private var ticker: Timer?, deadline: Timer?, settle: Timer?
  private var radioPlayback = RadioPlayback()
  private var leveling: ReceiveLevel?
  func applyReceiveLevel(_ enabled: Bool) {
    // Keep a single processing choice throughout a private Watch reply.
    // A new turn reads the saved value when its first packet arrives.
    guard !needsLevel, watchReply == nil, enabled != (leveling != nil) else { return }
    leveling = enabled ? ReceiveLevel(lighterM17: codec.light) : nil
  }
  private var lastActivity = -Double.infinity {
    didSet {
      if !lastActivity.isFinite {
        clearReceiveWait()
      } else {
        if !channelBusy { channelBusy = true }
        scheduleReceiveWait()
      }
    }
  }
  private var lastPacket = -Double.infinity
  private var needsPrime = true
  private var needsLevel = true
  private var restartDecoder = true
  // Caller history remains available for logging after the radio goes idle.
  @Published private(set) var liveCaller = ""
  var homeState: HomeRadioState {
    HomeRadioState(connected: connected, pending: pending, progress: linkProgress,
      ready: ready, paused: paused, checking: checkingLink, muted: muted,
      skipping: skipping, hasCaller: !liveCaller.isEmpty, held: held, voiceStarted: voiceStarted, cue: cuePending,
      draining: draining, channelBusy: channelBusy, writable: writable)
  }
  var receivingCaller: Bool {
    !held && !pending && ready && !paused && !checkingLink
      && !liveCaller.isEmpty && liveCaller != "Unknown"
  }
  private var callerWindow: TimeInterval {
    station.p25 ? ReceiveStats.p25Window : ReceiveStats.quietInterval
  }
  private var callerExpiry: Timer?
  func incomingSpeaker(_ id: String, arrivedAt: TimeInterval? = nil) {
    let age = arrivedAt.map { max(0, ProcessInfo.processInfo.systemUptime - $0) } ?? 0
    let remaining = max(0, callerWindow - age)
    if liveCaller != id { liveCaller = id }
    if !RadioDeadline.move(callerExpiry, after: remaining) {
      callerExpiry = RadioDeadline.after(remaining) { [weak self] in
        guard let self else { return }
        if self.station.p25 { self.endTurn(flushSpeaker: true) } else { self.clearSpeaker() }
      }
    }
  }
  #if targetEnvironment(simulator)
    func previewCaller() {
      caller = "N0ABC"
      rememberCaller("N0XYZ")
      rememberCaller(caller)
      liveCaller = caller
      let now = ProcessInfo.processInfo.systemUptime
      rxStats.beginOutput(buffer: 640, at: now)
      let level = ReceiveLevel()
      var frame = (0..<160).map { Int16(12000 * sin(Double($0) * .pi / 20)) }
      rxStats.add(bytes: 27, width: 9, m17: false, echo: false, repaired: false, now: now,
                  decoded: [frame, frame, frame], unit: .packets(3))
      for _ in 0..<3 {
        let output = level.playback(&frame, mask: 0, concealed: false)
        rxStats.comparePlayback(frame, output, enabled: true, concealed: false)
      }
      note = "Listening"
    }
  #endif
  private func clearSpeaker() {
    callerExpiry?.invalidate()
    callerExpiry = nil
    if !liveCaller.isEmpty { liveCaller = "" }
  }
  private func endTurn(flushSpeaker: Bool = false) {
    if flushSpeaker && station.p25 && !restartDecoder && connected && !paused && !muted && !skipping && !held && !needsPrime {
      let tail = codec.finishP25()
      play(leveling?.targetPlayback(tail, db: playbackTarget) ?? tail)
    }
    clearSpeaker()
    rxStats.end()
    if archive.capturing { archive.finish() }
    leveling = nil
    needsLevel = true
    lastPacket = -.infinity
    restartDecoder = true
    if skipping { skipping = false }
  }
  private var observers = [NSObjectProtocol]()
  private var signature: String { signature(of: session.currentRoute) }
  private func signature(of r: AVAudioSessionRouteDescription) -> String {
    return (r.inputs + r.outputs).map { $0.portType.rawValue + ":" + $0.uid }.joined(separator: "|")
  }
  @Published private(set) var foreground = true
  // Keep the audio reason independent of transport progress. A reconnect
  // can finish before the system returns the audio session to us.
  private var pauseReason: String?
  @Published private(set) var paused = false
  // System-wide, so disconnecting must not clear this before the reset.
  @Published private(set) var mediaUnavailable = false
  private static let waitingForMedia = "Waiting for audio services…"
  @Published private(set) var activityPause = HomeRadioState.AudioPause.paused
  private func describePause(_ reason: String, _ activity: HomeRadioState.AudioPause = .paused) {
    activityPause = activity
    pauseReason = reason
    if connected { note = reason }
  }
  private enum InterruptionState { case clear, resumeIfAllowed, waitingForHeadset, stayPaused }
  private var excludeInterruptedSpeech = false
  // An engine stop sometimes arrives first. Only a matching interruption
  // can claim this pause, and only its explicit shouldResume can restore it.
  private struct EngineStop {
    var deadline: ContinuousClock.Instant
    let route: HeadsetReturn
  }
  private var engineStop: EngineStop?
  private var interruptionState: InterruptionState = .clear
  private var interrupted: Bool { interruptionState != .clear }
  private var receiveOnly = false
  private var echoMic = false
  private var listenOnly: Bool {
    if station.xrf { return true }
    #if targetEnvironment(simulator)
      // Match the mock duplex state when exercising button ownership on loopback.
      if testingButton && station.host == "127.0.0.1" && (!receiveOnly || lockedButtonSession || testingLockedStream) { return false }
    #endif
    if station.nxdn && station.nxRadio.source == 0 { return true }
    if link?.monitorOwn == true { return true }
    if echoMic && station.echoTest && link?.station.echoTest == true { return false }
    return UserDefaults.standard.object(forKey: "listenOnly") as? Bool ?? true
  }

  private var headset = HeadsetReturn()
  private var resumeHeadset: Bool {
    outputRoute == .headset && UserDefaults.standard.bool(forKey: "headsetReturn")
  }
  func cancelHeadsetReturn() {
    guard headset.pending else { return }
    engineStop = nil
    let starting = headset.restoring != nil
    headset = HeadsetReturn()
    if starting { pauseAudio() }
    if paused { describePause("Audio paused. Tap Resume audio.", .resume) }
  }
  // A headset can recover before the main queue sees the route change.
  // Keep the restored player, but never drain speech from the intervening mic.
  private func checkRestoredInput(previous: String?, removed: Bool) {
    guard outputRoute == .headset, removed || (previous != nil && previous != path) else { return }
    if lockedButtonSession || standbyInput != nil { disarmChangedHeadset() }
    guard held, owner != .watch else { return }
    cancel()
    note = "Headset changed. Release PTT and press again."
  }
  private func disarmChangedHeadset() {
    stopStandby()
    lockedButtonSession = false
    needsForegroundAfterRouteChange = true
    reportButton(.route)
    event("Headset changed · reopen Home for PTT")
  }
  private func routeLost(duringRebuild: Bool = false) {
    if trackingButton || lockedButtonSession { reportButton(.route) }
    let lostHeadset = (ready || duringRebuild) && link != nil && resumeHeadset && !interrupted
    // Phone interruptions can stop the existing player while the socket
    // is still rejoining. The unchanged route and matching call matter
    // here, even before the server confirms the destination.
    // Preserve the original ports separately from the optional headset
    // return attempt. A call can start before that attempt sees a route change.
    var beforeStop = headset
    beforeStop.protectResume()
    let stoppedInPlace = ready && link != nil && (connected || pending) && !duringRebuild && !interrupted
      && !engine.isRunning && !path.isEmpty && path == signature
      && (outputRoute == .phone || (beforeStop.required != nil && !beforeStop.pending))
    echoMic = false
    var recovery = headset
    recovery.lost(enabled: lostHeadset)
    audioUnavailable("Audio route changed.")
    if stoppedInPlace && paused {
      engineStop = EngineStop(deadline: .now.advanced(by: .seconds(1)), route: beforeStop)
    }
    if recovery.pending {
      headset = recovery
      describePause(
        "Waiting for the same headset. Choose it in Control Center or tap Resume audio.", .headset)
    }
  }
  // The audio category may be restored before Bluetooth is available.
  // Only wait for an already verified route. A failed restore is one-shot.
  private func missingOutput(_ reason: String) {
    let route = session.currentRoute
    let output = outputRoute.accepts(route, uid: nil) ? route.outputs.first?.uid : nil
    if headset.shouldWaitForReturn(enabled: resumeHeadset, eligibleOutput: output) {
      routeLost(duringRebuild: true)
    } else {
      audioUnavailable(reason)
    }
  }
  private func resumeReturnedHeadset() {
    guard headset.pending, paused, connected, !interrupted, resumeHeadset,
      archive.playing == nil
    else { return }
    let route = session.currentRoute
    guard let output = route.outputs.first,
      headset.begin(output: output.uid, eligible: outputRoute.accepts(route, uid: nil))
    else { return }
    resumeAudio()
  }
  private var sceneRetry: Timer?
  private var lastVoiceUptime = -Double.infinity
  // Never change the audio category mid-word. Recheck once per quiet
  // interval, only while a change is actually outstanding.
  // Preserve the activated output across lock. Replacing it at the first
  // quiet gap can leave iOS refusing activation until the next unlock.
  private func keepDuplexOutput(playback: Bool) -> Bool {
    let route = session.currentRoute
    // A pending login may park an already configured player. Restoring
    // transmit controls still requires a writable, confirmed connection.
    let eligible = connected ? writable : (playback && pending && link != nil)
    guard eligible, !listenOnly, ready, engine.isRunning,
      !draining, !capturing, captureEngine == nil, signature(of: route) == path,
      let output = route.outputs.first
    else { return false }
    switch outputRoute {
    case .phone:
      guard outputRoute.accepts(route, uid: nil), headset.canKeepDuplex(nil) else { return false }
    case .headset:
      guard let input = route.inputs.first, outputRoute.accepts(route, uid: input.uid),
        headset.canKeepDuplex(.init(output: output.uid, mic: input.uid))
      else { return false }
    }
    #if targetEnvironment(simulator)
      if denyActivation { return false }
    #endif
    if playback {
      guard !receiveOnly else { return false }
      parkedMic = mic
      live = false
      receiveOnly = true
      mic = standbyInput == nil ? "Mic off" : "TID-MIC active"
      event("Background playback kept active")
    } else {
      guard let saved = parkedMic, foreground, !appInactive else { return false }
      parkedMic = nil
      mic = saved
      receiveOnly = false
      live = true
    }
    return true
  }
  private func reconcileSceneAudio() {
    sceneRetry?.invalidate()
    sceneRetry = nil
    guard link != nil, !paused, !interrupted, !held else { return }
    let playback = !foreground || appInactive || !connected || listenOnly || !writable
    guard receiveOnly != playback || (ready && !engine.isRunning) else { return }
    if playback && keepDuplexOutput(playback: true) { return }
    if ready && engine.isRunning,
      let delay = RadioDeadline.quietDelay(
        lastVoice: lastVoiceUptime, now: ProcessInfo.processInfo.systemUptime)
    {
      sceneRetry = RadioDeadline.after(delay) { [weak self] in
        self?.reconcileSceneAudio()
      }
      return
    }
    if !playback && keepDuplexOutput(playback: false) { return }
    pauseAudio(preservingRoute: true)
    resumeAudio()
  }

  // UIKit can revoke foreground access before SwiftUI delivers scenePhase.
  // Close the transmit gate immediately, without tearing down reception.
  private var unlockPending = false {
    didSet { if !unlockPending && !retryingPlayback { endPlaybackRetry() } }
  }
  private var playbackRetry: Timer?
  private var playbackTask = UIBackgroundTaskIdentifier.invalid
  private var retryingPlayback = false
  private var playbackAttempt = 0
  private var playbackTicket = 0
  private func endPlaybackRetry() {
    playbackTicket &+= 1
    playbackRetry?.invalidate()
    playbackRetry = nil
    playbackAttempt = 0
    let task = playbackTask
    playbackTask = .invalid
    if task != .invalid { UIApplication.shared.endBackgroundTask(task) }
  }
  // Lock can deny activation just as the last buffered voice drains.
  // Keep only this short recovery window alive, never the idle connection.
  private func retryLockedPlayback() {
    let delays = [0.2, 0.6, 1.2]
    guard playbackAttempt < delays.count else {
      event("Audio still busy · waiting for unlock")
      describePause("Waiting for audio. Unlock to resume.", .unlock)
      endPlaybackRetry()
      return
    }
    let ticket = playbackTicket
    if playbackAttempt == 0 {
      event("Background playback activation denied")
      playbackTask = UIApplication.shared.beginBackgroundTask(withName: "Restore radio playback") {
        [weak self] in
        guard let self, self.playbackTicket == ticket else { return }
        self.endPlaybackRetry()
      }
    }
    describePause("Restoring background audio…", .restoring)
    playbackRetry = RadioDeadline.after(delays[playbackAttempt]) { [weak self] in
      guard let self, self.playbackTicket == ticket else { return }
      self.playbackRetry = nil
      guard self.unlockPending, self.paused, !self.interrupted, !self.mediaUnavailable,
        self.link != nil, !self.foreground || self.appInactive
      else { self.endPlaybackRetry(); return }
      self.playbackAttempt += 1
      // Background resume is synchronous and playback-only. Another
      // temporary denial schedules the next attempt in the same window.
      self.retryingPlayback = true
      self.resumeAudio()
      self.retryingPlayback = false
      if self.ready { self.event("Background playback restored") }
      if self.playbackRetry == nil { self.endPlaybackRetry() }
    }
  }
  #if targetEnvironment(simulator)
    var outputToken: ObjectIdentifier { ObjectIdentifier(engine) }
    func simulateEngineStopBeforeCall() {
      precondition(CommandLine.arguments.contains("-sceneTest") && station.host == "127.0.0.1")
      precondition(connected && ready && !foreground && !held && !capturing)
      engine.stop()
      NotificationCenter.default.post(name: .AVAudioEngineConfigurationChange, object: engine)
      precondition(paused && !ready && !permitted && engineStop != nil)
    }
    var simulatePriorityDenial = false
    var preResumeHomebrewPackets: Int { link?.preResumeHomebrewPackets ?? 0 }
    func moveDuringBusyCall() {
      precondition(CommandLine.arguments.contains("-busyMove") && station.host == "127.0.0.1")
      precondition(connected && paused && simulateBusyMic && !foreground && !held && !permitted)
      link?.betterPathAvailable()
      precondition(!connected && !permitted && !live)
    }
    var simulateBusyMic = false
    private var denyActivation = false
    func denyNextBackgroundActivation() {
      precondition(CommandLine.arguments.contains("-lockedReply") && station.host == "127.0.0.1")
      denyActivation = true
    }
  #endif
  private func recoverAfterUnlock() {
    guard unlockPending, foreground, !appInactive, paused, !interrupted,
      !mediaUnavailable, link != nil
    else { return }
    unlockPending = false
    resumeAudio()
  }
  @Published private var appInactive = false
  private var sceneInactive = false
  // Preserve only an already keyed, verified standby mic. A transition
  // must never start capture, renew a deadline, or grant another press.
  private var canCarryTID: Bool {
    guard holdingTID, AinaButton.lockedEnabled,
      !cuePending, !listenOnly, !muted, writable, ready, !pending, !checkingLink,
      !paused, !interrupted, !mediaUnavailable, !needsForegroundAfterRouteChange,
      outputRoute == .headset, engine.isRunning, inputPrepared, let input = standbyInput,
      captureEngine === input || draining, confirmedTIDRoute,
      foreground ? (live && !receiveOnly) : lockedButtonReady
    else { return false }
    return accessory.validateHold(draining: draining)
  }
  private func stopForInactivity() {
    if station.parrot { listeningRevision = UUID() }
    guard held, !canCarryTID else { return }
    cancel()
    note = connected ? "Listening" : "Voice check cancelled."
  }
  private func applicationActivity(_ active: Bool) {
    let wasInactive = appInactive
    appInactive = !active
    if wasInactive != appInactive { keyboard.invalidatePending() }
    if !active {
      stopForInactivity()
    } else {
      recoverAfterUnlock()
      if foreground && connected { reconcileSceneAudio() }
    }
  }
  func scene(_ phase: ScenePhase) {
    sceneInactive = phase == .inactive
    if foreground != (phase == .active) { keyboard.invalidatePending() }
    if phase == .background { echoMic = false }
    let carry = canCarryTID
    if !carry && lockedButtonSession && buttonOwnsPress && held { cancel() }
    foreground = phase == .active
    lockedButtonSession = carry && !foreground
    if carry {
      if foreground {
        if let saved = parkedMic { mic = saved }
        parkedMic = nil
      } else if parkedMic == nil {
        parkedMic = mic
        mic = "TID-MIC active"
      }
      live = foreground
      receiveOnly = !foreground
    }
    if foreground {
      if connected { link?.resumeSessionClock() }
      needsForegroundAfterRouteChange = false
      if standbyInput != nil && !inputPrepared { stopStandby() }
    }
    meter.visible = foreground && homeVisible
    rxStats.visible = meter.visible && statsEnabled
    if !foreground { stopForInactivity() }
    if phase == .background && link == nil && (pending || ready) {
      if joining {
        // A lock during mic authorization or route settling must not turn
        // the user's Connect request into a cancelled offline test.
        pauseAudio()
        beginLogin()
        resumeAudio()
      } else {
        stop("Offline audio stopped.")
      }
    }
    sceneRetry?.invalidate()
    sceneRetry = nil
    if phase == .background {
      if headset.restoring != nil { cancelHeadsetReturn() }
    }
    if foreground {
      recoverAfterUnlock()
      resumeReturnedHeadset()
    }
    if phase != .inactive && (connected || phase == .background) { reconcileSceneAudio() }
    if phase == .background && !held { armLockedButton() }
  }
  private func pauseAudio(preservingRoute: Bool = false) {
    cancelHangupRetry()
    stopStandby()
    engineStop = nil
    parkedMic = nil
    unlockPending = false
    clearSpeaker()
    rxStats.closeP25()
    rxStats.end()
    startNewReading = true
    // Category changes can silently select a different headset. Bind every
    // automatic rebuild to the last verified output and duplex microphone.
    if preservingRoute {
      headset.protectResume()
    } else {
      headset = HeadsetReturn()
    }
    sceneRetry?.invalidate()
    sceneRetry = nil
    archive.finish()
    archive.stop()
    guard link != nil || joining else {
      stop("Audio interrupted.")
      return
    }
    generation += 1
    settle?.invalidate()
    paused = true
    mic = "Inactive"
    speaker = "Inactive"
    ready = false
    live = false
    cancel()
    stopOutput()
    engine.stop()
    // A route rebuild is not a new station. Preserve Skip while
    // packets for the same transmission continue arriving.
    restartDecoder = true
    describePause("Audio paused.")
  }
  // A transient route problem must not tear down the radio session.
  private func audioUnavailable(_ reason: String) {
    guard link != nil else {
      stop(reason)
      return
    }
    // Drop still-buffered speech from the unavailable route on recovery.
    excludeInterruptedSpeech = true
    pauseAudio()
    describePause(reason + " Tap Resume audio.", .resume)
  }
  // An interruption can lack an end notification. A deliberate foreground
  // retry lets iOS arbitrate activation again without rejoining the network.
  func retryAudio() {
    guard !mediaUnavailable, foreground, paused, link != nil else { return }
    interruptionState = .clear
    headset = HeadsetReturn()
    cancelHangupRetry()
    resumeAudio()
  }
  func resumeAudio() {
    guard !mediaUnavailable, paused, !interrupted, link != nil else { return }
    engineStop = nil
    unlockPending = false
    paused = false
    pauseReason = nil
    if connected {
      event("Audio restarting while connected")
      note = "Connected · Restoring audio…"
    }
    startAudio(playbackOnly: listenOnly || !foreground || appInactive || !connected || !writable)
  }
  var hasRadioLink: Bool { link != nil }
  var offersEchoProxy: Bool { connected && link?.offersEchoProxy == true }
  func tryEchoProxy() {
    guard foreground, offersEchoProxy, !held, !draining, !pending, ready, let link else { return }
    if !link.tryEchoProxy() && connected && self.link === link {
      note = "Wait for the caller to finish, then try again."
    }
  }
  func enableEchoMic() {
    guard foreground, ready, connected, writable, station.echoTest, link?.station.echoTest == true,
      !held, !interrupted, !pending, listenOnly
    else { return }
    echoMic = true
    pauseAudio(preservingRoute: true)
    resumeAudio()
  }
  func listenPreferenceChanged(_ listen: Bool) {
    if let link, station.echoTarget != nil {
      link.echoListenOnly(listen)
      writable = link.writable
      if listen { live = false }
    }
    echoMic = false
    // Writability is unknown until online. Keep the prepared player and
    // defer mic eligibility to login, but always honor Listen only immediately.
    if pending && !connected && !listen { return }
    guard link != nil, !interrupted, !paused, ready, receiveOnly != (listen || !writable) else {
      return
    }
    pauseAudio(preservingRoute: true)
    resumeAudio()
  }
  // Media services can reset before permission or the input-route settling
  // timer completes. Revoke both callbacks even if the engine is not ready.
  private func mediaServicesChanged(lost: Bool) {
    guard !lost || !mediaUnavailable else { return }
    mediaUnavailable = lost
    archive.checkOutput(reset: true)
    echoMic = false
    guard link != nil || joining else {
      if ready || pending {
        stop(lost ? Self.waitingForMedia : "Audio reset. Start audio again.")
      } else if !lost && note == Self.waitingForMedia {
        note = "Audio reset. Start audio again."
      }
      return
    }
    if interrupted { interruptionState = .stayPaused }
    excludeInterruptedSpeech = true
    pauseAudio()
    describePause(lost ? Self.waitingForMedia : "Audio reset. Tap Resume audio.", lost ? .services : .resume)
    if joining { beginLogin() }
  }
  // A permitted hangup can precede release of the phone audio route.
  // Retry only inside the original two seconds, never resume a press.
  private var hangupDeadline: ContinuousClock.Instant?
  private var hangupRetry: Timer?
  private func cancelHangupRetry() {
    hangupDeadline = nil
    hangupRetry?.invalidate()
    hangupRetry = nil
  }
  private func retryAfterHangup(until deadline: ContinuousClock.Instant) {
    guard ContinuousClock.now.advanced(by: .milliseconds(600)) < deadline else { return }
    hangupRetry = RadioDeadline.after(0.6) { [weak self] in
      guard let self else { return }
      self.hangupRetry = nil
      guard ContinuousClock.now < deadline, self.interruptionState == .resumeIfAllowed,
        self.paused, !self.mediaUnavailable, self.link != nil else { return }
      self.interruptionState = .clear
      // pauseAudio clears all retry state on each denial. Pass the same
      // deadline through the next attempt so a slow route can still recover.
      self.hangupDeadline = deadline
      // resumeAudio selects playback only if the screen has since locked.
      self.resumeAudio()
    }
  }
  private func interruption(_ n: Notification) {
    guard let raw = n.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
      let type = AVAudioSession.InterruptionType(rawValue: raw)
    else { return }
    cancelHangupRetry()
    switch type {
    case .began:
      // Route loss can precede the call notification. Preserve an unspent
      // return, but cancel any restore that is already starting audio.
      if headset.restoring != nil || !resumeHeadset { cancelHeadsetReturn() }
      archive.stop()
      guard link != nil || joining else {
        if ready || pending { stop("Audio interrupted.") }
        return
      }
      guard !interrupted else { return }
      excludeInterruptedSpeech = true
      // A locked activation denial is a pending automatic retry. Hand it
      // to the interruption so only an allowed hangup can restart audio.
      let stoppedForCall = engineStop.map { ContinuousClock.now <= $0.deadline } ?? false
      if stoppedForCall, let engineStop { headset = engineStop.route }
      engineStop = nil
      if !paused || unlockPending || stoppedForCall {
        interruptionState = .resumeIfAllowed
      } else {
        interruptionState = headset.pending ? .waitingForHeadset : .stayPaused
      }
      unlockPending = false
      echoMic = false
      if !paused {
        pauseAudio(preservingRoute: true)
        describePause("Audio interrupted.", .interrupted)
        if joining { beginLogin() }
      } else if stoppedForCall {
        describePause("Audio interrupted.", .interrupted)
      }
    case .ended:
      guard interrupted else { return }
      let restore = interruptionState
      interruptionState = .clear
      guard restore != .stayPaused else { return }
      let options = AVAudioSession.InterruptionOptions(
        rawValue: n.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0)
      if !options.contains(.shouldResume) {
        cancelHeadsetReturn()
        describePause("Audio paused. Tap Resume audio.", .resume)
      } else if restore == .waitingForHeadset {
        resumeReturnedHeadset()
      } else {
        if foreground && !appInactive {
          hangupDeadline = ContinuousClock.now.advanced(by: .seconds(2))
        }
        resumeAudio()
      }
    @unknown default: break
    }
  }
  deinit {
    endPlaybackRetry()
    cancelHangupRetry()
    for observer in observers { NotificationCenter.default.removeObserver(observer) }
  }
  init() {
    for name in [
      UIApplication.willResignActiveNotification, UIApplication.didBecomeActiveNotification,
    ] {
      observers.append(
        NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) {
          [weak self] event in
          self?.applicationActivity(event.name == UIApplication.didBecomeActiveNotification)
        })
    }
    keyboard.edge = { [weak self] in self?.hardware($0, from: .keyboard, received: $1) }
    accessory.edge = { [weak self] in self?.hardware($0, from: .aina, received: $1) }
    for name in [
      AVAudioSession.routeChangeNotification, AVAudioSession.interruptionNotification,
      AVAudioSession.mediaServicesWereLostNotification,
      AVAudioSession.mediaServicesWereResetNotification,
      Notification.Name.AVAudioEngineConfigurationChange,
    ] {
      observers.append(
        NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) {
          [weak self] n in
          guard let self else { return }
          if n.name == AVAudioSession.interruptionNotification {
            self.interruption(n)
            return
          }
          let lost = n.name == AVAudioSession.mediaServicesWereLostNotification
          if lost || n.name == AVAudioSession.mediaServicesWereResetNotification {
            self.mediaServicesChanged(lost: lost)
            return
          }
          guard !self.mediaUnavailable else { return }
          if n.name == AVAudioSession.routeChangeNotification {
            self.archive.checkOutput(reset: false)
          }
          if n.name == AVAudioSession.routeChangeNotification && self.paused {
            self.resumeReturnedHeadset()
            return
          }
          guard self.ready else { return }
          if n.name == Notification.Name.AVAudioEngineConfigurationChange,
            let source = n.object as? AVAudioEngine, source !== self.engine
          {
            if source === self.standbyInput && !self.inputPrepared {
              self.reportButton(.mic)
              self.stopStandby()
              if self.trackingButton { self.cancel() }
              self.event("TID-MIC stopped · return to Home")
            }
            return
          }
          // The engine can stop even if the port UIDs did not change.
          if self.engine.isRunning && self.path == self.signature {
            if n.name == AVAudioSession.routeChangeNotification && (self.held || self.lockedButtonSession || self.standbyInput != nil) {
              let prior = n.userInfo?[AVAudioSessionRouteChangePreviousRouteKey] as? AVAudioSessionRouteDescription
              let reason = n.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
              self.checkRestoredInput(
                previous: prior.map { self.signature(of: $0) },
                removed: reason == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue)
            }
            return
          }
          self.routeLost()
        })
    }
  }
  func prepare(playbackOnly: Bool = false) {
    stop("Checking audio…")
    pending = true
    startAudio(playbackOnly: playbackOnly)
  }
  private func startAudio(playbackOnly: Bool) {
    parkedMic = nil
    guard !mediaUnavailable else {
      if joining {
        pauseAudio()
        describePause(Self.waitingForMedia, .services)
        beginLogin()
      } else {
        stop(Self.waitingForMedia)
      }
      return
    }
    receiveOnly = playbackOnly
    if playbackOnly {
      configure()
      return
    }
    #if targetEnvironment(simulator)
      // Exercise duplex state transitions on loopback without opening a real input.
      let early = CommandLine.arguments.contains("-earlyJoin")
      if early && (joining || deferTestInput) && station.host == "127.0.0.1" { return }
      if (CommandLine.arguments.contains("-sceneTest") || CommandLine.arguments.contains("-watchEcho") || early)
        && CommandLine.arguments.contains("-syntheticInput") && station.host == "127.0.0.1"
      {
        if simulateBusyMic {
          activationFailed(NSError(domain: NSOSStatusErrorDomain,
            code: AVAudioSession.ErrorCode.insufficientPriority.rawValue))
          return
        }
        if CommandLine.arguments.contains("-lockedReply") {
          // Exercise the phone's actual category without tapping a microphone.
          configure()
          return
        }
        receiveOnly = true
        configure()
        if ready {
          receiveOnly = false
          live = connected && writable && !listenOnly
          mic = "Simulated"
        }
        return
      }
    #endif
    let g = generation
    AVAudioApplication.requestRecordPermission { [weak self] ok in
      DispatchQueue.main.async {
        self?.permissionResult(ok, generation: g)
      }
    }
  }
  private func permissionResult(_ allowed: Bool, generation request: Int) {
    guard generation == request else { return }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-earlyJoin") {
        preconditionFailure("Obsolete permission result reached audio startup")
      }
    #endif
    guard allowed else {
      audioUnavailable("Allow microphone access in Settings.")
      return
    }
    configure()
  }
  private func activationFailed(_ error: Error) {
    let failure = error as NSError
    // Either denial can outlast the call-ended notification briefly.
    // Only retry playback in the background, within the existing deadline.
    guard failure.domain == NSOSStatusErrorDomain,
      failure.code == AVAudioSession.ErrorCode.insufficientPriority.rawValue
        || failure.code == AVAudioSession.ErrorCode.cannotInterruptOthers.rawValue
    else {
      audioUnavailable(error.localizedDescription)
      return
    }
    // A call already in progress can deny even playback without first sending
    // a begin notification. Treat the denial as the start so a permitted
    // end can restore audio. Manual retry still works if no end arrives.
    if foreground && !appInactive && !interrupted && !mediaUnavailable {
      let resource = receiveOnly ? "Device audio" : "Microphone"
      let reason = resource + " busy. Wait for the call or other audio to finish."
      guard joining || link != nil else { stop(reason); return }
      excludeInterruptedSpeech = true
      let deadline = hangupDeadline
      interruptionState = .resumeIfAllowed
      echoMic = false
      pauseAudio(preservingRoute: true)
      describePause(reason + " Tap Resume audio.", .busy)
      if joining { beginLogin() }
      event(resource + " busy · audio paused")
      if let deadline { retryAfterHangup(until: deadline) }
      return
    }
    guard link != nil, !interrupted, !mediaUnavailable, !foreground || appInactive else {
      audioUnavailable("Audio is busy.")
      return
    }
    excludeInterruptedSpeech = true
    pauseAudio(preservingRoute: true)
    unlockPending = true
    retryLockedPlayback()
  }

  private func configure() {
    // A permission callback can arrive after UIKit resigns active but before
    // SwiftUI reports background. Never request microphone access in that gap.
    if link != nil && (!foreground || appInactive) { receiveOnly = true }
    do {
      if receiveOnly {
        // A nonmixable session cannot always activate from the Lock Screen.
        let background = !foreground || appInactive
        try session.setCategory(
          .playback, mode: .default, options: background ? [.mixWithOthers] : [])
        #if targetEnvironment(simulator)
          if simulatePriorityDenial {
            simulatePriorityDenial = false
            throw NSError(domain: NSOSStatusErrorDomain,
              code: AVAudioSession.ErrorCode.insufficientPriority.rawValue)
          }
          if denyActivation {
            denyActivation = false
            throw NSError(domain: NSOSStatusErrorDomain, code: 560_557_684)
          }
        #endif
        try session.setActive(true)
        verify(nil)
        return
      }
      try session.setCategory(
        .playAndRecord, mode: .default,
        options: outputRoute.options)
      try session.setPreferredIOBufferDuration(0.02)
      try session.setActive(true)
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-lockedReply") && station.host == "127.0.0.1"
          && CommandLine.arguments.contains("-syntheticInput")
        {
          verify(nil)
          if ready { mic = "Simulated" }
          return
        }
      #endif
      let required = headset.required?.mic
      let tidOnly = outputRoute == .headset && accessory.saved != nil && accessory.isTID &&
        AinaButton.lockedEnabled
      guard let p = outputRoute.preferred(session, required: required, tidOnly: tidOnly) else {
        if tidOnly { missingOutput("Select the TID-MIC in Control Center."); return }
        missingOutput(required == nil ? outputRoute.unavailable : "Headset microphone changed.")
        return
      }
      try session.setPreferredInput(p)
      let g = generation
      settle = RadioDeadline.after(0.85) { [weak self] in
        guard let self, self.generation == g else { return }
        self.verify(p.uid)
      }
    } catch { activationFailed(error) }
  }
  private func verify(_ uid: String?) {
    let r = session.currentRoute
    guard outputRoute.accepts(r, uid: uid), let o = r.outputs.first else {
      missingOutput(outputRoute.unavailable)
      return
    }
    if outputRoute == .headset && accessory.saved != nil && accessory.isTID &&
      AinaButton.lockedEnabled &&
      !AudioRoute.tidPair(input: uid == nil ? o.portName : r.inputs.first?.portName ?? "", output: o.portName) {
      missingOutput("Select the TID-MIC in Control Center.")
      return
    }
    guard headset.matches(.init(output: o.uid, mic: uid)) else {
      missingOutput("Headset changed.")
      return
    }
    engine = AVAudioEngine()
    player = AVAudioPlayerNode()
    engine.attach(player)
    engine.connect(player, to: engine.mainMixerNode, format: format)
    // Only offline comparison playback needs a native-rate input up front.
    // Accessing inputNode on the radio player would enable input while idle.
    if !receiveOnly && !joining && link == nil {
      let f = engine.inputNode.outputFormat(forBus: 0)
      guard f.sampleRate >= 8000, f.channelCount > 0 else {
        audioUnavailable("No usable audio input.")
        return
      }
      nativeFormat = AVAudioFormat(standardFormatWithSampleRate: f.sampleRate, channels: 1)!
      originalPlayer = AVAudioPlayerNode()
      engine.attach(originalPlayer)
      engine.connect(originalPlayer, to: engine.mainMixerNode, format: nativeFormat)
    }
    do { try engine.start() } catch {
      activationFailed(error)
      return
    }
    let verified = session.currentRoute
    guard outputRoute.accepts(verified, uid: uid), verified.outputs.first?.uid == o.uid else {
      missingOutput("Audio changed during startup.")
      return
    }
    headset.remember(outputRoute == .headset ? .init(output: o.uid, mic: uid) : nil)
    mic = receiveOnly ? "Mic off" : r.inputs.first?.portName ?? "Unavailable"
    speaker = o.portName
    if excludeInterruptedSpeech {
      link?.discardBufferedSpeech()
      excludeInterruptedSpeech = false
    }
    path = signature(of: verified)
    ready = true
    cancelHangupRetry()
    if link != nil {
      live = connected && writable && !receiveOnly && !listenOnly
      if connected { note = "Listening" }
      return
    }
    pending = false
    note = "Hold to record. Release to hear your voice."
    if joining {
      joining = false
      connect()
    }
  }
  private var joining = false
  @Published private(set) var listeningRevision = UUID()
  @Published var muted = false {
    didSet {
      if muted { stopStandby(); _ = codec.finishP25() }
      if muted != oldValue {
        keyboard.invalidatePending()
        listeningRevision = UUID()
      }
    }
  }
  var listeningAction: String? {
    guard connected, ready, !pending, !held, !draining, !paused, !checkingLink, !interrupted else {
      return nil
    }
    return listeningRevision.uuidString
  }
  @Published var skipping = false
  @Published var writable = false {
    didSet { if oldValue != writable { keyboard.invalidatePending() } }
  }
  private(set) var connectionID = UUID()
  private var lastHeardAt = -Double.infinity
  @Published private(set) var callerRun = 0
  var recentCaller: Bool { ProcessInfo.processInfo.systemUptime - lastHeardAt < 8 }
  @Published var caller = ""
  @Published private var heardNX = [String]()
  @Published private var otherHeard = [String]()
  struct HeardStamp {
    let destination: String
    let when: Date
  }
  private var heardStamps = [String: HeardStamp]()
  private var stampPrefix: String { station.nxdn ? "nx:" : "voice:" }
  func stamp(_ id: String) -> HeardStamp? { heardStamps[stampPrefix + id] }
  private func rememberCaller(_ id: String) {
    let key = stampPrefix + id
    heardStamps[key] = HeardStamp(destination: station.destination, when: Date())
    if heard.first != id {
      heard = Array(([id] + heard.filter { $0 != id }).prefix(20))
      let prefix = stampPrefix
      heardStamps = heardStamps.filter { !$0.key.hasPrefix(prefix) || heard.contains(String($0.key.dropFirst(prefix.count))) }
    } else {
      objectWillChange.send()
    }
  }
  var heard: [String] {
    get { station.nxdn ? heardNX : otherHeard }
    set { if station.nxdn { heardNX = newValue } else { otherHeard = newValue } }
  }
  func join() {
    guard station.valid, !held, !pending, !connected else { return }
    if ready && receiveOnly && listenOnly {
      connect()
    } else {
      stop("Checking audio…")
      pending = true
      joining = true
      startAudio(playbackOnly: listenOnly)
    }
  }
  func silence(_ skip: Bool) {
    if skip {
      if ProcessInfo.processInfo.systemUptime - lastPacket <= callerWindow { skipping = true }
    } else {
      // A muted packet can still be waiting on a missing predecessor.
      // Advance the receive queues before reopening the speaker. Ongoing
      // interruptions already do this when the audio session returns.
      if muted && connected && ready && !paused && !interrupted {
        link?.discardBufferedSpeech()
      }
      muted.toggle()
    }
    stopOutput()
  }
  func stop(_ message: String) {
    cancelHangupRetry()
    stopStandby()
    engineStop = nil
    parkedMic = nil
    watchEcho = nil
    unlockPending = false
    headset = HeadsetReturn()
    sceneRetry?.invalidate()
    sceneRetry = nil
    archive.finish()
    archive.stop()
    echoMic = false
    checkingLink = false
    excludeInterruptedSpeech = false
    interruptionState = .clear
    paused = false
    pauseReason = nil
    lastActivity = -.infinity
    lastVoiceUptime = -.infinity
    endTurn()
    rxStats.reset()
    joining = false
    writable = false
    caller = ""
    generation += 1
    settle?.invalidate()
    ready = false
    pending = false
    live = false
    connected = false
    cancel()
    let closing = link
    link = nil
    closing?.close()
    clearRecording()
    stopOutput()
    engine.stop()
    playing = false
    try? session.setActive(false, options: .notifyOthersOnDeactivation)
    mic = "Inactive"
    speaker = "Inactive"
    note = message
  }
  func retargetBrandMeister(_ code: String) -> Bool {
    guard connected, ready, foreground, !pending, !held, !paused, !interrupted,
      !checkingLink, station.dmr, station.profile == nil, let link,
      link.station.group == station.group, link.station.call == station.call,
      link.station.radioID == station.radioID, link.station.host == station.host,
      link.station.secret == station.secret, link.retargetBrandMeister(code)
    else { return false }
    listeningRevision = UUID()
    stopOutput()
    endTurn()
    rxStats.reset()
    meter.reset()
    lastActivity = -.infinity
    lastVoiceUptime = -.infinity
    caller = ""
    heard = []
    station.group = code
    if link.writable {
      note = "Listening"
    } else {
      pending = true
      live = false
      writable = false
      connected = false
      note = "Switching to TG " + code + "…"
    }
    return true
  }
  func connect() {
    guard ready, station.valid, !held, !pending, !connected else { return }
    beginLogin()
  }
  @Published private(set) var channelBusy = false
  private var busyExpiry: Timer?
  private func clearReceiveWait() {
    busyExpiry?.invalidate()
    busyExpiry = nil
    if channelBusy { channelBusy = false }
  }
  private func scheduleReceiveWait() {
    guard let wait = HomeRadioState.receiveWait(last: lastActivity, now: ProcessInfo.processInfo.systemUptime) else {
      clearReceiveWait()
      return
    }
    // Extend one common-mode timer instead of waking repeatedly during speech.
    if RadioDeadline.move(busyExpiry, after: wait) { return }
    busyExpiry = RadioDeadline.after(wait) { [weak self] in
      self?.busyExpiry = nil
      self?.scheduleReceiveWait()
    }
  }
  private func yieldPress(to incoming: RadioDeadline.Incoming) {
    guard held || cuePending else { return }
    guard RadioDeadline.yieldPress(to: incoming, held: held, cue: cuePending, sent: sent,
                                   yieldsOnAir: station.linearVoice || yieldsToReflector) else { return }
    if trackingButton { reportButton(.busy) }
    cancel()
    note = "Channel busy. Release and try again."
  }
  private func observeActivity(_ l: Link) {
    lastActivity = -.infinity
    l.activity = { [weak self, weak l] in
      guard let self, let l, self.link === l else { return }
      self.lastActivity = ProcessInfo.processInfo.systemUptime
      self.yieldPress(to: .carrier)
    }
  }
  // Only these reflector modes yield an existing transmission on activity.
  private var yieldsToReflector: Bool { station.nxdn || (station.m17 && !station.m17Echo) }
  #if targetEnvironment(simulator)
    var reflectorBusy: Bool { channelBusy && yieldsToReflector }
    func simulateReflectorPress(_ s: Station, on l: Link, cue: Bool) {
      station = s
      link = l
      observeActivity(l)
      held = true
      cuePending = cue
      if !cue { queue = [LiveFrame(Bytes(repeating: 0, count: 9))] }
    }
    var yieldedToReflector: Bool {
      reflectorBusy && !held && !cuePending && !draining && queue.isEmpty
    }
  #endif
  private func beginLogin() {
    guard link == nil, !connected, !held, station.valid, ready || (joining && paused) else {
      return
    }
    joining = false
    clearRecording()
    pending = true
    note =
      "Connecting to "
      + (station.linearVoice || station.nxdn || station.m17 || station.fusion || station.p25
        ? station.destination : station.host)
    let l = Link(
      station,
      monitorOwn: station.p25 && listenOnly && UserDefaults.standard.bool(forKey: "monitorP25"))
    link = l
    radioEvents.removeAll()
    event("Connecting")
    l.linkEvent = { [weak self, weak l] label in
      guard let self, let l, self.link === l else { return }
      self.event(label)
    }
    l.freshnessChanged = { [weak self, weak l] stale in
      guard let self, let l, self.link === l, self.connected else { return }
      self.checkingLink = stale
      if stale && self.cuePending {
        self.cancel()
        self.note = "Checking connection. Release and try again."
      }
    }
    let awaiting: (String, String?) -> Void = { [weak self, weak l] message, progress in
      guard let self, let l, self.link === l else { return }
      self.archive.finish()
      self.watchEcho = nil
      self.echoMic = false
      self.linkProgress = progress
      self.pending = true
      self.checkingLink = false
      self.live = false
      self.writable = false
      self.connected = false
      self.cancel()
      self.stopOutput()
      // Revoke an in-flight mic setup as well as an already running input.
      // Restoring a link never restores a press or a Parrot mic exception.
      if !self.receiveOnly && !self.interrupted && !self.paused {
        self.pauseAudio(preservingRoute: true)
        self.resumeAudio()
      }
      self.caller = ""
      self.endTurn()
      self.rxStats.reset()
      self.lastActivity = -.infinity
      self.lastVoiceUptime = -.infinity
      self.note = message
    }
    l.subscribing = { [weak self, weak l] in
      guard let self, let l, self.link === l else { return }
      self.event("Login accepted · Joining")
      self.linkProgress = "Joining"
      self.note = "Waiting for BrandMeister to confirm the destination…"
    }
    let echoStatus: (Bool) -> String = { $0 ? "Waiting for network…" : "Reconnecting to EchoLink…" }
    l.echoInterrupted = { offline in awaiting(echoStatus(offline), offline ? "Waiting for network" : "Reconnecting") }
    l.echoRecoveryPathChanged = { [weak self, weak l] offline in
      guard let self, let l, self.link === l, self.pending, !self.connected else { return }
      self.linkProgress = offline ? "Waiting for network" : "Reconnecting"
      self.note = echoStatus(offline)
    }
    l.switchingToProxy = { awaiting("Trying your EchoLink proxy…", nil) }
    l.waitingForNetwork = { awaiting("Waiting for network…", "Waiting for network") }
    l.recovering = { delay in
      awaiting("Reconnecting in \(delay) s…", "Reconnecting")
    }
    l.online = { [weak self, weak l] in
      guard let self, let l, self.link === l else { return }
      // While pending, freshness notifications can't update Home.
      // Carry the current block into the newly confirmed session.
      self.checkingLink = l.reportedStale
      self.listeningRevision = UUID()
      self.event("Online")
      self.connectionID = UUID()
      self.writable = l.writable
      self.pending = false
      self.connected = true
      self.finishStandbyRetry()
      self.resumeReturnedHeadset()
      let playback = self.listenOnly || !self.writable || !self.foreground || self.appInactive
      self.live = self.ready && !self.receiveOnly && !playback
      self.note = self.paused ? (self.pauseReason ?? "Audio paused. Tap Resume audio.") : "Listening"
      // Login can finish after the screen locks, before the first caller.
      // Apply the same verified route rules as an already-online session.
      if self.ready && self.receiveOnly != playback { self.reconcileSceneAudio() }
    }
    l.failed = { [weak self, weak l] reason in
      guard let self, let l, self.link === l else { return }
      self.event("Connection stopped")
      let issue = self.pending && !self.connected ? JoinIssue(attempted: l.station, reason: reason) : nil
      self.stop(reason)
      self.joinIssue = issue
    }
    l.p25Ended = { [weak self, weak l] in
      guard let self, let l, self.link === l else { return }
      self.rxStats.closeP25()
      // END can arrive after a rejected cycle already closed the decoder.
      self.endTurn(flushSpeaker: true)
    }
    l.turnEnded = { [weak self, weak l] in
      guard let self, let l, self.link === l else { return }
      if !self.watchPCM.isEmpty { self.finishWatch(true) }
      // Missing P25 controls invalidate the codec state, not the caller.
      // Only validated speech can move the deadline. A real END above,
      // a different caller, or expiry clears Skip and the live identity.
      if self.station.p25 {
        self.restartDecoder = true
        return
      }
      self.endTurn()
    }
    observeActivity(l)
    l.receive = { [weak self, weak l] b in
      guard let self, let l, self.link === l else { return }
      #if targetEnvironment(simulator)
        if self.interrupted { self.interruptedPackets += 1 }
      #endif
      // Headerless speech can arrive between the cue and the first packet.
      // M17 signals non-final frames separately. A late final frame alone
      // must not take the channel. Neither should a synthesized gap.
      if self.held || self.cuePending {
        let speech = !b.isEmpty && !l.repairedAudio && !self.station.m17
        self.yieldPress(to: speech ? .speech : .gap)
      }
      guard self.connected, !self.held else { return }
      let identity = l.terminal.caller ?? "Unknown"
      let now = ProcessInfo.processInfo.systemUptime
      let arrived = self.station.p25 && l.p25Arrival.isFinite ? l.p25Arrival : now
      let elapsed = arrived - self.lastPacket
      let expired = self.station.p25 ? elapsed >= self.callerWindow : elapsed > self.callerWindow
      if expired || identity != self.caller {
        self.endTurn()
        self.startNewReading = true
      } else if self.station.p25 && elapsed >= 0.65 {
        // A slow unverified prefix can bridge the normal decoder timeout.
        self.restartDecoder = true
      }
      self.lastPacket = arrived
      self.lastActivity = now
      // Keep timing during a phone call but never record, play or publish
      // the interrupted packets, even when a route is still being restored.
      guard self.ready else { return }
      guard self.engine.isRunning, self.path == self.signature else {
        self.routeLost()
        return
      }
      // A short transmission can end while RadioID is still resolving.
      // Retain a separate freshness timestamp independent of the jitter buffer.
      if self.liveCaller != identity { self.callerRun &+= 1 }
      let newSpeaker = self.liveCaller != identity
      self.incomingSpeaker(identity, arrivedAt: self.station.p25 ? arrived : nil)
      self.lastHeardAt = now
      if self.station.p25 { self.rxStats.beginP25(identity, at: arrived) }
      if self.startNewReading {
        self.meter.reset()
        if !self.station.p25 { self.rxStats.reset() }
        self.startNewReading = false
      }
      // Caller history and the busy-channel guard still follow silent packets.
      if newSpeaker || self.caller != identity {
        if self.caller != identity { self.caller = identity }
        if !self.station.usesIAX && !self.station.parrot && !self.station.m17Echo
          && !self.ownCaller
        {
          self.rememberCaller(identity)
        }
      }
      // Count media duration even when decoding is bypassed. Only decoded,
      // original frames contribute to the observed power and meter.
      let echo = self.station.echoTarget != nil
      let width = Codec.liveWidth(
        linear: self.station.linearVoice, m17: self.station.m17, p25: self.station.p25)
      let receivedBytes = b.count
      func account(_ frames: [[Int16]]) -> Float? {
        self.rxStats.add(
          bytes: receivedBytes, width: width, m17: self.station.m17, echo: echo,
          repaired: l.repairedAudio, now: now, decoded: frames, repairs: l.iaxRepairs,
          unit: self.station.receiveUnit)
      }
      let audible = !self.muted && !self.skipping
      guard audible || self.meter.visible || self.archive.enabled else {
        _ = account([])
        // Stateful decoders must start fresh after any bypassed frames.
        self.restartDecoder = true
        return
      }
      if self.restartDecoder {
        self.restartDecoder = false
        self.codec = Codec(
          self.station.halfRate, p25: self.station.p25, m17: self.station.m17,
          linear: self.station.linearVoice)
        self.needsPrime = true
      }
      if audible {
        self.lastVoiceUptime = now
        // Recover output before priming so the current packet starts a
        // fresh buffer. Leave the radio session and decoder untouched.
        let playbackNow = LiveQueue.now
        if self.watchReply == nil && self.liveQueue.stalled(at: playbackNow) {
          self.stopOutput(preservingLevel: true)
          self.rxStats.resetOutputQueue()
        }
        if self.needsPrime {
          self.needsPrime = false
          // Queue recovery discards delayed audio, but the caller and
          // decoder are unchanged. Keep even a disabled leveler disabled.
          if self.needsLevel {
            self.leveling = self.levelIncoming ? ReceiveLevel(lighterM17: self.codec.light) : nil
            self.needsLevel = false
          }
          self.radioPlayback = RadioPlayback()
          // EchoLink needs 80 ms for the lost packet plus 80 ms of reorder time and 20 ms margin.
          // Each caller gets fresh leveling. Speech still waiting to play
          // already covers part or all of the next call's jitter allowance.
          let target =
            self.station.echoTarget != nil
            ? 1440
            : self.station.fusion
              ? 1120
              : (self.station.linearVoice || self.station.nxdn || self.station.p25
                || self.station.m17
                ? 960 : 640)
          let (prime, ahead) = self.liveQueue.startup(
            target: target, at: playbackNow, age: self.watchReply == nil ? l.packetAge : 0)
          if self.watchReply == nil { self.rxStats.beginOutput(buffer: target, at: now, ahead: ahead, padding: prime) }
          if prime > 0 { self.play([Float](repeating: 0, count: prime), priming: true) }
        }
      }
      let concealed = b.isEmpty || l.repairedAudio
      let gap = echo && b.isEmpty
      let soften = self.station.m17 && b.count == 8
      var mask: UInt8 = self.station.m17 ? M17.voiceMask(b) : 0
      let b = gap ? Bytes(repeating: 0, count: 1280) : b
      guard b.count % width == 0, !b.isEmpty || self.station.p25 || self.station.m17 || width == 9
      else { return }
      let frames =
        self.station.m17
        ? self.codec.decodeM17(b)
        : stride(from: 0, to: max(b.count, 1), by: width).map { i in
          self.codec.decodePCM(b.isEmpty ? [] : Array(b[i..<i + width]))
        }
      #if targetEnvironment(simulator)
        self.decodedBlocks += frames.count
      #endif
      let peak = account(self.statsEnabled || self.meter.visible ? frames : [])
      if self.station.parrot {
        l.parrotReport?.count("decoded")
        if frames.contains(where: { $0.contains(where: { $0 > 200 || $0 < -200 }) }) {
          l.parrotReport?.count("speechLevel")
        }
        if !audible { l.parrotReport?.count("suppressed") }
      }
      if let peak, self.meter.visible { self.meter.sample(peak) }
      // The entire packet has arrived. Keep DSP and metering at 20 ms,
      // but submit its samples together without waiting for another packet.
      var packet = [Float]()
      if audible && frames.count > 1 { packet.reserveCapacity(frames.count * 160) }
      if self.archive.enabled {
        self.archive.capture(
          frames, self.ownCaller ? self.station.call : identity, self.station.destination,
          source: self.station.linearVoice ? .decoded :
            .radio(missing: concealed, multiBlock: self.station.framesPerPacket > 1),
          quietInterval: self.station.p25 ? ReceiveStats.p25Window : 0.8)
      }
      // Preserve the network frames only for a pending private Watch reply.
      // Gaps or incomplete clips fall back to the iPhone's repaired PCM.
      if audible, self.watchReply != nil, self.station.parrot, l.station.parrot,
        width == 9, !concealed, b.count == 27, self.watchPCM.count < 57600,
        self.watchFrames.count * 320 == self.watchPCM.count * 9 {
        if self.watchFrames.isEmpty { self.levelWatchReplay = self.leveling != nil }
        self.watchFrames.append(contentsOf: b)
      }
      for original in frames {
        if audible {
          var pcm = original
          if soften { rx_soften_m17(&pcm) }
          if echo || !self.station.linearVoice {
            pcm = self.radioPlayback.render(
              pcm, missing: concealed, multiBlock: echo || self.station.framesPerPacket > 1)
          }
          if self.station.p25 && self.leveling == nil { self.codec.filterP25(&pcm, enabled: self.p25Noise) }
          // Keep the next 20 ms voicing hint for a post-loss M17 onset.
          let leveled = self.leveling?.playback(&pcm, mask: mask, concealed: concealed,
            highM17: self.station.m17 && b.count == 16, repairs: l.iaxRepairs,
            p25Codec: self.station.p25 ? self.codec : nil, p25Noise: self.p25Noise,
            dStar: !self.station.linearVoice && !self.station.halfRate && !self.station.m17 && !self.station.p25,
            target: self.playbackTarget)
          mask >>= 2
          let block = leveled ?? pcm.map { Float($0) / 32768 }
          if self.statsEnabled && self.watchReply == nil {
            self.rxStats.comparePlayback(original, block, enabled: leveled != nil,
                                         concealed: concealed, repairs: l.iaxRepairs)
          }
          if self.watchReply != nil && self.station.parrot && l.station.parrot {
            if self.watchPCM.count < 57600 {
              let samples = block.map { Int16(min(1, max(-1, $0)) * 32767) }
              samples.withUnsafeBytes { self.watchPCM.append(contentsOf: $0) }
            }
            if !RadioDeadline.move(self.watchQuiet, after: 0.8) {
              self.watchQuiet = RadioDeadline.after(0.8) { [weak self] in self?.finishWatch(true) }
            }
          } else if frames.count == 1 { self.play(block) } else { packet.append(contentsOf: block) }
        }
      }
      if !packet.isEmpty { self.play(packet) }
    }
    l.start()
  }
  private func clearRecording() {
    comparisonTask?.cancel()
    comparisonTask = nil
    comparison = nil
    comparisonPCM = []
    filteredMode = nil
    filteredReference = nil
    if originalPlayer.engine != nil { originalPlayer.stop() }
    original = []
    filtered = []
    processed = []
    recordedMode = nil
  }
  func micMeasurement(_ eq: VoiceEQ) -> VoiceChain.Result {
    VoiceChain.measure(comparisonPCM, input: lastPeaks?.input ?? 0, eq: eq)
  }

  func compare(_ choice: VoiceComparison, lighter: Bool? = nil, eq: VoiceEQ = .load(),
               trialGain: Int? = nil) {
    guard ready, foreground, !connected, !pending, !held, link == nil,
          recordedMode != nil, !comparisonPCM.isEmpty else { return }
    guard let mode = choice.mode else {
      if choice == .filtered {
        let target = filteredMode ?? TransmitGain.mode(station)
        let db = trialGain ?? target.db
        let protect = trialGain != nil || (UserDefaults.standard.object(forKey: "calibratedGain") as? Int) == db
        var chain = VoiceChain(eq, protect: protect)
        filtered = chain.apply(comparisonPCM, scale: TransmitGain.scale(db)).map { Float($0) / 32768 }
        filteredReference = target.rawValue + " · " + String(db) + " dB gain"
      }
      replay(choice == .original ? .original : .filtered)
      return
    }
    comparisonTask?.cancel()
    serial += 1
    let s = serial, g = generation, pcm = comparisonPCM, db = trialGain ?? mode.db
    let protect = trialGain != nil || (UserDefaults.standard.object(forKey: "calibratedGain") as? Int) == db
    stopOutput()
    originalPlayer.stop()
    playing = true
    comparison = choice
    note = "Preparing " + choice.rawValue + "…"
    comparisonTask = Task.detached(priority: .userInitiated) { [weak self] in
      let audio = choice.pair(pcm, db: db, lighter: lighter, eq: eq, protect: protect)
      if Task.isCancelled { return }
      await MainActor.run { [weak self] in
        guard let self, self.serial == s, self.generation == g, self.ready,
              !self.held, !self.connected, self.link == nil, !self.pending else { return }
        self.comparisonTask = nil
        guard let audio else {
          self.playing = false
          self.comparison = nil
          self.note = "Couldn’t play " + choice.rawValue + ". Try another mode."
          return
        }
        self.note = choice.rawValue + " · " + String(db) + " dB gain"
        self.filtered = audio.filtered
        self.filteredMode = mode
        self.filteredReference = self.note
        self.playComparison(audio.decoded, raw: false)
      }
    }
  }
  enum VoiceStage { case original, filtered, radio }
  func replay(_ stage: VoiceStage) {
    guard ready, !connected, !pending, !held, recordedMode != nil else { return }
    comparisonTask?.cancel()
    comparisonTask = nil
    comparison = stage == .original ? .original : stage == .filtered ? .filtered : nil
    serial += 1
    stopOutput()
    originalPlayer.stop()
    let raw = stage == .original
    let sound: [Float]
    switch stage {
    case .original:
      sound = original
      note = "Original mic · " + String(Int(nativeFormat.sampleRate)) + " Hz"
    case .filtered:
      sound = filtered
      note = filteredReference.map { "Filtered · " + $0 } ?? "Filtered mic · Before encoding"
    case .radio:
      sound = processed
      note = "Radio playback · After decoding"
    }
    playComparison(sound, raw: raw)
  }
  private func playComparison(_ sound: [Float], raw: Bool) {
    play(sound, raw: raw)
    playing = true
    let s = serial
    let g = generation
    let duration = Double(sound.count) / (raw ? nativeFormat.sampleRate : 8000)
    DispatchQueue.main.asyncAfter(deadline: .now() + duration + 0.25) { [weak self] in
      guard let self, self.serial == s, self.generation == g, !self.connected, !self.pending else {
        return
      }
      self.playing = false
      self.comparison = nil
      self.note = "Ready for another voice check."
    }
  }
  #if targetEnvironment(simulator)
    private var decodedBlocks = 0
    private(set) var interruptedPackets = 0
    private(set) var playedSizes = [Int]()
    private(set) var playedSamples = Data()
    private(set) var backgroundSpeech = [String: Int]()
    private(set) var backgroundFrames = 0
    private(set) var foregroundFrames = 0
  #endif
  private var liveQueue = LiveQueue()
  private func stopOutput(preservingLevel: Bool = false) {
    _ = codec.finishP25()
    needsPrime = true
    if !preservingLevel { needsLevel = true }
    radioPlayback = RadioPlayback()
    liveQueue.reset()
    if player.engine != nil { player.stop() }
  }

  private func play(_ pcm: [Float], raw: Bool = false, priming: Bool = false) {
    let player = raw ? originalPlayer : self.player
    let format = raw ? nativeFormat : self.format
    guard !pcm.isEmpty else { return }
    guard engine.isRunning, path == signature,
      let buf = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(pcm.count))
    else { return }
    buf.frameLength = buf.frameCapacity
    pcm.withUnsafeBufferPointer {
      buf.floatChannelData![0].update(from: $0.baseAddress!, count: pcm.count)
    }
    if connected && !raw {
      let overflow = liveQueue.wouldOverflow(pcm.count)
      if overflow { stopOutput(preservingLevel: true) }
      if !priming {
        rxStats.submitted(pcm.count, at: ProcessInfo.processInfo.systemUptime, overflow: overflow)
      }
      let mark = liveQueue.append(pcm.count)
      let report = station.parrot && !priming ? link?.parrotReport : nil
      #if targetEnvironment(simulator)
        let probe = CommandLine.arguments.contains("-sceneTest") || CommandLine.arguments.contains("-phoneEcho")
          || CommandLine.arguments.contains("-tidDrop")
        let trackCaller = CommandLine.arguments.contains("-lockedReply")
          || CommandLine.arguments.contains("-tidDrop") || CommandLine.arguments.contains("-sceneTGIF")
        let fixtureCaller = trackCaller && !foreground
          && !priming && pcm.contains(where: { $0 != 0 }) ? caller : nil
        let blocks = priming && CommandLine.arguments.contains("-phoneEcho") ? 0 : pcm.count / 160
        if CommandLine.arguments.contains("-rapidClips") { playedSizes.append(pcm.count) }
        if probe && !foreground {
          playedSizes.append(pcm.count)
          playedSamples.append(pcm.withUnsafeBytes { Data($0) })
        }
        let completion: AVAudioPlayerNodeCompletionCallbackType =
          probe ? .dataPlayedBack : .dataConsumed
      #else
        let probe = false
        let completion: AVAudioPlayerNodeCompletionCallbackType = .dataConsumed
      #endif
      if mark != nil || probe || report != nil {
        player.scheduleBuffer(buf, completionCallbackType: report == nil ? completion : .dataPlayedBack) { [weak self] _ in
          // Main may be blocked during a route change or device sleep.
          // Account for when the player advanced, not when Main caught up.
          let completedAt = LiveQueue.now
          DispatchQueue.main.async {
            guard let self else { return }
            if let mark { self.liveQueue.complete(mark, at: completedAt) }
            report?.count("speakerCallback")
            #if targetEnvironment(simulator)
              if probe && self.connected && self.ready {
                if self.foreground {
                  self.foregroundFrames += blocks
                } else {
                  self.backgroundFrames += blocks
                  if let fixtureCaller { self.backgroundSpeech[fixtureCaller, default: 0] += blocks }
                }
              }
            #endif
          }
        }
      } else {
        player.scheduleBuffer(buf)
      }
    } else {
      player.scheduleBuffer(buf)
    }
    if !player.isPlaying { player.play() }
    if station.parrot && !priming { link?.parrotReport?.count(player.isPlaying ? "speakerQueued" : "speakerStopped") }
  }
  // The remote carrier can clear without causing a SwiftUI render.
  // Never latch that transient state into UIButton.isEnabled.
  var controlEnabled: Bool {
    foreground && !appInactive && !receiveOnly && ready && !pending
      && (!connected || (live && writable && !muted && (held || !checkingLink)))
  }
  var permitted: Bool { controlEnabled && (link?.canKey ?? !connected) }
  private var watchReply: ((Data) -> Void)?
  private var watchPCM = Data()
  @Published var p25Noise = (UserDefaults.standard.object(forKey: "p25Noise") as? Bool ?? true) {
    didSet { UserDefaults.standard.set(p25Noise, forKey: "p25Noise") }
  }
  private var playbackTarget: Int {
    guard watchReply == nil else { return 0 }
    let db = UserDefaults.standard.integer(forKey: "targetPeak")
    return (-24 ... -6).contains(db) ? db : 0
  }
  var levelIncoming: Bool { UserDefaults.standard.object(forKey: "levelReceived") as? Bool ?? true }
  private(set) var levelWatchReplay = false
  private var watchFrames = Data()
  var watchReplay: String? { canReplayWatch ? watchEcho?.action : nil }
  func fetchWatchAudio(_ action: String, offset: UInt8) -> Data {
    guard let echo = watchEcho, echo.action == action, echo.connection == connectionID,
      connected, station.parrot, !muted, !paused, !interrupted,
      ProcessInfo.processInfo.systemUptime < echo.expires else { return Data() }
    let final = echo.data != WristEcho.pending
    let part = WristPlayout.part(final ? echo.data : watchPCM, packed: final ? echo.packed : watchFrames,
                                 offset: offset, final: final)
    if part.count > 4 { link?.parrotReport?.count(final ? "watchRead" : "earlyRead") }
    return part
  }
  func fetchPackedEcho(_ action: String) -> Data {
    guard let echo = watchEcho, echo.action == action, echo.connection == connectionID,
          connected, station.parrot, ProcessInfo.processInfo.systemUptime < echo.expires else { return Data() }
    if echo.data == WristEcho.pending { return WristEcho.pending }
    guard !echo.packed.isEmpty, echo.packed.count * 320 == echo.data.count * 9 else { return Data() }
    link?.parrotReport?.count("watchRead")
    return echo.packed
  }
  @Published private(set) var watchStatus: String?
  private var watchEcho: (action: String, connection: UUID, expires: Double, data: Data, packed: Data)? {
    didSet {
      if let watchEcho {
        watchStatus = watchEcho.data == WristEcho.pending ? "Waiting for Parrot…" : "Echo ready for Watch"
      } else if watchStatus != nil { watchStatus = nil }
    }
  }
  func watchPlayback(_ token: String, _ status: WristReturn.Status) {
    guard let echo = watchEcho, token == echo.action, echo.connection == connectionID,
      ProcessInfo.processInfo.systemUptime < echo.expires, connected, station.parrot else { return }
    let cached = echo.data != WristEcho.pending
    switch status {
    case .received where cached: watchStatus = "Echo reached Watch"
    case .playing where cached || !watchPCM.isEmpty: watchStatus = "Playing on Watch"
    case .finished where cached: watchStatus = "Watch playback finished"
    case .failed: watchStatus = "Watch playback unavailable"
    case .inactive: watchStatus = "Raise your wrist to check the echo"
    default: return
    }
    link?.parrotReport?.count("watch_" + String(describing: status))
  }
  var canReplayWatch: Bool {
    guard let echo = watchEcho, echo.data != WristEcho.pending, echo.connection == connectionID,
      connected, station.parrot, !held, !draining, !muted, !paused, !interrupted, ready,
      !skipping, !playing, archive.playing == nil else { return false }
    return ProcessInfo.processInfo.systemUptime < echo.expires
  }
  func replayWatch() {
    guard canReplayWatch, foreground, homeVisible, !appInactive, path == signature,
      engine.isRunning, let data = watchEcho?.data else { return }
    let audio = data.withUnsafeBytes { bytes in
      stride(from: 0, to: bytes.count, by: 2).map {
        Float(Int16(littleEndian: bytes.loadUnaligned(fromByteOffset: $0, as: Int16.self))) / 32768
      }
    }
    stopOutput()
    link?.parrotReport?.count("localReplay")
    play(audio)
  }
  func fetchWatchEcho(_ action: String) -> Data {
    guard let echo = watchEcho, echo.action == action, echo.connection == connectionID,
      connected, station.parrot, ProcessInfo.processInfo.systemUptime < echo.expires
    else { return Data() }
    link?.parrotReport?.count(echo.data == WristEcho.pending ? "watchPoll" : "watchRead")
    return echo.data
  }
  func submitWatchEcho(_ request: WristParrot) -> Data {
    let action = request.action
    let started = watchParrot(request) { [weak self] data in
      guard !data.isEmpty, self?.watchEcho?.action == action else { return }
      self?.cacheEcho(action, data)
    }
    guard started else { return Data() }
    cacheEcho(action, WristEcho.pending)
    return WristEcho.pending
  }
  private func cacheEcho(_ action: String, _ data: Data) {
    let expiry = ProcessInfo.processInfo.systemUptime + 30
    watchEcho = (action, connectionID, expiry, data, data == WristEcho.pending ? Data() : watchFrames)
    DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self] in
      if self?.watchEcho?.expires == expiry { self?.watchEcho = nil }
    }
  }
  private var watchTimeout: Timer?
  private var watchQuiet: Timer?
  private var watchFeed: Timer?
  private var watchInput = Data()
  private var streamingWatch = false

  func watchSlice(_ part: WristSlice) -> Bool {
    if part.index == 0 {
      let action = part.action
      guard beginWatch(action, streamed: true, input: part.pcm, reply: { [weak self] data in
        guard !data.isEmpty, self?.watchEcho?.action == action else { return }
        self?.cacheEcho(action, data)
      }) else { return false }
      cacheEcho(action, WristEcho.pending)
      return true
    }
    guard streamingWatch, watchEcho?.action == part.action, owner == .watch, held,
      watchFeed != nil, station.parrot, link?.station.parrot == true else { return false }
    if part.index == WristSlice.stop { watchLost("watchStop"); return true }
    guard Int(part.index) * WristSlice.width == watchInput.count else {
      link?.parrotReport?.count("sliceOrder")
      return false
    }
    link?.parrotReport?.count("sliceAdded")
    watchInput.append(part.pcm)
    return true
  }
  func watchLost(_ reason: String = "watchLinkLost") {
    if station.parrot { listeningRevision = UUID() }
    if owner == .watch && held {
      // Stop sending immediately. A paused wrist can still collect the part
      // already sent to 9990. Never restart the feed when it wakes.
      let partial = sent > 0 && watchEcho != nil && watchReply != nil && station.parrot
      watchFeed?.invalidate()
      watchFeed = nil
      link?.parrotReport?.count("watchLost")
      link?.parrotReport?.count(reason)
      cancel(keepPartialEcho: partial)
      note = partial ? "Watch paused. Listening for a partial echo." : "Watch disconnected. Test stopped."
    }
  }
  var canWatchParrot: Bool {
    homeVisible && station.parrot && link?.station.parrot == true && connected && live && !listenOnly
      && listeningAction != nil && !muted && foreground && !appInactive && !skipping
  }
  private func finishWatch(_ success: Bool) {
    watchTimeout?.invalidate()
    watchQuiet?.invalidate()
    watchFeed?.invalidate()
    watchTimeout = nil
    watchQuiet = nil
    watchFeed = nil
    streamingWatch = false
    watchInput = Data()
    let callback = watchReply
    watchReply = nil
    let sound = watchPCM
    watchPCM = Data()
    if callback != nil && !success { watchEcho = nil }
    if callback != nil { link?.parrotReport?.count(success ? "watchReply" : "watchFailed") }
    callback?(success ? sound : Data())
    watchFrames = Data()
  }
  @discardableResult
  func watchParrot(_ request: WristParrot, reply: @escaping (Data) -> Void) -> Bool {
    guard (-1...3).contains(Date().timeIntervalSince(request.date)),
      (44800...49600).contains(request.pcm.count), request.pcm.count.isMultiple(of: 2)
    else { reply(Data()); return false }
    return beginWatch(request.action, streamed: false, input: request.pcm, reply: reply)
  }
  private func beginWatch(_ action: String, streamed: Bool, input: Data, reply: @escaping (Data) -> Void) -> Bool {
    guard canWatchParrot, homeVisible, watchReply == nil, !playing, archive.playing == nil,
      action == listeningAction else { reply(Data()); return false }
    down(watch: true)
    guard held, owner == .watch else { reply(Data()); return false }
    watchReply = reply
    // Allow four seconds for the paced send, then the full REWIND return window.
    watchTimeout = RadioDeadline.after(29) { [weak self] in
      guard let self else { return }
      if self.owner == .watch { self.cancel() }
      self.finishWatch(false)
    }
    streamingWatch = streamed
    watchInput = input
    let total = streamed ? WristSlice.width * 5 : input.count
    let began = ProcessInfo.processInfo.systemUptime
    var offset = 0
    let feed = Timer(timeInterval: 0.06, repeats: true) { [weak self] timer in
      guard let self, self.watchFeed === timer else { timer.invalidate(); return }
      let now = ProcessInfo.processInfo.systemUptime
      guard self.held, self.owner == .watch, self.connected, self.foreground, self.homeVisible,
        self.link?.station.parrot == true, self.station.parrot, self.live, !self.listenOnly,
        !self.appInactive, !self.muted, now - began < (streamed ? 4.5 : 4) else { self.cancel(); return }
      // A single 600 ms slice is vulnerable to a late second delivery.
      // Reserve two before the first radio packet. Never pause or restart
      // a transmission in progress, and bound the initial wait.
      if streamed && offset == 0 {
        if now - began >= 1.25 { self.watchLost("sliceTimeout"); return }
        if self.watchInput.count < WristSlice.width * 2 { return }
      }
      let end = min(total, offset + 960)
      // Never fill a stalled Watch link with silence or re-key on late data.
      guard end <= self.watchInput.count else { self.watchLost("sliceUnderrun"); return }
      let samples = self.watchInput[offset..<end].withUnsafeBytes { raw in
        raw.bindMemory(to: Int16.self).map { Float($0) / 32768 }
      }
      self.process(samples, arrived: now)
      offset = end
      if end == total && self.held {
        self.watchInput = Data()
        self.streamingWatch = false
        timer.invalidate()
        self.watchFeed = nil
        self.up()
      }
    }
    watchFeed = feed
    if streamed { feed.fireDate = Date(timeIntervalSinceNow: 0.60) }
    RunLoop.main.add(feed, forMode: .common)
    return true
  }
  #if targetEnvironment(simulator)
    @MainActor func interruptParrotFixture() async {
      guard let link, link.station.host == "127.0.0.1", link.station.parrot,
        CommandLine.arguments.contains("-syntheticInput") else { preconditionFailure() }
      let previous = connectionID
      let decoded = decodedBlocks
      link.transportLost(routeChanged: true)
      precondition(!connected && !held && !live && !echoMic && watchReply == nil && watchPCM.isEmpty)
      precondition(watchEcho == nil && link.parrotReport == nil)
      for _ in 0..<120 where !connected { try? await Task.sleep(for: .milliseconds(50)) }
      precondition(connected && connectionID != previous && !canWatchParrot && !held && !live)
      try? await Task.sleep(for: .milliseconds(600))
      precondition(decoded == decodedBlocks && link.terminal.caller == nil && !held)
    }
    private var simulatingPhoneEcho: Bool {
      CommandLine.arguments.contains("-phoneEcho") && CommandLine.arguments.contains("-syntheticInput")
        && station.parrot && station.host == "127.0.0.1" && link?.station.host == "127.0.0.1"
    }
    @MainActor func phoneEchoFixture(_ pcm: [Int16]) async {
      precondition(simulatingPhoneEcho && pcm.count == 24000)
      down()
      precondition(held && owner == .screen && !capturing)
      let start = ProcessInfo.processInfo.systemUptime
      for offset in stride(from: 0, to: pcm.count, by: 160) {
        let due = start + Double(offset + 160) / 8000
        let wait = due - ProcessInfo.processInfo.systemUptime
        if wait > 0 { try? await Task.sleep(for: .seconds(wait)) }
        precondition(held && simulatingPhoneEcho)
        process(pcm[offset..<(offset+160)].map { Float($0) / 32768 }, arrived: ProcessInfo.processInfo.systemUptime)
      }
      up()
      precondition(lastTiming?.complete == true && lastTiming?.online == true && lastTiming?.firstPacket != nil)
    }
  #endif
  private func down(watch: Bool = false, buttonPress: Bool = false,
                    pressed: Double = ProcessInfo.processInfo.systemUptime) {
    #if targetEnvironment(simulator)
      if !watch && CommandLine.arguments.contains("-syntheticInput") && !simulatingPhoneEcho { return }
    #endif
    link?.checkOnWake()
    guard canPress(button: buttonPress), !held else { return }
    let clear = link?.checkEchoPress() ?? true
    guard canPress(button: buttonPress), !held else { return }
    guard clear, link?.canKey ?? !connected else {
      if trackingButton { reportButton(.busy) }
      note = "Channel unavailable. Release and try again."
      return
    }
    guard engine.isRunning, path == signature else {
      routeLost()
      return
    }
    if let reason = HomeRadioState.pressBlock(last: lastActivity, pressed: pressed,
                                              now: ProcessInfo.processInfo.systemUptime) {
      if trackingButton { reportButton(.busy) }
      note = reason
      return
    }
    #if targetEnvironment(simulator)
      if testingButton && !testingLockedStream {
        held = true
        return
      }
    #endif
    finishWatch(false)
    watchEcho = nil
    if station.parrot { link?.parrotReport = ParrotReport(watch: watch) }
    stopOutput()
    playing = false
    archive.finish()
    archive.stop()
    codec = Codec(
      station.halfRate, p25: station.p25, m17: station.m17,
      linear: station.linearVoice && connected,
      iaxPreview: station.usesIAX && !connected,
      echoPreview: station.echoTarget != nil && !connected)
    sent = 0
    nextBurst = 0
    serial += 1
    let s = serial
    clip = []
    queue = []
    lastSentSince = nil
    partialSince = nil
    samples = []
    clearRecording()
    #if targetEnvironment(simulator)
      let synthetic = watch || simulatingPhoneEcho
    #else
      let synthetic = watch
    #endif
    let tone: TalkPermit = accessory.usesOwnTone(buttonPress: buttonPress)
      ? .none : TalkPermit.selected(headset: outputRoute == .headset)
    pressTiming = watch ? nil : PressTiming(
      start: pressed, mode: TransmitGain.mode(station).rawValue,
      headset: outputRoute == .headset, online: connected, tone: synthetic ? .none : tone)
    if synthetic {
      owner = watch ? .watch : .screen
      processor = Speech(rate: 8000)
      micChain = VoiceChain()
      transmitScale = TransmitGain.scale(TransmitGain.mode(station).db)
      meter.reset()
      talkClock = TalkClock(online: true, echo: true)
      held = true
      note = watch ? "Preparing Watch test…" : "Mic ready"
      armPressDeadline()
      return
    }
    if trackingButton && station.parrot {
      link?.parrotReport?.count(tone == .none ? "lockedNoCue" : "lockedCue")
    }
    if tone == .none {
      beginCapture(s)
    } else {
      playPermit(tone, press: s)
    }
  }

  // Schedule on the verified output only. No tap, encoder input or network
  // audio is started until the speaker finishes and this press is rechecked.
  private func playPermit(_ tone: TalkPermit, press: Int) {
    var pcm = tone.samples(headset: outputRoute == .headset)
    #if targetEnvironment(simulator)
      if testingLockedStream || CommandLine.arguments.contains("-permitCheck") {
        pcm = Array(repeating: 0, count: pcm.count)
      }
    #endif
    guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(pcm.count))
    else {
      note = "Tone unavailable. Release and try again."
      return
    }
    buffer.frameLength = buffer.frameCapacity
    pcm.withUnsafeBufferPointer {
      buffer.floatChannelData![0].update(from: $0.baseAddress!, count: pcm.count)
    }
    // Clear the receive peak before Home switches to the mic meter.
    meter.reset()
    cuePending = true
    held = true
    note = "Wait for the tone…"
    cueTimeout = RadioDeadline.after(1.2) { [weak self] in
      guard let self, self.cuePending, self.serial == press else { return }
      if self.trackingButton { self.reportButton(.tone) }
      self.cancel()
      self.note = "Tone interrupted. Release and try again."
    }
    player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
      DispatchQueue.main.async { self?.permitFinished(press) }
    }
    pressTiming?.requested = ProcessInfo.processInfo.systemUptime
    player.play()
  }

  private func permitFinished(_ press: Int) {
    guard serial == press, cuePending, held else { return }
    link?.checkFreshness()
    let clear = link?.checkEchoPress() ?? true
    guard serial == press, cuePending, held else { return }
    guard clear, pressStillValid(), engine.isRunning, canPress(button: buttonOwnsPress),
      link?.canKey ?? !connected, !paused, !interrupted, !draining else {
      if held {
        if trackingButton { reportButton(.busy) }
        cancel()
        note = "Audio or channel unavailable. Release and try again."
      }
      return
    }
    pressTiming?.finished = ProcessInfo.processInfo.systemUptime
    cuePending = false
    cueTimeout?.invalidate()
    cueTimeout = nil
    beginCapture(press)
  }

  private func beginCapture(_ s: Int) {
    if trackingButton && station.parrot { link?.parrotReport?.count("captureRequested") }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-permitCheck") {
        precondition(!connected && link == nil && !capturing && !cuePending && queue.isEmpty)
        held = true
        simulatedStarts += 1
        return
      }
    #endif
    #if targetEnvironment(simulator)
      if testingLockedStream {
        precondition(station.host == "127.0.0.1" && lockedButtonReady && held && buttonOwnsPress)
        processor = Speech(rate: 8000)
        transmitScale = TransmitGain.scale(-12)
        currentPeaks = TransmitPeaks(mode: TransmitGain.mode(station), gain: -12, online: true)
        talkClock = TalkClock(online: true, echo: station.echoTest)
        armPressDeadline()
        return
      }
    #endif
    if trackingButton && !inputPrepared {
      reportButton(.mic)
      cancel()
      return
    }
    let input = connected ? (standbyInput ?? AVAudioEngine()) : engine
    let node = input.inputNode
    let f = node.outputFormat(forBus: 0)
    guard f.sampleRate >= 8000, f.channelCount > 0 else {
      if trackingButton { reportButton(.mic) }
      cancel()
      audioUnavailable("Input unavailable.")
      return
    }
    processor = Speech(
      rate: f.sampleRate,
      cleanup: UserDefaults.standard.object(forKey: "micCleanup") as? Bool ?? false)
    let mode = TransmitGain.mode(station)
    let gain = mode.db
    micChain = VoiceChain(.load(), protect: UserDefaults.standard.object(forKey: "calibratedGain") as? Int == gain)
    transmitScale = TransmitGain.scale(gain)
    currentPeaks = TransmitPeaks(mode: mode, gain: gain, online: connected)
    meter.reset()
    talkClock = TalkClock(online: connected, echo: station.echoTest)
    rxStats.closeP25()
    held = true
    note = connected ? "Mic ready • Speak now" : "Recording locally • 30 s limit"
    node.installTap(onBus: 0, bufferSize: AVAudioFrameCount(f.sampleRate * 0.02), format: f) {
      [weak self] b, time in
      guard let p = b.floatChannelData?[0] else { return }
      let captured = ContinuousClock.now
      let host = mach_absolute_time()
      let firstSample = time.isHostTimeValid ? time.hostTime : nil
      let position = time.isSampleTimeValid ? time.sampleTime : nil
      let sampleRate = b.format.sampleRate
      let arrived = ProcessInfo.processInfo.systemUptime
      let data = Array(UnsafeBufferPointer(start: p, count: Int(b.frameLength)))
      DispatchQueue.main.async {
        guard let self, self.held, self.serial == s else { return }
        self.processTap(data, arrived: arrived, captured: captured, host: host,
          firstSample: firstSample, position: position, sampleRate: sampleRate)
      }
    }
    capturing = true
    if connected {
      captureEngine = input
      do {
        if input !== standbyInput { try input.start() }
        if trackingButton && station.parrot { link?.parrotReport?.count("engineStarted") }
      } catch {
        if trackingButton && station.parrot {
          link?.parrotReport?.count("micStartError_\((error as NSError).code)")
        }
        if trackingButton { reportButton(.mic) }
        cancel()
        if !foreground { event("Background mic could not start") }
        note = "Microphone unavailable. Release and try again."
        return
      }
      guard engine.isRunning, path == signature else {
        cancel()
        routeLost()
        return
      }
    }
    armPressDeadline()
  }

  // Share one timer between the duration limit and mic continuity. Sample
  // callbacks advance the input deadline without resetting a timer per tap.
  private func armPressDeadline() {
    inputDue = connected ? talkClock.start.advanced(by: .milliseconds(1500)) : nil
    schedulePressCheck()
  }
  private func schedulePressCheck() {
    let stopAt = talkClock.stopAt
    let due = min(stopAt, inputDue ?? stopAt)
    let delay = max(0.001, ContinuousClock.now.duration(to: due) / .seconds(1))
    let timer = Timer(timeInterval: delay, repeats: false) { [weak self] fired in
      guard let self, self.deadline === fired, self.held, !self.draining else { return }
      let now = ContinuousClock.now
      guard self.inputCurrent(at: now) else { return }
      if now >= stopAt { self.pressLimitReached() } else { self.schedulePressCheck() }
    }
    deadline = timer
    RunLoop.main.add(timer, forMode: .common)
  }
  private func inputCurrent(at now: ContinuousClock.Instant) -> Bool {
    guard let inputDue, now >= inputDue else { return true }
    if trackingButton { reportButton(buttonStage == .pressed ? .noInput : .stalled) }
    cancel()
    if connected { note = "Microphone stopped. Release and press again." }
    return false
  }
  private func pressLimitReached() {
    // The duration timer may run before an overdue accessory watchdog.
    // Check ownership before up() starts draining the last audio packets.
    guard held, !draining, pressStillValid() else { return }
    up()
  }
  private func pressStillValid() -> Bool {
    // A headset can lose its audio and button links together.
    // Handle the route first so both playback and capture stop.
    guard path == signature else {
      routeLost()
      return false
    }
    if buttonOwnsPress && !foreground && !lockedButtonReady {
      cancel()
      return false
    }
    if owner == .keyboard { return keyboard.validateHold(draining: draining) }
    guard buttonOwnsPress else { return true }
    guard accessory.validateHold(draining: draining) else {
      if buttonOwnsPress { buttonEvent(.lost) }
      return false
    }
    return true
  }
  @discardableResult
  private func enqueueVoice(_ frame: Bytes, since: ContinuousClock.Instant? = nil) -> Bool {
    guard frame.count == codec.width else {
      cancel()
      note = "Voice encoding failed. Try again."
      return false
    }
    if connected {
      queue.append(LiveFrame(frame, since: since ?? partialSince))
    } else {
      clip.append(frame)
    }
    partialSince = nil
    return true
  }
  private func voiceCurrent(_ since: ContinuousClock.Instant?) -> Bool {
    guard connected, let since, since.duration(to: .now) >= .seconds(Self.captureGap)
    else {
      return true
    }
    cancel()
    if connected { note = "Speech delayed. Release and press again." }
    return false
  }
  private func encodeMic(_ frame: [Float]) -> Float? {
    let normalized = processor.normalize(frame)
    if comparisonOpen && !connected {
      if comparisonPCM.isEmpty, let peaks = currentPeaks {
        filteredReference = peaks.mode.rawValue + " · " + String(peaks.gain) + " dB gain"
      }
      comparisonPCM += normalized
    }
    let pcm = micChain.apply(normalized, scale: transmitScale)
    let peak = pcm.reduce(Float(0)) { max($0, abs(Float($1)) / 32768) }
    currentPeaks?.observeOutput(peak)
    if !connected { filtered.append(contentsOf: pcm.map { Float($0) / 32768 }) }
    if comparisonOpen && !connected {
      partialSince = nil
    } else if !enqueueVoice(codec.encode(pcm)) {
      return nil
    }
    return peak
  }
  private func processTap(
    _ data: [Float], arrived: TimeInterval, captured: ContinuousClock.Instant,
    host: UInt64, firstSample: UInt64?, position: Int64? = nil, sampleRate: Double = 0
  ) {
    // Input liveness uses callback time. Speech age also includes time
    // spent in the audio engine before this buffer reached the tap.
    var stamp: ContinuousClock.Instant?
    if connected, let firstSample, firstSample > 0, firstSample <= host {
      let delay = AVAudioTime.seconds(forHostTime: host - firstSample)
      stamp = captured.advanced(by: .seconds(-min(Self.captureGap, delay)))
    }
    let oldest = connected ? captureClock.oldest(callback: captured, hostStamp: stamp,
      position: position, frames: data.count, sampleRate: sampleRate) : captured
    process(data, arrived: arrived, captured: captured, oldest: oldest)
  }

  private func process(
    _ data: [Float], arrived: TimeInterval, captured: ContinuousClock.Instant = .now,
    oldest: ContinuousClock.Instant? = nil
  ) {
    guard !data.isEmpty, pressStillValid(), inputCurrent(at: captured),
      voiceCurrent(queue.first?.arrived ?? partialSince), voiceCurrent(oldest ?? captured)
    else {
      return
    }
    // The tap may run before an overdue timer when iOS resumes the app.
    // Never extend a timed-out press by accepting another microphone block.
    if deadline != nil && ContinuousClock.now >= talkClock.stopAt {
      pressLimitReached()
      return
    }
    if let prior = inputDue {
      let next = captured.advanced(by: .seconds(Self.captureGap))
      inputDue = next
      // A fast first tap shortens the startup allowance.
      if next < prior {
        deadline?.invalidate()
        schedulePressCheck()
      }
    }
    if trackingButton && buttonStage == .pressed { reportButton(.input) }
    if var timing = pressTiming, timing.firstInput == nil {
      timing.firstInput = arrived
      pressTiming = timing
      if !connected && timing.complete {
        lastTiming = timing
        pressTiming = nil
      }
    }
    var peak: Float?
    currentPeaks?.observeInput(data)
    if trackingButton && !buttonHasSignal && (currentPeaks?.input ?? 0) > 0 {
      buttonHasSignal = true
    }
    if !connected { original += data }
    for value in processor.resample(data) {
      if samples.isEmpty { partialSince = oldest ?? captured }
      samples.append(value)
      if samples.count == 160 {
        guard let level = encodeMic(samples) else { return }
        peak = max(peak ?? 0, level)
        samples.removeAll(keepingCapacity: true)
      }
    }
    if let peak { meter.sample(peak) }
    if connected { pump() }
  }
  private func pump() {
    pump { link?.checkEchoPress() ?? true }
  }

  private func maySendVoice() -> Bool {
    guard held, connected, pressStillValid(), inputCurrent(at: .now),
      voiceCurrent(queue.first?.arrived ?? partialSince)
    else {
      return false
    }
    if !draining && deadline != nil && ContinuousClock.now >= talkClock.stopAt {
      pressLimitReached()
      return false
    }
    if link?.canKey == false {
      cancel()
      note = "Channel busy."
      return false
    }
    guard live || (buttonOwnsPress && lockedButtonReady), engine.isRunning, queue.count < 35 else {
      audioUnavailable("Voice path interrupted.")
      return false
    }
    return true
  }

  // EchoLink consumes individual 20 ms blocks but sends four per GSM
  // datagram. Keep receiving until the whole first packet is available.
  private var openingEcho: Bool { sent == 0 && station.echoTarget != nil }
  private var burstSize: Int { openingEcho ? 4 : station.framesPerPacket }

  private func pump(checkOpening: () -> Bool) {
    guard maySendVoice() else { return }
    let size = burstSize
    guard queue.count >= size, ticker == nil else { return }
    let now = ProcessInfo.processInfo.systemUptime
    if now >= nextBurst {
      // The opening blocks are already captured. The fifth EchoLink
      // block is due in 20 ms, not another full 80 ms packet later.
      let interval = Double(station.framesPerPacket) * 0.02
      if sent == 0 {
        let clear = checkOpening()
        guard held, connected else { return }
        guard clear else {
          cancel()
          note = "Channel busy."
          return
        }
        // Draining incoming EchoLink traffic can take time. Revalidate the
        // press and age of the oldest sample before committing any speech.
        guard maySendVoice(), queue.count >= size else { return }
        nextBurst = ProcessInfo.processInfo.systemUptime + interval
      } else {
        // Correct small timer slips, but never dump overdue packets together.
        nextBurst = max(nextBurst + interval, now + interval * 0.9)
      }
      submitBurst(size) { packet, final in
        link?.speak(packet, final: final)
        return link?.voiceStarted == true
      }
    }
    guard held, connected, queue.count >= station.framesPerPacket else { return }
    let wait = max(0.001, nextBurst - ProcessInfo.processInfo.systemUptime)
    let timer = Timer(timeInterval: wait, repeats: false) { [weak self] timer in
      guard let self, self.ticker === timer else { return }
      self.ticker = nil
      self.pump()
    }
    ticker = timer
    RunLoop.main.add(timer, forMode: .common)
  }
  private func submitBurst(_ size: Int, _ send: (Bytes, Bool) -> Bool) {
    guard openingEcho else {
      sendNext(size, send)
      return
    }
    for _ in 0..<size {
      sendNext(1, send)
      // A synchronous route failure can cancel the press inside speak().
      guard held && connected else { return }
    }
    if !voiceStarted {
      cancel()
      note = "EchoLink could not start. Release and try again."
    }
  }
  private func sendNext(_ n: Int, _ send: (Bytes, Bool) -> Bool) {
    if queue.count >= n {
      // A transport failure can synchronously cancel PTT and empty the queue.
      let packet = queue.prefix(n).flatMap { $0.audio }
      lastSentSince = queue.first?.arrived
      queue.removeFirst(n)
      sent += n
      let started = send(packet, draining && queue.isEmpty)
      guard held, connected else { return }
      if !voiceStarted && started {
        voiceStarted = true
        if !draining {
          note = owner == .watch ? "Sending Watch test to private Parrot 9990" : "Transmitting to " + station.destination
        }
        if trackingButton { reportButton(.sent) }
      }
      if voiceStarted, var timing = pressTiming {
        timing.firstPacket = ProcessInfo.processInfo.systemUptime
        if timing.complete { lastTiming = timing }
        pressTiming = nil
      }
      if draining && queue.isEmpty {
        cancel(normalRelease: true)
        guard connected else { return }
        if !station.linearVoice && !station.echoTest { completedReply &+= 1 }
        note = "Listening • " + station.destination
      }
    }
  }
  func endPTT() {
    guard connected, held else { return }
    // Leave the physical input latched until its own release. Never synthesize
    // a release here or a repeated hold report could start another call.
    cancel()
    note = "Transmission stopped. Release PTT before pressing again."
  }

  private var cancellingPress = false
  private func cancel(normalRelease: Bool = false, keepPartialEcho: Bool = false) {
    guard !cancellingPress else { return }
    cancellingPress = true
    defer { cancellingPress = false }
    if trackingButton {
      if normalRelease { reportButton(buttonHasSignal ? .complete : .silent) }
      else if buttonStage == .pressed || buttonStage == .input || buttonStage == .sent {
        reportButton(.stopped)
      }
      trackingButton = false
    }
    pressTiming = nil
    ticker?.invalidate()
    ticker = nil
    draining = false
    owner = .screen
    touchOwner = nil
    held = false
    // Release the channel before callbacks or audio teardown can block.
    // A normal release has already drained its final voice frames.
    link?.finish(discardPartial: !normalRelease)
    if !normalRelease && !keepPartialEcho { finishWatch(false) }
    stopCapture()
    if !homeVisible { stopStandby() }
    meter.reset()
    queue = []
    lastSentSince = nil
    partialSince = nil
    samples = []
    clip = []
  }
  func up() {
    guard held, !draining, inputCurrent(at: .now) else { return }
    // A release may flush a live stream, but must never start a new
    // transmission from a partial packet after the press has expired.
    if connected && sent == 0 && deadline != nil && ContinuousClock.now >= talkClock.stopAt {
      cancel()
      note = "Time limit reached. Release PTT."
      return
    }
    if cuePending {
      if trackingButton { reportButton(.short) }
      cancel()
      note = connected ? "Listening" : "Hold through the tone to record."
      return
    }
    if path != signature {
      routeLost()
      return
    }
    // Match Android. Padding may finish a live call, but a short tap
    // must never key a channel by padding its first incomplete packet.
    if connected && sent == 0 && queue.count < burstSize {
      if trackingButton { reportButton(buttonStage == .pressed ? .noInput : .brief) }
      cancel()
      note = "Released before speech. Nothing sent."
      return
    }
    let zero = [Int16](repeating: 0, count: 160)
    if !samples.isEmpty {
      let padded = samples + [Float](repeating: 0, count: 160 - samples.count)
      guard encodeMic(padded) != nil else { return }
    }
    if comparisonOpen && !connected {
      cancel()
      guard !comparisonPCM.isEmpty else {
        note = "Hold a little longer to record."
        return
      }
      recordedMode = station.halfRate
      replay(.original)
      return
    }
    guard connected ? (sent > 0 || !queue.isEmpty) : !clip.isEmpty else {
      if trackingButton { reportButton(buttonStage == .pressed ? .noInput : .brief) }
      cancel()
      note = "Hold a little longer to record."
      return
    }
    // Encoding silence can still emit speech buffered by the codec.
    let tailSince = queue.last?.arrived ?? lastSentSince
    for _ in 0..<4 {
      let tail = codec.encode(zero)
      guard enqueueVoice(tail, since: tailSince) else { return }
    }
    if connected {
      stopCapture()
      serial += 1
      draining = true
      let size = station.framesPerPacket
      let pad = station.p25 ? P25.padding(sent + queue.count) : (size - queue.count % size) % size
      for _ in 0..<pad { guard enqueueVoice(codec.encode(zero), since: tailSince) else { return } }
      pump()
    } else {
      processed = clip.flatMap { codec.decode($0) }
      cancel()
      recordedMode = station.halfRate
      replay(.radio)
    }
  }
}

#if targetEnvironment(simulator)
  extension Console {
    // No microphone tap. Seed a partially drained press on a loopback-only link.
    private func checkLockedButton() {
      precondition(testingButton && receiveOnly && foreground && !held && homeVisible)
      precondition(AudioRoute.tidPair(input: "TID-MIC012abc", output: "TID-MIC012ABC"))
      for name in ["Car", "TID-MIC999999", "TID-MIC", ""] {
        precondition(!AudioRoute.tidPair(input: "TID-MIC012ABC", output: name))
      }
      let original = outputRoute
      let oldHeadset = headset
      defer { headset = oldHeadset }
      headset = HeadsetReturn()
      headset.remember(.init(output: "test-output", mic: "test-input"))
      outputRoute = .headset
      foreground = false
      parkedMic = "TID-MIC"
      accessory.simulateConnection(0, tid: true)
      accessory.simulateNotification(1)
      precondition(!held)
      accessory.simulateNotification(0)
      lockedButtonSession = true
      precondition(lockedButtonReady && !controlEnabled)
      guard let link else { preconditionFailure() }
      for pressBeforeLoss in [true, false] {
        if pressBeforeLoss {
          accessory.simulateNotification(1)
          precondition(held && buttonOwnsPress)
          queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
        }
        link.waitingForNetwork?()
        precondition(pending && !connected && !held && !capturing && queue.isEmpty)
        link.recovering?(1)
        accessory.simulateNotification(1)
        precondition(lockedButtonSession && !lockedButtonReady && !held)
        link.online?()
        accessory.simulateNotification(1)
        precondition(connected && !held && sent == 0)
        accessory.simulateNotification(0)
        precondition(lockedButtonReady)
      }
      screenPressed()
      hardware(.press, from: .keyboard)
      precondition(!held)
      muted = true
      accessory.simulateNotification(1)
      precondition(!held && buttonStage == .muted && !trackingButton)
      accessory.simulateNotification(0)
      muted = false
      lastActivity = ProcessInfo.processInfo.systemUptime
      accessory.simulateNotification(1)
      precondition(!held && buttonStage == .busy && !trackingButton)
      accessory.simulateNotification(0)
      lastActivity = -.infinity
      for header in [true, false] {
        accessory.simulateNotification(1)
        precondition(held && buttonOwnsPress && !cuePending && sent == 0)
        queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
        if header {
          link.activity?()
        } else {
          // Exercise the actual receive callback without playing synthetic
          // audio. A gap alone must leave this press intact.
          ready = false
          link.receive?([])
          precondition(held && !queue.isEmpty && !channelBusy)
          link.receive?(Bytes(repeating: 0, count: station.framesPerPacket * 9))
          precondition(lastPacket.isFinite && !archive.capturing)
          endTurn()
          ready = true
        }
        precondition(!held && queue.isEmpty && channelBusy && buttonStage == .busy)
        // Even after the channel clears a repeated down cannot re-key.
        lastActivity = -.infinity
        accessory.simulateNotification(1)
        precondition(!held && sent == 0)
        accessory.simulateNotification(0)
      }
      accessory.simulateNotification(1)
      precondition(held && buttonOwnsPress)
      accessory.simulateNotification(0)
      precondition(!held && sent == 0)
      accessory.simulateNotification(1)
      precondition(held)
      buttonEvent(.lost)
      precondition(!held && !lockedButtonSession && !capturing && queue.isEmpty)
      precondition(buttonStage == .lost && !trackingButton)
      accessory.simulateNotification(0)
      lockedButtonSession = true
      checkRestoredInput(previous: path, removed: false)
      precondition(lockedButtonReady)
      checkRestoredInput(previous: path, removed: true)
      precondition(!lockedButtonReady && needsForegroundAfterRouteChange)
      link.recovering?(1)
      link.online?()
      precondition(!lockedButtonSession && !lockedButtonReady)
      needsForegroundAfterRouteChange = false
      live = true
      parkedMic = nil
      outputRoute = original
      foreground = true
      accessory.simulateConnection(0)
      accessory.simulateNotification(0)
      precondition(accessory.ready && !accessory.isTID)
    }
    private func checkButtonOwnership() {
      precondition(station.host == "127.0.0.1" && CommandLine.arguments.contains("-paceTest"))
      let oldHome = homeVisible
      testingButton = true
      defer {
        testingButton = false
        homeVisible = oldHome
        receiveOnly = true
      }
      homeVisible = true
      checkLockedButton()
      buttonEvent(.press)
      precondition(!held && receiveOnly)
      receiveOnly = false
      homeVisible = false
      screenPressed()
      buttonEvent(.press)
      precondition(!held)
      homeVisible = true
      screenPressed()
      precondition(held)
      queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
      homeVisible = false
      precondition(!held && queue.isEmpty && sent == 0)
      homeVisible = true
      screenReleased()
      precondition(!held)
      screenPressed()
      buttonEvent(.press)
      buttonEvent(.release)
      buttonEvent(.lost)
      precondition(held && !buttonOwnsPress)
      screenReleased()
      precondition(!held)
      keyboard.check(self)
      // The same capture engine serves standby and an active TID hold.
      // Dismissing Home must not stop that engine before the release.
      accessory.simulateConnection(0, tid: true)
      for lost in [false, true] {
        accessory.simulateNotification(1)
        precondition(browsingWithTID)
        let input = AVAudioEngine()
        standbyInput = input
        captureEngine = input
        homeVisible = false
        screenCancelled()
        screenReleased()
        precondition(browsingWithTID && captureEngine === input && standbyInput === input)
        if lost { accessory.simulateNotification(2) } else { accessory.simulateNotification(0) }
        precondition(!held && standbyInput == nil && captureEngine == nil)
        accessory.simulateNotification(0)
        accessory.simulateNotification(1)
        precondition(!held)
        accessory.simulateNotification(0)
        homeVisible = true
      }
      accessory.simulateConnection(0)
      accessory.simulateNotification(0)
      // Revoke app activity while SwiftUI still reports an active scene.
      for tail in [false, true] {
        for input in [PressOwner.screen, .keyboard, .aina] {
          switch input {
          case .watch: preconditionFailure()
          case .screen: screenPressed()
          case .keyboard: keyboard.simulateStart()
          case .aina: accessory.simulateNotification(1)
          }
          precondition(held && owner == input && foreground)
          queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
          samples = [0.5]
          draining = tail
          applicationActivity(false)
          precondition(!held && !draining && queue.isEmpty && samples.isEmpty && sent == 0)
          precondition(connected && ready && !controlEnabled && foreground)
          screenPressed()
          buttonEvent(.press)
          precondition(!held)
          applicationActivity(true)
          precondition(controlEnabled && !held)
          switch input {
          case .watch: preconditionFailure()
          case .screen: screenReleased()
          case .keyboard:
            keyboard.simulateState(nil)
            precondition(!keyboard.validateHold(draining: false))
            keyboard.endSimulation()
          case .aina:
            accessory.simulateNotification(129)
            precondition(!held)
            accessory.simulateNotification(0)
          }
          precondition(!held)
        }
      }
      precondition(TouchPTTMode.initial(always: false) == .auto)
      precondition(TouchPTTMode.initial(always: true) == .always)
      for mode in TouchPTTMode.allCases {
        for busy in [true, false] {
          for ble in [true, false] {
            for key in [true, false] {
              let shown = mode.visible(active: busy, aina: ble, keyboard: key)
              switch mode {
              case .auto: precondition(shown == (busy || !(ble || key)))
              case .always: precondition(shown)
              case .hide: precondition(shown == busy)
              }
            }
          }
        }
      }
      // A press made behind a modal cannot key when the modal closes.
      homeVisible = false
      accessory.simulateNotification(1)
      homeVisible = true
      accessory.simulateNotification(129)
      precondition(!held)
      accessory.simulateNotification(0)
      // Start with a quiet subscription whose actual timer has fired.
      precondition(accessory.ready && accessory.status == "PTT1 ready")
      accessory.simulateNotification(1)
      precondition(held && buttonOwnsPress)
      for early: UInt8? in [nil, 1, 129] {
        queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
        accessory.simulateConnection(0, early: early)
        precondition(!held && !buttonOwnsPress && queue.isEmpty && sent == 0)
        accessory.simulateNotification(129)
        accessory.simulateNotification(1)
        precondition(!held && !accessory.ready && accessory.status == "Release all buttons")
        accessory.simulateNotification(0)
        precondition(accessory.ready && accessory.status == "PTT1 ready" && !held)
        accessory.simulateNotification(1)
        precondition(held && buttonOwnsPress)
        accessory.simulateNotification(3)
        precondition(!held && !accessory.ready && queue.isEmpty && sent == 0)
        accessory.simulateNotification(129)
        precondition(!held && !accessory.ready)
        accessory.simulateNotification(128)
        precondition(accessory.ready && !held)
        accessory.simulateNotification(1)
        precondition(held && buttonOwnsPress)
      }
      accessory.simulateConnection(1)
      accessory.simulateNotification(129)
      precondition(!held && !buttonOwnsPress)
      accessory.simulateConnection(0)
      accessory.simulateNotification(128)
      precondition(accessory.ready && accessory.status == "PTT1 ready" && !held)
      accessory.simulateExpiredPress()
      precondition(held && buttonOwnsPress)
      queue = (0..<station.framesPerPacket).map { _ in LiveFrame(Bytes(repeating: 0, count: 9)) }
      pump()
      precondition(!held && !buttonOwnsPress && queue.isEmpty && sent == 0)
      precondition(!accessory.ready && accessory.status == "Release all buttons")
      // A layout replacement can remove a control without a final touch event.
      let window = UIApplication.shared.connectedScenes.compactMap { ($0 as? UIWindowScene)?.keyWindow }.first!
      let old = Hold.control(self)
      window.addSubview(old)
      old.sendActions(for: .touchDown)
      precondition(held)
      queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
      old.removeFromSuperview()
      precondition(!held && queue.isEmpty && sent == 0, "Detached PTT still keyed")
      let replacement = Hold.control(self)
      window.addSubview(replacement)
      replacement.sendActions(for: .touchDown)
      precondition(held)
      window.addSubview(old)
      old.sendActions(for: .touchDown)
      old.removeFromSuperview()
      old.sendActions(for: .touchUpOutside)
      old.sendActions(for: .touchCancel)
      precondition(held, "Old control ended replacement hold")
      replacement.sendActions(for: .touchUpInside)
      precondition(!held && sent == 0)
      replacement.removeFromSuperview()
      let touch = Hold.control(self)
      window.addSubview(touch)
      defer { touch.removeFromSuperview() }
      // Render while an unavailable peer blocks transmission. No view
      // update occurs between the failed attempt and the next clear press.
      let connectedLink = link
      var blocked = Station(call: "N0ABC", starHost: "127.0.0.1")
      blocked.echoTarget = "*ECHOTEST*"
      link = Link(blocked)
      Hold(radio: self).configure(touch)
      precondition(touch.isEnabled && !permitted)
      touch.sendActions(for: .touchDown)
      precondition(!held && !capturing && sent == 0)
      link = connectedLink
      touch.sendActions(for: .touchUpInside)
      precondition(!held && !capturing && sent == 0 && permitted)
      touch.sendActions(for: .touchDown)
      precondition(held && !buttonOwnsPress)
      queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
      touch.sendActions(for: .touchCancel)
      precondition(!held && !draining && queue.isEmpty && sent == 0)
      accessory.simulateReport(0)
      accessory.simulateReport(1)
      touch.sendActions(for: .touchCancel)
      touch.sendActions(for: .touchUpInside)
      precondition(held && buttonOwnsPress && sent == 0)
      accessory.simulateReport(0)
      precondition(!held && !buttonOwnsPress)
      for timerFirst in [false, true] {
        accessory.simulateExpiredPress()
        precondition(held && buttonOwnsPress)
        queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
        if timerFirst { pressLimitReached() }
        accessory.simulateReport(128)
        precondition(!held && !buttonOwnsPress && !draining && queue.isEmpty && sent == 0)
        accessory.simulateReport(1)
        precondition(held && buttonOwnsPress)
        accessory.simulateReport(0)
        precondition(!held && !buttonOwnsPress && sent == 0)
      }
      for edge in [AinaMask.Edge.release, .lost, .none] {
        buttonEvent(.press)
        screenReleased()
        precondition(held && buttonOwnsPress)
        if edge == .none { homeVisible = false } else { buttonEvent(edge) }
        precondition(!held && !buttonOwnsPress && !capturing && sent == 0)
      }
    }
    private func checkInterruptedTail() {
      precondition(station.host == "127.0.0.1" && CommandLine.arguments.contains("-paceTest"))
      let oldHome = homeVisible
      testingButton = true
      receiveOnly = false
      homeVisible = true
      defer {
        testingButton = false
        receiveOnly = true
        homeVisible = oldHome
        sent = 0
        nextBurst = 0
      }
      let count = station.framesPerPacket
      // A short detour through the built-in mic must invalidate the press
      // even when the notification runs after the headset returns.
      let originalRoute = outputRoute
      for tail in [false, true] {
        accessory.simulateConnection(0)
        accessory.simulateNotification(0)
        accessory.simulateNotification(1)
        precondition(held && buttonOwnsPress)
        outputRoute = .headset
        draining = tail
        queue = Array(repeating: LiveFrame(Bytes(repeating: 99, count: 9)), count: count)
        checkRestoredInput(previous: path, removed: false)
        precondition(held && queue.count == count)
        if tail {
          NotificationCenter.default.post(
            name: AVAudioSession.routeChangeNotification, object: session,
            userInfo: [AVAudioSessionRouteChangeReasonKey: AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue])
        } else {
          checkRestoredInput(previous: "temporary-built-in-mic", removed: false)
        }
        precondition(!held && !draining && queue.isEmpty && ready && connected && !paused && sent == 0)
        outputRoute = originalRoute
        accessory.simulateNotification(0)
      }
      // Loss before the first packet must discard the entire queued burst.
      keyboard.simulateStart()
      precondition(held && owner == .keyboard)
      sent = 0
      queue = Array(repeating: LiveFrame(Bytes(repeating: 99, count: 9)), count: count)
      keyboard.simulateState(nil)
      pump()
      precondition(!held && sent == 0 && queue.isEmpty && ticker == nil)
      keyboard.endSimulation()
      // Bluetooth can report disconnected before the delegate is called.
      // Test both a delayed press and a loss before the first mic packet.
      for latePress in [true, false] {
        accessory.simulateConnection(0)
        accessory.simulateNotification(0)
        if !latePress {
          accessory.simulateNotification(1)
          precondition(held && buttonOwnsPress)
          queue = Array(repeating: LiveFrame(Bytes(repeating: 99, count: 9)), count: count)
        }
        accessory.simulatePendingDisconnect()
        if latePress { accessory.simulateNotification(1) } else { pump() }
        precondition(!accessory.ready && !held && sent == 0 && queue.isEmpty && ticker == nil)
        accessory.simulateNotification(129)
        precondition(!held)
      }
      // Lose the transport during the last channel check, before the delegate runs.
      for tid in [false, true] {
        for tail in [false, true] {
          accessory.simulateConnection(0, tid: tid)
          accessory.simulateNotification(0)
          accessory.simulateNotification(1)
          precondition(held && buttonOwnsPress)
          draining = tail
          nextBurst = 0
          queue = Array(repeating: LiveFrame(Bytes(repeating: 99, count: 9)), count: count)
          pump {
            accessory.simulatePendingDisconnect()
            return true
          }
          precondition(!held && !accessory.ready && sent == 0 && queue.isEmpty && ticker == nil && connected)
        }
      }
      for expiredMic in [false, true] {
        screenPressed()
        precondition(held)
        nextBurst = 0
        queue = Array(repeating: LiveFrame(Bytes(repeating: 99, count: 9)), count: count)
        pump {
          let stale = ContinuousClock.now.advanced(by: .milliseconds(-800))
          if expiredMic { inputDue = stale }
          else { queue[0] = LiveFrame(queue[0].audio, since: stale) }
          return true
        }
        precondition(!held && sent == 0 && queue.isEmpty && ticker == nil && connected)
      }
      for marker: UInt8 in [31, 32, 33, 35, 36, 37, 38, 39, 40, 43, 44] {
        let hardware = marker == 31 || marker == 32 || marker == 36 || marker == 37 || marker >= 38
        accessory.simulateConnection(0, tid: marker == 38 || marker == 39 || marker == 43)
        accessory.simulateNotification(0)
        if hardware {
          accessory.simulateNotification(1)
        } else if marker == 35 {
          keyboard.simulateStart()
        } else {
          screenPressed()
        }
        precondition(held && owner == (hardware ? .aina : marker == 35 ? .keyboard : .screen))
        precondition(homeState.badge == "MIC" && homeState.pressActivity == "Mic ready")
        precondition(listeningAction == nil)
        sent = 0
        nextBurst = 0
        queue =
          Array(repeating: LiveFrame(Bytes(repeating: marker, count: 9)), count: count)
          + Array(repeating: LiveFrame(Bytes(repeating: 99, count: 9)), count: count)
        pump()
        precondition(sent == count && ticker != nil)
        precondition(homeState.badge == "TX" && homeState.pressActivity == "Talking")
        if marker == 39 || marker == 40 {
          endPTT()
          precondition(connected && !held && queue.isEmpty && ticker == nil && sent == count)
          accessory.simulateNotification(marker == 39 ? 1 : 129)
          precondition(!held)
          accessory.simulateNotification(0)
          accessory.simulateNotification(1)
          precondition(held && buttonOwnsPress)
          endPTT()
          accessory.simulateNotification(0)
          continue
        }
        if hardware {
          accessory.simulateNotification(0)
        } else if marker == 35 {
          // The state changes before the release callback reaches the app.
          keyboard.simulateState(false)
          pump()
          precondition(draining && sent == count)
          let tail = queue.count
          keyboard.simulateDelayedRelease()
          precondition(draining && queue.count == tail)
        } else {
          screenReleased()
        }
        precondition(held && draining && !queue.isEmpty)
        if marker == 43 || marker == 44 {
          // A second physical down before unkey must retire the old queue.
          // Repeated down reports cannot start a delayed transmission.
          accessory.simulateNotification(1)
          precondition(!held && !draining && ticker == nil && queue.isEmpty && sent == count,
            "Previous BLE speech survived a second press")
          accessory.simulateNotification(marker == 43 ? 1 : 129)
          precondition(!held)
          accessory.simulateNotification(0)
          accessory.simulateNotification(1)
          precondition(held && buttonOwnsPress)
          endPTT()
          accessory.simulateNotification(0)
          continue
        }
        if marker == 38 {
          // Model sleep after TID key-up. The button is still connected
          // and uptime has barely advanced, but the queued speech expired.
          let beforeSleep = ContinuousClock.now.advanced(by: .milliseconds(-800))
          queue[0] = LiveFrame(queue[0].audio, since: beforeSleep)
          nextBurst = 0
          ticker?.invalidate()
          ticker = nil
          pump()
          precondition(accessory.ready && !held && !draining && queue.isEmpty && sent == count)
        } else if marker == 36 || marker == 37 {
          if marker == 36 {
            accessory.simulatePendingDisconnect()
          } else {
            // A chord after release must invalidate the queued tail, even
            // when a neutral notification follows before the next pump.
            accessory.simulateNotification(3)
            precondition(!held && !draining && queue.isEmpty && ticker == nil)
            accessory.simulateNotification(129)
            precondition(!held && !accessory.ready)
            accessory.simulateNotification(0)
          }
          nextBurst = 0
          ticker?.invalidate()
          ticker = nil
          pump()
          precondition(accessory.ready == (marker == 37))
          precondition(!held && !draining && queue.isEmpty && sent == count)
        } else if marker != 32 {
          if !hardware {
            accessory.simulateNotification(3)
            precondition(held && draining && ticker != nil)
          }
          accessory.simulateConnection(1)
          accessory.simulateNotification(129)
          if !hardware { precondition(held && draining && ticker != nil) }
        }
        if marker == 35 {
          keyboard.simulateState(nil)
          pump()
          precondition(!held && !draining && queue.isEmpty && ticker == nil)
          keyboard.endSimulation()
        } else if marker != 31 {
          homeVisible = false
        }
        precondition(!held && !draining && ticker == nil && queue.isEmpty && sent == count)
        homeVisible = true
        pump()
        precondition(!held && sent == count)
      }
    }
    // Simulate a blocked driver until the local peer sees the terminator.
    private static func awaitLocalEnd() {
      let ack = URL.documentsDirectory.appendingPathComponent("end-received")
      let limit = ContinuousClock.now.advanced(by: .seconds(1))
      while !FileManager.default.fileExists(atPath: ack.path) && ContinuousClock.now < limit {
        Thread.sleep(forTimeInterval: 0.01)
      }
      let result = FileManager.default.fileExists(atPath: ack.path) ? "released" : "blocked"
      try? result.write(to: URL.documentsDirectory.appendingPathComponent("stop-order"),
        atomically: true, encoding: .utf8)
    }
    private func checkMissingInput() {
      // With an empty send queue, only the press deadline can release PTT.
      held = true
      sent = 0
      nextBurst = 0
      talkClock = TalkClock(online: true, echo: false)
      armPressDeadline()
      queue = Array(
        repeating: LiveFrame(Bytes(repeating: 34, count: 9)), count: station.framesPerPacket)
      pump()
      precondition(sent == station.framesPerPacket && queue.isEmpty && ticker == nil)
      if CommandLine.arguments.contains("-blockedMicStop") {
        precondition(station.host == "127.0.0.1")
        beforeCaptureStop = Self.awaitLocalEnd
      }
      // Quiet input extends the first check. No samples arrive after this.
      DispatchQueue.main.asyncAfter(deadline: .now() + 1.1) {
        self.process([0], arrived: ProcessInfo.processInfo.systemUptime)
        precondition(self.held && self.inputDue != nil)
      }
    }
    // Real permit completion, encoding, pacing and release. Substitute only
    // the parked Bluetooth route, key notifications and 8 kHz mic samples.
    private func checkLockedStream() {
      precondition(station.host == "127.0.0.1" && connected && ready && !live && receiveOnly)
      testingButton = true
      testingLockedStream = true
      homeVisible = true
      outputRoute = .headset
      accessory.simulateConnection(0, tid: true)
      live = true
      receiveOnly = false
      headset.remember(.init(output: "test-output", mic: "car-input"))
      precondition(lockedPTTHint == "Check TID-MIC audio")
      startStandby()
      precondition(standbyInput == nil)
      headset.remember(.init(output: "test-output", mic: "test-input"))
      precondition(lockedPTTHint == "Preparing TID-MIC")
      // Mount the actual Home status with no tap. Only the hardware is mocked.
      guard let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first
      else { preconditionFailure("Missing simulator scene") }
      let window = UIWindow(windowScene: scene)
      window.rootViewController = UIHostingController(rootView: AinaStatus(
        button: accessory, radio: self, lockedPTT: AinaButton.lockedEnabled, listenOnly: false))
      window.isHidden = false
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
        guard let original = self.standbyInput else { preconditionFailure("No initial standby") }
        // A new subscription while Home is visible has no neutral snapshot.
        self.accessory.simulateConnection(1, tid: true)
        precondition(self.standbyInput == nil && self.accessory.awaitingInitialRelease)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
          window.isHidden = true
          window.rootViewController = nil
          precondition(self.standbyInput !== original)
          self.checkPreparedStream()
        }
      }
    }
    private func checkPreparedStream() {
      guard let first = standbyInput else { preconditionFailure("Auto preparation failed") }
      startStandby()
      precondition(standbyInput === first && !held && !capturing && sent == 0)
      precondition(lockedPTTHint == "Tap and release PTT once")
      live = false
      receiveOnly = true
      foreground = false
      parkedMic = "TID-MIC"
      armLockedButton()
      precondition(lockedButtonSession && !lockedButtonReady && buttonStage == .neutral)
      accessory.simulateNotification(1)
      accessory.simulateNotification(1)
      precondition(!held && !cuePending && !lockedButtonReady && sent == 0)
      accessory.simulateNotification(0)
      precondition(lockedButtonReady && !held && !cuePending && sent == 0)
      parkedMic = nil
      live = true
      receiveOnly = false
      foreground = true
      precondition(lockedPTTHint == "Ready for locked PTT")
      // Start from Home with the actual BLE ownership path and a mock tap.
      // Test each disqualifier separately, including a saved opt-out.
      let defaults = UserDefaults.standard
      let savedLock = defaults.object(forKey: AinaButton.lockedKey)
      testingLockedStream = false
      for reason in ["disabled", "different mic", "pending tone", "car", "allowed"] {
        accessory.simulateNotification(1)
        precondition(held && buttonOwnsPress && live)
        captureEngine = reason == "different mic" ? AVAudioEngine() : first
        cuePending = reason == "pending tone"
        if reason == "disabled" { defaults.set(false, forKey: AinaButton.lockedKey) }
        if reason == "car" { headset.remember(.init(output: "car-output", mic: "test-input")) }
        applicationActivity(false)
        if reason == "allowed" {
          precondition(held && captureEngine === first)
          scene(.inactive)
          scene(.background)
          precondition(held && lockedButtonReady && pressStillValid())
          link?.setupPath(available: false, primary: nil)
          precondition(checkingLink && held && lockedButtonReady && pressStillValid())
          link?.setupPath(available: true, primary: .wifi)
          precondition(checkingLink && held && lockedButtonReady && pressStillValid())
          link?.confirmPathForTest()
          precondition(!checkingLink && held && lockedButtonReady && pressStillValid())
          scene(.inactive)
          accessory.simulateNotification(0)
          precondition(!held)
          accessory.simulateNotification(1)
          precondition(!held && sent == 0)
          accessory.simulateNotification(0)
          testingLockedStream = true  // Model duplex permission while rearming.
          scene(.background)
          precondition(lockedButtonReady)
          testingLockedStream = false
          accessory.simulateNotification(1)
          precondition(held)
          captureEngine = first
          scene(.active)
          precondition(held && live && !lockedButtonSession)
          accessory.simulateNotification(0)
        } else {
          precondition(!held && captureEngine == nil && !cuePending && sent == 0, reason)
          accessory.simulateNotification(0)
        }
        if reason == "disabled" { defaults.set(savedLock, forKey: AinaButton.lockedKey) }
        headset.remember(.init(output: "test-output", mic: "test-input"))
        applicationActivity(true)
        precondition(!held && standbyInput === first && live)
      }
      testingLockedStream = true
      stopStandby()
      live = false
      receiveOnly = true
      foreground = false
      armLockedButton()
      precondition(!lockedButtonSession)
      parkedMic = "TID-MIC"
      headset.remember(.init(output: "car-output", mic: "test-input"))
      armLockedButton()
      precondition(!lockedButtonSession)
      headset.remember(.init(output: "test-output", mic: "test-input"))
      // Idle engine stand-ins exercise cleanup without opening a real mic.
      standbyInput = AVAudioEngine()
      muted = true
      startStandby()
      precondition(standbyInput == nil)
      muted = false
      standbyInput = AVAudioEngine()
      homeVisible = false
      startStandby()
      precondition(standbyInput == nil)
      homeVisible = true
      standbyInput = AVAudioEngine()
      buttonEvent(.lost)
      precondition(standbyInput == nil)
      simulatedStandby = false
      scene(.background)
      accessory.simulateNotification(1)
      precondition(!lockedButtonReady && !held && !cuePending && sent == 0)
      precondition(buttonStage == .notArmed)
      accessory.simulateNotification(0)
      simulatedStandby = true
      standbyInput = AVAudioEngine()
      armLockedButton()
      precondition(lockedButtonReady && !controlEnabled)
      // Model the foreground-started engine explicitly so losing the
      // reference cannot be hidden by the simulator's mock mic readiness.
      guard let link, let prepared = standbyInput else { preconditionFailure() }
      for duringCue in [false, true] {
        if duringCue {
          accessory.simulateNotification(1)
          precondition(held && cuePending)
        }
        link.waitingForNetwork?()
        precondition(!held && !cuePending && !connected && pending && queue.isEmpty)
        precondition(standbyInput === prepared && lockedButtonSession, "lost verified standby on retry")
        let firstEnd = standbyUntil
        link.recovering?(1)
        precondition(firstEnd != nil && standbyUntil == firstEnd && standbyTimer?.isValid == true)
        accessory.simulateNotification(1)
        precondition(!held && !lockedButtonReady)
        link.online?()
        accessory.simulateNotification(1)
        precondition(!held && sent == 0 && lockedButtonReady && standbyInput === prepared)
        precondition(standbyTimer == nil && standbyUntil == nil)
        accessory.simulateNotification(0)
      }
      for expired in [true, false] {
        link.waitingForNetwork?()
        guard let end = standbyUntil else { preconditionFailure() }
        if expired {
          finishStandbyRetry(now: end)
        } else {
          headset.remember(.init(output: "car-output", mic: "test-input"))
        }
        link.online?()
        accessory.simulateNotification(1)
        precondition(!held && !lockedButtonSession && standbyInput == nil && standbyTimer == nil)
        accessory.simulateNotification(0)
        headset.remember(.init(output: "test-output", mic: "test-input"))
        standbyInput = AVAudioEngine()
        armLockedButton()
        precondition(lockedButtonReady)
      }
      // A stopped input must disarm even when the output is unchanged.
      link.waitingForNetwork?()
      simulatedStandby = false
      NotificationCenter.default.post(name: .AVAudioEngineConfigurationChange, object: standbyInput)
      precondition(standbyInput == nil && !lockedButtonSession && standbyTimer == nil)
      link.online?()
      simulatedStandby = true
      precondition(!lockedButtonReady)
      standbyInput = AVAudioEngine()
      armLockedButton()
      // A real timer firing during an outage also releases the input.
      link.waitingForNetwork?()
      standbyTimer?.fire()
      precondition(standbyInput == nil && !lockedButtonSession && standbyTimer == nil)
      link.online?()
      standbyInput = AVAudioEngine()
      armLockedButton()
      precondition(lockedButtonReady)
      // The output stayed put, but the mic changed after arming.
      headset.remember(.init(output: "test-output", mic: "car-input"))
      accessory.simulateNotification(1)
      precondition(!held && !cuePending && sent == 0 && buttonStage == .route)
      precondition(standbyInput == nil)
      accessory.simulateNotification(0)
      headset.remember(.init(output: "test-output", mic: "test-input"))
      accessory.simulateNotification(1)
      precondition(!held && !lockedButtonSession && needsForegroundAfterRouteChange)
      accessory.simulateNotification(0)
      needsForegroundAfterRouteChange = false
      standbyInput = AVAudioEngine()
      armLockedButton()
      precondition(lockedButtonReady)
      // Releasing during the permit sound must not leave a delayed mic start.
      accessory.simulateNotification(1)
      precondition(cuePending && held)
      accessory.simulateNotification(0)
      precondition(!held && !cuePending && deadline == nil && sent == 0)
      precondition(buttonStage == .short && !trackingButton)
      let silent = CommandLine.arguments.contains("-tidSilence")
      // Exercise real elapsed time, including session polls across the old
      // cutoff. Only a simulator with the loopback TG 3100 fixture may run it.
      let longHold = CommandLine.arguments.contains("-tidLongHold")
      if longHold {
        precondition(station.dmr && !station.parrot && station.host == "127.0.0.1" && station.group == "3100")
      }
      let total = longHold ? 2100 : 12
      let unlockAt = longHold ? 1450 : 4
      let menuAt = longHold ? 1550 : 8
      var waitingForTimeout = true
      var checkShortRelease = true
      accessory.simulateNotification(1)
      precondition(cuePending && held && buttonOwnsPress)
      var blocks = 0
      _ = Timer.scheduledTimer(withTimeInterval: 0.02, repeats: true) { [weak self] timer in
        guard let self else { timer.invalidate(); return }
        precondition(!self.capturing && self.captureEngine == nil && !self.live && !self.foreground)
        if self.cuePending { return }
        if waitingForTimeout {
          if self.held { return }
          precondition(self.sent == 0 && self.buttonStage == .noInput && !self.trackingButton)
          precondition(self.deadline == nil && self.queue.isEmpty && self.connected)
          self.accessory.simulateNotification(0)
          waitingForTimeout = false
          self.accessory.simulateNotification(1)
          precondition(self.held && self.cuePending && self.trackingButton)
          return
        }
        if checkShortRelease {
          // Exercise the physical release path after the permit tone. One
          // sample short of a packet must leave the loopback peer silent.
          checkShortRelease = false
          let n = self.burstSize * 160 - 1
          self.process(Array(repeating: 0.1, count: n), arrived: ProcessInfo.processInfo.systemUptime)
          precondition(self.held && self.sent == 0 && self.buttonStage == .input)
          self.accessory.simulateNotification(0)
          precondition(!self.held && !self.draining && !self.trackingButton && self.buttonStage == .brief)
          precondition(self.queue.isEmpty && self.samples.isEmpty && self.lockedButtonReady)
          self.accessory.simulateNotification(1)
          precondition(self.held && self.cuePending && self.trackingButton)
          return
        }
        let phoneCall = CommandLine.arguments.contains("-tidPhoneCall")
        let buttonDrop = CommandLine.arguments.contains("-tidDrop")
        if buttonDrop || phoneCall || CommandLine.arguments.contains("-tidRouteChange") {
          // Submit three packets together. Only the first can leave before
          // the route changes. The other two must never reach the peer.
          let burst = self.station.framesPerPacket
          let input = (0..<(burst * 480)).map { Float(sin(Double($0) * 0.26)) * 0.18 }
          self.process(input, arrived: ProcessInfo.processInfo.systemUptime)
          precondition(self.sent == burst && self.ticker != nil && self.queue.count == 2 * burst)
          if buttonDrop {
            timer.invalidate()
            self.captureEngine = self.standbyInput
            if CommandLine.arguments.contains("-afterRelease") {
              self.accessory.simulateNotification(0)
              precondition(self.draining && self.held)
            }
            // The audio timer observes a failed button link before CoreBluetooth
            // delivers didDisconnect. No queued audio may cross that boundary.
            precondition(self.station.host == "127.0.0.1")
            self.accessory.beforeTransportStop = Self.awaitLocalEnd
            self.accessory.simulatePendingDisconnect()
            self.pump()
            precondition(!self.held && !self.draining && !self.accessory.ready)
            guard self.note.contains("Button connection interrupted."), self.buttonStage == .lost else {
              self.stop("Done")
              SceneCheck.report("missing disconnect reason")
              return
            }
            precondition(self.standbyInput == nil && self.captureEngine == nil && !self.lockedButtonSession)
            precondition(self.queue.isEmpty && self.ticker == nil && self.deadline == nil)
            self.accessory.simulateNotification(1)
            self.accessory.simulateNotification(0)
            // Reconnect before the physical key comes up. Even a fresh
            // press after release cannot reopen a retired mic while locked.
            self.accessory.simulateConnection(1, tid: true)
            self.accessory.simulateNotification(1)
            precondition(!self.accessory.ready && !self.held && self.buttonStage == .lost)
            self.accessory.simulateNotification(0)
            precondition(self.accessory.ready && !self.lockedButtonReady)
            self.accessory.simulateNotification(1)
            self.accessory.simulateNotification(0)
            precondition(!self.held && self.standbyInput == nil && self.captureEngine == nil)
            precondition(self.queue.isEmpty && self.deadline == nil && !self.trackingButton)
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
              precondition(self.sent == burst && self.connected && !self.held && !self.foreground)
              precondition(self.decodedBlocks >= 12 && !self.backgroundSpeech.isEmpty)
              self.stop("Done")
              SceneCheck.report("locked disconnect passed")
            }
            return
          }
          if phoneCall {
            timer.invalidate()
            // Use the same ownership as a running standby tap, without real input.
            self.captureEngine = self.standbyInput
            let args = CommandLine.arguments
            let variant = args[args.firstIndex(of: "-tidPhoneCall")! + 1]
            func call(_ type: AVAudioSession.InterruptionType, allowed: Bool = true) {
              NotificationCenter.default.post(
                name: AVAudioSession.interruptionNotification, object: self.session,
                userInfo: [AVAudioSessionInterruptionTypeKey: type.rawValue,
                  AVAudioSessionInterruptionOptionKey: allowed ? AVAudioSession.InterruptionOptions.shouldResume.rawValue : UInt(0)])
            }
            let callFirst = variant == "first" || variant == "first-tail"
            if variant == "first-tail" {
              self.accessory.simulateNotification(0)
              precondition(self.draining && self.held && !self.queue.isEmpty)
            }
            if callFirst {
              call(.began)
              precondition(self.paused && !self.held && !self.draining && self.queue.isEmpty)
            } else {
              self.engine.stop()
            }
            NotificationCenter.default.post(name: .AVAudioEngineConfigurationChange, object: self.engine)
            precondition(self.paused && !self.ready && self.connected && !self.held)
            precondition(self.standbyInput == nil && self.captureEngine == nil && !self.lockedButtonSession)
            precondition(self.queue.isEmpty && self.ticker == nil && self.deadline == nil)
            precondition((self.engineStop != nil) == !callFirst)
            if variant == "cancel" { self.cancelHeadsetReturn() }
            if variant == "expired" { self.engineStop?.deadline = .now.advanced(by: .seconds(-1)) }
            // A duplicate begin must not consume the pending headset return.
            call(.began)
            let saved = HeadsetReturn.Route(output: "test-output", mic: "test-input")
            if variant == "cancel" || variant == "expired" {
              precondition(self.headset.required == nil)
            } else {
              precondition(self.headset.required == saved, "call lost locked headset identity after player stop")
              precondition(!self.headset.matches(.init(output: saved.output, mic: "car")))
            }
            self.accessory.simulateNotification(1)
            precondition(self.interrupted && !self.held && !self.permitted)
            call(.ended, allowed: variant != "denied")
            call(.ended)
            // This simulator has only a speaker. Never resume on that output.
            precondition(!self.interrupted && self.paused && !self.ready)
            let waiting = callFirst || variant == "normal" || variant == "expired"
            precondition(self.headset.pending == waiting)
            if waiting {
              var probe = self.headset
              precondition(!probe.begin(output: "car", eligible: true))
              precondition(probe.begin(output: saved.output, eligible: true))
              precondition(probe.required == saved && probe.matches(saved))
            }
            self.accessory.simulateNotification(0)
            self.accessory.simulateNotification(1)
            self.accessory.simulateNotification(0)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
              precondition(self.sent == burst && self.connected && !self.held && self.queue.isEmpty)
              precondition(!self.capturing && self.standbyInput == nil && !self.lockedButtonReady)
              self.stop("Done")
              SceneCheck.report("locked call passed")
            }
            return
          }
          self.checkRestoredInput(previous: "temporary-car-audio", removed: false)
          precondition(self.needsForegroundAfterRouteChange && !self.lockedButtonSession)
          precondition(self.buttonStage == .route && !self.trackingButton)
          precondition(!self.held && self.queue.isEmpty && self.ticker == nil && self.deadline == nil)
          self.accessory.simulateNotification(0)
          self.accessory.simulateNotification(1)
          precondition(!self.held && !self.cuePending)
          self.accessory.simulateNotification(0)
          timer.invalidate()
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
            precondition(self.sent == burst && self.connected && !self.held)
            self.stop("Done")
            SceneCheck.report("locked route passed")
          }
          return
        }
        if blocks < total {
          precondition(self.held && self.buttonOwnsPress && self.inputDue != nil, self.note)
          if longHold && CommandLine.arguments.contains("-resizeDuringHold") {
            // Require actual SwiftUI Home layout changes on this same console.
            switch blocks {
            case 100, 600: self.testWindowWidth = 360
            case 350, 850: self.testWindowWidth = 740
            case 1100: precondition(self.testPanelChanges == [false, true, false, true],
                                    "Missing Home transitions: \(self.testPanelChanges)")
            default: break
            }
          }
          if blocks == unlockAt || blocks == menuAt {
            // Preserve the simulated tap and the original deadline through
            // both possible UIKit / SwiftUI orders, with packets in flight.
            let timer = self.deadline
            self.captureEngine = self.standbyInput
            self.scene(.inactive)
            if blocks == unlockAt { self.applicationActivity(true) }
            self.scene(.active)
            if blocks == menuAt { self.applicationActivity(true) }
            precondition(self.held && self.live && !self.lockedButtonSession && self.pressStillValid())
            if blocks == menuAt && !silent {
              self.homeVisible = false
              self.screenCancelled()
              precondition(self.browsingWithTID)
            }
            if blocks == unlockAt { self.applicationActivity(false) }
            self.scene(.inactive)
            if blocks == menuAt { self.applicationActivity(false) }
            self.scene(.background)
            precondition(self.keepTIDSubscription && self.held && self.lockedButtonReady && self.pressStillValid())
            precondition(self.captureEngine === self.standbyInput && self.deadline === timer && timer != nil)
            self.captureEngine = nil
          }
          let offset = blocks * 160
          let input = (offset..<(offset+160)).map { Float(sin(Double($0) * 0.26)) * 0.18 }
          self.process(silent ? Array(repeating: 0, count: input.count) : input, arrived: ProcessInfo.processInfo.systemUptime)
          blocks += 1
          if blocks == total {
            self.accessory.simulateNotification(0)
            precondition(self.draining && self.held && self.buttonOwnsPress)
          }
          return
        }
        if self.held { return }
        precondition(self.sent == (total + (self.station.dmr ? 6 : 4)) && self.queue.isEmpty && self.ticker == nil)
        precondition(!self.draining && self.deadline == nil && self.connected)
        let result: ButtonStage = silent ? .silent : .complete
        precondition(!self.trackingButton && self.buttonStage == result)
        precondition(self.buttonResult?.hasSuffix(result.rawValue) == true)
        if !silent {
          precondition(!self.homeVisible && self.standbyInput == nil && !self.lockedButtonSession && self.keepTIDSubscription)
          self.accessory.simulateNotification(1)
          precondition(!self.held && !self.cuePending)
          self.accessory.simulateNotification(0)
        }
        timer.invalidate()
        self.stop("Done")
        precondition(self.standbyInput == nil)
        SceneCheck.report(silent ? "silent TID passed" : "locked TID passed")
      }
    }
    private func checkEchoOpening() {
      let original = station
      defer { station = original }
      station = Station(call: "N0ABC", echoTarget: "*ECHOTEST*")
      let frame = LiveFrame(Bytes(repeating: 0, count: 320))
      for stopAt in 1...5 {
        held = true
        sent = 0
        queue = Array(repeating: frame, count: 4)
        var calls = 0
        submitBurst(4) { _, _ in
          calls += 1
          if calls == stopAt { cancel() }
          return false
        }
        precondition(calls == min(4, stopAt) && !held && queue.isEmpty && !voiceStarted)
      }
      for n in 0...4 {
        held = true
        sent = 0
        nextBurst = 0
        queue = Array(repeating: frame, count: n)
        samples = Array(repeating: 0.1, count: 159)
        var checks = 0
        // Refuse the final carrier check. Never hand fixture PCM to the
        // underlying DMR or D-STAR loopback transport.
        pump { checks += 1; return false }
        precondition(checks == (n == 4 ? 1 : 0))
        if n < 4 {
          precondition(held && !voiceStarted && ticker == nil)
          up()
          precondition(note == "Released before speech. Nothing sent.")
        } else { precondition(note == "Channel busy.") }
        precondition(!held && sent == 0 && queue.isEmpty && samples.isEmpty && ticker == nil)
      }
    }
    private func checkDelayedDrain(_ dmr: Bool) {
      let count = station.framesPerPacket
      let tone = (0..<160).map { Int16(12000 * sin(Double($0) * .pi / 20)) }
      let silence = [Int16](repeating: 0, count: 160)
      codec = Codec(dmr)
      let control = Codec(dmr)
      for _ in 0..<6 {
        _ = codec.encode(tone)
        _ = control.encode(silence)
      }
      held = true
      sent = 0
      nextBurst = 0
      let captured = ContinuousClock.now.advanced(by: .milliseconds(-600))
      for _ in 0..<count {
        partialSince = captured
        precondition(enqueueVoice(codec.encode(tone)))
        _ = control.encode(silence)
      }
      pump()
      precondition(held && sent == count && queue.isEmpty)
      nextBurst = ProcessInfo.processInfo.systemUptime + 1
      up()
      precondition(draining && ticker != nil)
      let reference = (0..<4).map { _ in control.encode(silence) }
      precondition(queue.prefix(4).map { $0.audio } != reference, "No codec carryover")
      // Simulate an overdue timer after a prompt physical release.
      Thread.sleep(forTimeInterval: 0.2)
      ticker?.invalidate()
      ticker = nil
      nextBurst = 0
      pump()
      precondition(!held && sent == count && queue.isEmpty && connected, "Expired codec tail sent")
    }
    func checkPacing() {
      let dmr = CommandLine.arguments.contains("-sceneDMR")
      let longHold = dmr && CommandLine.arguments.contains("-tidLongHold")
      station = Station(
        dmr: dmr, call: "N0ABC", dmrHost: "127.0.0.1", starHost: "127.0.0.1",
        reflector: "REF001", radioID: "1234567", group: longHold ? "3100" : "9990", secret: "fixture")
      precondition(listenOnly)
      accessory.checkConnectionTimers()
      accessory.simulateConnection(0)
      precondition(!accessory.ready)
      join()
      var stalledAt: TimeInterval?
      var started = false
      _ = Timer.scheduledTimer(withTimeInterval: 0.025, repeats: true) { [weak self] timer in
        guard let self, self.foreground, self.connected && self.ready, self.writable else { return }
        precondition(self.station.host == "127.0.0.1" && !self.capturing)
        if !started {
          guard let stalledAt else {
            guard self.accessory.ready else { return }
            if CommandLine.arguments.contains("-lockedTidTest") {
              timer.invalidate()
              self.checkLockedStream()
              return
            }
            self.live = true
            self.checkEchoOpening()
            // Release one sample short of each possible opening frame.
            for n in 0..<self.station.framesPerPacket {
              self.held = true
              self.sent = 0
              self.queue = Array(repeating: LiveFrame(Bytes(repeating: 0, count: 9)), count: n)
              self.samples = Array(repeating: 0.1, count: 159)
              self.up()
              precondition(!self.held && self.sent == 0 && self.queue.isEmpty && self.samples.isEmpty)
              precondition(self.note == "Released before speech. Nothing sent.")
            }
            self.checkButtonOwnership()
            self.codec = Codec(dmr)
            self.checkInterruptedTail()
            stalledAt = ProcessInfo.processInfo.systemUptime
            self.checkMissingInput()
            return
          }
          if self.held { return }
          precondition(ProcessInfo.processInfo.systemUptime - stalledAt >= 1.75)
          precondition(
            self.note.hasPrefix("Microphone stopped") && self.deadline == nil && self.queue.isEmpty)
          self.sent = 0
          // A returning tap or touch-up can beat the timer on a busy run loop.
          for lateTap in [true, false] {
            self.held = true
            self.inputDue = .now.advanced(by: .milliseconds(-100))
            if lateTap {
              self.process([0], arrived: ProcessInfo.processInfo.systemUptime)
            } else {
              self.up()
            }
            precondition(!self.held && self.inputDue == nil && self.sent == 0)
          }
          // Simulate returning after sleep with a fresh mic block or
          // packet timer ahead of the duration callback on the main queue.
          for echo in [true, false] {
            for event in ["tap", "packet", "release", "timer"] {
              self.held = true
              let limit = echo ? 10 : 180
              self.talkClock = TalkClock(online: true, echo: echo,
                start: .now.advanced(by: .seconds(-limit)))
              self.armPressDeadline()
              self.inputDue = .now.advanced(by: .milliseconds(500))
              self.queue = Array(repeating: LiveFrame(Bytes(repeating: 99, count: 9)),
                                 count: self.station.framesPerPacket)
              switch event {
              case "tap": self.process([0.5], arrived: ProcessInfo.processInfo.systemUptime)
              case "packet": self.pump()
              case "release": self.up()
              default: self.deadline?.fire()
              }
              precondition(!self.held && self.deadline == nil && self.inputDue == nil && self.sent == 0)
              precondition(self.queue.isEmpty && self.note.hasPrefix("Time limit reached"))
            }
          }
          let stale = ContinuousClock.now.advanced(by: .milliseconds(-800))
          // Late delivery by the engine and a main-queue stall can add up
          // even when neither delay alone would time out the microphone.
          let host = AVAudioTime.hostTime(forSeconds: 5)
          for queued in [0, 400] {
            self.held = true
            let captured = ContinuousClock.now.advanced(by: .milliseconds(-queued))
            self.processTap([0.5], arrived: ProcessInfo.processInfo.systemUptime,
              captured: captured, host: host,
              firstSample: host - AVAudioTime.hostTime(forSeconds: queued == 0 ? 0.8 : 0.4))
            precondition(!self.held && self.connected && self.sent == 0 &&
              self.note.hasPrefix("Speech delayed"), "accepted old microphone buffer")
          }
          // A driver can supply sequential sample positions without host
          // times. Three short delays must still age the next live tap.
          self.held = true
          let currentTap = ContinuousClock.now
          for i in 0..<3 {
            _ = self.captureClock.oldest(
              callback: currentTap.advanced(by: .milliseconds(-810 + 270 * i)), hostStamp: nil,
              position: Int64(i * 160), frames: 160, sampleRate: 8000)
          }
          self.processTap([0.5], arrived: ProcessInfo.processInfo.systemUptime,
            captured: currentTap, host: host, firstSample: nil, position: 480, sampleRate: 8000)
          precondition(!self.held && self.connected && self.sent == 0 &&
            self.note.hasPrefix("Speech delayed"), "accepted accumulated microphone delay")
          // Normal input latency is counted once, even across a split
          // frame. Invalid and future host times use the callback clock.
          for first in [nil, UInt64(0), host + 1, host - AVAudioTime.hostTime(forSeconds: 0.1)] {
            self.held = true
            self.processor = Speech(rate: 8000)
            let captured = ContinuousClock.now
            self.inputDue = captured.advanced(by: .milliseconds(500))
            self.processTap(Array(repeating: 0.5, count: 80),
              arrived: ProcessInfo.processInfo.systemUptime, captured: captured,
              host: host, firstSample: first)
            let age = self.partialSince!.duration(to: captured)
            precondition(self.held && self.sent == 0 && self.inputDue == captured.advanced(by: .seconds(Self.captureGap)))
            if first == nil || first == 0 || first! > host { precondition(age == .zero) }
            else { precondition(age > .milliseconds(99) && age < .milliseconds(101)) }
            self.cancel()
          }
          // Simulate a delayed tap, a stalled packet timer and release
          // with only a partial frame. None may reach the loopback peer.
          self.held = true
          self.process([0.5], arrived: ProcessInfo.processInfo.systemUptime, captured: stale)
          precondition(!self.held && self.connected && self.live && self.sent == 0)
          self.held = true
          for _ in 0..<self.station.framesPerPacket {
            self.partialSince = stale
            precondition(self.enqueueVoice(Bytes(repeating: 99, count: 9)))
          }
          self.pump()
          precondition(
            !self.held && self.queue.isEmpty && self.sent == 0)
          self.held = true
          self.samples = [0.5]
          self.partialSince = stale
          self.up()
          precondition(!self.held && self.samples.isEmpty && self.sent == 0 && self.connected)
          self.held = true
          self.up()
          precondition(!self.held && self.sent == 0 && self.ticker == nil)
          self.held = true
          self.codec = Codec(dmr)
          // Stall after the first burst. Send only a terminator, then
          // confirm a new press can start cleanly on the same socket.
          let burst = self.station.framesPerPacket
          self.queue = Array(repeating: LiveFrame(Bytes(repeating: 42, count: 9)), count: burst * 2)
          self.pump()
          precondition(self.sent == burst && self.ticker != nil)
          self.queue = self.queue.map { LiveFrame($0.audio, since: stale) }
          self.pump()
          precondition(
            !self.held && self.connected && self.sent == burst && self.ticker == nil
              && self.queue.isEmpty)
          self.checkDelayedDrain(dmr)
          // A TID hold past the former cutoff must survive browsing and
          // drain all original packets on physical release away from Home.
          self.testingButton = true
          self.receiveOnly = false
          self.accessory.simulateConnection(0, tid: true)
          self.homeVisible = true
          self.accessory.simulateLongTIDPress()
          precondition(self.browsingWithTID && self.pressStillValid(), self.note)
          self.sent = 0
          self.nextBurst = 0
          for i in 1...12 { precondition(self.enqueueVoice(Bytes(repeating: UInt8(i), count: 9))) }
          self.pump()
          precondition(self.sent == self.station.framesPerPacket)
          self.homeVisible = false
          self.screenCancelled()
          precondition(self.browsingWithTID && self.pressStillValid(), self.note)
          self.accessory.simulateNotification(0)
          precondition(self.draining && self.held && self.ticker != nil)
          started = true
        } else if !self.held {
          precondition(self.sent == (dmr ? 18 : 16) && self.ticker == nil && self.queue.isEmpty)
          self.stop("Done")
          timer.invalidate()
          SceneCheck.report("paced")
        }
      }
    }
    // Test calls crossing initial acceptance, reconnect and explicit disconnect.
    private func checkHeadsetLoss() {
      precondition(ready && connected && !held && listenOnly && station.host == "127.0.0.1")
      precondition(UserDefaults.standard.bool(forKey: "headsetReturn"))
      // The hardware identity here is synthetic. The live simulator output
      // remains the built-in speaker, which must never satisfy headset mode.
      outputRoute = .headset
      headset.remember(.init(output: "fixture-hfp", mic: "fixture-mic"))
      path = "fixture-hfp"
      held = true
      owner = .aina
      echoMic = true
      queue = [LiveFrame(Bytes(repeating: 99, count: 9))]
      pump()
      precondition(connected && paused && !ready && !live && !held && !permitted && !echoMic)
      precondition(queue.isEmpty && sent == 0 && !buttonOwnsPress && headset.pending)
      for _ in 0..<3 {
        NotificationCenter.default.post(
          name: AVAudioSession.routeChangeNotification, object: session)
        precondition(headset.pending && paused && !ready && connected)
      }
      NotificationCenter.default.post(
        name: AVAudioSession.mediaServicesWereResetNotification, object: session)
      precondition(!headset.pending && paused && !ready)
      changeRoute(.phone)
      precondition(ready && !held && !live && !permitted && connected)
    }
    // Stall simulated input before the first network login. Exercise both
    // orders of screen lock and phone interruption across a socket change.
    private func earlyJoinCheck() {
      precondition(
        station.host == "127.0.0.1" && !listenOnly
          && CommandLine.arguments.contains("-syntheticInput"))
      let lockFirst = CommandLine.arguments.contains("-lockFirst")
      let reset = CommandLine.arguments.contains("-startupReset")
      func mediaLost() {
        NotificationCenter.default.post(
          name: AVAudioSession.mediaServicesWereLostNotification,
          object: AVAudioSession.sharedInstance())
      }
      func mediaReset() {
        NotificationCenter.default.post(
          name: AVAudioSession.mediaServicesWereResetNotification,
          object: AVAudioSession.sharedInstance())
      }
      func call(_ type: AVAudioSession.InterruptionType, _ resume: Bool = false) {
        NotificationCenter.default.post(
          name: AVAudioSession.interruptionNotification, object: AVAudioSession.sharedInstance(),
          userInfo: [
            AVAudioSessionInterruptionTypeKey: type.rawValue,
            AVAudioSessionInterruptionOptionKey: resume
              ? AVAudioSession.InterruptionOptions.shouldResume.rawValue : UInt(0),
          ])
      }
      var pass = 0
      var lockedAt: TimeInterval = 0
      weak var lockedLink: Link?
      _ = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { [weak self] timer in
        guard let self else {
          timer.invalidate()
          return
        }
        if pass == 0 {
          guard self.foreground else { return }
          if reset {
            self.deferTestInput = true
            self.prepare()
            let old = self.generation
            mediaReset()
            self.permissionResult(true, generation: old)
            precondition(!self.pending && !self.ready && !self.paused && self.link == nil)
            self.deferTestInput = false
          }
          self.join()
          precondition(self.joining && self.pending && self.link == nil && !self.ready)
          let aborted = self.generation
          self.stop("Cancelled")
          self.permissionResult(true, generation: aborted)
          precondition(!self.ready && !self.pending && self.link == nil && self.note == "Cancelled")
          self.join()
          self.permissionResult(false, generation: aborted)
          precondition(self.joining && self.pending && self.link == nil && !self.ready)
          let g = self.generation
          if reset {
            mediaLost()
            precondition(self.mediaUnavailable && self.paused && !self.joining && self.link != nil)
            self.permissionResult(true, generation: g)
            precondition(!self.ready && !self.held)
            mediaReset()
            self.scene(.background)
          } else if lockFirst {
            self.scene(.background)
          } else {
            call(.began)
          }
          self.permissionResult(lockFirst, generation: g)
          precondition(self.generation != g && !self.joining && self.link != nil && self.pending)
          precondition(!self.held && !self.live && !self.permitted && !self.capturing)
          pass = 1
          return
        }
        guard self.connected, let link = self.link else { return }
        if pass == 3 {
          // The user stays locked. No further scene or audio notifications.
          precondition(self.link === lockedLink && !self.foreground && !self.held && !self.capturing)
          precondition(!self.permitted)
          if !self.ready || !self.receiveOnly {
            precondition(ProcessInfo.processInfo.systemUptime - lockedAt < 1.5,
                         "Background denial stranded audio until unlock")
            return
          }
          precondition(!self.live && !self.paused && !self.unlockPending && self.receiveOnly && self.mic == "Mic off")
          self.scene(.active)
          precondition(self.live && !self.held)
          precondition(self.playbackTask == .invalid && self.playbackRetry == nil)
          self.denyActivation = true
          self.lastVoiceUptime = -.infinity
          self.scene(.background)
          let remaining = self.playbackRetry
          self.stop("Done")
          precondition(remaining?.isValid == false && self.playbackTask == .invalid)
          call(.ended, true)
          precondition(!self.pending && !self.connected && !self.ready && !self.permitted)
          timer.invalidate()
          UserDefaults.standard.set(true, forKey: "listenOnly")
          SceneCheck.report("early passed")
          return
        }
        if pass == 1 {
          if reset {
            precondition(
              self.paused && !self.ready && self.note == "Audio reset. Tap Resume audio.")
            self.retryAudio()
            precondition(self.paused && !self.ready)
            self.scene(.active)
            self.deferTestInput = true
            self.retryAudio()
            let old = self.generation
            precondition(!self.ready && !self.paused)
            self.settle = RadioDeadline.after(0.1) { preconditionFailure("stale input route") }
            mediaReset()
            self.permissionResult(true, generation: old)
            precondition(self.paused && !self.ready && self.settle?.isValid == false)
            self.deferTestInput = false
            self.retryAudio()
            precondition(self.ready && self.live && !self.held)
            // A release tail is still queued when the audio server disappears.
            self.owner = .aina
            self.held = true
            self.draining = true
            self.queue = [LiveFrame(Bytes(repeating: 42, count: 9))]
            mediaLost()
            let lostGeneration = self.generation
            mediaLost()
            precondition(self.generation == lostGeneration && self.mediaUnavailable)
            precondition(
              !self.held && !self.draining && !self.buttonOwnsPress && self.queue.isEmpty)
            call(.began)
            call(.ended, true)
            self.retryAudio()
            precondition(self.paused && !self.ready && !self.live && self.link === link)
            mediaReset()
            precondition(!self.mediaUnavailable && self.paused && !self.ready)
            self.retryAudio()
            precondition(self.ready && self.live && !self.held && self.link === link)
            call(.began)
            self.scene(.background)
          } else if lockFirst {
            precondition(self.ready && self.receiveOnly && !self.foreground)
            call(.began)
          } else {
            precondition(self.interrupted && self.paused && !self.ready)
            self.scene(.background)
          }
          link.transportLost(routeChanged: true)
          precondition(self.pending && !self.connected && self.paused)
          pass = 2
          return
        }
        precondition(
          self.interrupted && self.paused && !self.held && !self.ready && !self.foreground)
        if reset {
          mediaReset()
          call(.ended, true)
          precondition(self.paused && !self.ready && self.connected)
          self.scene(.active)
          self.retryAudio()
          precondition(self.ready && self.live && !self.held)
          call(.began)
          self.scene(.background)
        }
        call(.ended, true)
        precondition(
          self.connected && self.ready && self.receiveOnly && !self.held && !self.permitted)
        self.scene(.active)
        precondition(self.ready && self.live && !self.held && !self.capturing)
        call(.began)
        call(.ended)
        precondition(self.paused && !self.ready && !self.permitted)
        self.retryAudio()
        precondition(self.ready && self.live && !self.held && self.queue.isEmpty)
        // Local-only race checks. No mic tap or speech should ever start.
        self.serial += 1
        self.playPermit(.regular, press: self.serial)
        link.ageForTest(RadioDeadline.freshness + 1)
        self.permitFinished(self.serial)
        precondition(self.checkingLink && !self.held && !self.cuePending && !self.capturing)
        link.ageForTest(0)
        link.checkFreshness()
        self.serial += 1
        self.playPermit(.regular, press: self.serial)
        var peer = self.station
        peer.call = "N0XYZ"
        peer.radioID = "7654321"
        var other = peer
        other.group = "3100"
        other.reflector = "REF030"
        func header(_ station: Station) -> Bytes {
          station.dmr ? Terminal().frame(0x911, station.header) : station.dplus(27, 0)
        }
        link.accept(header(other))
        precondition(self.held && self.cuePending && !self.capturing)
        link.accept(header(peer))
        precondition(!self.held && !self.cuePending && !self.capturing && self.queue.isEmpty)
        self.permitFinished(self.serial)
        precondition(!self.held && !self.capturing && self.sent == 0)
        // Lock, transient background denial and both UIKit / scene unlock orders.
        for uiFirst in [false, true] {
          self.denyActivation = true
          self.applicationActivity(false)
          self.scene(.background)
          precondition(self.paused && self.unlockPending && !self.permitted && !self.held)
          if uiFirst { self.applicationActivity(true) } else { self.scene(.active) }
          precondition(self.paused && !self.permitted)
          if uiFirst { self.scene(.active) } else { self.applicationActivity(true) }
          precondition(self.ready && self.live && !self.held && self.link === link)
          let running = self.engine
          self.scene(.background)
          precondition(self.ready && self.receiveOnly && !self.permitted && self.engine === running)
          self.scene(.active)
          precondition(self.engine === running && self.live && self.captureEngine == nil)
        }
        // Repeated refusal exhausts the bounded retries. Unlock still works.
        self.denyActivation = true
        self.scene(.background)
        for _ in 0..<3 {
          self.denyActivation = true
          guard let retry = self.playbackRetry else { preconditionFailure() }
          retry.fire()
          precondition(self.paused && self.unlockPending && !self.permitted && !self.capturing)
        }
        precondition(self.playbackRetry == nil && self.playbackTask == .invalid)
        self.scene(.active)
        precondition(self.ready && self.live && !self.held)
        // A call can start after the lock transition was denied audio.
        // Exercise both hangup orders and a second background denial.
        for order in 0...2 {
          self.denyActivation = true
          self.scene(.background)
          precondition(self.paused && self.unlockPending)
          let pendingRetry = self.playbackRetry
          call(.began)
          precondition(pendingRetry?.isValid == false && self.playbackTask == .invalid)
          if order == 0 { self.scene(.active) }
          if order == 2 { self.denyActivation = true }
          call(.ended, true)
          if order == 1 { precondition(self.ready && self.receiveOnly) }
          if order == 2 { precondition(self.paused && self.unlockPending) }
          if order != 0 { self.scene(.active) }
          precondition(self.ready && self.live && !self.paused && !self.unlockPending,
                       "Allowed hangup stranded the lock-screen audio retry")
          precondition(self.link === link && !self.held && !self.capturing && self.queue.isEmpty)
        }
        self.denyActivation = true
        self.scene(.background)
        call(.began)
        call(.ended)
        self.scene(.active)
        precondition(self.paused && !self.unlockPending && !self.permitted)
        self.retryAudio()
        // Model a headset that disappears without a route notification as
        // the audio category changes. The simulator offers its speaker.
        let duplex = HeadsetReturn.Route(output: "fixture-hfp", mic: "fixture-mic")
        self.headset.remember(duplex)
        self.scene(.background)
        precondition(self.paused && !self.ready && !self.live && self.link === link)
        self.retryAudio()
        precondition(self.paused && !self.permitted)
        self.scene(.active)
        self.retryAudio()
        precondition(self.ready && self.live && !self.held)
        self.scene(.background)
        precondition(self.ready && self.receiveOnly)
        self.headset.remember(.init(output: duplex.output, mic: nil))
        self.scene(.active)
        precondition(self.paused && !self.ready && !self.permitted && self.link === link)
        self.retryAudio()
        precondition(self.ready && self.live && !self.held && self.link === link)
        self.denyActivation = true
        self.lastVoiceUptime = ProcessInfo.processInfo.systemUptime
        self.scene(.background)
        precondition(self.ready && !self.permitted)
        lockedAt = ProcessInfo.processInfo.systemUptime
        lockedLink = link
        pass = 3
      }
    }
    private func checkCallDuringLogin() {
      precondition(pending && station.host == "127.0.0.1" && listenOnly)
      func call(_ type: AVAudioSession.InterruptionType, resume: Bool = false) {
        NotificationCenter.default.post(
          name: AVAudioSession.interruptionNotification,
          object: AVAudioSession.sharedInstance(),
          userInfo: [
            AVAudioSessionInterruptionTypeKey: type.rawValue,
            AVAudioSessionInterruptionOptionKey: resume
              ? AVAudioSession.InterruptionOptions.shouldResume.rawValue : UInt(0),
          ])
      }
      var pass = 0
      call(.began)
      precondition(paused && !ready && pending && !permitted)
      _ = Timer.scheduledTimer(withTimeInterval: 0.04, repeats: true) { [weak self] timer in
        guard let self, self.foreground, self.connected, let link = self.link else { return }
        precondition(self.paused && !self.ready && !self.held && !self.live && !self.permitted)
        precondition(self.mic == "Inactive" && self.speaker == "Inactive")
        self.screenPressed()
        self.buttonEvent(.press)
        precondition(!self.held && !self.capturing)
        switch pass {
        case 0:
          precondition(self.note == "Audio interrupted.")
          call(.ended, resume: true)
          precondition(self.ready && !self.paused && !self.permitted)
          // Stop the engine while retaining the same output UID. A route
          // notification must not leave the console reporting silent RX.
          self.engine.stop()
          precondition(self.path == self.signature)
          NotificationCenter.default.post(
            name: AVAudioSession.routeChangeNotification, object: self.session)
          precondition(self.paused && !self.ready && !self.permitted && self.link === link)
          // Engine configuration can change before the interruption begins.
          self.scene(.background)
          call(.began)
          precondition(self.paused && self.interrupted && !self.held)
          call(.ended, resume: true)
          guard self.ready && !self.paused && self.receiveOnly && !self.permitted
            && !self.capturing && self.link === link else {
            SceneCheck.report("same-route engine stop stranded locked playback")
            timer.invalidate()
            return
          }
          // Refused, duplicate and unrelated later ends cannot restart it.
          self.engine.stop()
          NotificationCenter.default.post(name: .AVAudioEngineConfigurationChange, object: self.engine)
          call(.began)
          call(.ended)
          call(.ended, resume: true)
          precondition(self.paused && !self.ready && !self.permitted)
          self.scene(.active)
          self.retryAudio()
          precondition(self.ready && !self.paused && !self.held && self.link === link)
          self.engine.stop()
          self.routeLost()
          precondition(self.engineStop != nil)
          self.engineStop?.deadline = .now.advanced(by: .seconds(-1))
          call(.began)
          call(.ended, resume: true)
          precondition(self.paused && !self.ready && self.engineStop == nil)
          self.retryAudio()
          precondition(self.ready && !self.held && self.link === link)
          self.checkHeadsetLoss()
          // A call interrupts a verified headset. The simulator still
          // routes to the speaker and must stay paused after shouldResume.
          self.outputRoute = .headset
          let previous = HeadsetReturn.Route(output: "fixture-out", mic: "fixture-in")
          self.headset.remember(previous)
          call(.began)
          precondition(self.headset.required == previous && !self.headset.pending)
          call(.ended, resume: true)
          precondition(self.paused && self.connected && !self.ready && !self.live)
          // The built-in speaker must not consume a future same-headset return.
          guard self.headset.pending else {
            SceneCheck.report("Lost headset identity on interrupted playback")
            timer.invalidate()
            return
          }
          call(.began)
          call(.began)
          NotificationCenter.default.post(name: AVAudioSession.routeChangeNotification, object: self.session)
          precondition(self.interrupted && self.headset.pending && !self.ready && !self.held)
          call(.ended, resume: true)
          precondition(self.headset.pending && self.paused && !self.ready && !self.permitted)
          var probe = self.headset
          precondition(!probe.begin(output: "unrelated", eligible: true))
          precondition(probe.begin(output: previous.output, eligible: true))
          precondition(probe.matches(previous))
          precondition(!probe.matches(.init(output: previous.output, mic: "different")))
          call(.began)
          call(.ended)
          call(.ended, resume: true)
          precondition(!self.headset.pending && self.paused && !self.held && !self.permitted)
          self.changeRoute(.phone)
          precondition(self.ready && !self.permitted && self.headset.required == nil)
          call(.began)
          link.transportLost()
          let waiting = self.note
          call(.ended)
          precondition(self.pending && self.paused && self.note == waiting)
        case 1:
          precondition(self.note == "Audio paused. Tap Resume audio.")
          self.retryAudio()
          precondition(self.ready && !self.permitted)
          link.transportLost()
          // While the socket is reconnecting, a call can stop the engine
          // just before iOS posts the interruption notification.
          self.scene(.background)
          precondition(self.pending && !self.connected && self.ready)
          self.engine.stop()
          NotificationCenter.default.post(name: .AVAudioEngineConfigurationChange, object: self.engine)
          precondition(self.paused && !self.ready)
          call(.began)
          call(.ended, resume: true)
          guard self.ready && !self.paused && self.receiveOnly && !self.permitted
            && !self.capturing && self.pending && self.link === link else {
            SceneCheck.report("engine stopped during reconnect left locked playback paused")
            timer.invalidate()
            return
          }
          // An explicit denial wins over a duplicate end notification,
          // even while network progress owns the visible status line.
          let progress = self.note
          self.engine.stop()
          NotificationCenter.default.post(name: .AVAudioEngineConfigurationChange, object: self.engine)
          call(.began)
          precondition(self.pauseReason == "Audio interrupted." && self.note == progress)
          call(.ended)
          call(.ended, resume: true)
          self.scene(.active)
          precondition(self.paused && !self.ready && self.pending && self.note == progress)
          self.retryAudio()
          precondition(self.ready && self.receiveOnly && !self.permitted && self.link === link)
          call(.began)
        case 2:
          precondition(self.note == "Audio interrupted.")
          NotificationCenter.default.post(
            name: AVAudioSession.mediaServicesWereResetNotification,
            object: AVAudioSession.sharedInstance())
          link.transportLost()
          call(.ended, resume: true)
          precondition(self.paused && !self.ready)
        case 3:
          precondition(self.note == "Audio reset. Tap Resume audio.")
          var source = self.station
          source.call = "N0XYZ"
          source.radioID = "1234321"
          let peer = Terminal()
          func frame(_ n: UInt32) {
            let bits = Bytes(repeating: 0, count: source.dmr ? 27 : 9)
            if source.dmr {
              link.accept(peer.frame(n == 0 ? 0x911 : 0x920, n == 0 ? source.header : bits))
            } else {
              link.accept(source.dplus(50, n, bits))
            }
          }
          // A new socket logged in while the interrupted path was paused.
          // End arrives ahead of the last voice. No tail may cross resume.
          func deferredEnd(_ last: UInt32) {
            if source.dmr { peer.voice &+= 1 }
            link.accept(source.dmr ? peer.frame(0x912) : source.dplus(50, last + 2, end: true))
            precondition(link.bufferedTerminalSpeech)
          }
          func checkLateTail(_ last: UInt32) {
            let before = self.decodedBlocks
            precondition(self.ready && !self.permitted && !link.bufferedTerminalSpeech)
            precondition(link.terminal.caller == nil && link.terminal.stream == nil)
            let next = peer.voice
            if source.dmr { peer.voice &-= 2 }
            frame(last + 1)
            if source.dmr { peer.voice = next }
            precondition(self.decodedBlocks == before && self.liveQueue.backlog == 0)
          }
          frame(0)
          frame(1)
          deferredEnd(1)
          self.retryAudio()
          precondition(self.ready && self.mic == "Mic off")
          checkLateTail(1)
          frame(0)
          frame(1)
          let firstLevel = self.leveling
          self.homeVisible = true
          precondition(self.meter.visible)
          // Change turns faster than the player can drain. Keep every decoded
          // sample and reset the gain, but don't stack another 80 ms per turn.
          let initial = self.liveQueue.backlog
          let packet = source.dmr ? 480 : 160
          precondition(initial == 640 + packet)
          for _ in 0..<6 {
            let previous = self.leveling
            self.meter.reset()
            self.meter.sample(1)
            self.meter.sample(1)
            link.turnEnded?()
            link.receive?(Bytes(repeating: 0, count: source.dmr ? 27 : 9))
            let measured = self.rxStats.running.power
            precondition(measured.samples == packet)
            precondition(self.meter.level == Float(measured.magnitude) / 32768)
            if let previous { precondition(self.leveling != nil && self.leveling !== previous) }
          }
          let added = self.liveQueue.backlog - initial
          precondition(added >= 6 * packet && added < 6 * packet + 640)
          // No completions after a short caller. The next packet must
          // restart local output without rejoining or dropping the first word.
          self.liveQueue.reset()
          let beforeSleep = LiveQueue.now - 2
          let delayed = self.liveQueue.append(800, at: beforeSleep)!
          let stale = self.liveQueue.append(800, at: beforeSleep)!
          self.liveQueue.complete(delayed, at: beforeSleep + 0.1)
          precondition(self.liveQueue.stalled(at: LiveQueue.now))
          let activeLevel = self.leveling
          precondition(activeLevel != nil)
          let beforeStall = self.decodedBlocks
          link.receive?(Bytes(repeating: 0, count: source.dmr ? 27 : 9))
          self.liveQueue.complete(stale)
          precondition(self.liveQueue.backlog == 640 + packet && self.player.isPlaying)
          precondition(self.decodedBlocks == beforeStall + packet / 160)
          precondition(self.rxStats.running.queueResets == 1 && self.link === link)
          precondition(self.leveling === activeLevel, "Stalled output reset the caller's gain")
          // Force overflow with no elapsed time or change of speaker.
          _ = self.liveQueue.append(9600 - self.liveQueue.backlog)
          link.receive?(Bytes(repeating: 0, count: source.dmr ? 27 : 9))
          precondition(self.liveQueue.backlog == packet && self.needsPrime)
          link.receive?(Bytes(repeating: 0, count: source.dmr ? 27 : 9))
          precondition(!self.needsPrime && self.leveling === activeLevel)
          precondition(self.liveQueue.backlog >= 640 + packet)
          // A settings change must not clear the audio queue, the peak
          // meter or the running caller. Only the comparison restarts.
          let queued = self.liveQueue.backlog
          let priorSamples = self.rxStats.running.power.samples
          self.applyReceiveLevel(false)
          precondition(self.leveling == nil && self.liveQueue.backlog == queued)
          link.receive?(Bytes(repeating: 0, count: source.dmr ? 27 : 9))
          precondition(self.rxStats.running.levelingEnabled == false)
          precondition(self.rxStats.running.power.samples == priorSamples + packet)
          self.applyReceiveLevel(true)
          let fresh = self.leveling
          precondition(fresh != nil && fresh !== activeLevel)
          self.applyReceiveLevel(true)
          precondition(self.leveling === fresh)
          link.receive?(Bytes(repeating: 0, count: source.dmr ? 27 : 9))
          precondition(self.rxStats.running.levelingEnabled == true)
          precondition(self.rxStats.running.power.samples == priorSamples + 2 * packet)
          precondition(self.liveQueue.backlog == queued + 2 * packet && self.link === link)
          self.silence(true)
          precondition(self.skipping && self.liveQueue.backlog == 0)
          precondition(self.rxStats.running.active)
          call(.began)
          let interruptedReading = self.rxStats.running
          precondition(!interruptedReading.active && !self.rxStats.scheduled)
          frame(2)
          precondition(self.rxStats.running == interruptedReading)
          call(.ended, resume: true)
          frame(3)
          precondition(self.ready && self.skipping && self.liveQueue.backlog == 0)
          link.accept(source.dmr ? peer.frame(0x912) : source.dplus(50, 4, end: true))
          precondition(!self.skipping && self.leveling == nil)
          frame(0)
          frame(1)
          if let firstLevel {
            precondition(self.leveling != nil && self.leveling !== firstLevel)
          }
          precondition(!self.skipping && self.liveQueue.backlog > 0)
          self.silence(true)
          self.lastPacket -= 1
          frame(2)
          precondition(!self.skipping && self.liveQueue.backlog > 0)
          self.archive.setEnabled(false)
          self.homeVisible = false
          self.silence(false)
          let before = self.decodedBlocks
          self.lastActivity = -.infinity
          let prior = self.rxStats.running.blocks
          let beforeMute = self.rxStats.running.playback
          for n: UInt32 in 3...15 { frame(n) }
          precondition(self.rxStats.running.blocks > prior)
          precondition(self.decodedBlocks == before && self.liveQueue.backlog == 0)
          precondition(self.lastActivity.isFinite && self.heard.first == self.caller)
          self.homeVisible = true
          frame(16)
          precondition(self.decodedBlocks > before && self.liveQueue.backlog == 0)
          precondition(self.meter.scheduled)
          self.meter.reset()
          let decoded = self.decodedBlocks
          let filled = self.rxStats.running.filled
          let power = self.rxStats.running.power
          link.receive?([])
          precondition(self.rxStats.running.power == power)
          precondition(self.rxStats.running.filled == filled + 1)
          // Muted speech and concealment must not change the paired levels.
          precondition(self.rxStats.running.playback == beforeMute)
          precondition(self.decodedBlocks > decoded && !self.meter.scheduled)
          self.silence(false)
          self.homeVisible = false
          frame(17)
          precondition(self.liveQueue.backlog >= 640 && !self.needsPrime)
          // A gap before packet 19 keeps it in the reorder buffer. Neither
          // that payload nor its missing predecessor belongs after resume.
          call(.began)
          if source.dmr { peer.voice &+= 1 }
          frame(19)
          precondition(link.bufferedTerminalSpeech)
          let priorBlocks = self.decodedBlocks
          call(.ended, resume: true)
          let next = peer.voice
          if source.dmr { peer.voice &-= 2 }
          frame(18)
          if source.dmr { peer.voice = next }
          precondition(
            self.decodedBlocks == priorBlocks && self.liveQueue.backlog == 0,
            "Interrupted terminal audio reached the decoder")
          frame(20)
          precondition(self.decodedBlocks > priorBlocks && self.liveQueue.backlog > 0)
          // Also test a held end across the DPlus sequence rollover.
          call(.began)
          deferredEnd(20)
          call(.ended, resume: true)
          checkLateTail(20)
          // Unmute before a missing packet arrives. Neither that packet
          // nor the buffered successor may play, even on the same call.
          frame(0)
          frame(1)
          self.silence(false)
          if source.dmr { peer.voice &+= 1 }
          frame(3)
          precondition(self.muted && link.bufferedTerminalSpeech)
          let mutedCount = self.decodedBlocks
          self.silence(false)
          precondition(!self.muted && !link.bufferedTerminalSpeech)
          let unmuted = peer.voice
          if source.dmr { peer.voice &-= 2 }
          frame(2)
          if source.dmr { peer.voice = unmuted }
          precondition(self.decodedBlocks == mutedCount && self.liveQueue.backlog == 0)
          frame(4)
          precondition(self.decodedBlocks > mutedCount && self.liveQueue.backlog > 0)
          link.accept(source.dmr ? peer.frame(0x912) : source.dplus(50, 5, end: true))
          for reset in [false, true] {
            frame(0)
            frame(1)
            precondition(self.liveQueue.backlog > 0)
            if reset {
              NotificationCenter.default.post(
                name: AVAudioSession.mediaServicesWereResetNotification, object: self.session)
            } else {
              self.routeLost()
            }
            precondition(self.paused && !self.ready && self.connected)
            if source.dmr { peer.voice &+= 1 }
            frame(3)
            precondition(link.bufferedTerminalSpeech)
            let count = self.decodedBlocks
            self.retryAudio()
            precondition(self.ready && !link.bufferedTerminalSpeech && self.liveQueue.backlog == 0)
            let after = peer.voice
            if source.dmr { peer.voice &-= 2 }
            frame(2)
            if source.dmr { peer.voice = after }
            precondition(self.decodedBlocks == count && self.liveQueue.backlog == 0)
            frame(4)
            precondition(self.decodedBlocks > count && self.liveQueue.backlog > 0)
            link.accept(source.dmr ? peer.frame(0x912) : source.dplus(50, 5, end: true))
          }
          call(.began)
          self.stop("Done")
          call(.ended, resume: true)
          precondition(
            !self.pending && !self.connected && !self.ready && !self.permitted
              && self.note == "Done")
          timer.invalidate()
          SceneCheck.report("interruption passed")
        default: preconditionFailure()
        }
        pass += 1
      }
    }
    private func checkLoginMove() {
      precondition(station.host == "127.0.0.1" && listenOnly && pending)
      guard let link else { preconditionFailure() }
      let roaming = CommandLine.arguments.contains("-wifiRoam")
      link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(1))
      let report = URL.documentsDirectory.appendingPathComponent("scene.txt")
      var step = 0
      _ = Timer.scheduledTimer(withTimeInterval: 0.025, repeats: true) { [weak self] timer in
        guard let self, self.link === link else { preconditionFailure() }
        precondition(!self.permitted && !self.held && !self.live && !self.capturing)
        if self.connected {
          precondition(step == 2 && self.writable && !self.pending)
          timer.invalidate()
          self.stop("Done")
          link.setupPath(available: true, primary: .cellular)
          precondition(!self.connected && !self.pending && !self.ready)
          SceneCheck.report("passed")
          return
        }
        precondition(self.pending && !self.writable)
        if (try? String(contentsOf: report, encoding: .utf8)) == "hint" + String(step) {
          SceneCheck.report("checking")
          link.pathPreference(true)
          link.pathPreference(true)
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
            link.pathPreference(false)
          }
          DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) {
            SceneCheck.report(link.readySocketForTest ? "kept" + String(step) : "retry")
          }
          return
        }
        if let message = try? String(contentsOf: report, encoding: .utf8),
          message == "move" + String(step)
        {
          if roaming {
            // The loopback socket has already exchanged IPv4 login data.
            // An IPv6-only change must not retire it before authentication.
            precondition(link.readySocketForTest)
            link.setupPath(available: true, primary: .wifi, gateways: [WiFiRoute.fixture(7 + step)[1]])
            precondition(link.readySocketForTest, "IPv6 update retired IPv4 login")
          }
          link.setupPath(available: true, primary: nil)
          for _ in 0..<2 {
            link.setupPath(
              available: true, primary: roaming || step == 1 ? .wifi : .cellular,
              gateways: WiFiRoute.fixture(step + 2))
          }
          precondition(self.note.contains(step == 0 ? "1 s" : "2 s"))
          SceneCheck.report("moved" + String(step))
          if step == 1 && CommandLine.arguments.contains("-bounceRetry") {
            for delay in [0.1, 0.45] {
              DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                link.setupPath(available: false, primary: nil)
                link.setupPath(available: false, primary: nil)
                precondition(self.pending && !self.permitted && !self.connected)
              }
              DispatchQueue.main.asyncAfter(deadline: .now() + delay + 0.15) {
                link.setupPath(available: true, primary: .wifi)
                link.setupPath(available: true, primary: .wifi)
                precondition(self.pending && !self.permitted && !self.connected)
              }
            }
          }
          step += 1
        }
      }
    }
    private func checkGroupChange() {
      station.group = "91"
      join()
      var step = 0
      var heardAt: TimeInterval?
      var checkedFirst = false
      _ = Timer.scheduledTimer(withTimeInterval: 0.025, repeats: true) { [weak self] timer in
        guard let self, let link = self.link else { return }
        if step == 0 {
          guard self.foreground, self.connected, self.ready else { return }
          if CommandLine.arguments.contains("-missingGroupEnd") {
            let now = ProcessInfo.processInfo.systemUptime
            let expected = checkedFirst ? 18 : 9
            guard self.decodedBlocks >= expected else { return }
            precondition(self.decodedBlocks == expected)
            if heardAt == nil {
              precondition(!self.retargetBrandMeister("3100"))
              heardAt = now
              SceneCheck.report(checkedFirst ? "rekeyed" : "first voice")
            }
            guard now - heardAt! > RadioDeadline.rewindIdle + 0.12 else { return }
            if !checkedFirst {
              checkedFirst = true
              heardAt = nil
              SceneCheck.report("repeat")
              return
            }
          }
          precondition(!self.retargetBrandMeister("9990"))
          precondition(!self.retargetBrandMeister("Direct 1987654"))
          precondition(self.retargetBrandMeister("3100"))
          precondition(!self.connected && self.pending && !link.writable && !self.permitted)
          link.speak(Bytes(repeating: 0, count: 27))
          step = 1
          if CommandLine.arguments.contains("-cancelGroup") {
            timer.invalidate()
            self.stop("Cancelled")
            precondition(!self.connected && !self.pending && self.link == nil)
            SceneCheck.report("cancelled")
            return
          }
          if CommandLine.arguments.contains("-pathGap") || CommandLine.arguments.contains("-pathReturn") {
            link.setupPath(available: false, primary: nil)
            if CommandLine.arguments.contains("-pathReturn") {
              link.setupPath(available: true, primary: .wifi)
            }
          }
          if CommandLine.arguments.contains("-moveGroup") { link.betterPathAvailable() }
          if CommandLine.arguments.contains("-preferGroup") {
            link.pathPreference(true)
            link.pathPreference(true)
          }
          if CommandLine.arguments.contains("-withdrawGroup") {
            link.pathPreference(true)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { link.pathPreference(false) }
          }
        } else if self.pending {
          precondition(!self.connected && !self.permitted && !link.writable && self.caller.isEmpty)
        } else if self.connected {
          precondition(
            self.station.group == "3100" && link.station.group == "3100" && link.writable)
          if step == 1 {
            if CommandLine.arguments.contains("-pathGap") {
              precondition(link.holdingOnViablePath)
              precondition(self.checkingLink, "switch cleared missing-path PTT block")
              link.checkFreshness()
              precondition(self.checkingLink)
              link.setupPath(available: true, primary: .wifi)
            }
            if CommandLine.arguments.contains("-pathGap") || CommandLine.arguments.contains("-pathReturn") {
              precondition(self.checkingLink && !self.permitted)
              SceneCheck.report("checking")
              step = 3
              return
            }
          }
          if step == 3 && self.checkingLink { return }
          if step == 1 || step == 3 {
            precondition(!self.checkingLink)
            SceneCheck.report("ready")
            step = 2
          }
          guard !self.caller.isEmpty else { return }
          precondition(self.caller == "7654321" && self.heard == ["7654321"])
          precondition(!self.retargetBrandMeister("91"))
          timer.invalidate()
          self.stop("Done")
          SceneCheck.report("passed")
        }
      }
    }
    func checkHandoff() {
      let dmr = CommandLine.arguments.contains("-sceneDMR")
      station = Station(
        dmr: dmr, call: "N0ABC", dmrHost: "127.0.0.1", starHost: "127.0.0.1",
        reflector: "REF001", radioID: "1234567", group: "9990", secret: "fixture")
      if dmr && CommandLine.arguments.contains("-groupChange") {
        precondition(listenOnly)
        checkGroupChange()
        return
      }
      if CommandLine.arguments.contains("-earlyJoin") {
        station.group = "91"
        UserDefaults.standard.set(false, forKey: "listenOnly")
        earlyJoinCheck()
        return
      }
      precondition(listenOnly)
      if CommandLine.arguments.contains("-callDuringLogin") { station.group = "91" }
      join()
      if CommandLine.arguments.contains("-routeSwitch") {
        checkLoginMove()
        return
      }
      if CommandLine.arguments.contains("-callDuringLogin") {
        checkCallDuringLogin()
        return
      }
      var step = 0
      let changedHeadset = CommandLine.arguments.contains("-preferNetwork")
      if CommandLine.arguments.contains("-shortLogins") {
        var drops = 0
        _ = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { [weak self] timer in
          guard let self, self.connected, let link = self.link else { return }
          precondition(self.station.host == "127.0.0.1" && self.listenOnly && !self.held)
          drops += 1
          link.transportLost()
          precondition(!self.connected && !self.live && !self.writable)
          if drops <= 6 {
            precondition(self.pending)
          } else {
            timer.invalidate()
            precondition(!self.pending && self.link == nil && !self.ready && !self.permitted)
            precondition(self.note.contains("tap Connect"))
            SceneCheck.report("short logins stopped")
          }
        }
        return
      }
      var switches = CommandLine.arguments.contains("-repeatHandoff") ? 8 : 0
      _ = Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { [weak self] timer in
        guard let self, let link = self.link, self.foreground, self.connected, step != 1
        else { return }
        if step == 2 && changedHeadset {
          precondition(self.paused && !self.ready && !self.live && !self.permitted)
          precondition(self.note == "Headset changed. Tap Resume audio.")
          self.retryAudio()
          precondition(self.ready && !self.paused)
        }
        guard self.ready else { return }
        precondition(self.receiveOnly && !self.live && !self.permitted && !self.held)
        switch step {
        case 0:
          precondition(self.writable && self.station.host == "127.0.0.1")
          if CommandLine.arguments.contains("-wifiSession") {
            link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(1))
            link.setupPath(available: true, primary: nil)
            if CommandLine.arguments.contains("-routerGap") {
              link.setupPath(available: false, primary: nil)
              link.setupPath(available: true, primary: .wifi)
              link.confirmPathForTest()
            }
            link.setupPath(
              available: true, primary: .wifi, gateways: WiFiRoute.fixture(1).reversed())
            // The local UDP peer is IPv4. IPv6-only churn must not
            // cause a reconnect or erase the original IPv4 gateway.
            link.setupPath(available: true, primary: .wifi, gateways: [WiFiRoute.fixture(2)[1]])
            precondition(self.connected && !self.pending && link.writable)
          }
          if CommandLine.arguments.contains("-stalePath") {
            link.setupPath(available: true, primary: dmr ? .wifi : .cellular)
            link.setupPath(available: true, primary: dmr ? .cellular : .wifi)
            precondition(self.connected && !self.pending && link.writable)
            link.setupPath(available: true, primary: dmr ? .wifi : .cellular)
          }
          self.echoMic = dmr
          self.receiveOnly = false
          self.live = true
          precondition(self.permitted)
          if CommandLine.arguments.contains("-routerGap") {
            for _ in 0..<2 { link.setupPath(available: false, primary: nil) }
            link.checkFreshness()
            self.down()
            precondition(self.connected && self.checkingLink && !self.permitted && !self.held && !self.cuePending)
            link.setupPath(available: true, primary: .wifi)
            self.down()
            precondition(self.checkingLink && !self.permitted && !self.held && !self.cuePending)
            link.confirmPathForTest()
            precondition(self.permitted && !self.checkingLink && !self.held)
          }
          link.ageForTest(12)
          self.down()
          precondition(!self.held && !self.permitted && self.checkingLink)
          link.accept([255, 254])
          precondition(self.checkingLink)
          if dmr {
            link.accept(Terminal().frame(0))
            precondition(self.checkingLink && !self.permitted)
            link.expectRewindReplyForTest()
          }
          link.accept(dmr ? Terminal().frame(0, []) : [3, 96, 0])
          precondition(self.permitted && !self.held && !self.checkingLink)
          self.held = true
          link.ageForTest(12)
          link.checkFreshness()
          precondition(self.checkingLink && self.permitted && self.held)
          self.draining = true
          self.queue =
            (0..<self.station.framesPerPacket).map { n in
              LiveFrame((0..<9).map { UInt8(n * 9 + $0) })
            }
            + Array(
              repeating: LiveFrame(Bytes(repeating: 99, count: 9)),
              count: self.station.framesPerPacket)
          self.pump()
          precondition(
            self.held && self.queue.count == self.station.framesPerPacket && self.ticker != nil)
          // Lose the path before even the shortest (20 ms) next packet is due.
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.005) {
            self.rxStats.add(
              bytes: 9, width: 9, m17: false, echo: false, repaired: false,
              now: ProcessInfo.processInfo.systemUptime)
            precondition(self.rxStats.running.active)
            let stalePath = CommandLine.arguments.contains("-stalePath")
            let roaming = CommandLine.arguments.contains("-wifiSession") || stalePath
            if stalePath {
              link.speechAgeForTest(0.05)
              link.setupPath(available: true, primary: dmr ? .cellular : .wifi)
              precondition(self.connected && self.held && self.checkingLink)
              precondition(link.handoffPendingForTest)
              link.speechAgeForTest(2)
              if dmr {
                link.checkFreshness()
              } else {
                link.setupPath(available: true, primary: .cellular)
                precondition(self.connected && self.held && !link.handoffPendingForTest)
                link.setupPath(available: true, primary: .wifi)
              }
            } else if roaming {
              link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(1) + WiFiRoute.fixture(2))
              precondition(self.connected && self.held && !link.handoffPendingForTest)
              if CommandLine.arguments.contains("-routerGap") {
                link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.unspecified)
                precondition(self.connected && self.held && !link.handoffPendingForTest)
                // The old socket remains viable while default path reports
                // either no network or a brief cellular detour.
                link.ageForTest(0)
                link.checkFreshness()
                link.setupPath(available: dmr, primary: dmr ? .cellular : nil)
                link.setupPath(available: true, primary: .wifi)
                precondition(self.connected && self.held)
              }
              for _ in 0..<2 {
                link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(2))
              }
            } else if changedHeadset {
              // Inject a formerly verified identity different from the
              // simulator's real playback output to exercise the UID guard.
              self.headset.remember(.init(output: "old-output", mic: "old-mic"))
              link.betterPathAvailable()
            } else {
              link.transportLost()
            }
            if !roaming { link.pathUnavailable(true) }
            precondition(
              self.rxStats.running == ReceiveSummary() && !self.rxStats.scheduled
                && self.caller.isEmpty)
            self.up()
            self.down()
            precondition(
              !self.held && self.pending && !self.connected && !self.writable && !self.live)
            precondition(
              self.ticker == nil && self.queue.isEmpty && !self.draining && !self.echoMic
                && self.receiveOnly)
            precondition(self.session.category == .playback && !self.permitted)
            precondition(self.paused == changedHeadset && self.ready != changedHeadset)
            precondition(!self.checkingLink)
            if !roaming { link.pathUnavailable(false) }
            step = 2
          }
          step = 1
        case 2:
          self.pump()
          self.up()
          self.down()
          precondition(self.queue.isEmpty && !self.held && self.listenOnly && !self.echoMic)
          if switches > 0 {
            switches -= 1
            // Exercise repeated network changes, including duplicate callbacks.
            link.transportLost(routeChanged: true)
            link.transportLost(routeChanged: true)
            precondition(self.pending && !self.connected && !self.live && !self.permitted)
            return
          }
          self.stop("Done")
          link.online?()
          link.failed?("Stale failure")
          link.recovering?(1)
          link.activity?()
          precondition(!self.connected && !self.pending && !self.ready && self.note == "Done")
          precondition(self.lastActivity == -.infinity)
          timer.invalidate()
          SceneCheck.report("handoff passed")
        default: break
        }
      }
    }

    func checkFirstEchoPacket(_ client: EchoSession, _ frames: [[Int16]]) {
      station = Station(call: "N0ABC", echoTarget: "*ECHOTEST*")
      connected = true
      held = true
      let start = ProcessInfo.processInfo.systemUptime
      pressTiming = PressTiming(start: start, mode: "EchoLink", headset: false, online: true,
        tone: .none, firstInput: start)
      queue = frames.map { frame in LiveFrame(frame.withUnsafeBytes { Array($0) }) }
      submitBurst(4) { packet, final in
        precondition(packet.count == 320 && !final && !voiceStarted && lastTiming == nil)
        client.speak(packet.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) })
        precondition(client.voiceStarted == (sent == 4))
        return client.voiceStarted
      }
      precondition(queue.isEmpty && sent == 4 && voiceStarted && lastTiming?.complete == true)
      held = false
      connected = false
    }
    func checkInterruptedSend() {
      for n in [1, 2, 3, 4, 5] {
        for extra in [0, 1] {
          held = true
          connected = true
          draining = true
          queue = Array(repeating: LiveFrame([17, 23]), count: n + extra)
          var called = false
          sendNext(n) { packet, last in
            called = true
            precondition(packet.count == 2 * n && last == (extra == 0))
            connected = false
            cancel()
            note = "Interrupted"
            return false
          }
          precondition(called && !held && !draining && queue.isEmpty && note == "Interrupted")
        }
      }
    }
    func checkRecording() {
      Task { @MainActor in
        let report = URL.documentsDirectory.appendingPathComponent("record-test.txt")
        func log(_ s: String) { try! s.write(to: report, atomically: true, encoding: .utf8) }
        let rapid = CommandLine.arguments.contains("-rapidClips")
        try? await Task.sleep(for: .seconds(1))
        if !rapid {
          log("downloading")
          if !archive.installed { archive.install() }
          while archive.downloading { try? await Task.sleep(for: .milliseconds(200)) }
          guard archive.installed else {
            log("failed " + archive.message)
            return
          }
          log("verified")
        }
        if CommandLine.arguments.contains("-recordBatch") {
          archive.setEnabled(true)
          let initial = Set(archive.clips.map { $0.id })
          let frame = [Int16](repeating: 42, count: 160)
          let other = [Int16](repeating: 71, count: 160)
          let packet = Array(repeating: frame, count: 5)
          for _ in 0..<1799 { archive.capture(packet, "N0XYZ", "Synthetic") }
          archive.capture([frame, frame, frame, frame], "N0XYZ", "Synthetic")
          archive.capture([frame, other, other], "N0XYZ", "Synthetic")
          try! await Task.sleep(for: .milliseconds(400))
          archive.capture([other], "N0XYZ", "Synthetic")
          try! await Task.sleep(for: .milliseconds(540))
          precondition(archive.capturing)
          for _ in 0..<40 where archive.capturing || archive.pendingWrites > 0 {
            try! await Task.sleep(for: .milliseconds(50))
          }
          let clips = archive.clips.filter { !initial.contains($0.id) }
          precondition(clips.count == 2 && !archive.capturing)
          let tail = try! Data(contentsOf: clips[0].pcm)
          let first = try! Data(contentsOf: clips[1].pcm)
          precondition(
            first == Array(repeating: Int16(42), count: 180 * 8000).withUnsafeBytes { Data($0) })
          precondition(tail == (other + other + other).withUnsafeBytes { Data($0) })
          precondition(archive.timerUpdates <= 4)
          for clip in clips { archive.remove(clip) }
          let batchUpdates = archive.timerUpdates
          for _ in 0..<80 {
            archive.capture([frame], "N0XYZ", "Synthetic")
            try! await Task.sleep(for: .milliseconds(20))
          }
          let pacedUpdates = archive.timerUpdates - batchUpdates
          precondition(archive.capturing && (2...5).contains(pacedUpdates))
          archive.finish()
          for _ in 0..<40 where archive.pendingWrites > 0 {
            try! await Task.sleep(for: .milliseconds(50))
          }
          let paced = archive.clips.filter { !initial.contains($0.id) }
          precondition(paced.count == 1 && paced[0].seconds == 1.6)
          archive.remove(paced[0])
          log(
            "PASS 9003 frames, exact split and quiet tail, \(batchUpdates) timer updates. 80 paced frames, \(pacedUpdates) updates"
          )
          return
        }
        station = Station(call: "N0ABC", radioID: "1234567")
        station.p25ID = "10200"
        muted = true
        homeVisible = false
        archive.setEnabled(true)
        join()
        for _ in 0..<60 where !connected { try? await Task.sleep(for: .milliseconds(100)) }
        guard let link, connected, !writable, !live, !permitted else {
          log("link failed " + note)
          return
        }
        log("monitoring")
        if rapid {
          let initial = Set(archive.clips.map { $0.id })
          let encoder = Codec(false, p25: true)
          if CommandLine.arguments.contains("-recordRepair") {
            // Real P25 ordering, decoding and file storage, with the speaker
            // muted and the meter hidden. Slot 10 is a 20 ms missing word.
            let decoder = Codec(false, p25: true)
            var expected = [Int16]()
            var repair = RadioPlayback()
            for i in 0..<18 {
              let pcm = (0..<160).map { Int16(5600 * sin(Double(i * 160 + $0) * .pi / 24)) }
              let bits = encoder.encode(pcm)
              if i != 10 { link.accept(station.p25Radio.packet(UInt32(i), bits)) }
              let raw = decoder.decodePCM(i == 10 ? [] : bits)
              let block = repair.render(raw, missing: i == 10, multiBlock: false)
              if i == 10 { precondition(block != raw && block.first == expected.last) }
              expected += block
            }
            link.accept(P25.end)
            // No audio arrives until the final cycle's reorder deadline.
            for _ in 0..<80 where archive.pendingWrites > 0 || archive.capturing
              || !archive.clips.contains(where: { !initial.contains($0.id) }) {
              try? await Task.sleep(for: .milliseconds(25))
            }
            let saved = archive.clips.filter { !initial.contains($0.id) }
            guard saved.count == 1, muted, !permitted, rxStats.running.filled == 1,
              (try? Data(contentsOf: saved[0].pcm)) == expected.withUnsafeBytes({ Data($0) })
            else {
              log("failed muted P25 repair, files \(saved.count), filled \(rxStats.running.filled), muted \(muted)")
              return
            }
            archive.remove(saved[0])
            // Exercise paired 20 ms blocks as in both M17 rates, a second
            // consecutive loss, then a different caller starting with loss.
            let tone = (0..<160).map { Int16(8200 * sin(Double($0) * .pi / 21)) }
            let stale = [Int16](repeating: 3000, count: 160)
            let gap = [stale, stale]
            archive.capture([tone, tone], "N0ABC", "M17", source: .radio(missing: false, multiBlock: true))
            for _ in 0..<2 {
              archive.capture(gap, "N0ABC", "M17", source: .radio(missing: true, multiBlock: true))
            }
            archive.capture(gap, "N0XYZ", "M17", source: .radio(missing: true, multiBlock: true))
            archive.finish()
            for _ in 0..<80 where archive.pendingWrites > 0 {
              try? await Task.sleep(for: .milliseconds(25))
            }
            let clips = archive.clips.filter { !initial.contains($0.id) }
            guard clips.count == 2,
              let first = try? Data(contentsOf: clips[1].pcm),
              let next = try? Data(contentsOf: clips[0].pcm),
              first.count == 1920, first.suffix(640).allSatisfy({ $0 == 0 }),
              first[640..<1280].contains(where: { $0 != 0 }), next == Data(count: 640)
            else { log("failed M17 recording repair or caller isolation"); return }
            for clip in clips { archive.remove(clip) }
            stop("Done")
            log("PASS muted P25 repair, M17 paired loss, 40 ms limit and caller isolation")
            return
          }
          if CommandLine.arguments.contains("-dropoutCheck") {
            let payload = encoder.encode(Array(repeating: Int16(0), count: 160))
            func cycle(_ omit: Int = -1) {
              for n in 0..<18 where n != omit {
                link.accept(station.p25Radio.packet(UInt32(n), payload))
              }
            }
            cycle()
            let run = callerRun
            silence(true)
            cycle(4)  // Missing source control. Never play this cycle.
            try? await Task.sleep(for: .milliseconds(950))
            guard skipping, receivingCaller, callerRun == run, archive.capturing else {
              log("failed P25 gap lost Skip or speaker")
              return
            }
            cycle()
            guard skipping, callerRun == run else {
              log("failed P25 gap restarted caller")
              return
            }
            let before = rxStats.running
            link.accept(P25.end)
            guard !skipping, !receivingCaller else {
              log("failed P25 END retained Skip or speaker")
              return
            }
            cycle()
            let after = rxStats.running
            link.accept(P25.end)
            guard before.blocks == 36, before.interruptions == 1, before.estimated >= 12,
              before.filled == 0, after.blocks == 18, after.estimated == 0
            else {
              log("failed P25 dropout \(before.blocks) \(before.estimated) \(after.blocks)")
              return
            }
            for _ in 0..<60 where archive.pendingWrites > 0 {
              try? await Task.sleep(for: .milliseconds(25))
            }
            let clips = archive.clips.filter { !initial.contains($0.id) }
            let lengths = clips.compactMap { try? Data(contentsOf: $0.pcm).count }.sorted()
            guard lengths == [18 * 320, 36 * 320] else {
              log("failed P25 dropout clip lengths " + String(describing: lengths))
              return
            }
            cycle()
            silence(true)
            let next = P25(source: 7654321, group: station.p25Radio.group)
            for i in 0..<18 { link.accept(next.packet(UInt32(i), payload)) }
            guard !skipping, liveCaller == "7654321", rxStats.running.blocks == 18 else {
              log("failed P25 replacement caller inherited Skip")
              return
            }
            link.accept(P25.end)
            cycle()
            silence(true)
            cycle(4)
            try? await Task.sleep(for: .milliseconds(250))
            link.accept(P25.end)
            guard !skipping, !receivingCaller else {
              log("failed P25 END after invalid control")
              return
            }
            cycle()
            silence(true)
            try? await Task.sleep(for: .milliseconds(1600))
            guard !skipping, !receivingCaller else {
              log("failed P25 missing END expiry")
              return
            }
            // A queued tail with a missing word drains after another opening.
            // Neither the timer nor that unverified prefix is new speech.
            let received = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) - 800_000_000
            for i in 0..<18 where i != 15 {
              link.accept(station.p25Radio.packet(UInt32(i), payload), receivedAt: received)
            }
            link.accept(station.p25Radio.packet(0, payload))
            try? await Task.sleep(for: .milliseconds(200))
            guard receivingCaller, archive.capturing else {
              log("failed P25 queued tail was lost")
              return
            }
            silence(true)
            for _ in 0..<4 {
              for i in 0..<14 { link.accept(station.p25Radio.packet(UInt32(i), payload)) }
              try? await Task.sleep(for: .milliseconds(160))
            }
            guard !skipping, !receivingCaller, !archive.capturing else {
              log("failed P25 incomplete prefix or late delivery extended caller lifetime")
              return
            }
            link.accept(P25.end)
            // Initially inside the 1200 ms live budget, stale by the time
            // the 100 ms reorder deadline releases this incomplete batch.
            let old = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) - 1_150_000_000
            let previousRun = callerRun
            for i in 0..<18 where i != 15 {
              link.accept(station.p25Radio.packet(UInt32(i), payload), receivedAt: old)
            }
            try? await Task.sleep(for: .milliseconds(200))
            guard callerRun == previousRun, !receivingCaller, !archive.capturing else {
              log("failed P25 stale timer reopened speech")
              return
            }
            for _ in 0..<60 where archive.pendingWrites > 0 {
              try? await Task.sleep(for: .milliseconds(25))
            }
            for clip in archive.clips where !initial.contains(clip.id) { archive.remove(clip) }
            stop("Done")
            log("PASS P25 dropout \(before.gapLabel), one clip and Skip retained, replacement, END, queued tail and incomplete prefixes")
            return
          }
          if CommandLine.arguments.contains("-interruptedClip") {
            func signal(_ type: AVAudioSession.InterruptionType) {
              NotificationCenter.default.post(
                name: AVAudioSession.interruptionNotification, object: session,
                userInfo: [
                  AVAudioSessionInterruptionTypeKey: type.rawValue,
                  AVAudioSessionInterruptionOptionKey: AVAudioSession.InterruptionOptions
                    .shouldResume.rawValue,
                ])
            }
            signal(.began)
            precondition(paused && !ready)
            // END beats the final three words while the session is paused.
            // Neither late packets nor synthetic gaps should open a clip.
            let old = P25(source: 7_654_321, group: 10200)
            let oldVoice = encoder.encode(Array(repeating: 0, count: 160))
            for i in 0..<15 { link.accept(old.packet(UInt32(i), oldVoice)) }
            link.accept(P25.end)
            signal(.ended)
            precondition(ready && connected && !paused && !permitted)
            for i in 15..<18 { link.accept(old.packet(UInt32(i), oldVoice)) }
            try? await Task.sleep(for: .milliseconds(160))
            signal(.began)
            precondition(paused && !ready)
            for i in 0..<36 {
              if i == 12 {
                signal(.ended)
                precondition(ready && connected && !paused && !permitted)
              }
              let pcm = (0..<160).map { Int16(6000 * sin(Double(i * 160 + $0) * 0.18)) }
              link.accept(station.p25Radio.packet(UInt32(i), encoder.encode(pcm)))
            }
            link.accept(P25.end)
            for _ in 0..<100 where archive.pendingWrites > 0 {
              try? await Task.sleep(for: .milliseconds(30))
            }
            let saved = archive.clips.filter { !initial.contains($0.id) }
            let lengths = saved.map { (try? Data(contentsOf: $0.pcm).count) ?? 0 }
            for item in saved { archive.remove(item) }
            stop("Done")
            guard lengths == [24 * 320] else {
              log("failed resumed clip bytes: " + String(describing: lengths))
              return
            }
            log(
              "PASS only 480 ms after interruption, 240 ms buffered during call and 60 ms late P25 tail excluded"
            )
            return
          }
          if CommandLine.arguments.contains("-storageFault") {
            func call() {
              for i in 0..<18 {
                let pcm = (0..<160).map { Int16(6000 * sin(Double(i * 160 + $0) * 0.18)) }
                link.accept(station.p25Radio.packet(UInt32(i), encoder.encode(pcm)))
              }
              link.accept(P25.end)
            }
            @MainActor func drain() async {
              for _ in 0..<100 where archive.pendingWrites > 0 {
                try? await Task.sleep(for: .milliseconds(30))
              }
              precondition(archive.pendingWrites == 0)
            }
            call()
            await drain()
            let prior = archive.clips.first!
            precondition(!initial.contains(prior.id))
            let audio = try! Data(contentsOf: prior.pcm)
            archive.failNextSave = true
            call()
            await drain()
            let failed = archive.failedClip!
            precondition(!FileManager.default.fileExists(atPath: failed.pcm.path))
            precondition(!FileManager.default.fileExists(atPath: failed.info.path))
            precondition(archive.saveIssue != nil && !archive.enabled && !archive.capturing)
            let before = decodedBlocks
            lastActivity = -.infinity
            call()
            precondition(
              lastActivity.isFinite && decodedBlocks == before && archive.pendingWrites == 0)
            // Show the receive meter while muted so decoding uses the real
            // voice path without sending audio to the computer's speaker.
            homeVisible = true
            call()
            precondition(decodedBlocks > before && archive.pendingWrites == 0 && connected && ready)
            archive.resumeSaving()
            precondition(archive.enabled && archive.saveIssue == nil)
            // Hold the main queue through five calls to delay disk callbacks.
            for _ in 0..<5 { call() }
            precondition(archive.pendingWrites == 4 && !archive.enabled && archive.saveIssue != nil)
            archive.resumeSaving()
            precondition(!archive.enabled)
            await drain()
            archive.resumeSaving()
            call()
            await drain()
            let saved = archive.clips.filter { !initial.contains($0.id) }
            precondition(saved.count == 6 && saved.allSatisfy({ $0.seconds == 0.36 }))
            precondition((try? Data(contentsOf: prior.pcm)) == audio)
            precondition(connected && ready && !writable && !permitted && archive.busy.isEmpty)
            for item in saved { archive.remove(item) }
            stop("Done")
            log(
              "PASS storage failure cleanup, continued decode, bounded writes, resume and prior clip preserved"
            )
            return
          }
          // Exercise actual playback scheduling without audible test sound.
          player.volume = 0
          muted = false
          statsEnabled = true
          for size in [18, 36] {
            playedSizes.removeAll()
            for i in 0..<size where i != 28 {
              let pcm = (0..<160).map { Int16(6000 * sin(Double(i * 160 + $0) * 0.18)) }
              link.accept(station.p25Radio.packet(UInt32(i), encoder.encode(pcm)))
            }
            guard archive.capturing else {
              log("failed capture")
              return
            }
            link.accept(P25.end)
            if size == 36 {
              // The final cycle awaits a missing word until the reorder deadline.
              for _ in 0..<30 where archive.capturing {
                try? await Task.sleep(for: .milliseconds(10))
              }
            }
            let expected =
              size == 18
              ? [960, 800, 800, 800, 480]
              : [800, 800, 800, 480, 800, 800, 160, 800, 320]
            let summary = rxStats.running
            let repaired = size == 18 ? 0 : 1
            guard playedSizes.suffix(expected.count).elementsEqual(expected),
              summary.blocks == size, summary.filled == repaired,
              summary.power.samples == (size - repaired) * 160
            else {
              log(
                "failed playback \(playedSizes), blocks \(summary.blocks), filled \(summary.filled), measured \(summary.power.samples)"
              )
              return
            }
            guard !archive.capturing else {
              log("failed boundary")
              return
            }
          }
          for _ in 0..<60 {
            let saved = archive.clips.filter { !initial.contains($0.id) }
            if saved.count == 2 {
              guard saved.allSatisfy({ $0.caller == "N0ABC" }),
                saved.map({ $0.seconds }) == [0.72, 0.36],
                saved.map({ (try? Data(contentsOf: $0.pcm).count) ?? 0 }) == [11520, 5760]
              else {
                log("failed saved audio lengths")
                return
              }
              for item in saved { archive.remove(item) }
              stop("Done")
              log(
                "PASS two same-station clips 360 and 720 ms, playback buffers, one 20 ms repair excluded from power"
              )
              return
            }
            try? await Task.sleep(for: .milliseconds(50))
          }
          log("failed saving separate recordings")
          return
        }
        let initial = Set(archive.clips.map { $0.id })
        let retry = CommandLine.arguments.contains("-retryTranscript")
        archive.failNextTranscript = retry
        var retried = false
        let source = try! Data(
          contentsOf: URL.documentsDirectory.appendingPathComponent("fixture.pcm"))
        let input = source.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) }
        let codec = Codec(false, p25: true)
        let n = (input.count + 159) / 160 + 4
        let padded =
          input + Array(repeating: Int16(0), count: (n + P25.padding(n)) * 160 - input.count)
        for i in 0..<padded.count / 160 {
          let bits = codec.encode(Array(padded[i * 160..<(i + 1) * 160]))
          link.accept(station.p25Radio.packet(UInt32(i), bits))
          if i % 18 == 17 { try? await Task.sleep(for: .milliseconds(40)) }
        }
        link.accept(P25.end)
        log("transcribing")
        for _ in 0..<450 {
          try? await Task.sleep(for: .milliseconds(100))
          guard let clip = archive.clips.first, !initial.contains(clip.id), clip.caller == "N0ABC"
          else { continue }
          if retry && !retried && !archive.busy.contains(clip.id)
            && archive.message.contains("save the transcript")
          {
            precondition(clip.text == nil && archive.installed && connected && ready)
            let original = try! Data(contentsOf: clip.pcm)
            precondition(
              !original.isEmpty && RecordingFiles.load().first?.id == clip.id
                && RecordingFiles.load().first?.text == nil)
            log("retrying transcript after storage failure")
            retried = true
            archive.transcribe(clip)
            continue
          }
          if let text = clip.text {
            precondition(retried == retry)
            precondition(clip.seconds > 10 && RecordingFiles.load().first?.text == text)
            archive.play(clip, active: true, route: .headset)
            precondition(
              archive.playing == nil && archive.message == AudioRoute.headset.unavailable)
            archive.play(clip, active: true, route: outputRoute)
            try? await Task.sleep(for: .milliseconds(300))
            precondition(archive.playing == clip.id)
            let original = try! Data(contentsOf: clip.pcm)
            archive.play(clip, active: true, route: outputRoute, clarity: true)
            try? await Task.sleep(for: .milliseconds(300))
            precondition(
              archive.playing == clip.id && (try! Data(contentsOf: clip.pcm)) == original)
            archive.stop()
            archive.remove(clip)
            precondition(!FileManager.default.fileExists(atPath: clip.pcm.path))
            stop("Done")
            log("PASS " + text)
            return
          }
        }
        log("failed transcript " + archive.message)
      }
    }
  }
#endif
