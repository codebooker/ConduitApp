import SwiftUI

enum VoiceComparison: String, CaseIterable {
  case original = "Original", filtered = "Filtered", star = "D-STAR", dmr = "DMR"
  case m17 = "M17 3200", m17Low = "M17 1600", fusion = "YSF DN", p25 = "P25"
  case iax = "IAX", echo = "EchoLink", allStar = "AllStar", nxdn = "NXDN"

  var mode: TransmitGain? {
    switch self {
    case .original, .filtered: return nil
    case .star: return .star
    case .dmr: return .dmr
    case .m17, .m17Low: return .m17
    case .fusion: return .fusion
    case .p25: return .p25
    case .iax: return .iax
    case .echo: return .echo
    case .allStar: return .allStar
    case .nxdn: return .nxdn
    }
  }

  // Each selection starts with the same 8 kHz samples before transmit gain.
  // Only local encoders and decoders are created. No station or link is needed.
  func render(_ samples: [Int16], db: Int, lighter: Bool? = nil) -> [Float]? {
    pair(samples, db: db, lighter: lighter)?.decoded
  }

  func pair(_ samples: [Int16], db: Int, lighter: Bool? = nil, eq: VoiceEQ = VoiceEQ(), protect: Bool = false)
    -> (filtered: [Float], decoded: [Float])? {
    guard mode != nil, !samples.isEmpty, samples.count % 160 == 0 else { return nil }
    var chain = VoiceChain(eq, protect: protect)
    let scale = TransmitGain.scale(db)
    let codec = Codec(self == .dmr || self == .fusion || self == .nxdn,
                      p25: self == .p25, m17: self == .m17 || self == .m17Low,
                      iaxPreview: self == .iax || self == .allStar, echoPreview: self == .echo, lighterPreview: lighter)
    let low = self == .m17Low
    let tx = low ? m17_make(0, 0) : nil
    defer { if let tx { m17_release(tx) } }
    let size = low ? 320 : 160
    // DN and NXDN share DMR's voice codec but carry different bursts.
    // Use the live packet formats with local identities and no network link.
    let words = self == .fusion ? 5 : self == .nxdn ? 4 : 1
    let frames = (samples.count + 640 + size - 1) / size
    let paddedFrames = ((frames + words - 1) / words) * words
    var stream = FusionStream()
    var burst = Bytes()
    var filtered = [Float]()
    filtered.reserveCapacity(samples.count)
    var output = [Float]()
    output.reserveCapacity(samples.count + 800)
    for offset in stride(from: 0, to: paddedFrames * size, by: size) {
      if Task.isCancelled { return nil }
      var block = Array(samples.dropFirst(offset).prefix(size))
      block += repeatElement(Int16(0), count: size - block.count)
      let pcm = chain.apply(block, scale: scale)
      // Keep the actual encoder input, excluding packet padding and decoder flush.
      if offset < samples.count {
        filtered.append(contentsOf: pcm.prefix(samples.count - offset).map { Float($0) / 32768 })
      }
      var decoded: [Int16]
      if low {
        guard let tx else { return nil }
        var bits = Bytes(repeating: 0, count: 8)
        m17_compress(tx, pcm, &bits)
        // The 1600 decoder returns two 20 ms blocks. Match live speaker
        // playback on each block without changing the stored mic samples.
        var frames = codec.decodeM17(bits)
        guard frames.count == 2, frames.allSatisfy({ $0.count == 160 }) else { return nil }
        for index in frames.indices { rx_soften_m17(&frames[index]) }
        decoded = frames[0] + frames[1]
      } else if words > 1 {
        let bits = codec.encode(pcm)
        guard bits.count == 9 else { return nil }
        burst += bits
        if burst.count < words * 9 { continue }
        let index = offset / (size * words)
        let received: Bytes
        if self == .fusion {
          let radio = Fusion("N0ABC")
          let packet = radio.transmit(burst, index + 1)
          guard let frame = radio.parse(packet, echo: true) else { return nil }
          let audio = stream.accept(frame, Double(index) / 10)
          guard audio.count == 1 else { return nil }
          received = audio[0].1
        } else {
          let sender = NXDN(call: "N0ABC", source: 1, group: 65000)
          let receiver = NXDN(call: "N0XYZ", source: 2, group: 65000)
          guard let packet = sender.packet(.voice, UInt32(index), burst),
                let frame = receiver.parse(packet) else { return nil }
          received = frame.audio
        }
        guard received.count == burst.count else { return nil }
        burst.removeAll(keepingCapacity: true)
        for word in 0..<words where index * words + word < frames {
          let start = word * 9
          let audio = codec.decodePCM(Array(received[start..<start + 9]))
          guard audio.count == size else { return nil }
          output.append(contentsOf: audio.map { Float($0) / 32768 })
        }
        continue
      } else {
        let bits = codec.encode(pcm)
        guard bits.count == codec.width else { return nil }
        decoded = codec.decodePCM(bits)
      }
      guard decoded.count == size else { return nil }
      output.append(contentsOf: decoded.map { Float($0) / 32768 })
    }
    return (filtered, output)
  }
}

