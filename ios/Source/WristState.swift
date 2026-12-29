import Foundation

struct WristState: Codable, Equatable {
  private static let processID = UUID()
  var session = processID
  var channel = ""
  var caller = ""
  var status = "Offline"
  var detail: String?
  var muted = false
  var action: String?
  var revision: UInt64 = 0
  // Older phones omit this field. Never infer a disabled preference from silence.
  var activityDisabled: Bool?
  var parrotReady: Bool?
  // Read-only handle for a completed echo. Never use as the current action.
  var replay: String?
  var packedEcho: Bool?
  var liveEcho: Bool?
  var earlyPlayback: Bool?
  var levelEcho: Bool?
  var levelReplay: Bool?
  // Keep local diagnostics out of the entire phone press, including
  // microphone preparation and the final queued audio.
  var pressInProgress: Bool {
    switch status {
    case "Preparing", "Mic ready", "Talking", "Finishing": return true
    default: return false
    }
  }
  var offlineHint: String {
    activityDisabled == true
      ? "On iPhone, turn on Live Activity in Settings → Live Activity."
      : "Connect to a channel in Conduit on your iPhone."
  }

  struct Request: Codable {
    var action: String?
    var mute: Bool?
    var issued = Date()
    func permitted(current: String?, muted: Bool, now: Date = Date()) -> Bool {
      guard let action, !action.isEmpty, current == action, let mute, mute != muted else {
        return false
      }
      return (-2...6).contains(now.timeIntervalSince(issued))
    }
  }
  func accepts(_ next: WristState, reply: Bool) -> Bool {
    if next.session != session { return reply }
    return next.revision >= revision
  }
  mutating func update(_ next: WristState) -> Bool {
    var value = next
    value.revision = revision
    guard value != self else { return false }
    value.revision = revision &+ 1
    self = value
    return true
  }
}

// One explicit, short private echo request. Immediate messaging only.
// Token changes on every press, route disruption and new connection.
struct WristParrot {
  static let prefix = Data("CWP9990".utf8)
  let action: String
  let date: Date
  let pcm: Data
  init(action: String, date: Date = Date(), pcm: Data) {
    self.action = action
    self.date = date
    self.pcm = pcm
  }
  var packet: Data {
    var result = Self.prefix + Data(action.utf8)
    var stamp = date.timeIntervalSince1970.bitPattern.littleEndian
    withUnsafeBytes(of: &stamp) { result.append(contentsOf: $0) }
    return result + pcm
  }
  init?(_ data: Data, now: Date = Date()) {
    let start = Self.prefix.count
    let offset = start + 44
    guard data.starts(with: Self.prefix), (44800...49600).contains(data.count - offset),
      (data.count - offset).isMultiple(of: 2),
      let token = String(data: data.dropFirst(start).prefix(36), encoding: .utf8),
      UUID(uuidString: token) != nil else { return nil }
    let bits = data.dropFirst(start + 36).prefix(8).reversed().reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
    let date = Date(timeIntervalSince1970: Double(bitPattern: bits))
    guard (-1...3).contains(now.timeIntervalSince(date)) else { return nil }
    self.init(action: token, date: date, pcm: Data(data.dropFirst(offset)))
  }
}

extension WristParrot {
  static func wave(_ pcm: Data) -> Data {
    var data = Data("RIFF".utf8)
    func append(_ value: UInt32) {
      var word = value.littleEndian
      withUnsafeBytes(of: &word) { data.append(contentsOf: $0) }
    }
    append(UInt32(36 + pcm.count))
    data.append(Data("WAVEfmt ".utf8))
    append(16)
    append(0x00010001)
    append(8000)
    append(16000)
    append(0x00100002)
    data.append(Data("data".utf8))
    append(UInt32(pcm.count))
    return data + pcm
  }
}

// Separate a one-time send from idempotent checks for its private echo.
// Distinct wire types keep legacy watches on the original single reply path.
enum WristEcho {
  static let submit = Data("CW2SEND".utf8)
  static let fetch = Data("CW2READ".utf8)
  static let pending = Data([1])
  static func submission(_ request: WristParrot) -> Data {
    submit + request.packet
  }
  static func query(_ action: String) -> Data { fetch + Data(action.utf8) }
  static func token(_ data: Data) -> String? {
    guard data.count == fetch.count + 36, data.starts(with: fetch),
      let value = String(data: data.dropFirst(fetch.count), encoding: .utf8),
      UUID(uuidString: value) != nil else { return nil }
    return value
  }
}

