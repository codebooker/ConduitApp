import AVFoundation
import SwiftUI
import VisionKit

struct DigiSettings: View {
  let call: String
  @ObservedObject var delivery: LogDelivery
  @State private var account: LogAccount?
  @State private var key = ""
  @State private var checking = false
  @State private var scanning = false
  @State private var forgetting = false
  @State private var note = ""
  var body: some View {
    Form {
      Section {
        Text("Use a personal DigiQSL token for " + call + ". Premium or Founder access is required.")
        Text("Save a card with your own picture on DigiQSL first. Card requests use your usual design and count toward your Quick send limit.")
      }
      Section {
        if let account {
          Toggle("Log to DigiQSL", isOn: Binding(get: { account.automatic }, set: {
            save(account, automatic: $0, cards: false)
          }))
          if account.automatic {
            Toggle("Automatically send a QSL card", isOn: Binding(get: { account.cards == true }, set: {
              save(account, automatic: true, cards: $0)
            }))
          }
          Picker("Default RS sent", selection: Binding(get: { account.voiceReport }, set: { value in
            var next = account
            next.sentReport = value
            save(next, automatic: account.automatic, cards: account.cards == true)
          })) {
            Text("Leave blank").tag("")
            ForEach(LogAccount.reports, id: \.self) { report in Text(report).tag(report) }
          }
          Text("Applies to new DigiQSL entries only. Use the voice report you give the other station. Edit existing entries on DigiQSL.")
            .font(.footnote)
          Text("Only new contacts you log are sent. Your selected band serves as a placeholder for internet contacts.")
          Button("Disconnect DigiQSL", role: .destructive) { forgetting = true }
            .confirmationDialog("Remove the token for " + call + "?", isPresented: $forgetting) {
              Button("Remove token", role: .destructive) {
                if LogVault.forget(.digi, call) { self.account = nil; note = "" }
                else { note = LogProblem.storage.rawValue }
              }
            }
        } else {
          SecureField("Paste API token", text: $key).textInputAutocapitalization(.never).autocorrectionDisabled()
          Button("Scan DigiQSL token") {
            Task {
              guard DataScannerViewController.isSupported,
                    await AVCaptureDevice.requestAccess(for: .video), DataScannerViewController.isAvailable
              else { note = "Camera unavailable. Paste your token."; return }
              scanning = true
            }
          }
          Text("On desktop, open Logbooks and choose Make mobile QR code.")
          Button(checking ? "Checking…" : "Check and save") {
            let value = key.trimmingCharacters(in: .whitespacesAndNewlines)
            checking = true
            Task {
              defer { checking = false }
              do {
                try await delivery.api.checkDigi(value, call: call)
                save(LogAccount(key: value), automatic: false, cards: false)
                key = ""
              } catch { note = "Check the token, membership and station call sign." }
            }
          }.disabled(key.isEmpty || call.isEmpty)
        }
      }.disabled(checking || delivery.running.contains(.digi))
      if !note.isEmpty { Text(note) }
      if let message = delivery.message[.digi], account != nil { Text(message) }
    }
    .navigationTitle("DigiQSL")
    .onAppear { account = LogVault.get(.digi, call) }
    .sheet(isPresented: $scanning) {
      NavigationStack {
        SetupScanner(scanned: { code in
          scanning = false
          let prefix = "CONDUIT-DIGIQSL1:"
          let value = String(code.dropFirst(prefix.count))
          key = ""
          if code.hasPrefix(prefix), LogService.digi.valid(value) { key = value; note = "Scanned. Check and save to connect." }
          else { note = "Use a Conduit DigiQSL code." }
        }, failed: { scanning = false; note = "Camera unavailable." })
        .toolbar { Button("Cancel") { scanning = false } }
      }
    }
  }
  func save(_ original: LogAccount, automatic: Bool, cards: Bool) {
    var next = original
    next.revision = UUID()
    next.automatic = automatic
    next.cards = automatic && cards
    if LogVault.store(next, .digi, call) { account = next; note = "" }
    else { note = LogProblem.storage.rawValue }
  }
}

struct DigiContactView: View {
  let row: Contact
  let call: String
  @ObservedObject var delivery: LogDelivery
  @ObservedObject var book: Library
  @State private var confirm = false
  @State private var selectedBand = ""
  private var needsBand: Bool { row.digiSendID == nil && row.needsDigiBand }
  private func submit(card: Bool) {
    guard let i = book.logs.firstIndex(where: { $0.id == row.id && $0.sameQSO(row) }),
          book.logs[i].digiSendID == nil else { return }
    if book.logs[i].needsDigiBand {
      book.logs[i].fillDigiBand(selectedBand)
      guard !book.logs[i].needsDigiBand else { return }
    }
    delivery.manualDigi(book.logs[i], book, card: card)
  }
  var body: some View {
    if let label = row.digiStatus { LabeledContent("DigiQSL", value: label) }
    if row.stationCall == call, LogVault.get(.digi, call) != nil {
      if needsBand {
        Picker("Band for this contact", selection: $selectedBand) {
          Text("Choose band").tag("")
          ForEach(LogBand.options.filter { !$0.isEmpty }, id: \.self) { band in
            Text(LogBand.label(band)).tag(band)
          }
        }
        Text("Your choice is saved to this contact when you submit. For internet contacts the band is a placeholder.")
          .font(.footnote)
      }
      Button(row.digiSendID == nil ? "DigiQSL options" : "Refresh card status") {
        if row.digiSendID == nil { confirm = true }
        else { delivery.manualDigi(row, book, card: false) }
      }
      .disabled((needsBand && selectedBand.isEmpty) || delivery.running.contains(.digi) || (row.digiQueue != nil && row.digiQueue == LogVault.get(.digi, call)?.revision))
      .confirmationDialog("Check uncertain uploads before retrying for " + row.call, isPresented: $confirm, titleVisibility: .visible) {
        Button("Log only") { submit(card: false) }
        Button("Log and request card") { submit(card: true) }
      }
      if row.digiSendID != nil, delivery.message[.digi] == "No card update yet" {
        Text("No card update yet. Check again later.").font(.footnote)
      }
    }
  }
}
