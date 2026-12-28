import SwiftUI

struct AudioTests: View {
  @ObservedObject var radio: Console
  let tune: (Favorite) -> Void

  private var busy: Bool {
    radio.connected || radio.pending || radio.held || radio.playing || radio.archive.playing != nil
  }

  private func destination(_ title: String, _ code: String, _ mode: RadioNetwork) -> some View {
    Button(title) {
      guard !busy, let target = Favorite.parse(code, network: mode) else { return }
      tune(target)
    }
  }

  @ViewBuilder private func measurement(_ title: String, _ value: Int?) -> some View {
    if let value {
      LabeledContent(title) { Text("\(value) ms").monospacedDigit() }
    }
  }

  var body: some View {
    Form {
      Section {
        NavigationLink("Offline voice test") { OfflineVoiceTest(radio: radio) }.disabled(busy)
      } footer: {
        Text(busy ? "Stop playback or disconnect before starting a test." :
          "Record once to set transmit gain, adjust EQ and compare modes.")
      }
      if let peaks = radio.lastPeaks {
        Section {
          LabeledContent(peaks.online ? peaks.mode.rawValue : "Offline · " + peaks.mode.rawValue,
                         value: "\(peaks.gain) dB gain")
          LabeledContent("Mic input", value: TransmitPeaks.label(peaks.input))
          LabeledContent("Before encoding", value: TransmitPeaks.label(peaks.output))
        } header: {
          Text("Last voice peaks")
        } footer: {
          if peaks.input >= 0.9999 {
            Text("Mic input reached full scale. Try moving the mic farther away. Lowering gain cannot repair distortion already captured.")
          } else if peaks.output > pow(Float(10), -15 / 20.0) {
            Text("Above −15 dBFS. Try lowering transmit gain for this mode.")
          } else {
            Text("Measured on this phone. The receiving station’s level may differ.")
          }
        }
      }
      if let t = radio.lastTiming {
        Section("Last PTT timing") {
          Text([t.online ? t.mode : "Offline · " + t.mode, t.headset ? "Headset" : "Built-in",
                t.tone == .none ? "Silent" : t.tone.rawValue].joined(separator: " · "))
            .font(.subheadline).foregroundStyle(.secondary)
          if radio.recentTimings.count >= 3 {
            let recent = radio.recentTimings
            Text("Median of last \(recent.count) presses").font(.subheadline.bold())
            measurement("Beep requested", recent.median(\.requested))
            measurement("First mic samples", recent.median(\.firstInput))
            measurement("First voice packet", recent.median(\.firstPacket))
            Text("Latest press").font(.subheadline.bold())
          }
          measurement("Beep requested", t.milliseconds(t.requested))
          measurement("Tone finished", t.milliseconds(t.finished))
          measurement("First mic samples", t.milliseconds(t.firstInput))
          measurement("First voice packet", t.milliseconds(t.firstPacket))
          Text("Measured from your press. The first packet time excludes network and echo delays.")
            .font(.footnote).foregroundStyle(.secondary)
        }
      }
      Section {
        destination("BrandMeister · Private Parrot 9990", "9990", .bm)
        destination("M17 · Parrot", "M17-M17 A #PARROT", .m17)
        destination("EchoLink · Test server", "*ECHOTEST*", .echo)
        destination("System Fusion · YSF 22022 (shared)", "22022", .ysf)
      } header: {
        Text("Network echo tests")
      } footer: {
        Text("Choose a destination, then tap Connect on Home. Other users may hear YSF tests.")
      }.disabled(busy)
    }.navigationTitle("Audio tests").navigationBarTitleDisplayMode(.inline)
  }
}
