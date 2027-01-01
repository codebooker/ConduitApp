import CryptoKit
import Foundation

typealias Bytes = [UInt8]

extension String {
  var bytes: Bytes { Array(utf8) }
  func field(_ n: Int) -> Bytes { Array((bytes + Bytes(repeating: 32, count: n)).prefix(n)) }
}

struct Station {
  var dmr = false, call = "", dmrHost = "", starHost = "", reflector = "", module = "A"
  var profile: DMRProfile?
  var echoTarget: String?
  var linearVoice: Bool { usesIAX || echoTarget != nil }
  var registered = false
  var aslID: String?
  var usesIAX: Bool { aslID != nil || iax != nil }
  var iax: IAXNode?
  var m17Code: String?
  var m17: Bool { m17Code != nil }
  var m17Echo: Bool { m17Code == "M17-M17 A#PARROT" }
  var nxdnID = ""
  var nxdnGroup: String?
  var nxdn: Bool { nxdnGroup != nil }
  var nxRadio: NXDN {
    NXDN(call: call, source: NXDN.number(nxdnID), group: UInt16(nxdnGroup ?? "") ?? 0)
  }
  var p25ID: String?
  var p25: Bool { p25ID != nil }
  var p25Radio: P25 { P25(source: id, group: UInt32(p25ID ?? "") ?? 0) }
  var fusionID: String?
  var fusion: Bool { fusionID != nil }
  var framesPerPacket: Int { nxdn ? 4 : m17 ? 2 : fusion ? 5 : dmr ? 3 : 1 }
  var halfRate: Bool { dmr || fusion || nxdn }
  var xrf: Bool { !dmr && !linearVoice && !m17 && !p25 && !fusion && !nxdn && reflector.hasPrefix("XRF") }
  var host: String {
    get {
      #if targetEnvironment(simulator)
        // Validate the pinned TGIF profile but keep the call-interruption test local.
        if profile?.network == .tgif && CommandLine.arguments.contains("-sceneTGIF") { return "127.0.0.1" }
      #endif
      return iax?.host ?? profile?.server ?? (dmr ? dmrHost : starHost)
    }
    set { if dmr { dmrHost = newValue } else { starHost = newValue } }
  }
  var radioID = "", group = "", secret = ""
  var id: UInt32 { UInt32(radioID) ?? 0 }
  var directDMR: Bool { dmr && group.hasPrefix("Direct ") }
  var tg: UInt32 { UInt32(directDMR ? String(group.dropFirst(7)) : group) ?? 0 }
  var individualDMR: Bool { directDMR || parrot }
  var endpoint: UInt32 { profile.map { id &* 100 &+ (UInt32($0.suffix) ?? 0) } ?? id }
  var address: Bytes { withUnsafeBytes(of: endpoint.bigEndian) { Array($0) } }
  var echoTest: Bool { parrot || m17Echo }
  var parrot: Bool { dmr && profile == nil && tg == 9990 }
  var destination: String {
    if let echoTarget { return "EchoLink " + echoTarget }
    if let aslID { return (registered ? "NODE " : "ASL ") + aslID }
    if let iax { return "IAX " + iax.number }
    if let m17Code { return m17Echo ? "M17 Parrot" : m17Code }
    if let nxdnGroup { return "NXDN " + nxdnGroup }
    if let p25ID { return "P25 " + p25ID }
    if let fusionID { return "YSF " + fusionID }
    if directDMR { return group }
    return parrot
      ? "Private Parrot 9990"
      : dmr
        ? (profile.map { $0.network.label + " " } ?? "") + "TG " + group : reflector + " " + module
  }
  var valid: Bool {
    if directDMR {
      guard profile == nil, !linearVoice, !m17, !fusion, !nxdn, !p25,
        Favorite.parse(group, network: .bmDirect)?.code == group, tg != id
      else { return false }
    }
    if let nxdnGroup {
      return !dmr && !p25 && !fusion && !m17 && !linearVoice && profile == nil
        && nxRadio.group > 0 && String(nxRadio.group) == nxdnGroup
        && (nxdnID.isEmpty || nxRadio.source > 0)
        && call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil && call.contains(where: { $0.isNumber })
        && call.contains(where: { $0.isLetter })
    }
    if let echoTarget {
      return !dmr && iax == nil && aslID == nil && profile == nil && !m17 && !p25 && !fusion
        && Favorite.parse(echoTarget, network: .echo) != nil && EchoControl.station(call) == call
        && !call.hasPrefix("*") && EchoLogin.read(call) != nil
    }
    if let aslID {
      return !dmr && iax == nil && profile == nil && !p25 && !fusion && !m17
        && aslID.wholeMatch(of: /[1-9][0-9]{3,6}/) != nil
        && call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil && call.contains(where: { $0.isLetter })
        && call.contains(where: { $0.isNumber })
        && (registered
          ? (DedicatedNode.read(call).map { $0.number != aslID } ?? false)
          : ASLLogin.read(call) != nil)
    }
    if let iax {
      return !dmr && profile == nil && !p25 && !fusion && !m17 && iax.valid
        && call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil && call.contains(where: { $0.isLetter })
        && call.contains(where: { $0.isNumber })
    }
    if let m17Code {
      return !dmr && profile == nil && !p25 && !fusion
        && Favorite.parse(m17Code, network: .m17)?.code == m17Code
        && call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil && call.contains(where: { $0.isLetter })
        && call.contains(where: { $0.isNumber })
    }
    if let p25ID {
      return !dmr && !fusion && profile == nil && (1_000_000...9_999_999).contains(id)
        && (1...65535).contains(p25Radio.group) && String(p25Radio.group) == p25ID
        && call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil && call.contains(where: { $0.isNumber })
        && call.contains(where: { $0.isLetter })
    }
    if let fusionID {
      return !dmr && profile == nil && fusionID.wholeMatch(of: /[0-9]{5}/) != nil
        && call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil && call.contains(where: { $0.isNumber })
        && call.contains(where: { $0.isLetter })
    }
    guard xrf || !host.isEmpty,
      (dmr && profile != nil) || host.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || ".-".contains($0)) }),
      call.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil, call.contains(where: { $0.isNumber }),
      call.contains(where: { $0.isLetter })
    else { return false }
    if dmr {
      return (1_000_000...9_999_999).contains(id) && (1...16_777_215).contains(tg)
        && (profile?.valid ?? !secret.isEmpty)
    }
    if xrf && (reflector.wholeMatch(of: /XRF[0-9]{3}/) == nil || reflector == "XRF000") { return false }
    return reflector.wholeMatch(of: /[A-Z0-9]{3,7}/) != nil && module.wholeMatch(of: /[A-Z]/) != nil
  }
  var login: Bytes { dmr ? "RPTL".bytes + address : call.field(8) + (module + module).bytes + [11] }
  var ping: Bytes { dmr ? "RPTPING".bytes + address : call.field(8) + [0] }
  var bye: Bytes { dmr ? "RPTCL".bytes + address : call.field(8) + module.bytes + [32, 0] }
  func authenticate(_ salt: Bytes) -> Bytes {
    "RPTK".bytes + address + Array(SHA256.hash(data: Data(salt + (profile?.key ?? secret).bytes)))
  }
  var config: Bytes {
    var b = "RPTC".bytes + address + call.field(8)
    b += "0000000000000000000001".bytes
    b += "000.00000000.0000000".bytes
    b += "Internet".field(20) + "Digital voice".field(19) + [52]
    b += "".field(124) + "Conduit iOS".field(40) + "Conduit".field(40)
    return b
  }
  func packet(_ stream: UInt32, _ seq: UInt32, _ voice: Bytes = [], end: Bool = false) -> Bytes {
    if dmr {
      var out = Bytes(repeating: 0, count: 55)
      let payload = Array((voice + Bytes(repeating: 0, count: 27)).prefix(27))
      burst(id, tg, stream, seq, end ? 1 : 0, payload, &out, endpoint, 2)
      return out
    }
    var b = "DSVT".bytes + [seq == 0 ? 16 : 32, 0, 0, 0, 32, 0, 1, 2]
    b += [UInt8(truncatingIfNeeded: stream >> 8), UInt8(truncatingIfNeeded: stream)]
    if seq == 0 {
      b += [128, 0, 0, 0]
      b += reflector.field(7) + module.bytes
      b += call.field(7) + module.bytes
      b += "CQCQCQ  ".bytes + call.field(8) + "RLY ".bytes
      var crc: UInt16 = 65535
      for v in b.dropFirst(15) {
        crc ^= UInt16(v)
        for _ in 0..<8 { crc = crc & 1 == 1 ? (crc >> 1) ^ 0x8408 : crc >> 1 }
      }
      b += [UInt8(truncatingIfNeeded: ~crc), UInt8(~crc >> 8)]
    } else {
      let n = UInt8((seq - 1) % 21)
      b.append(n | (end ? 64 : 0))
      b += end ? [0x55, 0xc8, 0x7a, 0x55, 0x55, 0x55, 0x55, 0x55, 0x55] : voice
      b += n == 0 ? [85, 45, 22] : [22, 41, 245]
    }
    return b
  }
  func unpack(_ b: Bytes) -> Bytes {
    if dmr {
      guard b.count == 55, b.starts(with: "DMRD".bytes), b[15] & 0x60 == 0,
        b[15] & 31 <= 5 || b[15] & 31 == 16,
        UInt32(b[8]) << 16 | UInt32(b[9]) << 8 | UInt32(b[10]) == tg
      else { return [] }
      return Array(b[20...32]) + [(b[33] & 240) | (b[39] & 15)] + Array(b[40...52])
    }
    guard b.count == 27, b.starts(with: "DSVT".bytes), b[4] == 32, b[14] & 64 == 0 else {
      return []
    }
    return Array(b[15...23])
  }
}


