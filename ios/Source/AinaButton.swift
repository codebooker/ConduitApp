import CoreBluetooth
import SwiftUI

final class AinaButton: NSObject, ObservableObject, CBCentralManagerDelegate, CBPeripheralDelegate {
  private static let service = CBUUID(string: "127face1-cb21-11e5-93d0-0002a5d5c51b")
  private static let keys = CBUUID(string: "BEEF")
  private var serviceID: CBUUID { mask.tid ? CBUUID(string: "FF00") : Self.service }
  private var keysID: CBUUID { mask.tid ? CBUUID(string: "FF01") : Self.keys }
  // Core Bluetooth may return the same peripheral on a later search.
  // Each visible choice belongs to one list, even if its name and order recur.
  struct Candidate: Identifiable, Equatable {
    let id = UUID()
    let peripheralID: UUID
    let name: String
    var number: Int?
    var label: String { number.map { "\(name) · Button \($0)" } ?? name }
  }
  private var peripherals = [UUID: CBPeripheral]()
  private func addCandidate(_ identifier: UUID, name: String) {
    guard candidates.count < 12, !candidates.contains(where: { $0.peripheralID == identifier }) else { return }
    var rows = candidates
    let matches = rows.indices.filter { rows[$0].name.lowercased() == name.lowercased() }
    if let first = matches.first { rows[first].number = 1 }
    rows.append(Candidate(peripheralID: identifier, name: name, number: matches.isEmpty ? nil : matches.count + 1))
    candidates = rows
  }
  private func selection(_ choice: Candidate) -> UUID? {
    guard active, settingsActive, saved == nil, current == nil, candidates.contains(choice) else { return nil }
    return choice.peripheralID
  }
  private let tidKey = "aina.tidIdentifier"
  static let lockedKey = "tidBackgroundPTT"
  static let lockedDefault = true
  static var lockedEnabled: Bool {
    UserDefaults.standard.object(forKey: lockedKey) as? Bool ?? lockedDefault
  }
  var isTID: Bool { mask.tid }
  static let micToneOnlyKey = "tidMicToneOnly"
  func usesOwnTone(buttonPress: Bool, enabled: Bool = UserDefaults.standard.bool(forKey: AinaButton.micToneOnlyKey)) -> Bool {
    buttonPress && mask.tid && enabled
  }
  var label: String { mask.tid ? "TID-MIC" : "AINA" }
  private let key = "aina.peripheral"
  private var central: CBCentralManager?
  private var current: CBPeripheral?
  private var control: CBCharacteristic?
  private var mask = AinaMask()
  private var timer: Timer?
  private var setupDeadline: Double?
  private static let setupLimit = 12.0
  private var watchdog: Timer?
  private var retry = AinaRetry()
  private var active = false
  private var searching = false
  private var scanning = false
  private enum Phase {
    case idle, connecting, services, characteristics, reading, subscribing, checking, listening
  }
  private var phase = Phase.idle
  var edge: ((AinaMask.Edge, Double) -> Void)?
  @Published private(set) var candidates = [Candidate]()
  @Published private(set) var status = "Off"
  @Published private(set) var ready = false
  // FF01 has no initial read. A verified subscription can prepare audio
  // before the first neutral report, but only the mask can grant a press.
  @Published private(set) var awaitingInitialRelease = false
  var canPrepareTID: Bool {
    isTID && phase == .listening && transportReady && (ready || awaitingInitialRelease)
  }
  @Published private(set) var saved = UserDefaults.standard.string(forKey: "aina.peripheral")
    .flatMap(UUID.init(uuidString:))
  var busy: Bool { current != nil || searching || timer?.isValid == true }
  // A suspended phone must not grant a held button extra heartbeat time.
  private let origin = ContinuousClock.now
  private var now: Double {
    #if targetEnvironment(simulator)
      if let testTime { return testTime }
    #endif
    let elapsed = origin.duration(to: .now).components
    return Double(elapsed.seconds) + Double(elapsed.attoseconds) / 1e18
  }
  deinit {
    timer?.invalidate()
    watchdog?.invalidate()
  }

