import AVFoundation
import CryptoKit
import SwiftUI

struct ReceivedClip: Codable, Identifiable {
  let id: UUID
  let caller: String
  let destination: String
  let when: Date
  let seconds: Double
  var text: String?
  var pcm: URL { RecordingFiles.root.appendingPathComponent(id.uuidString + ".pcm") }
  var info: URL { pcm.deletingPathExtension().appendingPathExtension("json") }
  func save() throws { try JSONEncoder().encode(self).write(to: info, options: .atomic) }
}

enum RecordingFiles {
  static let root = URL.applicationSupportDirectory.appendingPathComponent(
    "Received", isDirectory: true)
  static let model = root.appendingPathComponent("tiny.en.bin")
  static let size = 77_704_715
  static let digest = "921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f"
  static func prepare() throws {
    var folder = root
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    var flags = URLResourceValues()
    flags.isExcludedFromBackup = true
    try folder.setResourceValues(flags)
  }
  static func load() -> [ReceivedClip] {
    guard
      let files = try? FileManager.default.contentsOfDirectory(
        at: root, includingPropertiesForKeys: nil)
    else { return [] }
    return files.filter { $0.pathExtension == "json" }.compactMap { file -> ReceivedClip? in
      guard let data = try? Data(contentsOf: file),
        let clip = try? JSONDecoder().decode(ReceivedClip.self, from: data),
        FileManager.default.fileExists(atPath: clip.pcm.path)
      else { return nil }
      return clip
    }.sorted { $0.when > $1.when }
  }
  static func verified(_ file: URL) -> Bool {
    guard (try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize) == size,
      let data = try? Data(contentsOf: file, options: .mappedIfSafe)
    else { return false }
    return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined() == digest
  }
  static func download() async throws {
    let url = URL(
      string:
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin?download=true")!
    let (file, r) = try await URLSession.shared.download(from: url)
    defer { try? FileManager.default.removeItem(at: file) }
    guard (r as? HTTPURLResponse)?.statusCode == 200, r.url?.scheme == "https", verified(file)
    else { throw URLError(.cannotDecodeContentData) }
    try Task.checkCancellation()
    try prepare()
    if FileManager.default.fileExists(atPath: model.path) {
      try FileManager.default.removeItem(at: model)
    }
    try FileManager.default.moveItem(at: file, to: model)
  }
  static func wave(_ data: Data) -> Data {
    var wav = Data("RIFF".utf8)
    func number<T: FixedWidthInteger>(_ n: T) {
      withUnsafeBytes(of: n.littleEndian) { wav.append(contentsOf: $0) }
    }
    number(UInt32(36 + data.count))
    wav.append(Data("WAVEfmt ".utf8))
    number(UInt32(16))
    number(UInt16(1))
    number(UInt16(1))
    number(UInt32(8000))
    number(UInt32(16000))
    number(UInt16(2))
    number(UInt16(16))
    wav.append(Data("data".utf8))
    number(UInt32(data.count))
    wav.append(data)
    return wav
  }
}

final class Recordings: NSObject, ObservableObject, AVAudioPlayerDelegate {
  @Published private(set) var clips = [ReceivedClip]()
  @Published private(set) var playing: UUID?
  @Published private(set) var busy = Set<UUID>()
  @Published private(set) var installed = false
  @Published private(set) var downloading = false
  @Published var message = ""
  @Published private(set) var capturing = false
  private var installTask: Task<Void, Never>?
  private var playback: AVAudioPlayer?
  private var playbackOutput: String?
  func checkOutput(reset: Bool) {
    guard let playbackOutput else { return }
    let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
    if reset || outputs.count != 1 || outputs.first?.uid != playbackOutput {
      stop()
      message = "Audio route changed. Check the output before replaying."
    }
  }
  private var ownsSession = false
  private let disk = DispatchQueue(label: "Conduit.RecordingIO", qos: .utility)
  private let worker = DispatchQueue(label: "Conduit.Whisper", qos: .utility)
  private var pcm = Data()
  // Capture continues when live playback is muted or skipped, so it must
  // never depend on the speaker's history, leveler or volume.
  private var radioRepair = RadioPlayback()
  private var start = Date()
  private var caller = "", target = ""
  private var timer: Timer?
  private var requested = false
  private(set) var pendingWrites = 0
  @Published private(set) var saveIssue: String?
  // Keep the current clip intact if an earlier write fails mid-call.
  var enabled: Bool { requested && (saveIssue == nil || capturing) }
  #if targetEnvironment(simulator)
    var failNextSave = false
    var failNextTranscript = false
    private(set) var failedClip: ReceivedClip?
  #endif
  override init() {
    super.init()
    requested = UserDefaults.standard.bool(forKey: "recordReceived")
    disk.async {
      let rows = RecordingFiles.load()
      DispatchQueue.main.async { self.clips = rows }
      let ready = RecordingFiles.verified(RecordingFiles.model)
      DispatchQueue.main.async { self.installed = ready }
    }
  }
  func setEnabled(_ on: Bool) {
    requested = on
    if !on { finish() }
    if on { resumeSaving() }
  }
  func resumeSaving() {
    guard requested, saveIssue != nil else { return }
    guard pendingWrites < 4 else {
      saveIssue = "Still saving earlier calls. Try again shortly."
      return
    }
    saveIssue = nil
  }
  private var quietAt = -Double.infinity
  private var scheduledAt = -Double.infinity
  #if targetEnvironment(simulator)
    private(set) var timerUpdates = 0
  #endif

