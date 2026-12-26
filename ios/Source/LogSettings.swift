import AVFoundation
import SwiftUI
import VisionKit

struct LogSettings: View {
  let service: LogService
  let call: String
  @ObservedObject var delivery: LogDelivery
  @ObservedObject var library: Library
  @State private var account: LogAccount?
  @State private var key = ""
  @State private var books = [WRLBook]()
  @State private var checking = false
  @State private var note = ""
  @State private var scanning = false
  @State private var forgetting = false
  var body: some View {
    Form {
      Section {
        Text(
          service == .qrz
            ? "QRZ requires a subscription with Logbook API access. Internet contacts use the selected band as a placeholder. A blank band skips QRZ."
            : "Conduit checks this logbook before sending. Internet contacts use 70 cm and 440 MHz as placeholders. Sync imports matching Conduit entries for your call sign."
        )
        Text("Only newly logged contacts are sent. Recordings and transcripts stay on this phone.")
          .font(.footnote)
      }
      if call.isEmpty {
        Text("Set your call sign first.")
      } else if let a = account {
        Section(call) {
          if service == .wrl { Text(a.name) }
          Toggle(
            service == .qrz ? "Send on Log caller" : "Automatic sync",
            isOn: Binding(
              get: { a.automatic },
              set: { enabled in
                var changed = a
                changed.automatic = enabled
                changed.revision = UUID()
                persist(changed)
              }))
          if service == .wrl {
            Button("Sync now") { delivery.start(service, a, call, library) }
            Text(
              "Automatic sync also checks when you return to Conduit, at most once an hour when idle."
            ).font(.footnote)
          }
          Button("Forget login", role: .destructive) { forgetting = true }
        }.disabled(delivery.running.contains(service))
        if let status = delivery.message[service] { Text(status) }
      } else {
        Section(call) {
          SecureField(service == .qrz ? "Logbook API key" : "Live API key", text: $key)
            .textInputAutocapitalization(.never).autocorrectionDisabled().onChange(of: key) {
              _, _ in
              books = []
              note = ""
            }
          if service == .wrl {
            Button("Scan WRL key") {
              Task {
                guard DataScannerViewController.isSupported,
                  await AVCaptureDevice.requestAccess(for: .video),
                  DataScannerViewController.isAvailable
                else {
                  note = "Camera unavailable. Paste your live key."
                  return
                }
                scanning = true
              }
            }
          }
          if checking {
            ProgressView("Checking access…")
          } else {
            Button(service == .qrz ? "Check access and save" : "Check access") { check() }.disabled(
              key.isEmpty)
          }
        }.disabled(checking)
        if !books.isEmpty {
          Section("Choose a logbook") {
            ForEach(books) { b in
              Button(b.name) {
                persist(
                  LogAccount(
                    key: key.trimmingCharacters(in: .whitespacesAndNewlines), book: b.id,
                    name: b.name))
              }
            }
          }
        }
      }
      if !note.isEmpty { Text(note) }
    }.navigationTitle(service.title).navigationBarTitleDisplayMode(.inline)
      .onAppear { account = LogVault.get(service, call) }
      .confirmationDialog("Forget this login and stop automatic uploads?", isPresented: $forgetting)
    {
      Button("Forget login", role: .destructive) {
        if LogVault.forget(service, call) {
          account = nil
          note = ""
          delivery.message[service] = nil
        } else {
          note = LogProblem.storage.rawValue
        }
      }
    }
      .sheet(isPresented: $scanning) {
        NavigationStack {
          SetupScanner(
            scanned: { code in
              scanning = false
              let prefix = "CONDUIT-WRL1:"
              let value = String(code.dropFirst(prefix.count))
              if code.hasPrefix(prefix), LogService.wrl.valid(value) {
                key = value
              } else {
                note = "Invalid WRL code."
              }
            },
            failed: {
              scanning = false
              note = "Camera unavailable."
            }
          )
          .toolbar { Button("Cancel") { scanning = false } }
        }
      }
  }
  func check() {
    let value = key.trimmingCharacters(in: .whitespacesAndNewlines)
    checking = true
    note = ""
    books = []
    Task {
      defer { checking = false }
      do {
        if service == .qrz {
          try await delivery.api.qrz(value)
          persist(LogAccount(key: value))
        } else {
          books = try await delivery.api.books(value)
          if books.isEmpty { note = "No unlocked logbooks found." }
        }
      } catch { note = (error as? LogProblem ?? .response).rawValue }
    }
  }
  func persist(_ a: LogAccount) {
    guard LogVault.store(a, service, call) else {
      note = LogProblem.storage.rawValue
      return
    }
    account = a
    key = ""
    books = []
    note = ""
    delivery.message[service] = nil
    if service == .wrl && a.automatic { delivery.start(service, a, call, library) }
  }
}
