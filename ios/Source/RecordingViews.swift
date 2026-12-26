import SwiftUI

private struct RecordingWarning: View {
  @ObservedObject var archive: Recordings
  var body: some View {
    if let issue = archive.saveIssue {
      VStack(alignment: .leading, spacing: 4) {
        Label(
          archive.capturing ? "Recording will pause after this call" : "Recording paused",
          systemImage: "exclamationmark.triangle"
        ).font(.subheadline.bold()).foregroundStyle(.orange)
        Text(issue).font(.footnote)
        Button("Resume recording") { archive.resumeSaving() }.buttonStyle(.bordered)
      }.frame(maxWidth: .infinity, alignment: .leading)
    }
  }
}

struct RecordingStatus: View {
  var warningOnly = false
  @ObservedObject var archive: Recordings
  @AppStorage("recordReceived") var record = false
  var body: some View {
    if warningOnly && record && archive.saveIssue != nil {
      RecordingWarning(archive: archive)
    } else if record && !warningOnly && archive.saveIssue == nil {
      Label(
        archive.capturing ? "REC" : "Auto REC",
        systemImage: archive.capturing ? "record.circle.fill" : "record.circle"
      )
      .accessibilityLabel(archive.capturing ? "Recording incoming call" : "Recording enabled")
      .font(.caption.bold()).foregroundStyle(archive.capturing ? .red : .secondary)
    }
  }
}