// Fetch small, individually retryable portions. No read or receipt packet can key the radio.
struct WristReturn {
  static let packed = Data("CW4READ".utf8)
  static func compressed(_ token: String) -> Data { packed + Data(token.utf8) + Data([0]) }
  static let prefix = Data("CW3READ".utf8)
  static let receipt = Data("CW3STAT".utf8)
  enum Status: UInt8 { case received, playing, finished, failed, inactive }
  static let width = 12800
  private(set) var pcm = Data()
  private var size: Int?
  var index: UInt8 { UInt8(pcm.count / Self.width) }
  static func request(_ token: String, _ index: UInt8) -> Data {
    prefix + Data(token.utf8) + Data([index])
  }
  static func report(_ token: String, _ status: Status) -> Data {
    receipt + Data(token.utf8) + Data([status.rawValue])
  }
  static func parse(_ packet: Data, prefix: Data) -> (String, UInt8)? {
    guard packet.count == prefix.count + 37, packet.starts(with: prefix),
      let token = String(data: packet.dropFirst(prefix.count).prefix(36), encoding: .utf8),
      UUID(uuidString: token) != nil, let code = packet.last else { return nil }
    return (token, code)
  }
  static func part(_ data: Data, _ index: UInt8) -> Data {
    if data == WristEcho.pending && index == 0 { return data }
    let start = Int(index) * width
    guard (320...57600).contains(data.count), data.count.isMultiple(of: 320),
      start < data.count else { return Data() }
    return Data([index, UInt8(data.count / 320)]) + data.dropFirst(start).prefix(width)
  }
  enum Result { case invalid, more, complete }
  mutating func append(_ packet: Data) -> Result {
    guard packet.count >= 2, packet.first == index else { return .invalid }
    let length = Int(packet[packet.startIndex + 1]) * 320
    guard length <= 57600, length > pcm.count, size == nil || size == length,
      packet.count == 2 + min(Self.width, length - pcm.count) else { return .invalid }
    size = length
    pcm.append(packet.dropFirst(2))
    return pcm.count == length ? .complete : .more
  }
}

// Five 600 ms slices, sent immediately and never retried. Only slice zero
// may start a private echo. An explicit stop carries no microphone samples.
struct WristSlice {
  static let prefix = Data("CW5LIVE".utf8)
  static let width = 9600
  static let stop: UInt8 = 255
  let action: String
  let index: UInt8
  let pcm: Data

  static func packet(_ action: String, _ index: UInt8, _ pcm: Data, at date: Date = Date()) -> Data {
    var time = date.timeIntervalSince1970.bitPattern.littleEndian
    return prefix + Data(action.utf8) + Data([index]) + withUnsafeBytes(of: &time) { Data($0) } + pcm
  }
  init?(_ packet: Data, now: Date = Date()) {
    let n = Self.prefix.count
    guard packet.starts(with: Self.prefix), packet.count >= n + 45,
      let token = String(data: packet.dropFirst(n).prefix(36), encoding: .utf8),
      UUID(uuidString: token) != nil else { return nil }
    let i = packet[packet.startIndex + n + 36]
    guard (i < 5 && packet.count == n + 45 + Self.width) ||
      (i == Self.stop && packet.count == n + 45) else { return nil }
    let bits = packet.dropFirst(n + 37).prefix(8).reversed().reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
    guard (-1...1.5).contains(now.timeIntervalSince1970 - Double(bitPattern: bits)) else { return nil }
    action = token
    index = i
    pcm = Data(packet.dropFirst(n + 45))
  }
}

// Read-only cursor measured in 20 ms blocks. Leave one block in reserve
// until the end marker so even an exact-size final reply signals completion.
struct WristPlayout {
  static let prefix = Data("CW6READ".utf8)
  private(set) var offset: UInt8 = 0
  private(set) var finished = false
  private var repaired = false
  func request(_ action: String) -> Data { Self.prefix + Data(action.utf8) + Data([offset]) }
  static func part(_ pcm: Data, packed: Data, offset: UInt8, final: Bool) -> Data {
    let start = Int(offset)
    guard start < 180, start == 0 || (start >= 39 && (start - 39) % 24 == 0),
          pcm.count <= 57600, pcm.count.isMultiple(of: 320) else { return Data() }
    let available = pcm.count / 320 - start
    guard available >= 0 else { return Data() }
    let limit = start == 0 ? 39 : 24
    if !final && available <= limit { return WristEcho.pending }
    guard available > 0 else { return Data() }
    let count = min(limit, available)
    let packedOK = packed.count * 320 == pcm.count * 9 && packed.count.isMultiple(of: 27)
    let width = packedOK ? 9 : 320
    let body = (packedOK ? packed : pcm).dropFirst(start * width).prefix(count * width)
    return Data([offset, UInt8(count), packedOK ? 1 : 0, final && count == available ? 1 : 0]) + body
  }
  mutating func accept(_ packet: Data) -> (packed: Bool, audio: Data)? {
    guard !finished, packet.count >= 4 else { return nil }
    let header = Array(packet.prefix(4))
    let count = Int(header[1])
    let compressed = header[2] == 1
    let last = header[3] == 1
    let limit = offset == 0 ? 39 : 24
    guard header[0] == offset, header[2] <= 1, header[3] <= 1,
      count > 0, count <= limit, last || count == limit,
      Int(offset) + count <= (last ? 180 : 179),
      !compressed || (!repaired && count.isMultiple(of: 3)),
      packet.count == 4 + count * (compressed ? 9 : 320) else { return nil }
    offset += header[1]
    finished = last
    repaired = !compressed
    return (compressed, Data(packet.dropFirst(4)))
  }
}
