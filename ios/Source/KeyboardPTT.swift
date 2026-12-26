import GameController
import os
import SwiftUI

// Only install a handler on the configured function key. Never observe typing.
final class KeyboardPTT: ObservableObject {
  fileprivate static let keys: [GCKeyCode] = [
    .F1, .F2, .F3, .F4, .F5, .F6, .F7, .F8, .F9, .F10, .F11, .F12,
    .F13, .F14, .F15, .F16, .F17, .F18, .F19, .F20,
  ]
  private var selected = 0
  private var generation = 0
  private weak var device: GCKeyboard?
  private var button: GCControllerButtonInput?
  private var observers = [NSObjectProtocol]()
  // A key can already be down again when main handles an older press.
  // Advance on the input callback queue, before dispatching the release.
  private struct Stamp: Equatable, Sendable {
    var releases: UInt64 = 0
    var context: UInt64 = 0
  }
  private var sequence = OSAllocatedUnfairLock(initialState: Stamp())
  private var accepted: Stamp?
  // A view or link change invalidates pending starts only. The console
  // decides whether an already accepted transmission needs cancellation.
  func invalidatePending() { sequence.withLock { $0.context &+= 1 } }

  private var pressed = false
  private var armed = false
  // A keyboard profile can expose F-keys that the physical accessory lacks.
  @Published private(set) var verified = false
  @Published private(set) var status = ""
  var edge: ((AinaMask.Edge, Double) -> Void)?

  deinit {
    button?.pressedChangedHandler = nil
    for item in observers { NotificationCenter.default.removeObserver(item) }
  }

  static func selection(_ key: Int) -> Int {
    (1...keys.count).contains(key) ? key : 0
  }