struct ComparisonButtons: View {
  @ObservedObject var radio: Console
  let eq: VoiceEQ
  let trialGain: Int?
  @State private var lighter = UserDefaults.standard.bool(forKey: "m17Light")
  @State private var lastM17: VoiceComparison?
  @Environment(\.dynamicTypeSize) private var textSize
  var body: some View {
    let columns = Array(repeating: GridItem(.flexible(), spacing: 8),
                        count: textSize.isAccessibilitySize ? 1 : 2)
    LazyVGrid(columns: columns, spacing: 8) {
      ForEach(VoiceComparison.allCases, id: \.self) { choice in
        let selected = radio.comparison == choice
        Button {
          lastM17 = choice.mode == .m17 ? choice : nil
          radio.compare(choice, lighter: lighter, eq: eq, trialGain: trialGain)
        } label: {
          Text(choice.rawValue).font(.headline).minimumScaleFactor(0.8)
            .frame(maxWidth: .infinity, minHeight: 48)
            .foregroundStyle(selected ? Color.black : choice.mode == nil ? mint : Color.white)
            .background(selected ? mint : card, in: RoundedRectangle(cornerRadius: 13))
        }.buttonStyle(.plain).accessibilityAddTraits(selected ? .isSelected : [])
          .disabled(radio.recordedMode == nil || radio.held || radio.pending || radio.connected)
      }
    }
    if let lastM17, radio.recordedMode != nil, !radio.held, !radio.pending, !radio.connected {
      VStack(spacing: 6) {
        Text("Compare " + lastM17.rawValue).font(.headline)
        Picker("M17 playback", selection: $lighter) {
          Text("Standard").tag(false)
          Text("Lighter").tag(true)
        }.pickerStyle(.segmented)
          .onChange(of: lighter) { _, value in
            radio.compare(lastM17, lighter: value, eq: eq, trialGain: trialGain)
          }
        Text("Switch to replay this phrase. Your Sound settings stay the same.")
          .font(.footnote).foregroundStyle(radioMuted)
      }
    }
  }
}

