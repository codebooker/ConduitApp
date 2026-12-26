import AVFAudio

// Enforce the output even for playback-only sessions, where iOS chooses the
// route. Never pair a headset speaker with the phone's microphone for PTT.
enum AudioRoute: String, CaseIterable {
  case phone = "iPhone"
  case headset = "Headset only"
  static func tidPair(input: String, output: String) -> Bool {
    let name = input.uppercased()
    return name == output.uppercased() && (name == "TID-MIC" || name.wholeMatch(of: /TID-MIC[0-9A-F]{6}/) != nil)
  }
  var label: String { self == .phone ? "Built-in speaker & mic" : "Headset only" }
  var unavailable: String {
    self == .phone
      ? "Select built-in audio or change Settings → Sound."
      : "Connect a headset and select it in Control Center."
  }
  var options: AVAudioSession.CategoryOptions {
    self == .phone ? [.defaultToSpeaker] : [.allowBluetoothHFP]
  }
  func input(_ port: AVAudioSession.Port) -> Bool {
    switch self {
    case .phone: return port == .builtInMic
    case .headset: return [.bluetoothHFP, .bluetoothLE, .headsetMic, .usbAudio].contains(port)
    }
  }
  func allows(_ outputs: [AVAudioSession.Port], mic: AVAudioSession.Port?) -> Bool {
    guard outputs.count == 1, let output = outputs.first else { return false }
    if let mic, !input(mic) { return false }
    switch self {
    case .phone: return output == .builtInSpeaker || output == .builtInReceiver
    case .headset:
      switch output {
      case .bluetoothA2DP: return mic == nil
      case .bluetoothHFP, .bluetoothLE, .usbAudio: return mic == nil || mic == output
      case .headphones: return mic == nil || mic == .headsetMic
      default: return false
      }
    }
  }
  func accepts(_ route: AVAudioSessionRouteDescription, uid: String?) -> Bool {
    if let uid {
      guard route.inputs.count == 1, route.inputs.first?.uid == uid else { return false }
    }
    return allows(
      route.outputs.map(\.portType), mic: uid == nil ? nil : route.inputs.first?.portType)
  }
  func preferred(_ session: AVAudioSession, required: String?, tidOnly: Bool = false) -> AVAudioSessionPortDescription? {
    let choices = (session.availableInputs ?? []).filter {
      input($0.portType) && (!tidOnly || Self.tidPair(input: $0.portName, output: $0.portName))
    }
    if tidOnly && required == nil && choices.count != 1 { return nil }
    guard let selected = HeadsetReturn.preferredInput(
      available: choices.map(\.uid), active: session.currentRoute.inputs.first?.uid,
      required: required)
    else { return nil }
    return choices.first { $0.uid == selected }
  }
}
