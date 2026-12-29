import SwiftUI

struct BrandMeisterMasterPicker: View {
  // Offline snapshot of https://api.brandmeister.network/v2/master
  private static let masters: [(country: String, id: String)] = [
    ("Australia", "5051"),
    ("Austria", "2322"),
    ("Belgium", "2061"),
    ("Brazil", "7242"),
    ("Bulgaria", "2841"),
    ("Canada", "3021"),
    ("Chile", "7301"),
    ("China", "4602"),
    ("Czechia", "2302"),
    ("Denmark", "2382"),
    ("Finland", "2441"),
    ("France", "2081"),
    ("France", "2082"),
    ("Germany", "2621"),
    ("Germany", "2622"),
    ("Greece", "2022"),
    ("Hungary", "2162"),
    ("Ireland", "2721"),
    ("Israel", "4251"),
    ("Italy", "2222"),
    ("Malaysia", "5021"),
    ("Mexico", "3341"),
    ("Netherlands", "2041"),
    ("Norway", "2421"),
    ("Philippines", "5151"),
    ("Poland", "2602"),
    ("Portugal", "2682"),
    ("Romania", "2262"),
    ("Russia", "2502"),
    ("Russia", "2503"),
    ("Slovenia", "2931"),
    ("South Africa", "6551"),
    ("South Korea", "4501"),
    ("Spain", "2141"),
    ("Sweden", "2402"),
    ("Switzerland", "2282"),
    ("United Kingdom", "2341"),
    ("United States", "3102"),
    ("United States", "3103"),
    ("United States", "3104"),
  ]
  private static let suffix = ".master.brandmeister.network"
  @Binding var host: String
  @State private var custom: Bool

  init(host: Binding<String>) {
    _host = host
    _custom = State(initialValue: !Self.masters.contains { $0.id + Self.suffix == host.wrappedValue })
  }

  var body: some View {
    Picker("Master server", selection: Binding(
      get: { custom ? "" : host },
      set: { choice in
        if custom && choice.isEmpty { return }
        custom = choice.isEmpty
        host = choice
      })
    ) {
      ForEach(Self.masters, id: \.id) { master in
        Text("\(master.country) · \(master.id)").tag(master.id + Self.suffix)
      }
      Text("Custom hostname").tag("")
    }.pickerStyle(.menu)
    if custom {
      TextField("Master hostname", text: $host)
        .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
    } else {
      Text(host).font(.footnote).foregroundStyle(.secondary).textSelection(.enabled)
    }
    Text("Choose a master near you or enter a custom hostname.").font(.footnote)
  }
}
