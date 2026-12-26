import SwiftUI

struct TuneEntry: Identifiable {
  let id: String
  let name: String

  static func groups(_ data: Data) throws -> [Self] {
    guard data.count <= 1048576,
      let json = try JSONSerialization.jsonObject(with: data) as? [String: Any]
    else { throw URLError(.cannotParseResponse) }
    let rows = json.compactMap { key, value -> Self? in
      guard let number = Int(key), (1...16777215).contains(number), String(number) == key,
        number != 9990, let raw = value as? String, raw.utf8.count <= 480 else { return nil }
      let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !name.isEmpty, name.count <= 120,
        name.rangeOfCharacter(from: .controlCharacters) == nil else { return nil }
      return Self(id: key, name: name)
    }
    guard rows.count >= 10 else { throw URLError(.cannotParseResponse) }
    return rows.sorted { Int($0.id)! < Int($1.id)! }
  }

  static func load(_ mode: RadioNetwork) async throws -> [Self] {
    if mode == .bm {
      let url = URL(string: "https://api.brandmeister.network/v2/talkgroup/")!
      let (bytes, response) = try await URLSession.shared.bytes(for: URLRequest(url: url, timeoutInterval: 12))
      guard response.url == url, (response as? HTTPURLResponse)?.statusCode == 200,
        response.expectedContentLength <= 1048576 else { throw URLError(.badServerResponse) }
      var data = Data()
      for try await byte in bytes {
        guard data.count < 1048576 else { throw URLError(.dataLengthExceedsMaximum) }
        data.append(byte)
      }
      return try groups(data)
    }
    let directory: FusionDirectory = mode == .ysf ? .shared : mode == .p25 ? .p25 : .nxdn
    let entries = try await directory.snapshot()
    return entries.keys.sorted { ($0.count, $0) < ($1.count, $1) }.map {
      Self(id: $0, name: mode == .ysf ? entries[$0]!.name : mode.label)
    }
  }
}

struct TuneBrowser: View {
  let mode: RadioNetwork
  let select: (String) -> Void
  @Environment(\.dismiss) private var dismiss
  @State private var query = ""
  @State private var rows: [TuneEntry] = []
  @State private var failed = false
  @State private var attempt = 0
  var body: some View {
    List {
      if mode == .bm && (query.isEmpty || "Private Parrot 9990".localizedCaseInsensitiveContains(query)) {
        Button("Private echo test · Parrot 9990") { select("9990"); dismiss() }
      }
      if failed {
        Button("Directory unavailable · Retry") { failed = false; attempt += 1 }
      } else if rows.isEmpty {
        ProgressView("Loading directory")
      } else {
        let matches = rows.filter { query.isEmpty || $0.id.contains(query) || $0.name.localizedCaseInsensitiveContains(query) }
        if matches.isEmpty { Text("No matching directory entries") }
        ForEach(matches) { row in
          Button { select(row.id); dismiss() } label: {
            HStack {
              Text(row.id).bold()
              Text(row.name).foregroundStyle(.primary)
            }
          }
        }
      }
    }.navigationTitle(mode.label).navigationBarTitleDisplayMode(.inline)
      .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "Number or name")
      .task(id: attempt) {
        do {
          #if targetEnvironment(simulator)
            if CommandLine.arguments.contains("-testTuneDirectory") {
              let sample = Dictionary(uniqueKeysWithValues: (91...101).map { (String($0), "Test group " + String($0)) })
              rows = try TuneEntry.groups(JSONEncoder().encode(sample))
              return
            }
          #endif
          rows = try await TuneEntry.load(mode)
        } catch { if !Task.isCancelled { failed = true } }
      }
  }
}
