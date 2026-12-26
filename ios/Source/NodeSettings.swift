import Security
import SwiftUI

extension DedicatedNode {
  private static func query(_ call: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: "Conduit.AllStarLink.Node", kSecAttrAccount as String: call,
    ]
  }
  static func read(_ call: String) -> Self? {
    var q = query(call)
    q[kSecReturnData as String] = true
    var item: CFTypeRef?
    guard !call.isEmpty, SecItemCopyMatching(q as CFDictionary, &item) == errSecSuccess,
      let data = item as? Data, let value = try? JSONDecoder().decode(Self.self, from: data),
      value.valid
    else { return nil }
    return value
  }
  func save(_ call: String, onlyMissing: Bool = false) -> Bool {
    guard valid, !call.isEmpty, let data = try? JSONEncoder().encode(self) else { return false }
    let q = Self.query(call)
    let attrs = [
      kSecValueData as String: data as Any,
      kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as Any,
    ]
    let result = SecItemAdd(q.merging(attrs) { _, v in v } as CFDictionary, nil)
    if result == errSecDuplicateItem {
      return onlyMissing || SecItemUpdate(q as CFDictionary, attrs as CFDictionary) == errSecSuccess
    }
    return result == errSecSuccess
  }
  static func remove(_ call: String) -> Bool {
    SecItemDelete(query(call) as CFDictionary) == errSecSuccess
  }
}

struct NodeSettings: View {
  @Environment(\.dismiss) private var dismiss
  @ObservedObject var radio: Console
  @State private var number: String
  @State private var password = ""
  @State private var reserved = false
  @State private var confirm = false
  @State private var error = ""
  private let call: String, saved: Bool
  init(_ radio: Console) {
    self.radio = radio
    call = radio.station.call
    let current = DedicatedNode.read(call)
    _number = State(initialValue: current?.number ?? "")
    saved = current != nil
  }
  private func finish(_ ok: Bool) {
    password = ""
    if ok { dismiss() } else { error = "Unable to update Keychain. Unlock and try again." }
  }
  var body: some View {
    NavigationStack {
      Form {
        Section("Assigned to " + call) {
          TextField("Your node number", text: $number).keyboardType(.numberPad)
          SecureField("Node password", text: $password).autocorrectionDisabled()
            .textInputAutocapitalization(.never)
          Text(
            "Use the password from Node Settings. Connecting registers this device’s address with AllStarLink. Reusing a number that’s active elsewhere can disconnect that node. Voice is unencrypted."
          ).font(.footnote)
          Toggle("This node is reserved for this device", isOn: $reserved)
        }
        if !error.isEmpty { Text(error).foregroundStyle(.orange) }
        Button(saved ? "Replace node login" : "Save node login") {
          let item = DedicatedNode(number: number, password: password)
          guard item.valid else {
            error = "Enter your assigned four to seven digit node number and password."
            return
          }
          finish(item.save(call))
        }.disabled(!reserved || radio.station.call != call || radio.pending || radio.connected)
        if saved {
          Button("Forget node login", role: .destructive) { confirm = true }.confirmationDialog(
            "Remove node login?", isPresented: $confirm
          ) {
            Button("Remove", role: .destructive) { finish(DedicatedNode.remove(call)) }
          }
        }
      }.navigationTitle("AllStarLink · Node").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
    }
  }
}