final class Codec {
  private let receiveProfile: UInt8
  private var nativeTX, nativeRX: UnsafeMutableRawPointer?
  private func encodeNative(_ pcm: [Int16]) -> Bytes {
    if nativeTX == nil { nativeTX = dmr ? conduit_r2_trial_new() : conduit_r2_star_new() }
    guard let nativeTX else { return [] }
    var packet = Bytes(repeating: 0, count: 9)
    if dmr {
      var bits = Bytes(repeating: 0, count: 49)
      guard conduit_encode49(nativeTX, pcm, &bits) == 0,
            conduit_pack49(bits, &packet) == 0 else { return [] }
    } else {
      switch conduit_r2_star_word(nativeTX, pcm, &packet) {
      case 0: return [188,15,168,162,0,129,16,241,61]
      case 1: break
      default: return []
      }
    }
    return packet
  }
  let dmr: Bool
  // Allocate only the direction and mode actually used by this stream.
  private var tx, rx, encoder, high, low: UnsafeMutableRawPointer?
  private let p25, m17: Bool
  let light: Bool
  private var last = [Int16](repeating: 0, count: 160)
  #if targetEnvironment(simulator)
    var contexts: Int {
      [nativeTX, nativeRX].compactMap { $0 }.count
        + [tx, rx, encoder, high, low].compactMap { $0 }.count
    }
  #endif
  private let linear: Bool, iaxPreview: Bool
  private let gsmPreview: InternetVoice?
  static func liveWidth(linear: Bool, m17: Bool, p25: Bool) -> Int {
    linear ? 320 : m17 ? 8 : p25 ? 11 : 9
  }
  var width: Int {
    gsmPreview != nil
      ? 33 : iaxPreview ? 160 : Self.liveWidth(linear: linear, m17: m17, p25: p25)
  }
  func decodeM17(_ data: Bytes) -> [[Int16]] {
    guard m17 else { return [] }
    if data.isEmpty {
      let a = last.map { Int16(Int($0) * 3 / 5) }
      last = a.map { Int16(Int($0) * 3 / 5) }
      return [a, last]
    }
    if data.count == 16 {
      return [decodePCM(Array(data.prefix(8))), decodePCM(Array(data.suffix(8)))]
    }
    guard data.count == 8 else { return [] }
    if low == nil { low = m17_make(0, light ? 1 : 0) }
    guard let low else { return [] }
    var output = [Int16](repeating: 0, count: 320)
    m17_expand(low, &output, data)
    last = Array(output.suffix(160))
    return [Array(output.prefix(160)), last]
  }
  init(
    _ dmr: Bool, p25: Bool = false, m17: Bool = false, linear: Bool = false,
    iaxPreview: Bool = false, echoPreview: Bool = false, lighterPreview: Bool? = nil
  ) {
    // DMR and both reflector modes use 9-byte words. Use the corrected word order and receiver 654 before protocol-specific framing.
    receiveProfile = dmr ? 2 : 1
    self.iaxPreview = iaxPreview
    gsmPreview = echoPreview ? InternetVoice() : nil
    self.linear = linear
    self.m17 = m17
    self.p25 = p25
    light = m17 && (lighterPreview ?? UserDefaults.standard.bool(forKey: "m17Light"))
    self.dmr = dmr
  }
  deinit {
    if let nativeTX {
      if dmr { conduit_r2_trial_free(nativeTX) } else { conduit_r2_star_free(nativeTX) }
    }
    if let nativeRX { conduit_r2_rx_drop(nativeRX) }
    if let encoder { m17_release(encoder) }
    if let high { m17_release(high) }
    if let low { m17_release(low) }
    if let tx { imbe_release(tx) }
    if let rx { imbe_release(rx) }
  }
  func encode(_ pcm: [Int16]) -> Bytes {
    precondition(pcm.count == 160)
    if let gsmPreview { return gsmPreview.encode(pcm, as: .gsm) ?? [] }
    if iaxPreview { return pcm.map(IAXFormat.muLaw.pack) }
    if linear { return pcm.withUnsafeBytes { Array($0) } }
    var out = Bytes(repeating: 0, count: width)
    if m17 {
      if encoder == nil { encoder = m17_make(1, 0) }
      guard let encoder else { return [] }
      m17_compress(encoder, pcm, &out)
      return out
    }
    if p25 {
      if tx == nil { tx = imbe_make() }
      guard let tx else { return [] }
      var copy = pcm
      imbe_compress(tx, &copy, &out)
      return out
    }
    return encodeNative(pcm)
  }
  func decode(_ bytes: Bytes) -> [Float] {
    decodePCM(bytes).map { Float($0) / 32768 }
  }
  func filterP25(_ pcm: inout [Int16], enabled: Bool) {
    guard p25, let rx, pcm.count == 160 else { return }
    conduit_p25_listen(rx, &pcm, enabled ? 1 : 0)
  }
  func finishP25() -> [Float] {
    guard p25, let rx else { return [] }
    var tail = [Int16](repeating: 0, count: 80)
    guard conduit_p25_finish(rx, &tail) == 80 else { return [] }
    return tail.map { Float($0) / 32768 }
  }
  func decodePCM(_ bytes: Bytes) -> [Int16] {
    // Only explicit erasure markers may omit a frame. Validate before any native call.
    let erasure = bytes.isEmpty && (width == 9 || width == 11)
    guard bytes.count == width || erasure else { return [] }
    if let gsmPreview { return gsmPreview.decode(bytes, as: .gsm) ?? [] }
    if iaxPreview { return bytes.map(IAXFormat.muLaw.unpack) }
    if linear { return bytes.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) } }
    if m17 {
      if high == nil { high = m17_make(1, light ? 1 : 0) }
      guard let high else { return [Int16](repeating: 0, count: 160) }
      m17_expand(high, &last, bytes)
      return last
    }
    if p25 {
      if bytes.isEmpty {
        last = last.map { Int16(Int($0) * 3 / 5) }
        return last
      }
      var copy = bytes
      if rx == nil { rx = imbe_make() }
      guard let rx else { return [Int16](repeating: 0, count: 160) }
      imbe_expand(rx, &last, &copy)
      return last
    }
    if bytes.isEmpty {
      last = last.map { Int16(Int($0) * 3 / 5) }
      return last
    }
    var pcm = [Int16](repeating: 0, count: 160)
    if nativeRX == nil { nativeRX = conduit_r2_rx_init(receiveProfile) }
    guard let nativeRX else { return pcm }
    conduit_r2_rx_frame(nativeRX, bytes, 9, &pcm)
    last = pcm
    return pcm
  }
}