struct RecordingSettings: View {
  let ids: RadioDirectory
  let nx: RadioDirectory
  let book: Library
  @ObservedObject var archive: Recordings
  @ObservedObject var radio: Console
  @AppStorage("suggestReplies") var suggestReplies = false
  @AppStorage("contactBand") private var contactBand = "70CM"
  @AppStorage("recordReceived") var record = false
  @AppStorage("autoWords") var auto = false
  @AppStorage("monitorP25") var own = false
  @AppStorage("listenOnly") var listen = true
  var body: some View {
    Form {
      Section("Contacts") {
        Toggle("Suggest contacts after replies", isOn: $suggestReplies)
        Text("When you reply to a recent caller, Conduit can keep a draft on this phone. Drafts stay private until you save them.").font(.footnote)
        BandPicker(title: "Default radio band", band: $contactBand)
        Text("For internet contacts, 70 cm is a placeholder. Choose No RF band to leave it blank. This applies to new contacts.").font(.footnote)
      }
      Section {
        Toggle("Record incoming calls", isOn: $record).onChange(of: record) { _, value in
          archive.setEnabled(value)
        }
        if record { RecordingWarning(archive: archive) }
        NavigationLink("Saved recordings (\(archive.clips.count))") {
          RecordingList(ids: ids, nx: nx, book: book, archive: archive, radio: radio)
        }
      } header: {
        Text("On this device")
      } footer: {
        Text(
          "Includes muted and skipped calls. Record only when permitted. Recordings stay on this device until deleted. Long calls split every three minutes."
        )
      }
      Section {
        Toggle("Hear my other P25 radio", isOn: $own).disabled(
          !listen || radio.connected || radio.pending)
      } header: {
        Text("Listen-only tests")
      } footer: {
        Text(
          "Enable Listen only and disconnect before changing this. Your next P25 session can receive calls with your own radio ID and keeps PTT locked. Mute live audio on Home to avoid feedback."
        )
      }
      Section {
        if archive.installed {
          Label("Whisper English installed", systemImage: "checkmark.circle.fill").foregroundStyle(
            .mint)
          Toggle("Transcribe new recordings", isOn: $auto).disabled(!record)
        } else if archive.downloading {
          HStack {
            ProgressView()
            Text("Downloading and verifying…")
            Spacer()
            Button("Cancel") { archive.cancelDownload() }
          }
        } else {
          Button("Download Whisper English · 74 MiB") { archive.install() }
        }
      } header: {
        Text("Transcription")
      } footer: {
        Text(
          "Speech is processed on this device. Audio stays local. You can also transcribe a saved recording later. Check call signs against the audio."
        )
      }
      if !archive.message.isEmpty { Text(archive.message).foregroundStyle(.orange) }
    }.navigationTitle("Recording & transcripts").navigationBarTitleDisplayMode(.inline)
  }
}
struct RecordingList: View {
  let ids: RadioDirectory
  let nx: RadioDirectory
  let book: Library
  @ObservedObject var archive: Recordings
  @ObservedObject var radio: Console
  var query = ""
  @StateObject private var history = RadioDirectory()
  @StateObject private var roster = RadioDirectory()
  @AppStorage("recordingLookup") private var lookup = false
  @Environment(\.scenePhase) private var phase
  @State private var visible = Set<UUID>()
  @State private var deletion: ReceivedClip?
  @AppStorage("recordingClarity") private var clarity = false
  var body: some View {
    List {
      if !archive.message.isEmpty { Text(archive.message).foregroundStyle(.orange) }
      if archive.clips.isEmpty {
        ContentUnavailableView(
          "No recordings", systemImage: "waveform",
          description: Text("Enable recording in Settings → Logbook → Recording & transcripts."))
      }
      if !archive.clips.isEmpty {
        Section {
          Picker("Playback", selection: $clarity) {
            Text("Original").tag(false)
            Text("Speech clarity").tag(true)
          }.pickerStyle(.segmented)
            .onChange(of: clarity) { _, enabled in
              if let clip = archive.clips.first(where: { $0.id == archive.playing }) {
                archive.play(clip, active: radio.ready, route: radio.outputRoute, clarity: enabled)
              }
            }
          Toggle("Look up recorded callers", isOn: $lookup)
        } footer: {
          Text(
            "For visible recordings, sends missing DMR and P25 IDs to RadioID.net or downloads the NXDN list from Pi-Star. Audio and transcripts stay on this device."
          )
        }
      }
      let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
      let matches = archive.clips.filter { clip in
        if term.isEmpty { return true }
        let entry = clip.lookup.entry(ids: ids, nx: nx)
          ?? (lookup ? clip.lookup.entry(ids: history, nx: roster) : nil)
        let call = entry?.call ?? clip.caller
        return [call, clip.caller, book.names[call] ?? "", entry?.name ?? "", clip.destination,
                clip.text ?? ""].contains { $0.localizedStandardContains(term) }
      }
      if !archive.clips.isEmpty && matches.isEmpty { ContentUnavailableView.search(text: term) }
      ForEach(matches) { clip in
        VStack(alignment: .leading, spacing: 8) {
          RecordingTitle(
            clip: clip, ids: ids, nx: nx, history: history, roster: roster, book: book,
            lookup: lookup
          )
          .onAppear { visible.insert(clip.id) }
          .onDisappear { visible.remove(clip.id) }
          Text(
            clip.when.formatted(date: .abbreviated, time: .standard) + " · "
              + String(format: "%d:%02d", Int(clip.seconds) / 60, Int(clip.seconds) % 60)
          ).font(.caption.monospacedDigit())
          if let words = clip.text { Text(words).textSelection(.enabled) }
          HStack {
            let playing = archive.playing == clip.id
            Button {
              if playing {
                archive.stop()
              } else {
                archive.play(clip, active: radio.ready, route: radio.outputRoute, clarity: clarity)
              }
            } label: {
              Label(playing ? "Stop" : "Play", systemImage: playing ? "stop.fill" : "play.fill")
            }
            .disabled(radio.pending || radio.held || radio.paused || radio.playing)
            Spacer()
            if archive.busy.contains(clip.id) {
              ProgressView()
              Text("Transcribing…").font(.caption)
            } else if clip.text == nil && archive.installed {
              Button("Transcribe") { archive.transcribe(clip) }
            }
            if !archive.busy.contains(clip.id) {
              Button(role: .destructive) {
                deletion = clip
              } label: {
                Image(systemName: "trash").padding(.leading, 10)
              }.accessibilityLabel("Delete recording")
            }
          }.buttonStyle(.borderless).frame(minHeight: 36)
        }.padding(.vertical, 3)
      }
    }.navigationTitle("Recordings").navigationBarTitleDisplayMode(.inline)
      .task(id: lookup && phase == .active ? visible : []) {
        guard lookup else {
          await history.apply(.off)
          await roster.apply(.off)
          return
        }
        guard phase == .active else { return }
        let requests = archive.clips.filter { visible.contains($0.id) }.map(\.lookup)
        do {
          try await Task.sleep(for: .milliseconds(350))
          for request in requests {
            try Task.checkCancellation()
            guard request.entry(ids: ids, nx: nx) == nil,
              request.entry(ids: history, nx: roster) == nil
            else { continue }
            switch request {
            case .nx: await roster.apply(.roster)
            case .radio(let id):
              await history.update(id, enabled: true)
              try await Task.sleep(for: .seconds(1))
            case .none: break
            }
          }
        } catch { return }
      }
      .onDisappear { archive.stop() }
      .alert(
        "Delete recording and transcript?",
        isPresented: Binding(get: { deletion != nil }, set: { if !$0 { deletion = nil } }),
        presenting: deletion
      ) { item in
        Button("Delete", role: .destructive) { archive.remove(item) }
        Button("Cancel", role: .cancel) {}
      }
  }
}

