import Security
import SwiftUI

enum ASLLogin {
  private static func item(_ call: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: "Conduit.AllStarLink",
      kSecAttrAccount as String: call,
    ]
  }
  static func read(_ call: String) -> String? {
    var q = item(call)
    q[kSecReturnData as String] = true
    var result: CFTypeRef?
    guard SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess,
      let bytes = result as? Data
    else { return nil }
    return String(data: bytes, encoding: .utf8)
  }
  static func save(_ call: String, _ secret: String, missingOnly: Bool = false) -> Bool {
    guard !call.isEmpty, (1...64).contains(secret.unicodeScalars.count) else { return false }
    let q = item(call)
    let values: [String: Any] = [
      kSecValueData as String: Data(secret.utf8),
      kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
    ]
    let status = SecItemAdd(q.merging(values) { _, v in v } as CFDictionary, nil)
    if status == errSecDuplicateItem {
      return missingOnly
        || SecItemUpdate(q as CFDictionary, values as CFDictionary) == errSecSuccess
    }
    return status == errSecSuccess
  }
  static func remove(_ call: String) -> Bool {
    SecItemDelete(item(call) as CFDictionary) == errSecSuccess
  }
}
struct ASLSettings: View {
  @Environment(\.dismiss) var dismiss
  @ObservedObject var radio: Console
  @State private var password = ""
  @State private var error = ""
  @State private var confirm = false
  let call: String, saved: Bool
  init(_ radio: Console) {
    self.radio = radio
    call = radio.station.call
    saved = ASLLogin.read(radio.station.call) != nil
  }
  func finish(_ ok: Bool) {
    password = ""
    if ok { dismiss() } else { error = "Keychain unavailable. Unlock your device and try again." }
  }
  var body: some View {
    NavigationStack {
      Form {
        Section("Web Transceiver · AppAuth") {
          LabeledContent("Portal account", value: call)
          SecureField("Portal password", text: $password).textInputAutocapitalization(.never)
            .autocorrectionDisabled()
          Text(
            "Use your validated AllStarLink account. Conduit stores your password in Keychain and sends it to AllStarLink for a one-time token. The node receives the token and your call sign. Voice is unencrypted."
          ).font(.footnote)
        }
        if !error.isEmpty { Text(error).foregroundStyle(.orange) }
        Button(saved ? "Replace login" : "Save login") { finish(ASLLogin.save(call, password)) }
          .disabled(
            !(1...64).contains(password.unicodeScalars.count) || radio.station.call != call
              || radio.connected || radio.pending)
        if saved {
          Button("Forget login", role: .destructive) { confirm = true }.confirmationDialog(
            "Remove this portal login?", isPresented: $confirm
          ) { Button("Remove login", role: .destructive) { finish(ASLLogin.remove(call)) } }
        }
      }.navigationTitle("AllStarLink").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
    }
  }
}