  enum CaptureSource {
    case decoded
    case radio(missing: Bool, multiBlock: Bool)
  }

  // Share the timestamp and station metadata across a decoded packet.
  // Split only at a codec frame boundary, even inside a multi-frame burst.
  func capture(
    _ frames: [[Int16]], _ identity: String, _ destination: String,
    source: CaptureSource = .decoded, quietInterval: TimeInterval = 0.8
  ) {
    guard enabled, !frames.isEmpty else { return }
    let now = ProcessInfo.processInfo.systemUptime
    if caller != identity || target != destination || now >= quietAt { finish() }
    for samples in frames where !samples.isEmpty {
      if case .radio = source, samples.count != 160 { continue }
      if pcm.count >= 180 * 16000 { finish() }
      if pcm.isEmpty {
        guard enabled else { return }
        // Reserve a slot before accepting any samples. Four three-minute
        // clips at 8 kHz mono use about 11 MiB, even with a stalled disk.
        guard pendingWrites < 4 else {
          saveIssue = "Earlier calls are still saving. This call wasn’t recorded."
          return
        }
        caller = identity
        target = destination
        start = Date()
        capturing = true
      }
      let block: [Int16]
      switch source {
      case .decoded:
        block = samples
      case let .radio(missing, multiBlock):
        block = radioRepair.render(samples, missing: missing, multiBlock: multiBlock)
      }
      block.withUnsafeBytes { pcm.append(contentsOf: $0) }
    }
    guard !pcm.isEmpty else { return }
    quietAt = now + quietInterval
    // Let the timer stand through most packets. Move it shortly before
    // it would fire so sustained audio doesn't add periodic wakeups.
    if timer == nil || scheduledAt - now <= 0.2 { scheduleFinish(now) }
  }