  func setActive(_ enabled: Bool) {
    guard active != enabled else { return }
    active = enabled
    if !active {
      stop("Paused")
      return
    }
    if saved != nil { start() } else { status = "Off" }
  }
  func search() {
    guard active, settingsActive, !busy, saved == nil else { return }
    retry = AinaRetry()
    stop("Checking Bluetooth…")
    searching = true
    start()
  }
  // A saved subscription may be stale even though iOS still routes audio.
  // A manual restart creates a new central so old callbacks cannot take
  // down the replacement. Never carry a pressed state across the restart.
  func restartSavedButton() {
    guard active, saved != nil else { return }
    stop("Checking Bluetooth…")
    central?.delegate = nil
    central = nil
    retry = AinaRetry()
    start()
  }
  func recoverSavedButton() {
    guard active, saved != nil, central?.state == .poweredOn else { return }
    if phase == .listening && !transportReady { failed("Button disconnected.") }
    // A valid timer can still be queued after sleep. Recheck the
    // continuous deadline on return. A pending peripheral stays untouched.
    else if phase == .idle && !searching { start() }
  }
  func forget() {
    UserDefaults.standard.removeObject(forKey: key)
    UserDefaults.standard.removeObject(forKey: tidKey)
    saved = nil
    stop("Off")
  }
  private var settingsPresented = false
  private var settingsActive = false
  private var testPress = false
  private var tapStart: Double?
  private var tapComplete = false
  // Track the physical hold even when the test panel is hidden.
  private var setupDown = false
  private func clearSetupTap() {
    tapStart = nil
    tapComplete = false
  }
  func settingsVisible(_ visible: Bool, active: Bool = true) {
    settingsPresented = visible
    settingsActive = visible && active
    clearSetupTap()
  }
  func leaveSettings() {
    settingsVisible(false)
    // A selected button already subscribed can finish checking on Home.
    if saved == nil && phase != .checking { stop("Off") }
  }
  private func start() {
    if let central {
      centralManagerDidUpdateState(central)
    } else {
      central = CBCentralManager(delegate: self, queue: .main)
    }
  }
  #if targetEnvironment(simulator)
    var beforeTransportStop: (() -> Void)?
  #endif
  private func stop(_ reason: String) {
    clearSetupTap()
    setupDown = false
    searching = false
    let wasScanning = scanning
    scanning = false
    peripherals.removeAll()
    candidates = []
    timer?.invalidate()
    timer = nil
    watchdog?.invalidate()
    watchdog = nil
    // The key may already be up while the console is draining its last
    // packets. Only the console knows whether this accessory owns that tail.
    testPress = false
    let notifyLoss = mask.reset() == .lost || phase == .listening
    phase = .idle
    ready = false
    awaitingInitialRelease = false
    retry.stopped()
    setupDeadline = nil
    control = nil
    let retired = current
    current = nil
    status = reason
    // Retire the subscription before the console rechecks the button.
    // End its transmission before calling back into CoreBluetooth.
    if notifyLoss { edge?(.lost, ProcessInfo.processInfo.systemUptime) }
    #if targetEnvironment(simulator)
      let check = beforeTransportStop
      beforeTransportStop = nil
      check?()
    #endif
    if wasScanning && !scanning { central?.stopScan() }
    if let retired, current !== retired {
      retired.delegate = nil
      if central?.state == .poweredOn { central?.cancelPeripheralConnection(retired) }
    }
  }
  private func schedule(_ delay: Double, _ action: @escaping (AinaButton) -> Void) {
    timer?.invalidate()
    let t = Timer(timeInterval: delay, repeats: false) { [weak self] fired in
      guard let self, self.timer === fired else { return }
      self.timer = nil
      action(self)
    }
    timer = t
    RunLoop.main.add(t, forMode: .common)
  }
  private func nextRetryDelay() -> Int? {
    retry.next(tid: isTID, now: now)
  }
  private func bluetoothOff() {
    // A real radio power cycle starts a new recovery window. Repeated
    // poweredOn callbacks and ordinary disconnects still share one limit.
    retry = AinaRetry()
    stop("Turn on Bluetooth and try again.")
  }
  private func failed(_ reason: String) {
    stop(reason)
    // A brief car Bluetooth handover can outlast the 1, 2, 4 second
    // setup retries. Retry only failed setups, never poll a pending link.
    guard active, saved != nil, central?.state == .poweredOn else { return }
    guard let delay = nextRetryDelay() else {
      status = reason + " Tap Reconnect button to try again."
      return
    }
    status = "Reconnecting…"
    schedule(Double(delay)) { $0.start() }
  }
  private func savedConnectionDue() -> Bool {
    // An adapter callback or foreground transition may beat the timer.
    // Restore only its remaining delay after an explicit pause.
    switch retry.automatic(now: now) {
    case .exhausted:
      if status == "Paused" || status == "Waiting for Bluetooth…" {
        status = "Button disconnected. Tap Reconnect button to try again."
      }
      return false
    case .wait(let remaining):
      if timer == nil {
        status = "Reconnecting…"
        schedule(remaining) { $0.start() }
      }
      return false
    case .connect:
      timer?.invalidate()
      timer = nil
      return true
    }
  }
  func centralManagerDidUpdateState(_ manager: CBCentralManager) {
    guard manager === central, active else { return }
    switch manager.state {
    case .poweredOn:
      guard current == nil, !scanning else { return }
      if let saved {
        guard savedConnectionDue() else { return }
        mask = AinaMask(tid: UserDefaults.standard.string(forKey: tidKey) == saved.uuidString)
        guard let p = manager.retrievePeripherals(withIdentifiers: [saved]).first else {
          failed("Saved button unavailable.")
          return
        }
        connect(p)
      } else if searching {
        scanning = true
        status = "Searching nearby…"
        manager.scanForPeripherals(withServices: nil)
        schedule(12) { button in
          button.central?.stopScan()
          button.scanning = false
          button.searching = false
          button.status =
            button.candidates.isEmpty
            ? "No buttons found. Wake the button and try again." : "Choose your button"
        }
      }
    case .unauthorized: stop("Allow Bluetooth for Conduit in Settings.")
    case .unsupported: stop("Bluetooth LE unavailable.")
    case .poweredOff: bluetoothOff()
    default:
      if current != nil || scanning {
        stop("Waiting for Bluetooth…")
      } else {
        status = "Waiting for Bluetooth…"
      }
    }
  }
  func centralManager(
    _ central: CBCentralManager, didDiscover p: CBPeripheral, advertisementData data: [String: Any],
    rssi RSSI: NSNumber
  ) {
    guard central === self.central, scanning, candidates.count < 12,
      peripherals[p.identifier] == nil,
      let name = data[CBAdvertisementDataLocalNameKey] as? String ?? p.name,
      name.wholeMatch(of: /(?:ASB|TID-MIC)[0-9a-fA-F]{6}/) != nil
    else { return }
    peripherals[p.identifier] = p
    addCandidate(p.identifier, name: name)
    status = "Choose your button"
  }
  func choose(_ choice: Candidate) {
    guard let identifier = selection(choice), let p = peripherals[identifier],
      central?.state == .poweredOn else { return }
    let tid = choice.name.hasPrefix("TID-MIC")
    stop("Connecting…")
    mask = AinaMask(tid: tid)
    connect(p)
  }
  private func connect(_ p: CBPeripheral) {
    guard active, central?.state == .poweredOn else { return }
    current = p
    p.delegate = self
    awaitConnection(known: saved == p.identifier)
    central?.connect(p)
  }
  private func awaitConnection(known: Bool) {
    phase = .connecting
    setupDeadline = known ? nil : now + Self.setupLimit
    timer?.invalidate()
    timer = nil
    if known {
      // Leave one connection request with Core Bluetooth. No scan, retry
      // timer or app-level timeout while the saved button is out of range.
      status = "Waiting for saved button…"
    } else {
      status = "Connecting…"
      schedule(Self.setupLimit) { $0.failed("Button connection timed out.") }
    }
  }
  // Core Bluetooth may deliver a queued success before the overdue
  // run-loop timer after wake. Check elapsed time on that path too.
  private func setupCurrent() -> Bool {
    guard let deadline = setupDeadline, now >= deadline else { return true }
    failed(phase == .connecting ? "Button connection timed out." : "Button setup timed out.")
    return false
  }
  private func beginDiscovery() -> Bool {
    guard phase == .connecting, setupCurrent() else { return false }
    setupDeadline = now + Self.setupLimit
    phase = .services
    status = "Setting up " + label + "…"
    schedule(Self.setupLimit) { $0.failed("Button setup timed out.") }
    return true
  }
  func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
    guard central === self.central, current === p, active, beginDiscovery() else { return }
    p.discoverServices([serviceID])
  }
  func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?)
  {
    if central === self.central && current === p && phase == .connecting { failed("Couldn’t connect to the button.") }
  }
  func centralManager(
    _ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?
  ) {
    if central === self.central && current === p { failed("Button disconnected.") }
  }
  func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
    guard current === p, phase == .services, setupCurrent() else { return }
    guard error == nil, let service = p.services?.first(where: { $0.uuid == serviceID }) else {
      failed(label + " service unavailable.")
      return
    }
    phase = .characteristics
    p.discoverCharacteristics([keysID], for: service)
  }
  func peripheral(
    _ p: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?
  ) {
    guard current === p, phase == .characteristics, service.uuid == serviceID, setupCurrent() else { return }
    guard error == nil, let c = service.characteristics?.first(where: { $0.uuid == keysID }),
      c.properties.contains(.notify), mask.tid || c.properties.contains(.read)
    else {
      failed("PTT reports unavailable.")
      return
    }
    control = c
    if mask.tid {
      // FF01 is notify-only. Start disarmed until an observed release.
      phase = .subscribing
      p.setNotifyValue(true, for: c)
      return
    }
    phase = .reading
    // Read before subscribing so an old read can never masquerade as a press.
    p.readValue(for: c)
  }
  func peripheral(
    _ p: CBPeripheral, didUpdateNotificationStateFor c: CBCharacteristic, error: Error?
  ) {
    guard current === p, control === c else { return }
    guard error == nil, c.isNotifying else {
      failed("PTT notifications unavailable.")
      return
    }
    guard phase == .subscribing else { return }
    subscriptionReady()
  }
  private func subscriptionReady() {
    guard phase == .subscribing, setupCurrent() else { return }
    // FF01 can deliver a complete setup tap before iOS confirms notify.
    // Carry forward only neutral state, never a pending press or audio.
    if mask.tid, settingsActive, tapComplete, let tapStart,
       now - tapStart < AinaMask.heartbeatInterval {
      mask.snapshot([0])
    }
    clearSetupTap()
    setupDown = false
    // AINA's quiet heartbeat check starts after successful subscription.
    setupDeadline = nil
    // An idle read can be followed by a press before notifications start.
    // Observe one heartbeat window once per connection, or finish sooner
    // on a fresh state report. No recurring timer while idle.
    phase = .checking
    guard !mask.tid && mask.armed else {
      finishCheck()
      return
    }
    status = "Checking PTT1…"
    schedule(AinaMask.heartbeatInterval) { $0.finishCheck() }
  }
  private func finishCheck() {
    guard phase == .checking else { return }
    // Either the final report or the quiet timer can beat didDisconnect.
    // Do not remember a new peripheral or advertise a dead subscription.
    guard transportReady else {
      failed("Button disconnected during setup.")
      return
    }
    if let identifier = current?.identifier, saved != identifier {
      UserDefaults.standard.set(mask.tid ? identifier.uuidString : nil, forKey: tidKey)
      saved = identifier
      UserDefaults.standard.set(identifier.uuidString, forKey: key)
    }
    timer?.invalidate()
    timer = nil
    phase = .listening
    awaitingInitialRelease = mask.tid && !mask.armed
    retry.listening()
    describe()
  }
  func peripheral(_ p: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
    if current === p && invalidatedServices.contains(where: { $0.uuid == serviceID }) {
      failed("Button service changed.")
    }
  }
  private func describe() {
    // The connection can be healthy while a held or invalid mask still
    // requires a release. Publish only transitions, never each heartbeat.
    let usable = phase == .listening && mask.armed
    if ready != usable { ready = usable }
    let next = mask.held ? "PTT1 pressed" : mask.armed ? "PTT1 ready" : "Release all buttons"
    let text = mask.tid ? (mask.held ? "PTT pressed" : mask.armed ? "PTT ready" : "Tap and release PTT to enable") : next
    let display = mask.held && testPress ? "Test press detected · Release PTT" : text
    if status != display { status = display }
  }
  func peripheral(_ p: CBPeripheral, didUpdateValueFor c: CBCharacteristic, error: Error?) {
    // Core Bluetooth supplies a value without a hardware event timestamp.
    let received = ProcessInfo.processInfo.systemUptime
    guard active, current === p, control === c else { return }
    guard error == nil, let data = c.value, data.count == 1 else {
      failed("Invalid button report.")
      return
    }
    guard setupCurrent() else { return }
    if phase == .reading {
      mask.snapshot(Array(data))
      phase = .subscribing
      p.setNotifyValue(true, for: c)
      return
    }
    notification(Array(data), received: received)
  }
  private func notification(_ bytes: [UInt8], received: Double = ProcessInfo.processInfo.systemUptime) {
    switch phase {
    case .subscribing:
      if !mask.tid {
        mask.snapshot(bytes)
      } else {
        if bytes == [1] {
          guard !setupDown else { return }
          setupDown = true
          tapStart = settingsActive ? now : nil
          tapComplete = false
        } else if bytes == [0] {
          setupDown = false
          tapComplete = settingsActive && tapStart != nil
        } else {
          setupDown = true
          clearSetupTap()
        }
      }
    case .checking:
      mask.snapshot(bytes)
      finishCheck()
    case .listening:
      guard transportCurrent() else { return }
      accept(bytes, at: now, received: received)
    default: break
    }
  }
  private func accept(_ bytes: [UInt8], at instant: Double, received: Double = ProcessInfo.processInfo.systemUptime) {
    let previous = mask.deadline
    let wasArmed = mask.armed
    let waiting = awaitingInitialRelease
    let event = mask.report(bytes, at: instant)
    // Decide before publishing state. Keep tracking repeats and key-up even
    // if the operator returns Home while the test button is still down.
    let testDown = event == .press && settingsPresented
    if event == .press { testPress = testDown }
    if !mask.held { testPress = false }
    if waiting && bytes != [1] { awaitingInitialRelease = false }
    // Press and release callbacks can themselves detect a disconnect.
    // Publish first so returning here cannot overwrite the failure status
    // or schedule a watchdog for a replacement connection.
    if previous != mask.deadline { watch() }
    describe()
    if testDown { return }
    if event != .none {
      edge?(event, received)
    } else if (wasArmed || (waiting && !awaitingInitialRelease)) && !mask.armed {
      // After key-up the mask has no active press, but the console may
      // still own queued audio. Revoke it before a neutral report can rearm.
      edge?(.lost, ProcessInfo.processInfo.systemUptime)
    }
  }
  // The main queue may resume after the deadline with the audio callback
  // ahead of the watchdog. Never let that callback send a stale frame.
  private var transportReady: Bool {
    #if targetEnvironment(simulator)
      if let simulatedTransport { return simulatedTransport }
    #endif
    return active && central?.state == .poweredOn && current?.state == .connected
      && control?.isNotifying == true
  }

  // A queued notification or mic callback may run before didDisconnect.
  // Invalidate this connection before handing any edge to the console.
  private func transportCurrent() -> Bool {
    guard phase == .listening else { return false }
    guard transportReady else {
      failed("Button disconnected.")
      return false
    }
    return true
  }
  func validateHold(draining: Bool) -> Bool {
    guard transportCurrent() else { return false }
    // After release there is no heartbeat. The remaining captured packets
    // still belong to this connection until the final unkey.
    if draining { return true }
    guard !testPress, let due = mask.deadline else { return false }
    if now < due { return true }
    _ = mask.reset()
    watch()
    describe()
    return false
  }
  #if targetEnvironment(simulator)
    private var testTime: Double?
    private var simulatedTransport: Bool?
    func simulatePendingDisconnect() {
      precondition(central == nil && simulatedTransport == true && phase == .listening)
      simulatedTransport = false
    }
    func checkSetupLoss() {
      precondition(central == nil && CommandLine.arguments.contains("-paceTest"))
      for report in [false, true] {
        simulateConnection(0)
        guard let check = timer else { preconditionFailure() }
        precondition(phase == .checking && check.isValid && !ready)
        leaveSettings()
        precondition(check.isValid && phase == .checking)
        simulatedTransport = false
        if report { notification([0]) } else { check.fire() }
        precondition(!check.isValid && !ready && timer == nil && phase == .idle)
        precondition(status == "Button disconnected during setup." && !mask.armed)
        notification([1])
        precondition(!mask.held && !ready)
      }
      simulatedTransport = nil
    }
    private func checkSetupDeadlines() {
      // Leave the actual timer pending so the callback wins the queue race.
      for delay in [11.999, 12.0, 13.0, 180.0] {
        let first = AinaButton()
        first.testTime = 0
        first.awaitConnection(known: false)
        first.testTime = delay
        precondition(first.beginDiscovery() == (delay < 12))
        if delay >= 12 {
          precondition(first.phase == .idle && first.timer == nil && !first.ready)
        }
        first.stop("Paused")
        for tid in [false, true] {
          let mic = AinaButton()
          mic.simulatedTransport = true
          var edges = [AinaMask.Edge]()
          mic.edge = { event, _ in edges.append(event) }
          mic.testTime = 0
          mic.awaitConnection(known: true)
          mic.testTime = 600
          precondition(mic.timer == nil && mic.beginDiscovery())
          let oldTimer = mic.timer
          mic.mask = AinaMask(tid: tid)
          if !tid { mic.mask.snapshot([0]) }
          mic.phase = .subscribing
          mic.testTime = 600 + delay
          mic.subscriptionReady()
          mic.notification([0])
          mic.notification([1])
          precondition(oldTimer?.isValid == false)
          if delay >= 12 {
            precondition(!mic.ready && mic.phase == .idle && edges.isEmpty)
            precondition(mic.timer == nil && mic.watchdog == nil)
            mic.simulateConnection(1, tid: tid)
            mic.notification([1])
            precondition(edges.isEmpty)
            mic.notification([0])
            mic.notification([1])
          }
          precondition(edges == [.press])
          mic.notification([0])
          precondition(edges == [.press, .release])
          mic.stop("Paused")
        }
      }
    }
    private func checkSetupTap() {
      for scenario in ["tap", "duplicate", "up", "down", "hidden", "interrupted", "expired",
                       "malformed", "heldAgain", "reconnect", "linkLost",
                       "beforePage", "freshAfterRepeat", "agingRepeat"] {
        let mic = AinaButton()
        mic.testTime = 0
        mic.simulatedTransport = true
        mic.mask = AinaMask(tid: true)
        mic.phase = .subscribing
        mic.settingsVisible(scenario != "hidden")
        var events = [AinaMask.Edge]()
        mic.edge = { event, _ in events.append(event) }
        if scenario == "beforePage" || scenario == "freshAfterRepeat" {
          mic.settingsVisible(false)
          mic.notification([1])
          mic.settingsVisible(true)
          mic.notification([1])
          if scenario == "freshAfterRepeat" { mic.notification([0]) }
        }
        if scenario == "agingRepeat" { mic.notification([1]); mic.testTime = 1.5 }
        if scenario != "up" { mic.notification([1]) }
        if scenario != "down" { mic.notification([0]) }
        switch scenario {
        case "duplicate": mic.notification([0])
        case "interrupted": mic.settingsVisible(false); mic.settingsVisible(true)
        case "expired": mic.testTime = 1.5
        case "malformed": mic.notification([2])
        case "heldAgain": mic.notification([1])
        case "reconnect": mic.stop("Disconnected"); mic.phase = .subscribing
        case "linkLost": mic.simulatedTransport = false
        default: break
        }
        mic.subscriptionReady()
        let armed = scenario == "tap" || scenario == "duplicate" || scenario == "freshAfterRepeat"
        precondition(mic.ready == armed && events.isEmpty && mic.watchdog == nil, scenario)
        mic.settingsVisible(false)
        mic.notification([1])
        mic.notification([0])
        precondition(events == (armed ? [.press, .release] : []), scenario)
      }
    }
    private func checkTestNavigation() {
      for tid in [false, true] {
        let mic = AinaButton()
        mic.simulateConnection(0, tid: tid)
        mic.notification([0])
        mic.saved = UUID()
        var events = [AinaMask.Edge]()
        mic.edge = { event, _ in events.append(event) }
        mic.settingsVisible(true, active: false)
        mic.notification([1])
        mic.settingsVisible(true)
        mic.notification([0])
        precondition(events == [.release])
        events.removeAll()
        mic.notification([1])
        precondition(events.isEmpty && mic.mask.held && mic.status.contains("Test press"), "A test press reached the radio")
        mic.leaveSettings()
        mic.notification([tid ? 1 : 129])
        precondition(events.isEmpty && !mic.validateHold(draining: false))
        mic.notification([0])
        precondition(events == [.release])
        mic.notification([1])
        precondition(events == [.release, .press] && mic.validateHold(draining: false))
        // Opening the test page during a real hold must still allow key-up.
        mic.settingsVisible(true)
        mic.notification([tid ? 1 : 129])
        precondition(mic.validateHold(draining: false))
        mic.notification([0])
        precondition(events == [.release, .press, .release])
        mic.stop("Paused")
      }
    }
    private func checkLossDuringEdge() {
      for tid in [false, true] {
        for drop in [AinaMask.Edge.press, .release] {
          let mic = AinaButton()
          mic.simulateConnection(0, tid: tid)
          mic.notification([0])
          var events = [AinaMask.Edge]()
          mic.edge = { [weak mic] event, _ in
            guard let mic else { preconditionFailure() }
            events.append(event)
            if event == drop {
              mic.simulatePendingDisconnect()
              precondition(!mic.validateHold(draining: event == .release))
            } else if event == .lost {
              precondition(!mic.ready && !mic.canPrepareTID && mic.watchdog == nil)
              precondition(!mic.validateHold(draining: true))
            }
          }
          mic.notification([1])
          mic.notification([0])
          precondition(mic.status == "Button disconnected." && !mic.ready)
          let expected: [AinaMask.Edge] = drop == .press ? [.press, .lost] : [.press, .release, .lost]
          precondition(events == expected)
          mic.simulateConnection(1, tid: tid)
          mic.notification([1])
          mic.notification([0])
          precondition(events == expected && mic.ready)
          mic.edge = nil
        }
      }
    }
    static func pickerPreview() -> AinaButton {
      let picker = AinaButton()
      picker.saved = nil
      for _ in 0..<2 { picker.addCandidate(UUID(), name: "TID-MIC123ABC") }
      picker.addCandidate(UUID(), name: "ASB123ABC")
      return picker
    }
    private func checkPicker() {
      let picker = AinaButton()
      picker.saved = nil
      picker.active = true
      let a = UUID(), b = UUID()
      for prefix in ["TID-MIC", "ASB"] {
        let name = prefix + "123ABC"
        var prior = [Candidate]()
        for ids in [[a, b], [b, a], [a, b]] {
          picker.settingsVisible(true)
          picker.addCandidate(ids[0], name: name)
          picker.addCandidate(ids[0], name: name)
          let single = picker.candidates[0]
          precondition(single.label == name && picker.selection(single) == ids[0])
          picker.addCandidate(ids[1], name: name)
          let rows = picker.candidates
          precondition(rows.map(\.label) == [name + " · Button 1", name + " · Button 2"])
          precondition(picker.selection(single) == nil && rows.compactMap(picker.selection) == ids)
          precondition(prior.allSatisfy { picker.selection($0) == nil })
          prior += rows
          picker.settingsVisible(false)
          precondition(rows.allSatisfy { picker.selection($0) == nil })
          picker.leaveSettings()
          precondition(picker.candidates.isEmpty && !picker.ready && picker.saved == nil)
        }
      }
    }
    private func checkReturnBeforeTimer() {
      for tid in [false, true] {
        let mic = AinaButton()
        mic.mask = AinaMask(tid: tid)
        mic.testTime = 0
        for delay in (tid ? [1, 2, 4, 8, 16] : [1, 2, 4]) {
          precondition(mic.nextRetryDelay() == delay)
          precondition(!mic.savedConnectionDue())
          guard let pending = mic.timer else { preconditionFailure() }
          mic.testTime! += Double(delay) - 0.001
          for _ in 0..<12 {
            precondition(!mic.savedConnectionDue() && pending === mic.timer && pending.isValid)
          }
          mic.testTime! += 1
          precondition(mic.savedConnectionDue() && mic.timer == nil && !pending.isValid)
        }
        precondition(mic.nextRetryDelay() == nil)
        mic.testTime! += 59.99
        precondition(!mic.savedConnectionDue() && mic.timer == nil)
        mic.testTime! += 1
        precondition(mic.savedConnectionDue() && mic.nextRetryDelay() == nil)
        precondition(!mic.savedConnectionDue() && mic.timer == nil)
      }
    }
    func checkConnectionTimers() {
      checkReturnBeforeTimer()
      checkPicker()
      checkTestNavigation()
      checkLossDuringEdge()
      checkSetupTap()
      precondition(central == nil && CommandLine.arguments.contains("-paceTest"))
      stop("Paused")
      awaitConnection(known: false)
      guard let first = timer else { preconditionFailure() }
      precondition(first.isValid)
      stop("Paused")
      precondition(!first.isValid && !beginDiscovery())
      awaitConnection(known: true)
      precondition(timer == nil && watchdog == nil && !ready)
      notification([1])
      precondition(!mask.held && !mask.armed)
      stop("Paused")
      precondition(!beginDiscovery() && timer == nil)
      awaitConnection(known: true)
      precondition(beginDiscovery())
      guard let setup = timer else { preconditionFailure() }
      precondition(setup.isValid && !beginDiscovery() && timer === setup)
      setup.fire()
      precondition(!ready && phase == .idle && timer == nil && status == "Button setup timed out.")
      checkSetupDeadlines()
      checkSetupLoss()
      let mic = AinaButton()
      var events = [AinaMask.Edge]()
      mic.edge = { event, _ in events.append(event) }
      precondition(!mic.usesOwnTone(buttonPress: true, enabled: true))
      for tid in [false, true] {
        mic.mask = AinaMask(tid: tid)
        let delays = tid ? [1, 2, 4, 8, 16] : [1, 2, 4]
        for _ in 0..<3 {
          for delay in delays { precondition(mic.nextRetryDelay() == delay) }
          for _ in 0..<10 { precondition(mic.nextRetryDelay() == nil) }
          mic.bluetoothOff()
          precondition(!mic.ready && !mic.busy && events.isEmpty)
        }
      }
      precondition(mic.usesOwnTone(buttonPress: true, enabled: true) && !mic.usesOwnTone(buttonPress: true, enabled: false))
      precondition(!mic.usesOwnTone(buttonPress: false, enabled: true))
      mic.simulatedTransport = true
      mic.phase = .subscribing
      mic.notification([0])
      mic.subscriptionReady()
      precondition(!mic.ready && mic.timer == nil && mic.canPrepareTID)
      mic.notification([1])
      precondition(mic.canPrepareTID && !mic.ready && events.isEmpty)
      mic.notification([0])
      mic.notification([0])
      precondition(mic.ready && !mic.awaitingInitialRelease && events.isEmpty)
      mic.notification([1])
      precondition(mic.validateHold(draining: false) && mic.watchdog != nil)
      mic.notification([0])
      mic.notification([0])
      precondition(mic.watchdog == nil && events == [.press, .release])
      mic.notification([1])
      mic.simulatedTransport = false
      precondition(!mic.validateHold(draining: false))
      precondition(!mic.ready && events == [.press, .release, .press, .lost])
      mic.notification([0])
      precondition(!mic.ready && mic.watchdog == nil)

      // Power loss must revoke the old hold even if a queued press
      // arrives after the new notify-only subscription is established.
      events.removeAll()
      mic.simulateConnection(0, tid: true)
      mic.notification([1])
      mic.bluetoothOff()
      precondition(events == [.press, .lost] && mic.watchdog == nil && !mic.ready)
      mic.simulateConnection(1, tid: true)
      mic.notification([1])
      mic.notification([0])
      precondition(events == [.press, .lost] && mic.ready)
      mic.notification([1])
      mic.notification([0])
      precondition(events == [.press, .lost, .press, .release])
    }
    func simulateConnection(_ initial: UInt8, early: UInt8? = nil, tid: Bool = false) {
      precondition(central == nil && CommandLine.arguments.contains("-paceTest"))
      stop("Paused")
      awaitConnection(known: true)
      simulatedTransport = true
      precondition(timer == nil && !ready && beginDiscovery())
      precondition(timer?.isValid == true)
      mask = AinaMask(tid: tid)
      mask.snapshot([initial])
      phase = .subscribing
      if let early { notification([early]) }
      subscriptionReady()
    }
    func simulateNotification(_ byte: UInt8) {
      precondition(central == nil && CommandLine.arguments.contains("-paceTest"))
      notification([byte])
    }
    func simulateReport(_ byte: UInt8) {
      precondition(central == nil && CommandLine.arguments.contains("-paceTest"))
      accept([byte], at: now)
    }
    func simulateLongTIDPress() {
      precondition(central == nil && CommandLine.arguments.contains("-paceTest") && mask.tid)
      accept([0], at: now - 46)
      accept([1], at: now - 45)
    }
    func simulateExpiredPress() {
      precondition(central == nil && CommandLine.arguments.contains("-paceTest"))
      accept([0], at: now - 3)
      accept([1], at: now - 2)
    }
  #endif
  private func watch() {
    watchdog?.invalidate()
    watchdog = nil
    guard let until = mask.deadline else { return }
    let t = Timer(timeInterval: max(0.001, until - now), repeats: false) { [weak self] fired in
      guard let self, self.watchdog === fired, let due = self.mask.deadline else { return }
      if self.now < due {
        self.watch()
        return
      }
      self.watchdog = nil
      let event = self.mask.reset()
      self.describe()
      if event == .lost { self.edge?(.lost, ProcessInfo.processInfo.systemUptime) }
    }
    watchdog = t
    RunLoop.main.add(t, forMode: .common)
  }
}