final class ReceiveLevel {
  private var previousScale: Float = 0
  // Apply the same 7095-count reference as Android, after any P25 filtering.
  func targetPlayback(_ input: [Float], db: Int) -> [Float] {
    guard (-24 ... -6).contains(db), !input.isEmpty else { previousScale = 0; return input }
    let ceiling = Float(Int(32768 * pow(10.0, Double(db) / 20))) / 32768
    let peak = input.reduce(Float(7095) / 32768) { max($0, abs($1)) }
    let scale = ceiling / peak
    let start = previousScale == 0 ? scale : min(previousScale, scale)
    previousScale = scale
    return input.enumerated().map { i, sample in
      sample * (start + (scale - start) * Float(i + 1) / Float(input.count))
    }
  }
  private let state: UnsafeMutableRawPointer?
  init(lighterM17: Bool = false) {
    state = lighterM17 ? rx_create_lighter_m17() : rx_create()
  }
  deinit { rx_destroy(state) }
  func playback(_ pcm: inout [Int16], mask: UInt8, concealed: Bool, highM17: Bool = false, repairs: [Range<Int>] = [],
                p25Codec: Codec? = nil, p25Noise: Bool = false, dStar: Bool = false, target: Int = 0) -> [Float] {
    precondition(pcm.count == 160)
    var output = [Int16](repeating: 0, count: 160)
    if highM17 && !concealed && repairs.isEmpty {
      rx_m17_3200(state, &pcm, &output, mask)
    } else if repairs.isEmpty || concealed {
      rx_apply(state, &pcm, &output, mask, concealed ? 1 : 0)
    } else {
      var start = 0
      for gap in repairs {
        if start < gap.lowerBound {
          rx_iax_run(state, &pcm, &output, Int32(start), Int32(gap.lowerBound - start), 0)
        }
        rx_iax_run(state, &pcm, &output, Int32(gap.lowerBound), Int32(gap.count), 1)
        start = gap.upperBound
      }
      if start < 160 { rx_iax_run(state, &pcm, &output, Int32(start), Int32(160 - start), 0) }
    }
    if dStar && target == 0 { rx_star_trim(state, &pcm, &output) }
    p25Codec?.filterP25(&output, enabled: p25Noise)
    return targetPlayback(output.map { Float($0) / 32768 }, db: target)
  }
}
