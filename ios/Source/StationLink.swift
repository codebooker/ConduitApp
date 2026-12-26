import CryptoKit
import Foundation

extension UInt32 {
  var little: Bytes { withUnsafeBytes(of: littleEndian) { Array($0) } }
  var triple: Bytes {
    [
      UInt8(truncatingIfNeeded: self >> 16), UInt8(truncatingIfNeeded: self >> 8),
      UInt8(truncatingIfNeeded: self),
    ]
  }
}
extension Station {
  var ref: Bool { !dmr && reflector.hasPrefix("REF") }
  // DExtra carries raw DSVT. Normalize framing for the same module, caller,
  // sequence and end checks as DPlus. Some XRF bridges label the route XLX.
  func dextraFrame(_ raw: Bytes) -> Bytes? {
    guard xrf, (raw.count == 56 || raw.count == 27), raw.starts(with: "DSVT".bytes),
      raw[4] == (raw.count == 56 ? 16 : 32) else { return nil }
    var frame: Bytes = [UInt8(raw.count + 2), 128] + raw
    if raw.count == 56 {
      let alias = ("XLX" + String(reflector.dropFirst(3))).field(7) + module.bytes
      for start in [20, 28] where frame[start..<start+8].elementsEqual(alias) {
        frame.replaceSubrange(start..<start+8, with: reflector.field(7) + module.bytes)
      }
    }
    return frame
  }
  var terminal: Bytes { id.little + [0x21] + "Conduit iOS 0.8".bytes }
  var subscription: Bytes {
    individualDMR ? UInt32(5).little + id.little : UInt32(7).little + tg.little
  }
  var header: Bytes { [individualDMR ? 3 : 0, 0, 4] + tg.triple + id.triple + [0, 0, 0] }
  func proof(_ salt: Bytes) -> Bytes { Array(SHA256.hash(data: Data(salt + secret.bytes))) }
  var dplusLogin: Bytes {
    var packet = Bytes(repeating: 0, count: 28)
    packet[0] = 28
    packet[1] = 192
    packet[2] = 4
    packet.replaceSubrange(4..<4 + call.utf8.count, with: call.bytes)
    packet.replaceSubrange(20..<28, with: ("HS" + String(Int.random(in: 100000...999999))).bytes)
    return packet
  }
  func dplus(_ stream: UInt32, _ seq: UInt32, _ audio: Bytes = [], end: Bool = false) -> Bytes {
    var b = packet(stream, seq, audio, end: end)
    b[10] = 2
    b[11] = 1
    if end { b = Array(b.prefix(15)) + Bytes(repeating: 0, count: 9) + [85, 85, 85, 85, 200, 122] }
    return [UInt8(b.count + 2), 128] + b
  }
}