  func configure(_ key: Int) {
    let next = Self.selection(key)
    guard selected != next else { return }
    selected = next
    for item in observers { NotificationCenter.default.removeObserver(item) }
    observers.removeAll()
    detach()
    guard selected > 0 else { return }
    for name in [Notification.Name.GCKeyboardDidConnect, .GCKeyboardDidDisconnect] {
      observers.append(
        NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) {
          [weak self] notification in
          self?.detach()
          if notification.name == .GCKeyboardDidConnect { self?.attach() }
        })
    }
    attach()
  }

  private func detach() {
    generation &+= 1
    sequence = OSAllocatedUnfairLock(initialState: Stamp())
    accepted = nil
    verified = false
    button?.pressedChangedHandler = nil
    button = nil
    device = nil
    pressed = false
    armed = false
    status = selected == 0 ? "" : "F\(selected) · Keyboard disconnected"
    edge?(.lost, ProcessInfo.processInfo.systemUptime)
  }

  private func attach() {
    guard selected > 0, let keyboard = GCKeyboard.coalesced,
      let key = keyboard.keyboardInput?.button(forKeyCode: Self.keys[selected - 1])
    else { return }
    device = keyboard
    button = key
    let ticket = generation
    let sequence = self.sequence
    key.pressedChangedHandler = { [weak self, weak key] _, _, down in
      let received = ProcessInfo.processInfo.systemUptime
      let at = ContinuousClock.now
      let stamp = sequence.withLock { number in
        if !down { number.releases &+= 1 }
        return number
      }
      DispatchQueue.main.async {
        guard let self, let key, self.button === key, self.generation == ticket else { return }
        guard let current = self.currentKey else {
          self.detach()
          return
        }
        self.deliver(down, current: current, ticket: ticket, stamp: stamp, at: at, received: received)
      }
    }
    snapshot(key.isPressed)
  }

  private func deliver(_ down: Bool, current: Bool, ticket: Int, stamp: Stamp,
                       at: ContinuousClock.Instant, now: ContinuousClock.Instant = .now,
                       received: Double = ProcessInfo.processInfo.systemUptime) {
    guard ticket == generation else { return }
    if down {
      guard current, armed, !pressed, sequence.withLock({ $0 == stamp }) else { return }
      // Match Android's one-second limit only on the initial edge.
      guard now >= at, now - at <= .seconds(1) else {
        snapshot(true)
        return
      }
    }
    change(down, ticket: ticket, stamp: stamp, received: received)
  }

  // A queued release or disconnect can arrive behind a mic callback.
  // Check only the selected button, and only while it owns the press.
  private var currentKey: Bool? {
    #if targetEnvironment(simulator)
      if simulating { return simulatedDown }
    #endif
    guard let device, GCKeyboard.coalesced === device else { return nil }
    return button?.isPressed
  }

  func validateHold(draining: Bool) -> Bool {
    guard let down = currentKey else {
      detach()
      return false
    }
    if draining { return true }
    guard pressed else {
      edge?(.lost, ProcessInfo.processInfo.systemUptime)
      return false
    }
    if down && sequence.withLock({ $0.releases == accepted?.releases }) { return true }
    // Follow ordinary release semantics for samples already captured.
    // up() can synchronously start the final drain, so stop the outer pump.
    change(false, ticket: generation)
    return false
  }

  private func snapshot(_ down: Bool) {
    accepted = nil
    armed = !down
    pressed = false
    status = down ? "Release F\(selected)" : "F\(selected) · PTT key ready"
  }

  private func change(_ down: Bool, ticket: Int, stamp: Stamp? = nil,
                      received: Double = ProcessInfo.processInfo.systemUptime) {
    guard ticket == generation else { return }
    if down {
      guard armed, !pressed else { return }
      accepted = stamp ?? sequence.withLock { $0 }
      pressed = true
      edge?(.press, received)
    } else {
      let release = pressed
      snapshot(false)
      if release {
        if !verified { verified = true }
        edge?(.release, received)
      }
    }
  }

  #if targetEnvironment(simulator)
    private var simulating = false
    private var simulatedDown: Bool?
    func simulateStart() {
      precondition(CommandLine.arguments.contains("-paceTest") && selected == 0)
      simulating = true
      simulatedDown = true
      snapshot(false)
      change(true, ticket: generation)
    }
    func simulateState(_ state: Bool?) { simulatedDown = state }
    func simulateDelayedRelease() { change(false, ticket: generation) }
    func endSimulation() {
      // Cleanup must never synthesize a missing disconnect for the test.
      precondition(!pressed && !armed && simulatedDown == nil)
      simulating = false
      simulatedDown = nil
    }
    private func checkDelayedEdges(_ radio: Console) {
      let ticket = generation
      let start = ContinuousClock.now
      simulating = true
      simulatedDown = true
      func stamp() -> Stamp { sequence.withLock { $0 } }
      func deliverDown(_ value: Stamp, delay: Int = 0) {
        deliver(true, current: true, ticket: ticket, stamp: value, at: start,
                now: start + .milliseconds(delay))
      }
      func release() {
        sequence.withLock { $0.releases &+= 1 }
        deliver(false, current: false, ticket: ticket, stamp: stamp(), at: start,
                now: start + .seconds(60))
      }
      for delay in [0, 999, 1000, 1001, 60000] {
        snapshot(false)
        deliverDown(stamp(), delay: delay)
        precondition(radio.held == (delay <= 1000))
        deliverDown(stamp())
        precondition(radio.held == (delay <= 1000))
        release()
        precondition(!radio.held && armed)
      }
      let first = stamp()
      sequence.withLock { $0.releases &+= 1 } // released and physically pressed again
      deliverDown(first)
      precondition(!radio.held)
      deliver(false, current: true, ticket: ticket, stamp: stamp(), at: start)
      deliverDown(stamp())
      precondition(radio.held && validateHold(draining: false))
      invalidatePending()
      precondition(validateHold(draining: false))
      sequence.withLock { $0.releases &+= 1 }
      precondition(!validateHold(draining: false) && !radio.held)
      release()
      // A press received before or during another owner's transmission
      // must not start a second transmission when the screen lets go.
      let beforeScreen = stamp()
      radio.screenPressed()
      precondition(radio.held)
      let duringScreen = stamp()
      radio.screenReleased()
      for value in [beforeScreen, duringScreen] {
        deliverDown(value)
        precondition(!radio.held, "Stale keyboard press after screen release")
        release()
      }
      for state in [\Console.homeVisible, \Console.ready, \Console.connected,
                    \Console.live, \Console.writable] {
        precondition(radio[keyPath: state])
        let before = stamp()
        radio[keyPath: state] = false
        let during = stamp()
        radio[keyPath: state] = true
        deliverDown(before)
        deliverDown(during)
        precondition(!radio.held)
        release()
      }
      for state in [\Console.muted, \Console.pending] {
        precondition(!radio[keyPath: state])
        radio[keyPath: state] = true
        let during = stamp()
        radio[keyPath: state] = false
        deliverDown(during)
        precondition(!radio.held)
        release()
      }
      deliverDown(stamp())
      precondition(radio.held)
      release()
      simulatedDown = nil
      simulating = false
      detach()
      precondition(!radio.held && !verified)
    }
    func check(_ radio: Console) {
      for key in [Int.min, -1, 0, 21, Int.max] { precondition(Self.selection(key) == 0) }
      for key in 1...20 { precondition(Self.selection(key) == key) }
      precondition(selected == 0 && button == nil && CommandLine.arguments.contains("-paceTest"))
      checkDelayedEdges(radio)
      let ticket = generation
      snapshot(true)
      precondition(!verified)
      change(true, ticket: ticket)
      precondition(!radio.held)
      change(false, ticket: ticket)
      precondition(!verified)
      change(true, ticket: ticket)
      precondition(radio.held)
      radio.screenReleased()
      radio.screenCancelled()
      radio.buttonEvent(.release)
      radio.buttonEvent(.lost)
      precondition(radio.held)
      detach()
      precondition(!radio.held)
      snapshot(false)
      change(true, ticket: ticket)
      precondition(!radio.held)
      radio.screenPressed()
      precondition(radio.held)
      change(true, ticket: generation)
      change(false, ticket: generation)
      precondition(radio.held)
      radio.screenReleased()
      precondition(!radio.held)
      radio.homeVisible = false
      change(true, ticket: generation)
      radio.homeVisible = true
      change(true, ticket: generation)
      precondition(!radio.held)
      change(false, ticket: generation)
      change(true, ticket: generation)
      precondition(radio.held)
      change(false, ticket: generation)
      precondition(!radio.held && verified)
      detach()
      precondition(!verified)
    }
  #endif
}

