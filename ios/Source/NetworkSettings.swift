import SwiftUI

struct NetworkSettings: View {
  @Environment(\.dismiss) private var dismiss
  @ObservedObject var radio: Console
  @State private var profile: DMRProfile
  @State private var error = ""
  init(_ network: RadioNetwork, radio: Console) {
    self.radio = radio
    _profile = State(initialValue: DMRProfile.load(network, radio.station))
  }
  private func field(_ path: WritableKeyPath<DMRProfile, String>) -> Binding<String> {
    Binding(
      get: { profile[keyPath: path] },
      set: { v in
        var next = profile
        next[keyPath: path] = v.trimmingCharacters(in: .whitespacesAndNewlines)
        if path == \.server, next.server.hasPrefix("["),
          let parsed = RadioEndpoint.splitEndpoint(next.server, defaultPort: next.port)
        {
          next.server = parsed.host
          next.port = parsed.port
        }
        next.key = Credentials.load(radio.station, profile: next)
        profile = next
        error = ""
      })
  }
  var body: some View {
    NavigationStack {
      Form {
        Section("Station") {
          LabeledContent(radio.station.call, value: radio.station.radioID)
          TextField("Two-digit suffix", text: field(\.suffix)).keyboardType(.numberPad)
          Text("Use a unique suffix from 00 to 99 for this device.").font(.footnote)
        }
        Section("Master") {
          if profile.network == .tgif {
            LabeledContent("Server", value: "tgif.network")
            LabeledContent("UDP port", value: "62031")
          } else {
            TextField("Master hostname, IPv4 or IPv6", text: field(\.server)).textInputAutocapitalization(
              .never
            ).autocorrectionDisabled()
            TextField("UDP port", text: field(\.port)).keyboardType(.numberPad)
          }
          SecureField("Network key", text: $profile.key).textInputAutocapitalization(.never)
            .autocorrectionDisabled()
          Text(
            "Check the server with the network operator. Use this network’s own key. Conduit stores it in Keychain."
          ).font(.footnote)
        }
        Section {
          Text(
            "PTT uses slot 2. Connecting alone won’t activate a dynamic group. For listening, configure a static group on the network if available."
          )
          if profile.network == .tgif { Text("You can set static groups in TGIF Self-Care.") }
        }.font(.footnote)
        if !error.isEmpty { Text(error).foregroundStyle(.orange) }
      }.navigationTitle(profile.network.label).navigationBarTitleDisplayMode(.inline)
        .toolbar {
          ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
          ToolbarItem(placement: .confirmationAction) {
            Button("Save") {
              guard !radio.connected, !radio.pending, !radio.held else {
                error = "Disconnect before editing the network."
                return
              }
              guard profile.valid else {
                error = "Check the two-digit suffix, server, port and network key."
                return
              }
              guard profile.save(radio.station) else {
                error = "Couldn’t save this network. Check Station setup and unlock the phone."
                return
              }
              if radio.station.profile?.network == profile.network {
                radio.station.profile = profile
              }
              dismiss()
            }
          }
        }
    }
  }
}