final class Terminal {
  var control: UInt32 = 0, voice: UInt32 = 0
  var caller: String?
  var stream: UInt16?
  private var handoff = RewindHandoff()
  private var echoUntil: TimeInterval = 0
  private var echoHasVoice = false
  func beginEcho() {
    echoHasVoice = false
    echoUntil = 0
    caller = nil
  }
  func awaitEcho() {
    echoHasVoice = false
    echoUntil = ProcessInfo.processInfo.systemUptime + 25
  }
  // Only parser-validated stream boundaries may affect delayed voice.
  enum Boundary { case header, restart, end }
  private(set) var boundary: Boundary?
  private var lastAudio = -Double.infinity
  private var rewindOpeningUntil = -Double.infinity
  func rewindOpening(_ now: TimeInterval) -> TimeInterval {
    caller == nil ? 0 : max(0, rewindOpeningUntil - now)
  }
  // A REWIND sender can restart its sequence at the next press. Once
  // the receive window closes, only a new header can identify the voice.
  func expireRewind(at now: TimeInterval) -> Bool {
    guard caller != nil, now - lastAudio >= RadioDeadline.rewindIdle else { return false }
    caller = nil
    boundary = nil
    handoff = RewindHandoff()
    lastAudio = -.infinity
    return true
  }
  func endEcho() {
    // An empty private call is not an echo. Require a fresh matching header
    // for further speech, without ever extending the original deadline.
    if echoHasVoice { echoUntil = 0 }
  }
  func frame(_ type: Int, _ data: Bytes = []) -> Bytes {
    let media = type >= 0x911
    let seq = media ? voice : control
    if media { voice &+= 1 } else { control &+= 1 }
    return RewindWire.frame(type, data, sequence: seq)
  }
  func receive(_ type: Int, _ n: UInt32, _ data: Bytes, _ s: Station) -> Bytes? {
    boundary = nil
    if s.parrot && ProcessInfo.processInfo.systemUptime >= echoUntil {
      caller = nil
      return nil
    }
    let now = ProcessInfo.processInfo.systemUptime
    if type == 0x911 {
      guard data.count >= 9 else { return nil }
      let active = caller != nil
      let old = caller
      caller = nil
      guard data[0] & 63 == (s.individualDMR ? 3 : 0),
        data[3...5].elementsEqual((s.individualDMR ? s.id : s.tg).triple)
      else {
        return nil
      }
      let src = data[6...8].reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
      guard src > 0, src != s.id, !s.individualDMR || src == s.tg else { return nil }
      if !s.parrot && !handoff.header(n, from: src, active: active, at: now) {
        caller = old
        return nil
      }
      boundary = .header
      caller = String(src)
      if old != caller { rewindOpeningUntil = now + RadioDeadline.rewindIdle }
      lastAudio = now
    } else if type == 0x912 {
      if data.isEmpty && handoff.priorTail(n, at: now) { return nil }
      if !data.isEmpty {
        guard data.count >= 9, data[0] & 63 == (s.individualDMR ? 3 : 0),
          data[3...5].elementsEqual((s.individualDMR ? s.id : s.tg).triple),
          let caller, let source = UInt32(caller), data[6...8].elementsEqual(source.triple)
        else { return nil }
      }
      boundary = .end
      caller = nil
    } else if type == 0x920, caller != nil, data.count == 27,
      ProcessInfo.processInfo.systemUptime - lastAudio < RadioDeadline.rewindIdle
    {
      guard !handoff.priorTail(n, at: now) else { return nil }
      if s.parrot { echoHasVoice = true } else { handoff.voice(n, at: now) }
      rewindOpeningUntil = -.infinity
      lastAudio = now
      return data
    }
    return nil
  }
  private var starOpeningUntil = -Double.infinity
  func starOpening(_ now: TimeInterval) -> TimeInterval {
    stream == nil ? 0 : max(0, starOpeningUntil - now)
  }
  func star(_ b: Bytes, _ s: Station, at now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Bytes? {
    boundary = nil
    guard [29, 32, 58].contains(b.count), Int(b[0]) == b.count, b[1] == 128,
      b[2..<6].elementsEqual("DSVT".bytes)
    else { return nil }
    let id = UInt16(b[14]) << 8 | UInt16(b[15])
    if b.count == 58 {
      guard b[6] == 16 else { return nil }
      let target = s.reflector.field(7) + s.module.bytes
      let call = String(decoding: b[44..<52], as: UTF8.self).trimmingCharacters(
        in: .whitespacesAndNewlines)
      guard b[20..<28].elementsEqual(target) || b[28..<36].elementsEqual(target),
        call != s.call, !call.isEmpty else {
        // A reflected local header or an empty caller on another stream
        // must not retire the station we are listening to.
        if stream == id {
          stream = nil
          caller = nil
        }
        return nil
      }
      // After a missing end the same caller can reuse the stream ID.
      // Only a fresh turn gets a new wait for the first voice packet.
      let expired = stream != nil && now - lastAudio >= RadioDeadline.dplusIdle
      boundary = expired ? .restart : .header
      if stream == nil || caller != call || expired {
        starOpeningUntil = now + RadioDeadline.dplusIdle
      }
      caller = call
      stream = id
      lastAudio = now
    } else if id == stream, b[6] == 32 {
      if b[16] & 64 != 0 || b.count == 32 {
        boundary = .end
        stream = nil
        caller = nil
        return nil
      }
      let n = UInt32(b[16] & 31)
      guard n <= 20, now - lastAudio < RadioDeadline.dplusIdle else {
        return nil
      }
      lastAudio = now
      starOpeningUntil = -.infinity
      return Array(b[17..<26])
    }
    return nil
  }
}