struct OfflineVoiceTest: View {
  @State private var eq = VoiceEQ.load()
  @State private var measurement: VoiceChain.Result?
  @State private var applied = false
  @State private var showEQ = false
  @State private var previewAuto = false
  @State private var savedEQ = VoiceEQ.load()
  let calibrating: Bool
  init(radio: Console, calibrating: Bool = false) {
    self.radio = radio
    self.calibrating = calibrating
  }
  private var trialGain: Int? {
    if case let .level(db, _) = measurement, !applied, previewAuto { return db }
    return nil
  }
  private func applyLevels() {
    guard case let .level(db, _) = measurement, !radio.held, !radio.connected,
          radio.recordedMode != nil else { return }
    eq.save()
    savedEQ = eq
    for mode in TransmitGain.allCases { UserDefaults.standard.set(db, forKey: mode.key) }
    UserDefaults.standard.set(db, forKey: "calibratedGain")
    applied = true
  }
  private func band(_ name: String, _ index: Int, _ hz: Binding<Int>, _ gain: Binding<Int>) -> some View {
    VStack(spacing: 0) {
      HStack {
        Text(name).font(.headline)
        Spacer()
        Picker(name + " frequency", selection: hz) {
          ForEach(VoiceEQ.frequencies[index], id: \.self) { frequency in
            Text(String(frequency) + " Hz").tag(frequency)
          }
        }
        .labelsHidden().pickerStyle(.menu).frame(minHeight: 44)
      }
      Stepper("Gain  \(gain.wrappedValue) dB", value: gain, in: -6...6)
        .accessibilityLabel(name + " gain").accessibilityValue("\(gain.wrappedValue) dB")
        .frame(minHeight: 44)
    }
  }
  @ViewBuilder private var levels: some View {
    if let measurement {
      VStack(alignment: .leading, spacing: 10) {
        switch measurement {
        case .tooShort: Text("Hold for at least two seconds and speak a full phrase.")
        case .clipped: Text("Mic clipped. Move back a little and record again.")
        case .tooQuiet: Text("Too little speech. Check the mic and try again at normal volume.")
        case .tooLoud: Text("Lower the EQ boosts and try again.")
        case let .level(db, peak):
          Text(applied ? "Saved for all modes" : "Suggested gain for all modes").font(.headline)
          Text("\(db) dB gain · \(TransmitPeaks.label(peak)) peak").monospacedDigit()
          if !applied {
            Toggle("Preview suggested gain", isOn: $previewAuto)
            Button("Apply EQ and auto-set all gains") { applyLevels() }.frame(minHeight: 44)
            Text("Replaces individual gains. Peaks are limited to −15 dBFS before encoding at this setting.")
              .font(.footnote).foregroundStyle(radioMuted)
          }
        }
        DisclosureGroup("Transmit EQ", isExpanded: $showEQ) {
          band("Low", 0, $eq.lowHz, $eq.bass)
          Divider()
          band("Mid", 1, $eq.midHz, $eq.mid)
          Divider()
          band("High", 2, $eq.highHz, $eq.high)
          Button("Reset to flat") { eq = VoiceEQ() }.frame(minHeight: 44)
          if savedEQ != eq {
            Button("Save EQ only · keep current gains") {
              eq.save()
              savedEQ = eq
              previewAuto = false
            }.frame(minHeight: 44)
          }
          Text("Tap a mode below to preview this recording. Save to use these settings on air.")
            .font(.footnote).foregroundStyle(radioMuted)
        }
      }.padding(14).background(card, in: RoundedRectangle(cornerRadius: 16))
    }
  }
  @ObservedObject var radio: Console
  var body: some View {
    ScrollView {
      VStack(spacing: 12) {
        Text(calibrating
          ? "Hold to test. Speak for five seconds at your usual distance, including a louder word. Release to set all gains automatically. Nothing goes on the air."
          : "Speak normally for five seconds, including a louder word. Release to check your level and compare modes offline.")
          .font(.subheadline).foregroundStyle(radioMuted).frame(maxWidth: .infinity, alignment: .leading)
        Text(radio.note).multilineTextAlignment(.center).frame(minHeight: 44)
        if radio.ready && !radio.connected {
          Text(radio.cuePending ? "Get ready…" : radio.held ? "Release to finish" : "Hold to test")
            .font(.title3.bold()).foregroundStyle(.black)
            .frame(maxWidth: .infinity, minHeight: 62)
            .background(radio.held ? Color.orange : mint, in: RoundedRectangle(cornerRadius: 16))
            .overlay(Hold(radio: radio, offlineOnly: true))
        } else if !radio.pending && !radio.connected {
          Button("Prepare microphone") { radio.prepareComparison() }.frame(minHeight: 48)
        }
        levels
        ComparisonButtons(radio: radio, eq: eq, trialGain: trialGain)
        Text("Original plays the mic recording. Tap a mode, then Filtered to hear what went into that codec at the same transmit gain.")
          .font(.footnote).foregroundStyle(radioMuted)
      }.padding(.horizontal, 16).padding(.vertical, 8)
    }
    .navigationTitle("Offline voice test").navigationBarTitleDisplayMode(.inline)
    .onChange(of: radio.recordedMode) { _, recorded in
      applied = false
      previewAuto = false
      measurement = recorded == nil ? nil : radio.micMeasurement(eq)
      if recorded != nil && calibrating && eq == VoiceEQ.load() { applyLevels() }
    }
    .onChange(of: eq) { _, value in
      applied = false
      if radio.recordedMode != nil { measurement = radio.micMeasurement(value) }
    }
    .onAppear { radio.prepareComparison() }
    .onDisappear { radio.endComparison() }
  }
}