  private func scheduleFinish(_ now: TimeInterval) {
    scheduledAt = quietAt
    #if targetEnvironment(simulator)
      timerUpdates += 1
    #endif
    let delay = max(0.001, quietAt - now)
    if let timer, timer.isValid {
      timer.fireDate = Date(timeIntervalSinceNow: delay)
      return
    }
    timer = RadioDeadline.after(delay) { [weak self] in
      guard let self else { return }
      self.timer = nil
      let now = ProcessInfo.processInfo.systemUptime
      if now < self.quietAt { self.scheduleFinish(now) } else { self.finish() }
    }
  }
  func finish() {
    timer?.invalidate()
    timer = nil
    guard !pcm.isEmpty else { return }
    let bytes = pcm
    radioRepair = RadioPlayback()
    pcm = Data()
    capturing = false
    let item = ReceivedClip(
      id: UUID(), caller: caller, destination: target, when: start,
      seconds: Double(bytes.count) / 16000)
    let automatic = installed && UserDefaults.standard.bool(forKey: "autoWords")
    pendingWrites += 1
    #if targetEnvironment(simulator)
      let fail = failNextSave
      failNextSave = false
    #endif
    disk.async {
      do {
        try RecordingFiles.prepare()
        try bytes.write(to: item.pcm, options: .atomic)
        #if targetEnvironment(simulator)
          if fail { throw CocoaError(.fileWriteOutOfSpace) }
        #endif
        try item.save()
        DispatchQueue.main.async {
          self.pendingWrites -= 1
          self.clips.insert(item, at: 0)
          if automatic { self.transcribe(item) }
        }
      } catch {
        try? FileManager.default.removeItem(at: item.pcm)
        DispatchQueue.main.async {
          self.pendingWrites -= 1
          #if targetEnvironment(simulator)
            self.failedClip = item
          #endif
          self.saveIssue = "A recording couldn’t be saved. Check device storage."
        }
      }
    }
  }
  func install() {
    guard !downloading, !installed else { return }
    downloading = true
    message = ""
    installTask = Task { @MainActor in
      defer {
        downloading = false
        installTask = nil
      }
      do {
        try await RecordingFiles.download()
        installed = true
      } catch {
        if !Task.isCancelled {
          message =
            "Couldn’t verify the download. Check your connection and storage, then try again."
        }
      }
    }
  }
  func cancelDownload() { installTask?.cancel() }
  func transcribe(_ item: ReceivedClip) {
    guard installed, !busy.contains(item.id), clips.contains(where: { $0.id == item.id }) else {
      return
    }
    guard item.seconds >= 0.25 else {
      message = "Recording too short for transcription."
      return
    }
    busy.insert(item.id)
    message = ""
    #if targetEnvironment(simulator)
      let fail = failNextTranscript
      failNextTranscript = false
    #endif
    worker.async {
      let result = conduit_words(RecordingFiles.model.path, item.pcm.path)
      let text =
        result.map { String(cString: $0).trimmingCharacters(in: .whitespacesAndNewlines) } ?? ""
      free(result)
      // Keep the clip busy until the atomic metadata write finishes.
      // A failed write leaves Transcribe available for another attempt.
      var updated = item
      updated.text = text
      let saved: Bool
      do {
        #if targetEnvironment(simulator)
          if fail { throw CocoaError(.fileWriteOutOfSpace) }
        #endif
        if !text.isEmpty { try updated.save() }
        saved = !text.isEmpty
      } catch { saved = false }
      DispatchQueue.main.async {
        self.busy.remove(item.id)
        guard let i = self.clips.firstIndex(where: { $0.id == item.id }) else { return }
        guard saved else {
          self.message =
            text.isEmpty
            ? "No transcript returned. Tap Transcribe to retry."
            : "Couldn’t save the transcript. Check storage and tap Transcribe to retry."
          return
        }
        self.clips[i].text = text
      }
    }
  }
  func remove(_ item: ReceivedClip) {
    guard !busy.contains(item.id) else { return }
    if playing == item.id { stop() }
    do {
      try FileManager.default.removeItem(at: item.pcm)
      clips.removeAll { $0.id == item.id }
      try? FileManager.default.removeItem(at: item.info)
    } catch { message = "Couldn’t delete this recording." }
  }
  func stop() {
    playback?.stop()
    playback = nil
    playbackOutput = nil
    playing = nil
    if ownsSession {
      try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }
    ownsSession = false
  }
  func play(_ item: ReceivedClip, active: Bool, route: AudioRoute, clarity: Bool = false) {
    stop()
    message = ""
    do {
      if !active {
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playback)
        try session.setActive(true)
        ownsSession = true
      }
      var data = try Data(contentsOf: item.pcm)
      guard !data.isEmpty, data.count % 2 == 0, data.count <= 16000 * 181 else {
        throw CocoaError(.fileReadCorruptFile)
      }
      if clarity {
        data.withUnsafeMutableBytes { bytes in
          replay_clarity(bytes.bindMemory(to: Int16.self).baseAddress, Int32(bytes.count / 2))
        }
      }
      let player = try AVAudioPlayer(data: RecordingFiles.wave(data))
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-recordCheck") { player.volume = 0 }
      #endif
      let current = AVAudioSession.sharedInstance().currentRoute
      guard route.accepts(current, uid: nil), let output = current.outputs.first else {
        stop()
        message = route.unavailable
        return
      }
      playbackOutput = output.uid
      playback = player
      player.delegate = self
      guard player.play() else { throw CocoaError(.fileReadUnknown) }
      playing = item.id
    } catch {
      stop()
      message = "Unable to play the recording."
    }
  }
  func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
    if player === playback { stop() }
  }
}
