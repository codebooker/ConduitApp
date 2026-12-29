import Security
import SwiftUI

extension IAXNode {
  private func item(_ call: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "Conduit.IAXDirect",
      kSecAttrAccount as String: call + "#" + number,
    ]
  }
  static func load(_ number: String, _ call: String) -> IAXNode {
    let empty = Self(number: number)
    var q = empty.item(call)
    q[kSecReturnData as String] = true
    var result: CFTypeRef?
    guard !call.isEmpty, SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess,
      let bytes = result as? Data, let record = try? JSONDecoder().decode(Self.self, from: bytes),
      record.number == number, record.valid
    else { return empty }
    return record
  }
  func save(_ call: String, onlyMissing: Bool = false) -> Bool {
    guard valid, !call.isEmpty, let bytes = try? JSONEncoder().encode(self) else { return false }
    let q = item(call)
    let values: [String: Any] = [
      kSecValueData as String: bytes,
      kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
    ]
    if onlyMissing {
      let status = SecItemAdd(q.merging(values) { _, v in v } as CFDictionary, nil)
      return status == errSecSuccess || status == errSecDuplicateItem
    }
    let status = SecItemUpdate(q as CFDictionary, values as CFDictionary)
    if status == errSecItemNotFound {
      return SecItemAdd(q.merging(values) { _, v in v } as CFDictionary, nil) == errSecSuccess
    }
    return status == errSecSuccess
  }
}
struct IAXSettings: View {
  @Environment(\.dismiss) var dismiss
  @ObservedObject var radio: Console
  @State private var node: IAXNode
  @State private var number = ""
  @State private var error = ""
  private let call: String
  init(_ radio: Console) {
    self.radio = radio
    call = radio.station.call
    _node = State(initialValue: radio.station.iax ?? IAXNode(number: ""))
  }
  var body: some View {
    NavigationStack {
      Form {
        if node.number.isEmpty {
          Section("Node login") {
            TextField("Node number", text: $number).keyboardType(.numberPad)
            Button("Continue") {
              node = IAXNode.load(number, call)
              error = ""
            }.disabled(number.wholeMatch(of: /[1-9][0-9]{0,6}/) == nil)
            Text("Save a login here, then select the node in Direct Tune or Favorites.").font(.footnote)
          }
        } else {
          Section("IAX Direct · " + node.number) {
            Button("Change node") {
              number = node.number
              node = IAXNode(number: "")
              error = ""
            }
            LabeledContent("Station", value: call)
            TextField("Server name, IPv4 or IPv6", text: $node.host).keyboardType(.URL)
            TextField("UDP port", text: $node.port).keyboardType(.numberPad)
            TextField("Username", text: $node.user)
            SecureField("Node password", text: $node.password)
            TextField("Extension", text: $node.ext)
            TextField("Context (optional)", text: $node.context)
          }.autocorrectionDisabled().textInputAutocapitalization(.never)
          Text(
            "Use the details supplied by this node’s operator. Enter the port separately, including for IPv6. Changing the server or username clears the password. Save stores this connection in Keychain. Voice is unencrypted."
          ).font(.footnote)
        }
        if !error.isEmpty { Text(error).foregroundStyle(.orange) }
      }.navigationTitle("IAX Direct").navigationBarTitleDisplayMode(.inline)
        .onChange(of: [node.number, node.host, node.port, node.user]) { old, new in
          if old.first == new.first { node.password = "" }
        }
        .toolbar {
          ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
          ToolbarItem(placement: .confirmationAction) {
            Button("Save") {
              guard radio.station.call == call, !node.number.isEmpty,
                !radio.pending, !radio.connected, !radio.held
              else { return }
              var node = self.node
              if node.host.hasPrefix("["), node.host.hasSuffix("]"),
                let parsed = IAXNode.splitEndpoint(node.host) { node.host = parsed.host }
              guard node.valid else {
                error = "Check server, port, username, password and extension."
                return
              }
              guard node.save(call) else {
                error = "Unable to save in Keychain."
                return
              }
              if radio.station.iax?.number == node.number { radio.station.iax = node }
              dismiss()
            }.disabled(node.number.isEmpty)
          }
        }
    }
  }
}
