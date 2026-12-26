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

  func pair(_ samples: [Int16], db: Int, lighter: Bool? = nil)
    -> (filtered: [Float], decoded: [Float])? {
    guard mode != nil, !samples.isEmpty, samples.count % 160 == 0 else { return nil }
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
      let pcm = TransmitGain.apply(block, scale: scale)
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
          radio.compare(choice, lighter: lighter)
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
            radio.compare(lastM17, lighter: value)
          }
        Text("Switch to replay this phrase. Your Sound settings stay the same.")
          .font(.footnote).foregroundStyle(radioMuted)
      }
    }
  }
}

struct OfflineVoiceTest: View {
  @ObservedObject var radio: Console
  var body: some View {
    ScrollView {
      VStack(spacing: 12) {
        Text("Record once, then tap a mode to hear the same phrase. Nothing goes on the air.")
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
        ComparisonButtons(radio: radio)
        Text("Original plays the mic recording. Tap a mode, then Filtered to hear what went into that codec at the same transmit gain.")
          .font(.footnote).foregroundStyle(radioMuted)
      }.padding(.horizontal, 16).padding(.vertical, 8)
    }
    .navigationTitle("Offline voice test").navigationBarTitleDisplayMode(.inline)
    .onAppear { radio.prepareComparison() }
    .onDisappear { radio.endComparison() }
  }
}
