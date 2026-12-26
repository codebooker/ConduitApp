#if targetEnvironment(simulator)
  import Foundation

  enum NXDNChecks {
    static var active: Link?
    static func sample(_ n: Int) -> Bytes {
      var result = Bytes()
      for word in 0..<4 {
        var bits = Bytes()
        for i in (49 * word)..<(49 * word + 49) {
          bits.append((i * 13 + n * 7 + i / 11) % 23 < 10 ? 1 : 0)
        }
        var packed = Bytes(repeating: 0, count: 9)
        packVoiceWord(bits, &packed)
        result += packed
      }
      return result
    }
    static func run(_ listen: Bool = true) {
      let csv = """
        RADIO_ID,CALLSIGN,FIRST_NAME,LAST_NAME
        54321,N0XYZ,Pat,Ignored
        23456,N0ABC,Chris,Ignored
        23456,N0ABC,James,Ignored
        123,N0ABC,Ignored,Ignored
        123,W1XYZ,Ignored,Ignored
        65535,W1XYZ,Ignored,Ignored
        1234567,N0ABC,Ignored,Ignored
        """
      let entries = RadioDirectory.nxEntries(Data(csv.utf8))
      precondition(
        entries.count == 2 && entries["54321"]?.label == "Pat · N0XYZ"
          && entries["23456"]?.label == "N0ABC")
      var s = Station(call: "N0ABC")
      s.nxdnGroup = "31313"
      if !listen || CommandLine.arguments.contains("-preferNetwork") { s.nxdnID = "12345" }
      let f = Favorite.parse("NXDN TG 31313", network: .nxdn)!
      precondition(f.title == s.destination && !f.dmr && !f.network.homebrew)
      precondition(s.valid && s.halfRate && s.framesPerPacket == 4 && TransmitGain.mode(s) == .nxdn)
      precondition(NXDN.number("65535") == 0 && NXDN.number("1234567") == 0)
      precondition(Favorite.parse("65536", network: .nxdn) == nil)
      let peer = NXDN(call: "N0XYZ", source: 54321, group: 31313)
      var sequence = NXDNStream()
      let header = s.nxRadio.parse(peer.packet(.header)!)!
      var repeated = NXDNStream()
      for i in 0...8 {
        let time = Double(i) / 2
        precondition(repeated.accept(header, time).isEmpty)
        precondition(repeated.bufferedOpening(time) == max(0, 1 - time))
      }
      precondition(repeated.accept(header, 5).isEmpty)
      precondition(repeated.bufferedOpening(5) == 1)
      precondition(repeated.accept(header, 5.875).isEmpty)
      precondition(repeated.bufferedOpening(5.875) == 0.125)
      precondition(repeated.accept(header, 9).isEmpty)
      precondition(repeated.bufferedOpening(9) == 1)
      precondition(repeated.accept(s.nxRadio.parse(peer.packet(.end)!)!, 9.125).isEmpty)
      precondition(repeated.bufferedOpening(9.125) == 0)
      let other = NXDN(call: "N0DEF", source: 100, group: 31313)
      _ = sequence.accept(header, 0)
      _ = sequence.accept(header, 0.5)
      _ = sequence.accept(s.nxRadio.parse(other.packet(.end)!)!, 0.6)
      precondition(sequence.bufferedOpening(0.75) == 0.25 && sequence.bufferedOpening(1) == 0)
      _ = sequence.accept(s.nxRadio.parse(peer.packet(.end)!)!, 0.8)
      precondition(sequence.bufferedOpening(0.8) == 0)
      _ = sequence.accept(header, 0)
      for n in [0, 1, 2, 4, 5] {
        let b = peer.packet(.voice, UInt32(n), sample(n))!
        let frame = s.nxRadio.parse(b)!
        precondition(frame.phase == n % 4 && frame.audio == sample(n))
        let out = sequence.accept(frame, Double(n) * 0.08)
        precondition(sequence.bufferedOpening(0) == 0)
        precondition(out.count == (n == 4 ? 5 : 1) && out.last?.1 == sample(n))
        var bad = b
        bad[14] ^= 1
        precondition(s.nxRadio.parse(bad)?.phase == nil)
        for length in 0..<43 { precondition(s.nxRadio.parse(Array(b.prefix(length))) == nil) }
      }
      for offset in 0..<4 {
        var interrupted = NXDNStream()
        for n in [0, 1, 2, 4, 5, 6, 8] {
          let packet = peer.packet(.voice, UInt32(n + offset), sample(n))!
          let frame = s.nxRadio.parse(packet)!
          let time = Double(n) * 0.08
          let out = interrupted.accept(frame, time)
          precondition(out.count == (n == 8 ? 5 : 1) && out.last?.1 == sample(n))
          if n == 2 {
            interrupted.resumedAfterInterruption()
            precondition(interrupted.accept(frame, time + 0.01).isEmpty)
          }
        }
      }
      let link = Link(s)
      active = link
      if link.checkPreferredDigital() { return }
      var count = 0
      let console = Console()
      link.online = { [weak link] in
        precondition(link?.writable == !listen)
        for i in 0..<12 { link?.speak(sample(i)) }
        link?.finish()
        guard !listen, let link else { return }
        console.simulateReflectorPress(s, on: link, cue: true)
        link.accept(peer.packet(.header)!)
        precondition(console.yieldedToReflector)
        console.simulateReflectorPress(s, on: link, cue: false)
        link.speak(sample(0))
        link.accept(s.nxRadio.packet(.voice, 0, sample(0))!)
        link.accept(peer.packet(.end)!)
        link.accept(NXDN(call: "N0XYZ", source: 54321, group: 31312).packet(.header)!)
        precondition(console.held && !console.reflectorBusy)
      }
      var boundaries = 0
      link.turnEnded = {
        precondition(count == 12)
        boundaries += 1
      }
      link.receive = { [weak link] data in
        precondition(link?.terminal.caller == "54321" && data == sample(count))
        if !listen { precondition(console.yieldedToReflector) }
        count += 1
        if count == 12 {
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.60) {
            precondition(boundaries == 1 && !console.reflectorBusy && !console.held)
            active?.close()
            if listen { DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { run(false) } }
          }
        }
      }
      link.failed = { _ in preconditionFailure("NXDN local session failed") }
      link.start()
    }
  }
#endif
