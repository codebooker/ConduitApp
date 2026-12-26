import SwiftUI

struct M17Site: Identifiable {
  let id, modules, host, name, country: String
  let port: UInt16
  static let all: [M17Site] = {
    guard let file = Bundle.main.url(forResource: "m17", withExtension: "tsv"),
      let text = try? String(contentsOf: file, encoding: .utf8)
    else { return [] }
    return text.split(whereSeparator: \.isNewline).compactMap { line in
      let c = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
      guard c.count == 6, c[0].wholeMatch(of: /M17-[A-Z0-9]{3}/) != nil,
        c[1].wholeMatch(of: /[A-Z]{1,26}/) != nil, let port = UInt16(c[3]), port >= 1024,
        FusionDirectory.validHost(c[2].lowercased())
      else { return nil }
      return M17Site(id: c[0], modules: c[1], host: c[2], name: c[5], country: c[4], port: port)
    }
  }()
  static func find(_ code: String) -> M17Site? {
    guard code.count == 9 || code == "M17-M17 A#PARROT" else { return nil }
    return all.first { $0.id == code.prefix(7) && $0.modules.contains(code.prefix(9).last!) }
  }
}
struct M17Picker: View {
  @Binding var input: String
  @State private var query = ""
  @Environment(\.dismiss) private var dismiss
  var body: some View {
    List(
      M17Site.all.filter {
        query.isEmpty
          || ($0.id + " " + $0.name + " " + $0.country).localizedCaseInsensitiveContains(query)
      }
    ) { site in
      DisclosureGroup {
        ForEach(Array(site.modules), id: \.self) { letter in
          Button("Module " + String(letter)) {
            input = site.id + " " + String(letter)
            dismiss()
          }
        }
      } label: {
        VStack(alignment: .leading) {
          Text(site.id + " · " + site.country).bold()
          Text(site.name).font(.subheadline).foregroundStyle(.secondary)
        }
      }
    }.searchable(text: $query, prompt: "Reflector, name or country").navigationTitle(
      "M17 reflectors"
    ).navigationBarTitleDisplayMode(.inline)
  }
}
