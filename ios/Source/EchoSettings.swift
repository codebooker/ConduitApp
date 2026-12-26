import Security
import SwiftUI

enum EchoLogin {
  private static func item(_ call: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: "Conduit.EchoLink",
      kSecAttrAccount as String: call,
    ]
  }
  static func read(_ call: String) -> EchoAccount? {
    var q = item(call)
    q[kSecReturnData as String] = true
    var result: CFTypeRef?
    guard SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess,
      let bytes = result as? Data
    else { return nil }
    return decode(bytes)
  }
  static func decode(_ bytes: Data) -> EchoAccount? {
    if bytes.first == 0 {
      guard let a = try? JSONDecoder().decode(EchoAccount.self, from: bytes.dropFirst()), a.valid
      else { return nil }
      return a
    }
    guard let legacy = String(data: bytes, encoding: .utf8), EchoAccount.printable(legacy, 128)
    else { return nil }
    return EchoAccount(password: legacy)
  }
  static func save(_ call: String, _ secret: String, missingOnly: Bool = false) -> Bool {
    return save(call, EchoAccount(password: secret), missingOnly: missingOnly)
  }
  static func save(_ call: String, _ account: EchoAccount, missingOnly: Bool = false) -> Bool {
    guard !call.isEmpty, account.valid, let data = try? JSONEncoder().encode(account) else {
      return false
    }
    let q = item(call)
    let values: [String: Any] = [
      kSecValueData as String: Data([0]) + data,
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
struct EchoSettings: View {
  @Environment(\.dismiss) var dismiss
  @ObservedObject var radio: Console
  @State private var password = ""
  @State private var error = ""
  @State private var confirm = false
  @State private var route: EchoAccount.Route
  @State private var host: String
  @State private var port: String
  @State private var token = ""
  @State private var trust = false
  let call: String, saved: Bool
  private var account: EchoAccount? {
    let existing = EchoLogin.read(call)
    let secret = password.isEmpty ? existing?.password ?? "" : password
    if route == .direct { return EchoAccount(password: secret) }
    guard let number = UInt16(port), trust else { return nil }
    let address = host.trimmingCharacters(in: .whitespacesAndNewlines)
    let unchanged = existing?.host == address && existing?.port == number
    let key = token.isEmpty && unchanged ? existing?.token ?? "" : token
    return EchoAccount(password: secret, route: route, host: address, port: number, token: key)
  }
  init(_ radio: Console) {
    self.radio = radio
    call = radio.station.call
    let existing = EchoLogin.read(radio.station.call)
    saved = existing != nil
    _route = State(initialValue: existing?.route ?? .direct)
    _host = State(initialValue: existing?.host ?? "")
    _port = State(initialValue: String(existing?.port ?? 8100))
  }
  func finish(_ ok: Bool) {
    password = ""
    if ok { dismiss() } else { error = "Keychain unavailable. Unlock your device and try again." }
  }
  var body: some View {
    NavigationStack {
      Form {
        Section("Station login") {
          LabeledContent("Station", value: call)
          SecureField(saved ? "Keep saved password" : "EchoLink password", text: $password)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
          Text(
            "Use a validated EchoLink account and a unique password. Conduit saves it in Keychain. When you connect, the legacy EchoLink directory receives your password without encryption. Voice is also unencrypted. Use a trusted network."
          ).font(.footnote)
        }
        Section("Connection") {
          Picker("Route", selection: $route) {
            ForEach(EchoAccount.Route.allCases, id: \.self) { r in Text(r.rawValue).tag(r) }
          }
          if route == .direct {
            Text("Uses UDP ports 5198 and 5199. Saving Direct removes any saved proxy credentials.")
              .font(.footnote)
          } else {
            Text(
              route == .auto
                ? "Try Direct first. If there’s no answer, sign out and try your proxy once."
                : "Use your proxy for the directory and every call."
            ).font(.footnote)
            TextField("Proxy hostname or IP", text: $host).textInputAutocapitalization(.never)
              .autocorrectionDisabled().keyboardType(.URL).onChange(of: host) { _, _ in
                trust = false
              }
            TextField("Port", text: $port).keyboardType(.numberPad).onChange(of: port) { _, _ in
              trust = false
            }
            SecureField("Proxy password", text: $token).textInputAutocapitalization(.never)
              .autocorrectionDisabled()
            Text(
              "The proxy can read your station password and hear your calls. Only use a proxy you trust."
            ).foregroundStyle(.orange).font(.footnote)
            Toggle("I trust this proxy", isOn: $trust)
          }
        }
        if !error.isEmpty { Text(error).foregroundStyle(.orange) }
        Button(saved ? "Save changes" : "Save login") {
          if let account { finish(EchoLogin.save(call, account)) }
        }
        .disabled(
          account?.valid != true || radio.station.call != call || radio.connected || radio.pending)
        if saved {
          Button("Forget login", role: .destructive) { confirm = true }.confirmationDialog(
            "Remove this EchoLink login?", isPresented: $confirm
          ) { Button("Remove login", role: .destructive) { finish(EchoLogin.remove(call)) } }
        }
      }.navigationTitle("EchoLink").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
    }
  }
}