struct AinaStatus: View {
  @ObservedObject var button: AinaButton
  // BLE readiness can change after Home finishes rendering the radio.
  // Observe the button directly for both the hint and automatic preparation.
  @ObservedObject var radio: Console
  let lockedPTT: Bool
  let listenOnly: Bool
  @State private var failed = false
  var body: some View {
    if button.saved != nil || button.ready || button.awaitingInitialRelease {
      if lockedPTT && button.isTID && radio.connected && !radio.held {
        VStack(spacing: 0) {
          if radio.standbyInput != nil {
            Label("Mic active · " + radio.lockedPTTHint, systemImage: "mic.fill")
              .foregroundStyle(.orange)
          } else if !button.ready {
            Text(button.status)
          } else if listenOnly {
            Text("Listen only")
          } else if failed && radio.canPrepareInput {
            Button("Retry TID-MIC") { radio.startStandby() }
          } else {
            Text(radio.lockedPTTHint)
          }
        }
        .font(.caption).multilineTextAlignment(.center)
        // Observe BLE readiness as well as the radio. Recheck on each new
        // eligible foreground transition, never on a repeating timer.
        .onChange(of: !listenOnly && radio.standbyInput == nil && radio.canPrepareInput,
                  initial: true) { _, eligible in
          if eligible { radio.startStandby() }
          failed = eligible && radio.standbyInput == nil
        }
      } else {
        Label(button.label + " · " + button.status, systemImage: "dot.radiowaves.left.and.right").font(.caption)
      }
    }
  }
}