struct KeyboardStatus: View {
  @ObservedObject var input: KeyboardPTT
  var body: some View {
    if !input.status.isEmpty {
      Label(input.status, systemImage: "keyboard").font(.caption)
    }
  }
}

// Settings has no connection to the live PTT edge handler. Sample only
// supported function keys during an explicit, time-limited identification.
struct LearnPTTKey: View {
  @Binding var selection: Int
  @Environment(\.dismiss) private var dismiss
  @Environment(\.scenePhase) private var phase
  @State private var attempt: UUID?
  @State private var candidate: Int?
  @State private var message = "Connect your wired or Bluetooth button, then release all keys."
  private func cancel(_ text: String) {
    attempt = nil
    candidate = nil
    message = text
  }

  var body: some View {
    Form {
      Section {
        Label(message, systemImage: candidate == nil ? "keyboard" : "checkmark.circle.fill")
        if let candidate {
          Button("Use F\(candidate) for PTT") {
            selection = candidate
            dismiss()
          }
        }
        if attempt != nil {
          Button("Cancel check", role: .cancel) {
            cancel("Check cancelled. Your setting is unchanged.")
          }
        } else {
          Button(candidate == nil ? "Check my button" : "Check again") {
            candidate = nil
            attempt = UUID()
          }
        }
      } footer: {
        Text(
          "This checks for keyboard keys F1–F20 for 15 seconds. The check never transmits. You choose whether to save the key."
        )
      }
      Section("Current assignment") {
        LabeledContent("External PTT key", value: selection == 0 ? "Off" : "F\(selection)")
      }
    }
    .navigationTitle("Identify PTT key")
    .navigationBarTitleDisplayMode(.inline)
    .task(id: attempt) {
      guard let ticket = attempt, phase == .active else { return }
      await check(ticket)
    }
    .onDisappear { attempt = nil }
    .onChange(of: phase) { _, next in
      if next != .active { cancel("Check cancelled. Release all keys and try again.") }
    }
    .onReceive(NotificationCenter.default.publisher(for: .GCKeyboardDidDisconnect)) { _ in
      cancel("Keyboard disconnected. Reconnect it and try again.")
    }
  }
  @MainActor private func check(_ ticket: UUID) async {
    guard let device = GCKeyboard.coalesced, let input = device.keyboardInput else {
      cancel("No keyboard detected. Check the connection and try again.")
      return
    }
    let keys = KeyboardPTT.keys.enumerated().compactMap { index, code in
      input.button(forKeyCode: code).map { (index + 1, $0) }
    }
    guard !keys.isEmpty else {
      cancel("This device doesn’t report function keys to iOS.")
      return
    }
    var check = PTTLearn(now: ProcessInfo.processInfo.systemUptime)
    while !Task.isCancelled && ticket == attempt {
      guard GCKeyboard.coalesced === device else {
        cancel("Keyboard changed. Release all keys and try again.")
        return
      }
      check.sample(
        keys.compactMap { $0.1.isPressed ? $0.0 : nil }, at: ProcessInfo.processInfo.systemUptime)
      let next: String
      switch check.state {
      case .neutral: next = "Release all keys first."
      case .listening: next = "Press and hold your PTT button now."
      case .holding(let n): next = "F\(n) detected. Keep holding."
      case .release(let n): next = "Release F\(n) now."
      case .expired:
        cancel("No complete press detected. Hold just one button until asked to release.")
        return
      case .found(let n):
        message = "Your button sends F\(n)."
        candidate = n
        attempt = nil
        return
      }
      if message != next { message = next }
      do { try await Task.sleep(for: .milliseconds(50)) } catch { return }
    }
  }
}
