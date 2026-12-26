import Foundation

enum PreferredName {
  static func key(_ raw: String) -> String? {
    let call = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    guard call.wholeMatch(of: /[a-zA-Z0-9\/]{3,16}/) != nil, call.contains(where: \.isNumber),
      call.contains(where: \.isLetter)
    else { return nil }
    return call.uppercased()
  }
  static func clean(_ raw: String) -> String? {
    let name = raw.trimmingCharacters(in: .whitespaces).replacing(/\p{Zs}+/, with: " ")
    guard name.unicodeScalars.count <= 32,
      name.wholeMatch(of: /[\p{L}\p{N}][\p{L}\p{N}\p{M} ’'.-]*/) != nil
    else { return nil }
    return name
  }
  static func label(_ call: String, _ names: [String: String], fallback: String? = nil) -> String {
    guard let name = names[call] else { return fallback ?? call }
    return name + " · " + call
  }
  static func merged(_ local: [String: String], _ incoming: [String: String]) -> [String: String] {
    local.merging(incoming) { current, _ in current }
  }
}

#if os(iOS)
  import SwiftUI
  struct PersonalContacts: View {
    @ObservedObject var book: Library
    @State private var query = ""
    var body: some View {
      List {
        NavigationLink {
          NameEditor(book: book, initial: "")
        } label: {
          Label("Add preferred name", systemImage: "plus")
        }
        let matches = book.names.keys.filter { call in
          query.isEmpty || PreferredName.label(call, book.names).localizedStandardContains(query)
        }.sorted()
        if matches.isEmpty {
          Text(
            book.names.isEmpty
              ? "Save a name here or from a logbook entry. Only you see it." : "No matching names."
          ).foregroundStyle(.secondary)
        }
        ForEach(matches, id: \.self) { call in
          NavigationLink {
            NameEditor(book: book, initial: call)
          } label: {
            LabeledContent(call, value: book.names[call] ?? "")
          }
        }
      }.navigationTitle("Preferred names").navigationBarTitleDisplayMode(.inline)
        .searchable(text: $query, prompt: "Call sign or name")
    }
  }

  struct NameEditor: View {
    @ObservedObject var book: Library
    let initial: String
    @Environment(\.dismiss) private var dismiss
    @State private var typed = ""
    @State private var name = ""
    @State private var removing = false
    private var key: String? { PreferredName.key(initial.isEmpty ? typed : initial) }
    var body: some View {
      Form {
        Section {
          if initial.isEmpty {
            TextField("Call sign", text: $typed).textInputAutocapitalization(.characters)
              .autocorrectionDisabled()
          } else {
            LabeledContent("Call sign", value: initial)
          }
          TextField("Preferred name", text: $name).textInputAutocapitalization(.words)
            .autocorrectionDisabled()
          if let key, let existing = book.names[key], initial.isEmpty {
            LabeledContent("Current name", value: existing)
          }
        } footer: {
          Text(
            "Use up to 32 characters. This changes the display name on this device across all modes. Your log and exports keep the call sign."
          )
        }
        Button("Save name") {
          guard let key, let value = PreferredName.clean(name) else { return }
          book.names[key] = value
          dismiss()
        }.disabled(key == nil || PreferredName.clean(name) == nil)
        if !initial.isEmpty, book.names[initial] != nil {
          Button("Remove preferred name", role: .destructive) { removing = true }
            .confirmationDialog(
              "Remove preferred name for \(initial)?", isPresented: $removing,
              titleVisibility: .visible
            ) {
              Button("Remove name", role: .destructive) {
                book.names.removeValue(forKey: initial)
                dismiss()
              }
            }
        }
      }.navigationTitle("Preferred name").navigationBarTitleDisplayMode(.inline)
        .onAppear { name = book.names[initial] ?? "" }
    }
  }
#endif