extension ReceivedClip {
  var lookup: RecordingLookup { RecordingLookup(mode: LogCSV.mode(destination), caller: caller) }
}
private struct RecordingTitle: View {
  let clip: ReceivedClip
  @ObservedObject var ids: RadioDirectory
  @ObservedObject var nx: RadioDirectory
  @ObservedObject var history: RadioDirectory
  @ObservedObject var roster: RadioDirectory
  @ObservedObject var book: Library
  let lookup: Bool
  var body: some View {
    let entry =
      clip.lookup.entry(ids: ids, nx: nx)
      ?? (lookup ? clip.lookup.entry(ids: history, nx: roster) : nil)
    let call = entry?.call ?? clip.caller
    let name = book.names[call] ?? entry?.name ?? ""
    let label = name.isEmpty ? call : call + " · " + name
    ViewThatFits(in: .horizontal) {
      HStack {
        Text(label).bold().fixedSize()
        Spacer()
        Text(clip.destination).foregroundStyle(.secondary).fixedSize()
      }
      VStack(alignment: .leading, spacing: 2) {
        Text(label).bold()
        Text(clip.destination).foregroundStyle(.secondary)
      }
    }
  }
}

#if targetEnvironment(simulator)
  struct RecordingNamePreview: View {
    let book: Library
    @StateObject private var ids = RadioDirectory(fetch: { _, _ in
      DirectoryEntry(call: "N0ABC", name: "Sam")
    })
    @StateObject private var nx = RadioDirectory(roster: {
      ["123": DirectoryEntry(call: "N0XYZ", name: "Jamie")]
    })
    var body: some View {
      NavigationStack {
        List {
          ForEach(["TG 91", "P25 10200", "NXDN 31313", "IAX 12345", "REF001 C"], id: \.self) {
            destination in
            let caller =
              destination.hasPrefix("NXDN")
              ? "123" : (destination.hasPrefix("REF") || destination.hasPrefix("XRF")) ? "N0TEST" : "1234567"
            RecordingTitle(
              clip: ReceivedClip(
                id: UUID(), caller: caller, destination: destination, when: Date(), seconds: 10),
              ids: ids, nx: nx, history: ids, roster: nx, book: book, lookup: false)
          }
        }.navigationTitle("Recordings")
      }.task {
        await ids.update("1234567", enabled: true)
        await nx.apply(.roster)
      }
    }
  }
#endif