struct AinaSettings: View {
  @Environment(\.scenePhase) private var scenePhase
  @ObservedObject var button: AinaButton
  @AppStorage(AinaButton.lockedKey) private var lockedPTT = AinaButton.lockedDefault
  @AppStorage(AinaButton.micToneOnlyKey) private var micToneOnly = false
  var body: some View {
    List {
      Section("TID-MIC or AINA Smart Button v2") {
        Label(
          button.status,
          systemImage: button.ready ? "checkmark.circle" : "dot.radiowaves.left.and.right")
        if button.saved != nil {
          Button("Reconnect button") { button.restartSavedButton() }
          Button("Forget button", role: .destructive) { button.forget() }
        } else if button.busy {
          Button("Cancel") { button.forget() }
        } else {
          Button("Find nearby buttons") { button.search() }
        }
        if button.candidates.contains(where: { $0.number != nil }) {
          Text("Numbers apply only to this list. If unsure, turn off the other buttons, wake yours and search again. Test PTT here before returning Home.")
        }
        ForEach(button.candidates) { choice in
          Button(choice.label) { button.choose(choice) }
        }
      }
      Section("TID-MIC") {
        Text("Pair audio in Bluetooth settings, then select the matching TID-MIC here. After each connection, tap and release PTT once here to enable it. Normal calls allow up to 180 seconds per press. Echo tests stop after 10 seconds.")
        Toggle("Keep mic ready while locked", isOn: $lockedPTT)
        Text("With Headset only selected and Listen only off, Home keeps the TID-MIC active for locked PTT. This uses extra battery. Only a new press sends audio. Leaving Home ends standby after you release PTT. Mute or disconnect to stop the mic.")
        Toggle("Use TID-MIC tone only", isOn: $micToneOnly)
        Text("Silences Conduit’s tone only when you press the TID-MIC button. The mic can beep even on a busy channel. Check Conduit before speaking.")
      }
      Section("Using the button") {
        Text(
          "Test here first. Hold PTT to see the pressed status, then release it. On Home, hold PTT to speak and release to listen. Listen only keeps network PTT locked."
        )
        Text(
          "If audio works but PTT stops responding, tap Reconnect button, then tap and release PTT once. Your saved button and settings stay in place."
        )
        Text(
          "The button controls PTT only. Select your microphone and speaker separately in Sound. You can browse menus during a TID-MIC transmission. Release to listen and return to Home before the next press."
        )
      }
    }.navigationTitle("Bluetooth PTT")
      .onChange(of: scenePhase, initial: true) { _, phase in
        button.settingsVisible(true, active: phase == .active)
      }
      .onDisappear { button.leaveSettings() }
  }
}
