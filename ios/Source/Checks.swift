import Foundation

enum Checks {
  static func run() {
    var window = MeterWindow()
    var updates = 0
    for i in 0..<3000 {
      let time = Double(i) * 0.02
      if let due = window.due, due <= time {
        window.tick(time)
        updates += 1
      }
      window.sample(i % 2 == 0 ? 0.01 : 1, at: time)
      if i >= 4 { precondition(window.level == 1) }
    }
    precondition(updates <= 1000)
    window.tick(61)
    precondition(window.level == 0 && window.due == nil)
    let meter = AudioMeter()
    meter.sample(0.5)
    precondition(meter.level == 0.5 && meter.scheduled)
    meter.visible = false
    for _ in 0..<3000 { meter.sample(1) }
    precondition(!meter.scheduled && meter.level == 0)
    meter.visible = true
    meter.sample(1)
    precondition(meter.level == 1 && meter.scheduled)
    meter.reset()
    precondition(Set(TransmitGain.allCases.map { $0.key }).count == 9)
    var testStation = Station(dmr: true)
    precondition(TransmitGain.mode(testStation) == .dmr)
    testStation.dmr = false
    precondition(TransmitGain.mode(testStation) == .star)
    testStation.p25ID = "10200"
    precondition(TransmitGain.mode(testStation) == .p25)
    let full = Array(Int16.min...Int16.max)
    for db in TransmitGain.steps {
      let scale = pow(10, Float(db) / 20)
      let trimmed = TransmitGain.apply(full, scale: scale)
      if db == 0 { precondition(trimmed == full) }
      precondition(zip(trimmed, trimmed.dropFirst()).allSatisfy { $0 <= $1 })
      precondition(abs(Float(trimmed[36768]) - 4000 * scale) < 1)
      if db > 0 { precondition(trimmed.last! <= 32500 && trimmed.first! >= -32500) }
    }
    let clock = TalkClock(online: true, echo: false)
    precondition(clock.limit == 180 && clock.elapsed(clock.start.advanced(by: .milliseconds(49990))) == 49)
    precondition(!clock.warning(49) && clock.warning(50))
    precondition(clock.label(50) == "Wrap up in 10s" && clock.label(60) == "One minute")
    precondition(clock.label(62) == "Overtime +2s" && clock.label(180) == "Release PTT")
    precondition(TalkClock(online: true, echo: true).limit == 10)
    precondition(TalkClock(online: false, echo: true).limit == 30)
    var backlog = LiveQueue()
    let initial = backlog.append(960)!
    for _ in 0..<54 {
      precondition(!backlog.wouldOverflow(160))
      _ = backlog.append(160)
    }
    precondition(backlog.wouldOverflow(160))
    backlog.reset()
    _ = backlog.append(160)
    backlog.complete(initial)
    precondition(backlog.backlog == 160)
    let first = backlog.append(640)!
    let second = backlog.append(800)!
    backlog.complete(second)
    backlog.complete(first)
    precondition(backlog.backlog == 0)
    for _ in 0..<180000 {
      if let mark = backlog.append(160) { backlog.complete(mark) }
      precondition(backlog.backlog < 800)
    }
    var report = ""
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-echoVectors") { try! EchoChecks.run() }
      report += noise()
    #endif
    for rate in [8000, 16000, 44100, 48000] {
      let processor = Speech(rate: Double(rate))
      let wave = (0..<rate).map { Float(sin(2 * Double.pi * 1000 * Double($0) / Double(rate))) }
      let data = processor.resample(wave)
      precondition(abs(data.count - 8000) <= 1 && data.map { abs($0) }.max()! > 0.7)
    }
    #if targetEnvironment(simulator)
      for c in [
        Codec(false), Codec(true), Codec(false, p25: true), Codec(false, m17: true),
        Codec(false, linear: true),
      ] {
        let width = c.width
        for size in [1, width - 1, width + 1, 4097] {
          precondition(c.decodePCM(Bytes(repeating: 0, count: size)).isEmpty)
        }
        precondition(c.decodeM17(Bytes(repeating: 0, count: 15)).isEmpty)
        precondition(c.contexts == 0)
        for _ in 0..<2 {
          let bits = c.encode(Array(repeating: 0, count: 160))
          precondition(bits.count == width)
        }
        precondition(c.contexts == (width == 320 ? 0 : 1))
        for _ in 0..<2 {
          precondition(c.decodePCM(Array(repeating: 0, count: width)).count == 160)
        }
        precondition(c.contexts == (width == 320 ? 0 : 2))
      }
    #endif
    for dmr in [false, true] {
      var s = Station(
        dmr: dmr, call: "N0ABC", dmrHost: "localhost", starHost: "localhost", reflector: "REF001",
        radioID: "1234567", group: "91", secret: "fixture")
      let c = Codec(dmr)
      var audio = [Float]()
      var voice = Bytes()
      let link = Link(s)
      var ready = false
      link.online = { ready = true }
      if dmr {
        precondition(s.config.count == 302 && s.authenticate([1, 2, 3, 4]).count == 40)
        let server = Terminal()
        link.accept(server.frame(2, [1, 2, 3, 4]))
        link.accept(server.frame(0))
        precondition(!ready)
        link.accept(server.frame(0x901, s.subscription))
      } else {
        link.accept(link.hello)
        link.accept([8, 192, 4, 0] + "OKRW".bytes)
      }
      precondition(ready && s.valid)
      let header = s.packet(22, 0)
      precondition(header.count == (dmr ? 55 : 56))
      var n: UInt32 = 1
      for j in 0..<150 {
        let pcm = (0..<160).map { i in Int16(10000 * sin(Double(j * 160 + i) * 0.174)) }
        voice += c.encode(pcm)
        if voice.count == (dmr ? 27 : 9) {
          let b = s.packet(22, n, voice)
          precondition(s.unpack(b) == voice)
          if dmr {
            s.group = "92"
            precondition(s.unpack(b).isEmpty)
            s.group = "91"
          }
          for k in stride(from: 0, to: voice.count, by: 9) {
            audio += c.decode(Array(voice[k..<k + 9]))
          }
          n += 1
          voice = []
        }
      }
      precondition(s.unpack(s.packet(22, n, end: true)).isEmpty)
      let peak = audio.map { abs($0) }.max()!
      precondition(peak > 0.001)
      // Test the codec side of the erasure markers, separately from packet order.
      var previous = audio.suffix(160).map { Int16($0 * 32768) }
      precondition(previous.contains { $0 != 0 })
      for _ in 0..<6 {
        let fill = c.decodePCM([])
        precondition(fill == previous.map { Int16(Int($0) * 3 / 5) })
        previous = fill
      }
      precondition(Codec(dmr).decodePCM([]) == Array(repeating: Int16(0), count: 160))
      report += "\(dmr ? "DMR":"D-STAR") PASS • \(audio.count) samples • peak \(peak)\n"
    }
    try! report.write(
      to: URL.documentsDirectory.appendingPathComponent("checks.txt"), atomically: true,
      encoding: .utf8)
  }
}

#if targetEnvironment(simulator)
  enum Loop {
    static func flap() {
      for dmr in [true, false] {
        let station = Station(
          dmr: dmr, call: "N0ABC", dmrHost: "127.0.0.1",
          starHost: "127.0.0.1", reflector: "REF001", radioID: "1234567", group: "91",
          secret: "fixture")
        let link = Link(station)
        clients.append(link)
        var waits = 0
        var retries = 0
        link.waitingForNetwork = { waits += 1 }
        link.recovering = { delay in
          precondition(retries < 6 && delay == [1, 2, 4, 8, 16, 30][retries])
          retries += 1
        }
        link.online = { preconditionFailure("silent server") }
        var finished = false
        link.failed = { reason in
          precondition(!finished && waits == 7 && retries == 6)
          precondition(reason.hasPrefix("Connection lost"))
          finished = true
          try! "PASS".write(
            to: URL.documentsDirectory.appendingPathComponent(
              dmr ? "flap-dmr.txt" : "flap-star.txt"), atomically: true, encoding: .utf8)
        }
        var seen = false
        _ = Timer.scheduledTimer(withTimeInterval: 0.08, repeats: true) { timer in
          if finished {
            timer.invalidate()
            return
          }
          guard link.readySocketForTest else { return }
          if !seen {
            seen = true
            return
          }
          seen = false
          link.pathUnavailable(true)
          link.pathUnavailable(true)
          precondition(!link.writable && !link.readySocketForTest)
          link.speak(Bytes(repeating: 42, count: 9))
          link.pathUnavailable(false)
          link.pathUnavailable(false)
        }
        link.start()
      }
    }
    static var clients = [Link]()
    static func run() {
      for rate in [8000, 16000, 44100, 48000] {
        let processor = Speech(rate: Double(rate))
        let wave = (0..<rate).map { Float(sin(2 * Double.pi * 1000 * Double($0) / Double(rate))) }
        let data = processor.resample(wave)
        precondition(abs(data.count - 8000) <= 1 && data.map { abs($0) }.max()! > 0.7)
      }
      let echo = Station(dmr: true, radioID: "1234567", group: "9990")
      let terminal = Terminal()
      let reply: Bytes = [3, 0, 4] + echo.id.triple + UInt32(9990).triple
      let audio = Bytes(repeating: 7, count: 27)
      func accepted(_ header: Bytes) -> Bool {
        _ = terminal.receive(0x911, 1, header, echo)
        return terminal.receive(0x920, 2, audio, echo) != nil
      }
      precondition(!accepted(reply))
      terminal.awaitEcho()
      precondition(!accepted([0] + Array(reply.dropFirst())))
      precondition(!accepted(Array(reply.dropLast()) + [1]))
      precondition(!accepted([3, 0, 4] + UInt32(1_234_568).triple + UInt32(9990).triple))
      precondition(accepted(reply))
      terminal.beginEcho()
      precondition(!accepted(reply))
      for dmr in [false, true] {
        let parrot = dmr && CommandLine.arguments.contains("-parrot")
        let direct = dmr && CommandLine.arguments.contains("-bmDirect")
        let station = Station(
          dmr: dmr, call: "N0ABC", dmrHost: "127.0.0.1", starHost: "127.0.0.1", reflector: "REF001",
          radioID: "1234567", group: direct ? "Direct 1987654" : parrot ? "9990" : "91",
          secret: "fixture")
        if direct {
          precondition(
            station.valid && !station.echoTest && station.individualDMR && station.tg == 1_987_654)
          var invalid = station
          invalid.group = "Direct 1234567"
          precondition(!invalid.valid)
          invalid.group = "Direct 9990"
          precondition(!invalid.valid)
          let inbound = Terminal()
          let wanted: Bytes = [3, 0, 4] + station.id.triple + station.tg.triple
          _ = inbound.receive(0x911, 0, wanted, station)
          precondition(inbound.receive(0x920, 1, audio, station) == audio)
          _ = inbound.receive(0x912, 2, station.header, station)
          precondition(inbound.caller == "1987654")
          _ = inbound.receive(0x912, 2, wanted, station)
          precondition(inbound.caller == nil)
        }
        var initial = station
        if direct { initial.group = "Direct 1987653" }
        let client = Link(initial)
        precondition(!client.retargetBrandMeister(station.group))
        clients.append(client)
        let test = Bytes(0..<(dmr ? UInt8(27) : UInt8(9)))
        let recover = CommandLine.arguments.contains("-recover")
        let outage = CommandLine.arguments.contains("-simulateOutage")
        var waits = 0
        var restored = false
        client.waitingForNetwork = { [weak client] in
          waits += 1
          precondition(waits == 1 && client?.writable == false)
          client?.start()
          client?.speak(test)
          DispatchQueue.main.asyncAfter(deadline: .now() + 1.4) {
            precondition(client?.writable == false)
            restored = true
            client?.pathUnavailable(false)
            client?.pathUnavailable(false)
          }
        }
        var logins = 0
        var retries = 0
        client.recovering = { [weak client] delay in
          retries += 1
          precondition(
            client?.writable == false && client?.terminal.caller == nil
              && retries <= (outage ? 2 : 1)
              && delay == 1)
          client?.speak(test)
        }
        client.failed = { _ in preconditionFailure("Unexpected session loss") }
        client.online = { [weak client] in
          logins += 1
          precondition(logins <= 2 && (logins == 1 || !outage || restored))
          if dmr && CommandLine.arguments.contains("-orderTest") { client?.checkRapidDMR() }
          if let client {
            precondition(!client.retargetBrandMeister("91"))
            precondition(!client.retargetBrandMeister("Direct 1234567"))
            precondition(!client.retargetBrandMeister("Direct 9990"))
            if direct && logins == 1 {
              let control = client.terminal.control
              precondition(client.retargetBrandMeister(station.group))
              precondition(client.terminal.control == control && control > 0)
            } else if !direct {
              precondition(!client.retargetBrandMeister("Direct 1987654"))
            }
            precondition(client.station.group == station.group)
            client.speak(test)
            precondition(!client.retargetBrandMeister("Direct 1987653"))
            client.finish()
          }
        }
        var received = [Int]()
        let ordered = CommandLine.arguments.contains("-orderTest")
        let expected = [0, 1, 2] + Array(repeating: -1, count: dmr ? 3 : 1) + [4, 5, 6]
        if ordered {
          var ends = 0
          client.turnEnded = { [weak client] in
            ends += 1
            precondition(client?.terminal.caller == nil)
            if ends == 1 {
              precondition(received == expected)
            } else {
              precondition(ends == 2 && received == expected + [7])
              try! "PASS ordered".write(
                to: URL.documentsDirectory.appendingPathComponent(dmr ? "dmr.txt" : "star.txt"),
                atomically: true, encoding: .utf8)
              client?.close()
            }
          }
        }
        client.receive = { [weak client] b in
          if ordered {
            received.append(b.first.map(Int.init) ?? -1)
            precondition(received == Array((expected + [7]).prefix(received.count)))
            return
          }
          precondition(b == test)
          if direct {
            precondition(client?.terminal.caller == "1987654")
            precondition(client?.retargetBrandMeister("Direct 1987653") == false)
          }
          if recover && logins == 1 {
            client?.transportLost()
            client?.transportLost()
            if outage {
              client?.pathUnavailable(true)
              client?.pathUnavailable(true)
            }
            return
          }
          precondition(
            !recover || (retries == (outage ? 2 : 1) && waits == (outage ? 1 : 0) && logins == 2))
          try! (recover ? "PASS recovered" : "PASS").write(
            to: URL.documentsDirectory.appendingPathComponent(dmr ? "dmr.txt" : "star.txt"),
            atomically: true, encoding: .utf8)
          client?.close()
        }
        if recover {
          let cancelled = Link(station)
          clients.append(cancelled)
          cancelled.recovering = { _ in
            if outage { cancelled.pathUnavailable(true) }
            cancelled.close()
            cancelled.pathUnavailable(false)
          }
          cancelled.online = { preconditionFailure("Cancelled retry reconnected") }
          cancelled.start()
          cancelled.transportLost()
          // A real monitor may still be waiting for its initial path.
          cancelled.close()
          cancelled.recovering = nil
          var declined = false
          let rejected = Link(station)
          rejected.failed = { _ in declined = true }
          rejected.recovering = { _ in preconditionFailure("Retry after rejection") }
          if dmr {
            rejected.accept(Terminal().frame(8))
          } else {
            rejected.accept(rejected.hello)
            rejected.accept([8, 192, 4, 0] + "FAIL".bytes)
          }
          precondition(declined)
        }
        client.start()
      }
    }
  }
#endif

#if targetEnvironment(simulator)
  import AVFoundation
  import UIKit
  enum SceneCheck {
    @MainActor static var lookups = 0
    @MainActor static func lookup(_ id: String) {
      let repeated = CommandLine.arguments.contains("-lockedReply")
      let expected = repeated ? String(7654320 + lookups) : "7654321"
      precondition(id == expected && UIApplication.shared.applicationState == .active)
      lookups += 1
      precondition(lookups <= (repeated ? 5 : 1))
    }
    static func checkRoutes() {
      let only = AudioRoute.headset
      let phone = AudioRoute.phone
      precondition(
        only.options.contains(.allowBluetoothHFP) && !only.options.contains(.defaultToSpeaker))
      precondition(phone.options.contains(.defaultToSpeaker))
      let paired: [(AVAudioSession.Port, AVAudioSession.Port)] = [
        (.bluetoothHFP, .bluetoothHFP), (.bluetoothLE, .bluetoothLE), (.usbAudio, .usbAudio),
        (.headphones, .headsetMic),
      ]
      for (out, input) in paired {
        precondition(only.allows([out], mic: nil))
        precondition(only.allows([out], mic: input))
        precondition(!only.allows([out], mic: .builtInMic))
        precondition(!only.allows([out, .builtInSpeaker], mic: input))
        precondition(!phone.allows([out], mic: input))
        for (_, other) in paired where other != input {
          precondition(!only.allows([out], mic: other))
        }
      }
      precondition(only.allows([.bluetoothA2DP], mic: nil))
      precondition(!only.allows([.bluetoothA2DP], mic: .bluetoothHFP))
      precondition(!only.allows([], mic: nil))
      for out: AVAudioSession.Port in [.builtInReceiver, .builtInSpeaker] {
        precondition(!only.allows([out], mic: nil) && !only.allows([out], mic: .bluetoothHFP))
        precondition(phone.allows([out], mic: .builtInMic))
        precondition(!phone.allows([out], mic: .headsetMic))
      }
    }

    @MainActor static func sendFixture() async {
      let sender = SendSetup()
      defer { sender.reset() }
      do {
        try await Task.sleep(for: .seconds(1))
        let url = URL.documentsDirectory.appendingPathComponent("test-ticket")
        var approved = false
        try sender.test(url) {
          precondition(approved)
          let s = Station(dmr: true, call: "N0ABC", radioID: "1234567")
          var copy = StationExport(s, book: Library())
          copy.favorites = [Favorite(code:"91", name:"World 🌍"), Favorite(code:"XRF001C",name:"Star")]
          copy.selected = copy.favorites[1]
          copy.logs = [Contact(call:"N0XYZ",destination:"TG 91",stationCall:s.call,band:"70CM")]
          copy.names = ["N0XYZ":"José"]
          copy.estimates = [:]
          copy.grids = ["N0XYZ":"FN20"]
          try copy.addDMR("bm",1234567,"3102.master.brandmeister.network","placeholder")
          let suite = UUID().uuidString
          let prefs = UserDefaults(suiteName:suite)!
          defer { prefs.removePersistentDomain(forName:suite) }
          return try copy.encode(prefs)
        }
        var digits = ""
        for _ in 0..<300 {
          try await Task.sleep(for: .milliseconds(50))
          switch sender.step {
          case .compare(let value):
            if CommandLine.arguments.contains("-rejectFixture") {
              sender.reset()
              report("Cancelled " + value)
              return
            }
            digits = value
            approved = true
            sender.approve()
          case .sent: report("Sent " + digits); return
          case .failed: throw CopyError.closed
          default: break
          }
        }
        report("Send timeout")
      } catch { report("Send failed") }
    }

    @MainActor static func transfer() async {
      do {
        let sample = URL.documentsDirectory.appendingPathComponent("test-ticket")
        let code = try String(contentsOf: sample, encoding: .utf8)
        if CommandLine.arguments.contains("-windowsFixture") {
          let sending = CommandLine.arguments.contains("-toWindows")
          let books = CommandLine.arguments.contains("-withBooks")
          let bookID = UUID(uuidString: "11111111-1111-1111-1111-111111111111")!
          precondition((try? Ticket(code, existing: "N0ABC", toWindows: !sending)) == nil)
          precondition((try? Ticket(code, existing: "K1ABC", toWindows: sending)) == nil)
          let pc = try Ticket(code, existing: "N0ABC", toWindows: sending)
          let link = SetupWire(testPeer: pc)
          var compared = ""
          if sending {
            try await link.transmit(pair: .init()) { value in
              compared = value
              if CommandLine.arguments.contains("-rejectFixture") { throw CopyError.closed }
              let station = Station(dmr: true, call: "N0ABC", radioID: "1234567")
              var out = StationExport(station, book: Library())
              out.favorites = [Favorite(code:"91",name:"World")]
              out.selected = out.favorites[0]
              out.logs = [Contact(call:"K1ABC",destination:"TG 91",stationCall:station.call,band:"70CM")]
              out.grids = ["K1ABC":"FN31"]
              out.estimates = [:]
              out.names = [:]
              try out.addDMR("bm",1234567,"3102.master.brandmeister.network","sample-bm-login")
              let suite = UUID().uuidString
              let prefs = UserDefaults(suiteName:suite)!
              defer { prefs.removePersistentDomain(forName:suite) }
              prefs.set("FN20", forKey:"homeGrid")
              out.qrz = LogAccount(key:"sample-qrz-key", automatic:true)
              out.wrl = LogAccount(key:"wrl_live_sample", book:bookID, name:"Test book", automatic:false)
              let bm = CommandLine.arguments.contains("-withBM")
              let packet = try out.encode(prefs, toWindows:true, includeWindowsBooks:books, includeDesktopBM:bm)
              let checked = try StationImport(packet, call:station.call)
              precondition(checked.password == (bm ? "sample-bm-login" : "") && !checked.qrzAuto)
              precondition((checked.qrz != nil) == books && (checked.wrl != nil) == books)
              return packet
            }
          } else {
            let incoming = try await link.receive { compared = $0 }
            precondition(incoming.id == "1234567" && incoming.nxID == "456")
            precondition(incoming.contacts.count == 1 && incoming.favorites.count == 2)
            precondition(incoming.grids["K1ABC"] == "FN31" && incoming.password == (CommandLine.arguments.contains("-withBM") ? "sample-bm-login" : ""))
            precondition(incoming.gains.isEmpty && !incoming.qrzAuto)
            if books {
              precondition(incoming.qrz?.key == "sample-qrz-key" && incoming.wrl?.key == "wrl_live_sample")
              precondition(incoming.wrl?.book == bookID && incoming.wrl?.name == "Test book")
            } else { precondition(incoming.qrz == nil && incoming.wrl == nil) }
          }
          report("Windows passed " + compared)
          return
        }
        let ticket = try Ticket(code, existing: "N0ABC")
        var digits = ""
        let copy = try await SetupWire(testPeer: ticket).receive { digits = $0 }
        precondition(copy.profiles.last?.endpoint == "[2001:db8::12]:62032"
          && copy.profiles.last?.key == "sample-adn")
        precondition(copy.direct.count == 2 && copy.direct.last?.endpoint == "[2001:db8::12]:4570"
          && copy.direct.last?.password == "sample-v6")
        precondition(copy.names["N0XYZ"] == "José" && copy.defaultBand == "1.25M")
        let suite = UUID().uuidString
        let prefs = UserDefaults(suiteName: suite)!
        defer { prefs.removePersistentDomain(forName: suite) }
        prefs.set(3, forKey: TransmitGain.p25.key)
        copy.applySound(copyGains: false, to: prefs)
        precondition(
          prefs.integer(forKey: TransmitGain.p25.key) == 3 && prefs.bool(forKey: "m17Light"))
        copy.applySound(copyGains: true, to: prefs)
        precondition(prefs.integer(forKey: TransmitGain.p25.key) == -12 && copy.gains.count == 9)
        precondition(
          copy.contacts.count == 1 && copy.favorites.count == 13
            && copy.favorites[11].network == .bmDirect && digits.count == 6)
        report("Transfer passed " + digits)
      } catch { report("Transfer failed") }
    }
    static func report(_ state: String) {
      try! state.write(
        to: URL.documentsDirectory.appendingPathComponent("scene.txt"), atomically: true,
        encoding: .utf8)
    }
    static func start(_ radio: Console) {
      let dmr = CommandLine.arguments.contains("-sceneDMR")
      let duplex = CommandLine.arguments.contains("-syntheticInput")
      if duplex { UserDefaults.standard.set(false, forKey: "listenOnly") }
      radio.station = Station(
        dmr: dmr, call: "N0ABC", dmrHost: "127.0.0.1", starHost: "127.0.0.1", reflector: "REF001",
        radioID: "1234567", group: "91", secret: "fixture")
      let session = AVAudioSession.sharedInstance()
      func interrupt(_ type: AVAudioSession.InterruptionType, _ resume: Bool = false) {
        NotificationCenter.default.post(
          name: AVAudioSession.interruptionNotification, object: session,
          userInfo: [
            AVAudioSessionInterruptionTypeKey: type.rawValue,
            AVAudioSessionInterruptionOptionKey: resume
              ? AVAudioSession.InterruptionOptions.shouldResume.rawValue : UInt(0),
          ])
      }
      if CommandLine.arguments.contains("-busyMic") {
        if CommandLine.arguments.contains("-sceneTGIF") {
          radio.station.profile = DMRProfile(network: .tgif, server: RadioNetwork.tgif.defaultHost,
            port: "62031", suffix: "00", key: "fixture-tgif")
          precondition(radio.station.valid)
        }
        precondition(dmr && duplex && radio.station.host == "127.0.0.1")
        let busyPlayback = CommandLine.arguments.contains("-busyPlayback")
        var priorClips = Set<UUID>()
        var firstPacket = 0
        var checkAfter = ContinuousClock.now
        var stage = -1
        _ = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { timer in
          // A user taps Connect from the active app. onAppear can still
          // be inactive when launching over a different foreground app.
          if stage == -1 {
            guard radio.foreground && UIApplication.shared.applicationState == .active else { return }
            if busyPlayback {
              UserDefaults.standard.set(true, forKey: "listenOnly")
              radio.simulatePriorityDenial = true
              radio.join()
              precondition(radio.hasRadioLink && radio.paused && !radio.permitted)
              interrupt(.ended, true)
              stage = -2
              return
            }
            stage = 0
            radio.simulateBusyMic = true
            radio.join()
            return
          }
          if stage == -2 {
            precondition(!radio.connected && !radio.permitted && !radio.held)
            if radio.ready {
              precondition(!radio.live && radio.mic == "Mic off" && !radio.paused)
              report("playback restored before login")
              stage = 2
            }
            return
          }
          if stage == 15 {
            // The peer withholds its challenge until playback recovers.
            precondition(!radio.connected && radio.pending && !radio.live && !radio.held && !radio.permitted)
            if radio.ready {
              precondition(!radio.paused && radio.mic == "Mic off")
              report("playback restored during move")
              stage = 7
            }
            return
          }
          guard radio.connected else {
            if stage == 7 || stage == 14 { return }
            if !busyPlayback { report(radio.note) }
            return
          }
          func checkPaused() {
            precondition(radio.paused && !radio.ready && !radio.live && !radio.permitted)
            precondition(radio.note.contains("Microphone busy") && radio.note.contains("Resume audio"))
          }
          switch stage {
          case 0:
            checkPaused()
            radio.retryAudio()
            checkPaused()
            // A call already underway may deliver only its end. Another
            // active call can still deny the first permitted restart.
            interrupt(.ended, true)
            checkPaused()
            // Keep ownership through the first delayed retry too. The
            // phone can release audio without another end notification.
            checkAfter = ContinuousClock.now.advanced(by: .milliseconds(900))
            report("waiting for permitted restart")
            stage = 11
          case 11:
            checkPaused()
            precondition(!radio.held)
            guard ContinuousClock.now >= checkAfter else { return }
            radio.simulateBusyMic = false
            stage = 1
          case 1 where radio.live:
            UserDefaults.standard.set(true, forKey: "listenOnly")
            radio.listenPreferenceChanged(true)
            stage = 2
          case 2 where radio.ready && !radio.live:
            radio.simulateBusyMic = true
            UserDefaults.standard.set(false, forKey: "listenOnly")
            radio.listenPreferenceChanged(false)
            checkPaused()
            interrupt(.began)
            radio.simulateBusyMic = false
            interrupt(.ended, true)
            report("waiting for late interruption recovery")
            stage = 3
          case 3 where radio.live:
            interrupt(.began)
            radio.simulateBusyMic = true
            interrupt(.ended, true)
            checkPaused()
            // A second call starts before the scheduled retry. Even if
            // audio is available again, wait for its own end decision.
            interrupt(.began)
            radio.simulateBusyMic = false
            checkAfter = ContinuousClock.now.advanced(by: .milliseconds(950))
            stage = 10
          case 10:
            checkPaused()
            guard ContinuousClock.now >= checkAfter else { return }
            interrupt(.ended, false)
            interrupt(.ended, true)
            precondition(radio.paused && !radio.ready && !radio.held)
            radio.retryAudio()
            stage = 4
          case 4 where radio.live && CommandLine.arguments.contains("-sceneTGIF"):
            UserDefaults.standard.set(true, forKey: "listenOnly")
            radio.listenPreferenceChanged(true)
            stage = 5
          case 5 where radio.ready && !radio.live:
            // Enable PTT during a call already in progress. No begin
            // notification arrives before the user switches apps.
            radio.simulateBusyMic = true
            UserDefaults.standard.set(false, forKey: "listenOnly")
            radio.listenPreferenceChanged(false)
            checkPaused()
            priorClips = Set(radio.archive.clips.map { $0.id })
            firstPacket = radio.interruptedPackets
            radio.archive.setEnabled(true)
            precondition(radio.archive.enabled)
            report("call in progress")
            stage = 16
          case 16 where radio.interruptedPackets - firstPacket >= 6:
            checkPaused()
            precondition(radio.caller.isEmpty && !radio.archive.capturing)
            precondition(radio.archive.pendingWrites == 0 && radio.backgroundSpeech.isEmpty)
            report("interrupted caller suppressed")
            stage = 6
          case 6 where !radio.foreground && UIApplication.shared.applicationState == .background:
            if CommandLine.arguments.contains("-busyMove") {
              stage = 14
              radio.moveDuringBusyCall()
              if !CommandLine.arguments.contains("-hangupDuringMove") { return }
              stage = 15
            }
            fallthrough
          case 14:
            precondition(!radio.foreground && radio.paused && !radio.permitted && !radio.live)
            radio.simulateBusyMic = false
            radio.simulatePriorityDenial = CommandLine.arguments.contains("-denyPriority")
            if CommandLine.arguments.contains("-queuedResume") {
              // Let UDP receive a complete short turn while the main queue
              // is busy, then reopen playback before processing that turn.
              report("queue before TGIF hangup")
              Thread.sleep(forTimeInterval: 0.32)
            }
            interrupt(.ended, true)
            if CommandLine.arguments.contains("-denyPriority") {
              precondition(!radio.simulatePriorityDenial && radio.paused && !radio.permitted)
              report(radio.note)
            }
            if stage != 15 { stage = 7 }
          case 7 where radio.ready:
            precondition(!radio.foreground && !radio.live && !radio.held && !radio.permitted)
            precondition(radio.mic == "Mic off")
            report("background receive ready")
            stage = 8
          case 8 where radio.backgroundSpeech["7654321", default: 0] >= 16:
            precondition(!radio.foreground && !radio.live && !radio.held && !radio.permitted)
            if CommandLine.arguments.contains("-queuedResume") {
              // Prove the queued header, six voice packets and end arrived.
              precondition(radio.preResumeHomebrewPackets == 8)
            }
            precondition(radio.backgroundSpeech["7654319", default: 0] == 0)
            precondition(radio.backgroundSpeech["7654320", default: 0] == 0)
            report("background caller heard")
            stage = 9
          case 4 where radio.live:
            // Hold the route beyond the original deadline. Releasing it
            // later must not revive an expired retry or the old press.
            interrupt(.began)
            radio.simulateBusyMic = true
            interrupt(.ended, true)
            checkAfter = ContinuousClock.now.advanced(by: .milliseconds(2100))
            stage = 12
          case 12:
            checkPaused()
            guard ContinuousClock.now >= checkAfter else { return }
            radio.simulateBusyMic = false
            checkAfter = ContinuousClock.now.advanced(by: .milliseconds(800))
            stage = 13
          case 13:
            checkPaused()
            guard ContinuousClock.now >= checkAfter else { return }
            radio.retryAudio()
            stage = 9
          case 9 where radio.foreground && radio.live:
            precondition(radio.ready && !radio.paused && !radio.held)
            if CommandLine.arguments.contains("-sceneTGIF") {
              radio.archive.finish()
              guard radio.archive.pendingWrites == 0 else { return }
              let saved = radio.archive.clips.filter { !priorClips.contains($0.id) }
              // Twelve TGIF voice packets, three 160-sample PCM16 frames each.
              guard saved.count == 1, saved[0].caller == "7654321",
                let pcm = try? Data(contentsOf: saved[0].pcm), pcm.count == 12 * 3 * 160 * 2
              else {
                report("failed TGIF recording: " + saved.map { "\($0.caller) \($0.seconds)" }.joined(separator: ", "))
                timer.invalidate()
                return
              }
              radio.archive.remove(saved[0])
              radio.archive.setEnabled(false)
            }
            radio.stop("Done")
            timer.invalidate()
            report("busy mic passed")
          default: break
          }
        }
        return
      }
      radio.join()
      let lockedReply = CommandLine.arguments.contains("-lockedReply")
      let denied = CommandLine.arguments.contains("-denyLock")
      let lockJoining = CommandLine.arguments.contains("-lockJoining")
      var playerToken: ObjectIdentifier? = lockJoining ? radio.outputToken : nil
      if lockJoining {
        // SwiftUI may deliver a Listen only change after join starts.
        precondition(radio.pending && !radio.connected && radio.ready)
        radio.listenPreferenceChanged(false)
        precondition(playerToken == radio.outputToken && !radio.permitted)
      }
      var cycle = 0
      var stage = 0
      _ = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { timer in
        if lockJoining {
          precondition(lockedReply && !denied && duplex && dmr && !radio.held)
          precondition(playerToken == radio.outputToken && session.category == .playAndRecord)
          if !radio.connected {
            precondition(!radio.permitted && radio.pending)
            if !radio.foreground && UIApplication.shared.applicationState == .background {
              precondition(radio.ready && !radio.live && radio.mic == "Mic off")
              report("joining locked")
            }
          } else if !radio.foreground {
            precondition(!radio.permitted && !radio.live && radio.ready)
            if radio.backgroundSpeech["7654320", default: 0] >= 16 {
              precondition(MainActor.assumeIsolated { lookups } == 0)
              report("return")
            } else {
              report("ready")
            }
          } else if radio.live {
            precondition(radio.ready && !radio.held && radio.backgroundSpeech["7654320", default: 0] >= 16)
            radio.stop("Done")
            timer.invalidate()
            report("passed")
          }
          return
        }
        if !radio.connected {
          report(radio.note)
          return
        }
        precondition(!radio.held || (duplex && stage == 1 && radio.foreground))
        if !radio.foreground || !duplex { precondition(!radio.permitted) }
        if lockedReply {
          precondition(duplex && dmr && !radio.held)
          let reply = String(7654321 + cycle * 2)
          switch stage {
          case 0 where radio.foreground && radio.live:
            precondition(session.category == .playAndRecord)
            if let playerToken { precondition(playerToken == radio.outputToken) }
            playerToken = radio.outputToken
            if denied { radio.denyNextBackgroundActivation() }
            report("ready")
            stage = 1
          case 1 where !radio.foreground && UIApplication.shared.applicationState == .background
            && radio.ready && radio.radioEvents.last?.contains(denied ? "Background playback restored" : "Background playback kept active") == true:
            precondition(radio.mic == "Mic off" && !radio.live && radio.foregroundFrames > 0)
            report("background")
            stage = 2
          case 2 where radio.backgroundSpeech[reply, default: 0] >= 16:
            precondition(MainActor.assumeIsolated { lookups } == 2 * cycle + 1)
            precondition(session.category == (denied ? .playback : .playAndRecord))
            precondition(denied || playerToken == radio.outputToken)
            precondition(!radio.foreground && radio.ready && !radio.live && radio.caller == reply)
            if !denied && cycle < 2 {
              report("return")
              cycle += 1
              stage = 0
            } else {
              radio.stop("Done")
              timer.invalidate()
              report("passed")
            }
          default: break
          }
          return
        }
        switch stage {
        case 0 where radio.foreground:
          precondition(session.category == .playback && radio.ready)
          precondition(radio.live == duplex && radio.permitted == duplex)
          if duplex { radio.held = true }
          report("ready")
          stage = 1
        case 1 where !radio.foreground && UIApplication.shared.applicationState == .background:
          precondition(!radio.live && radio.mic == "Mic off" && radio.ready)
          if CommandLine.arguments.contains("-engineFirst") { radio.simulateEngineStopBeforeCall() }
          interrupt(.began)
          report("background")
          stage = 4
        case 4 where radio.interruptedPackets >= 3:
          precondition(
            radio.caller.isEmpty && radio.backgroundFrames == 0 && !radio.archive.capturing)
          precondition(radio.paused && !radio.ready && radio.connected && !radio.foreground)
          if CommandLine.arguments.contains("-queuedResume") {
            // Leave one real UDP datagram queued until after audio reopens.
            report("queue now")
            Thread.sleep(forTimeInterval: 0.32)
          }
          interrupt(.ended, true)
          precondition(radio.ready && !radio.live && !radio.held && radio.mic == "Mic off")
          report("resumed")
          stage = 2
        case 2
        where radio.caller == (dmr ? "7654321" : "N0XYZ") && !radio.foreground
          && radio.backgroundFrames >= (dmr ? 16 : 14) && radio.meter.level == 0
          && !radio.meter.scheduled && !radio.meter.visible:
          precondition(MainActor.assumeIsolated { lookups } == 0)
          let docs = URL.documentsDirectory
          try! radio.playedSamples.write(to: docs.appendingPathComponent("scene.f32"))
          try! String(describing: radio.playedSizes).write(
            to: docs.appendingPathComponent("scene-sizes.txt"), atomically: true, encoding: .utf8)
          report("received")
          stage = 3
        case 3 where radio.foreground && duplex && dmr && radio.foregroundFrames < 6:
          precondition(radio.ready && !radio.live && radio.mic == "Mic off")
        case 3 where radio.foreground && radio.live == duplex:
          if dmr && MainActor.assumeIsolated({ lookups }) == 0 { return }
          if duplex && dmr { precondition(radio.foregroundFrames >= 6) }
          precondition(radio.permitted == duplex)
          if duplex {
            precondition(radio.mic == "Simulated")
            radio.held = true
            interrupt(.began)
            interrupt(.began)
            precondition(!radio.held && !radio.live && !radio.permitted && radio.paused)
            interrupt(.ended, true)
            precondition(!radio.held && radio.live && radio.permitted && radio.ready)
            UserDefaults.standard.set(true, forKey: "listenOnly")
            radio.listenPreferenceChanged(true)
            precondition(!radio.permitted && !radio.live && radio.mic == "Mic off")
          }
          checkRoutes()
          // The simulator has no headset. Never let Headset only use the
          // available speaker while the network session remains open.
          radio.changeRoute(.headset)
          precondition(radio.paused && radio.connected && !radio.permitted && !radio.ready)
          radio.resumeAudio()
          precondition(radio.paused && radio.connected && !radio.ready && !radio.live)
          interrupt(.began)
          interrupt(.ended, true)
          precondition(radio.paused && !radio.ready && radio.connected)
          radio.changeRoute(.phone)
          precondition(radio.ready && !radio.paused && radio.connected && !radio.permitted)

          NotificationCenter.default.post(
            name: AVAudioSession.mediaServicesWereResetNotification, object: session)
          precondition(radio.paused && radio.connected && !radio.ready && !radio.permitted)
          // A later call must not clear an earlier route or media failure.
          interrupt(.began)
          interrupt(.ended, true)
          precondition(radio.paused && !radio.ready && radio.connected)
          radio.retryAudio()
          precondition(radio.ready && radio.connected && !radio.paused)
          interrupt(.began)
          precondition(!radio.ready && radio.paused && radio.connected)
          interrupt(.ended, true)
          precondition(radio.ready && radio.connected && !radio.paused)
          interrupt(.began)
          interrupt(.ended)
          precondition(!radio.ready && radio.paused && radio.connected)
          interrupt(.began)
          interrupt(.ended, true)
          precondition(radio.paused && !radio.ready && radio.connected)
          radio.retryAudio()
          precondition(radio.ready && radio.connected && !radio.paused)
          interrupt(.began)
          NotificationCenter.default.post(
            name: AVAudioSession.mediaServicesWereResetNotification, object: session)
          interrupt(.ended, true)
          precondition(!radio.ready && radio.paused && radio.connected)
          radio.retryAudio()
          interrupt(.began)
          radio.resumeAudio()
          precondition(!radio.ready && radio.paused)
          // No end event. Only the user-initiated retry can clear this.
          radio.retryAudio()
          precondition(radio.ready && radio.connected && !radio.paused)
          interrupt(.ended, false)
          precondition(radio.ready && !radio.paused)
          interrupt(.began)
          radio.stop("Disconnected")
          interrupt(.ended, true)
          precondition(!radio.ready && !radio.connected && !radio.pending)
          timer.invalidate()
          report("passed")
        default: break
        }
      }
    }
  }
#endif

#if targetEnvironment(simulator)
  extension Link {
    // Match Android DmrHandoffTest.crossedCalls on the simulator loopback session.
    func checkRapidDMR() {
      let oldReceive = receive
      let oldEnd = turnEnded
      defer {
        receive = oldReceive
        turnEnded = oldEnd
      }
      var result = [String]()
      receive = { [weak self] b in
        result.append((self?.terminal.caller ?? "?") + "/" + String(b.first ?? 255))
      }
      turnEnded = { result.append("-") }
      let peer = Terminal()
      let a: Bytes = [0, 0, 4, 0, 0, 91, 0, 0, 11]
      let b: Bytes = [0, 0, 4, 0, 0, 91, 0, 0, 22]
      func packet(_ n: UInt32, _ type: Int, _ body: Bytes) {
        peer.voice = n
        self.accept(peer.frame(type, body))
      }
      func voice(_ n: UInt32, _ sample: UInt8) {
        packet(n, 0x920, Bytes(repeating: sample, count: 27))
      }
      for base: UInt32 in [0, 1234, .max - 2, .max - 1, 0x7fff_fffd, 0x7fff_ffff] {
        for ended in [true, false] {
          for late in 0..<4 {
            result.removeAll()
            packet(base, 0x911, a)
            voice(base &+ 1, 1)
            if ended { packet(base &+ 2, 0x912, a) }
            packet(base &+ 3, 0x911, b)
            packet(base &+ 3, 0x911, b)
            if late == 0 { voice(base &+ 1, 1) }
            if late == 1 { packet(base, 0x911, a) }
            if late == 2 { packet(base &+ 2, 0x912, []) }
            voice(base &+ 5, 5)
            voice(base &+ 4, 4)
            if late == 3 { packet(base &+ 2, 0x912, []) }
            packet(base &+ 6, 0x912, b)
            precondition(result == ["11/1", "-", "22/4", "22/5", "-"])
            packet(base, 0x911, a)
            voice(base &+ 1, 7)
            packet(base &+ 2, 0x912, a)
            precondition(result.suffix(2) == ["11/7", "-"] && terminal.caller == nil)
          }
        }
      }
    }
    private func checkQueuedRadio() {
      var packets = [Bytes]()
      if station.profile != nil {
        var packet = Bytes(repeating: 0, count: 55)
        packet.replaceSubrange(0..<4, with: "DMRD".bytes)
        packet[7] = 11
        packet.replaceSubrange(8...10, with: station.tg.triple)
        packet[19] = 42
        for i: UInt8 in [0, 1, 3, 4] {
          packet[4] = i
          packet[15] = i == 0 ? 33 : 16
          packets.append(packet)
        }
      } else if station.dmr {
        var peer = station
        peer.radioID = "1987654"
        let server = Terminal()
        packets.append(server.frame(0x911, peer.header))
        for n: UInt32 in [1, 3, 4] {
          server.voice = n
          packets.append(server.frame(0x920, Bytes(repeating: UInt8(n), count: 27)))
        }
      } else if station.ref || station.xrf {
        var peer = station
        peer.call = "N0XYZ"
        for n: UInt32 in [0, 1, 3, 4] {
          let audio = n == 0 ? [] : Bytes(repeating: UInt8(n), count: 9)
          packets.append(peer.xrf ? peer.packet(77, n, audio) : peer.dplus(77, n, audio))
        }
      } else if station.nxdn {
        let peer = NXDN(call: "N0XYZ", source: 54321, group: station.nxRadio.group)
        packets = [peer.packet(.header)!, peer.packet(.voice, 0, NXDNChecks.sample(0))!,
                   peer.packet(.voice, 1, NXDNChecks.sample(1))!]
      } else if station.p25 {
        let peer = P25(source: 7654321, group: station.p25Radio.group)
        for n: UInt32 in 0...17 {
          packets.append(peer.packet(n, Bytes(repeating: UInt8(n), count: 11)))
        }
      } else if station.fusion {
        let peer = Fusion("AB1CD")
        for n in [1, 3, 4] {
          packets.append(peer.packet(.voice, n, Bytes(repeating: 0, count: 245)))
        }
      } else {
        let peer = M17("AB1CD", station.m17Code!)
        for n: UInt32 in [0, 2, 3] {
          packets.append(peer.packet(42, n, Bytes(repeating: UInt8(n), count: 16), false))
        }
      }
      var received = [Bytes](), activityCount = 0
      receive = { received.append($0) }
      activity = { activityCount += 1 }
      let before = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) - 1
      discardBufferedSpeech()
      for packet in packets.dropLast() { accept(packet, receivedAt: before) }
      precondition(received.isEmpty && activityCount == 0)
      accept(packets.last!, receivedAt: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.45) {
        precondition(received.count == 1 && !received[0].isEmpty, "Queued audio reached playback or fresh voice lost")
        self.close()
      }
    }
    func checkPreferredDigital() -> Bool {
      if CommandLine.arguments.contains("-resumeRadio") {
        failed = { preconditionFailure($0) }
        online = { [weak self] in DispatchQueue.main.async { self?.checkQueuedRadio() } }
        start()
        return true
      }
      if CommandLine.arguments.contains("-openingMove") {
        let empty = CommandLine.arguments.contains("-emptyOpening")
        var sentEnd = false
        var joins = 0, received = 0, retries = 0
        failed = { preconditionFailure($0) }
        receive = { if !$0.isEmpty { received += 1 } }
        recovering = { delay in
          retries += 1
          precondition(delay == 1 && retries == 1)
          precondition(empty ? sentEnd && received == 0 : received > 0)
        }
        online = { [weak self] in
          guard let self else { return }
          joins += 1
          if joins == 2 {
            precondition(retries == 1)
            DispatchQueue.main.async { self.close() }
            return
          }
          DispatchQueue.main.async {
            if self.station.dmr && self.station.profile == nil {
              var peer = self.station
              peer.radioID = "1987654"
              let server = Terminal()
              self.accept(server.frame(0x911, peer.header))
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.12) {
                sentEnd = empty
                self.accept(empty ? server.frame(0x912) : server.frame(0x920, Bytes(0..<27)))
              }
            } else if self.station.profile != nil {
              var packet = Bytes(repeating: 0, count: 55)
              packet.replaceSubrange(0..<4, with: "DMRD".bytes)
              packet[7] = 11
              packet.replaceSubrange(8...10, with: self.station.tg.triple)
              packet[15] = 33
              packet[19] = 42
              self.accept(packet)
              packet[4] = 1
              packet[15] = empty ? 34 : 16
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.12) { [packet] in
                sentEnd = empty
                self.accept(packet)
              }
            } else if self.station.nxdn {
              let peer = NXDN(call: "N0XYZ", source: 54321, group: self.station.nxRadio.group)
              self.accept(peer.packet(.header)!)
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.12) {
                if empty {
                  let other = NXDN(call: "N0DEF", source: 100, group: peer.group)
                  self.accept(other.packet(.end)!)
                  precondition(self.handoffPendingForTest && retries == 0)
                }
                sentEnd = empty
                self.accept(empty ? peer.packet(.end)! : peer.packet(.voice, 0, NXDNChecks.sample(0))!)
              }
            } else if self.station.ref || self.station.xrf {
              var peer = self.station
              peer.call = "N0XYZ"
              if self.station.xrf {
                precondition(!self.writable && !self.canKey)
                self.speak(Bytes(0..<9))
                self.accept(peer.packet(77, 0))
              } else {
                self.accept(peer.dplus(77, 0))
              }
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.12) { [peer] in
                sentEnd = empty
                self.accept(peer.xrf ? peer.packet(77, 1, Bytes(0..<9), end: empty)
                  : peer.dplus(77, 1, Bytes(0..<9), end: empty))
              }
            } else if self.station.p25 {
              let radio = P25(source: 7654321, group: self.station.p25Radio.group)
              let word = Bytes(repeating: 0, count: 11)
              self.accept(radio.packet(0, word))
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.18) {
                for i: UInt32 in 1...17 { self.accept(radio.packet(i, word)) }
              }
            } else if self.station.fusion {
              self.accept(Fusion("AB1CD").packet(.voice, 2, Bytes(repeating: 0, count: 245)))
            } else {
              let radio = M17("AB1CD", self.station.m17Code!)
              self.accept(radio.packet(42, 1, Bytes(repeating: 0, count: 16), false))
            }
            precondition(received == 0)
            self.preferredPathChanged(true)
            self.preferredPathChanged(true)
            precondition(self.handoffPendingForTest && !self.canKey && retries == 0)
            if empty {
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.45) {
                precondition(sentEnd && retries == 1 && received == 0)
              }
            }
          }
        }
        start()
        return true
      }
      if CommandLine.arguments.contains("-withdrawPoll") {
        var transitions = [Bool]()
        failed = { preconditionFailure($0) }
        recovering = { _ in preconditionFailure("Premature reconnect") }
        freshnessChanged = { [weak self] blocked in
          transitions.append(blocked)
          if transitions.count == 3 {
            precondition(transitions == [true, false, true])
            DispatchQueue.main.async { self?.close() }
          }
        }
        online = { [weak self] in
          DispatchQueue.main.async { self?.withdrawNearPollDeadlineForTest() }
        }
        start()
        return true
      }
      if CommandLine.arguments.contains("-pollCadence") {
        precondition(station.p25 || station.fusion || station.nxdn || station.profile != nil)
        var joins = 0
        var stale = false
        failed = { preconditionFailure($0) }
        freshnessChanged = { [weak self] blocked in
          if blocked {
            let elapsed = self?.controlAgeForTest ?? 0
            precondition((10.95...11.75).contains(elapsed))
          }
          stale = blocked
        }
        recovering = { [weak self] _ in
          precondition(stale && joins == 1)
          precondition((self?.sessionDeadlineMoves ?? 0) >= 1)
        }
        online = { [weak self] in
          joins += 1
          if joins == 2 { DispatchQueue.main.async { self?.close() } }
        }
        start()
        return true
      }
      guard CommandLine.arguments.contains("-preferNetwork") else { return false }
      var attempts = 0
      var retries = 0
      failed = { preconditionFailure($0) }
      recovering = { delay in
        retries += 1
        precondition(delay == 1 && retries == 1)
      }
      online = { [weak self] in
        guard let self else { return }
        attempts += 1
        precondition(writable)
        if attempts == 1 {
          let width = Codec.liveWidth(linear: false, m17: station.m17, p25: station.p25)
          let speech = Bytes(repeating: 42, count: station.framesPerPacket * width)
          if CommandLine.arguments.contains("-advisoryMove") {
            let withdraw = CommandLine.arguments.contains("-withdrawMove")
            if !withdraw { pathPreference(true) }
            speak(speech)
            if withdraw { pathPreference(true) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) {
              precondition(self.writable && retries == 0)
              self.speak(Bytes(repeating: 43, count: speech.count), final: self.station.m17)
              self.finish()
              if withdraw {
                self.pathPreference(false)
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) {
                  precondition(self.writable && retries == 0)
                  self.pathPreference(true)
                }
              }
            }
            return
          }
          if !CommandLine.arguments.contains("-idleMove") { speak(speech) }
          preferredPathChanged(true)
          preferredPathChanged(true)
          precondition(!writable && retries == 1)
          speak(speech)
          finish()
        } else {
          precondition(attempts == 2 && retries == 1)
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { self.close() }
        }
      }
      start()
      return true
    }
  }
  enum HomebrewCheck {
    static func rapidReplies(_ station: Station) {
      var rx = HomebrewReceiver()
      var events = [String]()
      var speaking = false
      func finish() {
        if speaking { events.append("-") }
        speaking = false
      }
      func collect(_ frames: [HomebrewReceiver.Speech]) {
        for i in frames.indices {
          if rx.newStreamOffset == i { finish() }
          let (caller, bytes) = frames[i]
          if let marker = bytes.first { events.append(caller + "/" + String(marker)) }
          speaking = true
        }
        if rx.newStreamOffset == frames.count || rx.turnClosed { finish() }
      }
      func reset(_ slot: UInt8 = 0) {
        rx = HomebrewReceiver()
        events.removeAll()
        speaking = false
        send(11, 10, 50, slot | 1, 0)
      }
      func send(_ id: UInt8, _ stream: UInt8, _ n: UInt8, _ flags: UInt8, _ ms: Int) {
        var packet = Bytes(repeating: 0, count: 55)
        packet.replaceSubrange(0..<4, with: "DMRD".bytes)
        packet[4] = n
        packet[7] = id
        packet.replaceSubrange(8...10, with: station.tg.triple)
        packet[15] = flags
        packet[19] = stream
        packet[20] = n
        collect(rx.parse(packet, station, now: Double(ms) / 1000))
      }
      func tick(_ ms: Int) { collect(rx.drain(Double(ms) / 1000)) }
      for slot: UInt8 in [0, 128] {
        for delay in 0...75 {
          for header in [false, true] {
            rx = HomebrewReceiver()
            events.removeAll()
            speaking = false
            send(11, 10, 2, slot | 1, 0)
            precondition(events.isEmpty && rx.bufferedOpening(0) == 0.075)
            send(11, 10, 2, slot | 1, delay / 2)
            if header { send(11, 10, 0, slot | 33, delay / 2) }
            send(11, 10, 1, slot | 16, delay)
            precondition(events == ["11/1", "11/2"] && rx.due == nil)
            send(11, 10, 3, slot | 34, 80)
            send(22, 11, 2, slot | 1, 100)
            send(22, 11, 2, slot | 1, 174)
            tick(174)
            precondition(events == ["11/1", "11/2", "-"])
            tick(175)
            precondition(events.last == "22/2")
            send(22, 11, 1, slot | 16, 176)
            send(22, 11, 3, slot | 34, 180)
            precondition(events == ["11/1", "11/2", "-", "22/2", "-"])
          }
        }
      }
      // Recovery can split a headerless reply while the previous
      // stream is still open. Only the post-resume suffix should play.
      for slot: UInt8 in [0, 128] {
        for first: UInt8 in [1, 2] {
          for cutoff: UInt8 in [1, 2] {
            for header in [false, true] {
              reset(slot)
              send(22, 11, first, slot | (first == 1 ? 16 : 1), 10)
              if cutoff == 2 { send(22, 11, 3 - first, slot | (first == 1 ? 1 : 16), 65) }
              rx.skipBufferedSpeech(0.07)
              if header { send(22, 11, 0, slot | 33, 72) }
              send(22, 11, 1, slot | 16, 75)
              send(22, 11, 2, slot | 1, 80)
              send(22, 11, 3, slot | 2, 110)
              tick(125)
              send(22, 11, 4, slot | 34, 150)
              let suffix = first == 1 && cutoff == 1 ? ["22/2", "22/3"] : ["22/3"]
              precondition(events == ["11/50", "-"] + suffix + ["-"], "After resume: \(events)")
              precondition(rx.turnClosed && rx.due == nil)
            }
          }
        }
      }
      for base: UInt8 in [1, 253, 254, 255] {
        for delay in [74, 75, 76, 110] {
          for flags: UInt8 in [0, 128] {
            rx = HomebrewReceiver()
            events.removeAll()
            speaking = false
            send(11, 10, base, flags | 1, 0)
            send(11, 10, base &+ 2, flags | 1, 10)
            send(11, 10, base &+ 3, flags | 34, 11)
            send(11, 10, base &+ 1, flags | 1, 10 + delay)
            precondition(events == [base, base &+ 1, base &+ 2].map { "11/" + String($0) } + ["-"])
            precondition(rx.turnClosed && rx.due == nil)
            for tail in [false, true] {
              rx = HomebrewReceiver()
              events.removeAll()
              speaking = false
              send(11, 10, base, flags | 1, 0)
              send(11, 10, base &+ 3, flags | (tail ? 34 : 1), 10)
              send(11, 10, base &+ 2, flags | 1, 10 + delay)
              tick(130)
              let suffix = tail ? "-" : "11/" + String(base &+ 3)
              precondition(events == ["11/" + String(base), "11/" + String(base &+ 2), suffix])
              precondition(rx.turnClosed == tail && rx.due == nil)
            }
          }
        }
      }
      rx = HomebrewReceiver()
      events.removeAll()
      speaking = false
      send(11, 10, 0, 33, 0)
      send(11, 10, 0, 33, 500)
      precondition(rx.bufferedOpening(0.5) == 0.25 && rx.bufferedOpening(0.75) == 0)
      send(11, 10, 1, 34, 510)
      precondition(rx.bufferedOpening(0.51) == 0)
      for offset in 0...750 {
        for mode in 0..<6 {
          reset()
          let first: UInt8 = mode % 2 == 0 ? 1 : 2
          for n in [first, 3 - first] {
            let t = offset + (n == first ? 0 : 60)
            for _ in 0..<2 { send(22, 11, n, n == 1 ? 16 : mode >= 4 ? 34 : 1, t) }
            if n == first && mode / 2 == 1 { send(22, 11, 0, 33, t + 10) }
          }
          tick(offset + 220)
          if mode < 4 { send(22, 11, 3, 34, offset + 230) }
          precondition(
            events
              == (mode >= 4 ? ["11/50", "-", "22/1", "-"] : ["11/50", "-", "22/1", "22/2", "-"]))
        }
      }
      for slot: UInt8 in [0, 128] {
        for id: UInt8 in [11, 22] {
          for first: UInt8 in [1, 2] {
            for endAt in 0...2 {
              for header in [false, true] {
                for short in [false, true] {
                  reset(slot)
                  for (step, n) in [first, 3, 3 - first].enumerated() {
                    let t = 10 + step * 15
                    let kind: UInt8 = n == 1 ? 16 : n == 3 && short ? 34 : n - 1
                    for dt in 0...1 { send(id, 11, n, slot | kind, t + dt) }
                    if step == endAt { for dt in 2...3 { send(11, 10, 51, slot | 34, t + dt) } }
                    if header && step == 1 { send(id, 11, 0, slot | 33, t + 4) }
                  }
                  if !short { send(id, 11, 4, slot | 34, 60) }
                  tick(220)
                  let who = String(id) + "/"
                  let expected =
                    ["11/50", "-", who + "1", who + "2"] + (short ? [] : [who + "3"]) + ["-"]
                  precondition(events == expected)
                }
              }
            }
          }
        }
      }
      reset()
      send(22, 11, 1, 16, 10)
      send(22, 11, 2, 1, 70)
      precondition(rx.due == 0.12)
      rx.skipBufferedSpeech(0.09)
      tick(150)
      precondition(rx.due == nil && events == ["11/50", "-"])
      send(22, 11, 2, 1, 160)
      send(22, 11, 3, 2, 170)
      precondition(events == ["11/50", "-", "22/3"])
      // A pending end must still retire its stream without replay.
      reset()
      send(22, 11, 1, 16, 10)
      send(22, 11, 2, 34, 70)
      rx.skipBufferedSpeech(0.09)
      tick(150)
      send(22, 11, 1, 16, 160)
      precondition(rx.turnClosed && rx.due == nil && events == ["11/50", "-"])
      reset()
      send(22, 11, 0, 161, 10)
      send(22, 11, 1, 144, 20)
      send(22, 11, 2, 129, 70)
      tick(200)
      precondition(events == ["11/50"] && rx.due == nil)
      for first: UInt8 in [1, 2] {
        reset()
        send(22, 11, first, first == 1 ? 16 : 1, 10)
        send(11, 10, 51, 34, 20)
        send(22, 11, 3, 2, 30)
        send(22, 11, 4, 34, 50)
        tick(104)
        precondition(events == (first == 1 ? ["11/50", "-", "22/1"] : ["11/50", "-"]))
        tick(106)
        precondition(events == ["11/50", "-", "22/" + String(first), "22/3", "-"])
        send(22, 11, 0, 33, 110)
        send(22, 11, 2, 1, 115)
        precondition(rx.turnClosed && rx.due == nil)
      }
      for slot: UInt8 in [0, 128] {
        for first: UInt8 in [1, 2] {
          for mode in 0..<5 {
            reset(slot)
            send(22, 11, first, slot | (first == 1 ? 16 : 1), first == 1 ? 10 : 70)
            send(22, 11, 3, slot | 2, 130)
            tick(160)
            send(22, 11, 3, slot | 2, 175)
            precondition(events == ["11/50"])
            if mode == 4 { send(11, 10, 51, slot | 2, 180) }
            send(22, mode == 3 ? 12 : 11, 4, slot | (mode == 1 ? 34 : 3), mode == 2 ? 210 : 190)
            tick(290)
            if mode >= 2 {
              precondition(events == (mode == 4 ? ["11/50", "11/51"] : ["11/50"]))
              continue
            }
            if mode == 0 { send(22, 11, 5, slot | 34, 300) }
            let start = ["11/50", "-", "22/" + String(first), "22/3"]
            precondition(events == start + (mode == 0 ? ["22/4", "-"] : ["-"]))
          }
        }
      }
      reset()
      send(22, 11, 1, 16, 10)
      send(22, 11, 3, 2, 30)
      tick(160)
      send(22, 11, 0, 33, 170)
      precondition(events == ["11/50", "-"] && rx.due == nil)
    }
    private static func checkLoginReceipt() {
      for mode in ["REWIND", "DPlus", "M17"] {
        var station = Station(dmr: mode == "REWIND", call: "N0ABC", reflector: "REF001",
          radioID: "1234567", group: "91", secret: "fixture")
        if mode == "M17" { station.m17Code = "M17-M17 C" }
        let link = Link(station)
        let reply: Bytes
        if mode == "REWIND" {
          let peer = Terminal()
          link.accept(peer.frame(2, [1, 2, 3, 4]))
          link.accept(peer.frame(0))
          reply = peer.frame(0x901, station.subscription)
        } else if mode == "DPlus" {
          link.accept(link.hello)
          reply = [8, 192, 4, 0] + "OKRW".bytes
        } else {
          reply = "ACKN".bytes
        }
        var ageAtLogin = -1.0
        link.online = { [weak link] in
          guard let link else { return }
          ageAtLogin = link.controlAgeForTest
          // Model the main queue stalling while Home updates audio.
          link.ageForTest(12)
        }
        link.accept(reply, receivedAt: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) - 2_000_000_000)
        precondition((2..<3).contains(ageAtLogin), "Lost login age " + mode + " " + String(ageAtLogin))
        var stale = false
        link.freshnessChanged = { stale = $0 }
        link.checkFreshness()
        precondition(link.controlAgeForTest >= 12 && stale, "Renewed after callback " + mode)
        link.close()
      }
    }
    private static func checkMediaIsolation() {
      for mode in ["REWIND", "DPlus", "M17"] {
        let dmr = mode == "REWIND"
        var s = Station(
          dmr: dmr, call: "N0ABC", reflector: "REF001", radioID: "1234567", group: "91",
          secret: "fixture")
        if mode == "M17" { s.m17Code = "M17-M17 C" }
        let link = Link(s)
        var peer = s
        peer.call = "N0XYZ"
        peer.radioID = "1987654"
        let server = Terminal()
        var stale = false
        var received = 0
        link.freshnessChanged = { stale = $0 }
        link.receive = { if !$0.isEmpty { received += 1 } }
        let heartbeat: Bytes
        if dmr {
          link.accept(server.frame(2, [1, 2, 3, 4]))
          link.accept(server.frame(0))
          link.accept(server.frame(0x901, s.subscription))
          precondition(link.openingForTest == 0)
          let header = server.frame(0x911, peer.header)
          link.accept(header)
          let opening = link.openingForTest
          precondition(opening > 0 && opening <= RadioDeadline.rewindIdle)
          link.accept(header)
          precondition(link.openingForTest <= opening && received == 0)
          heartbeat = server.frame(0)
        } else if mode == "M17" {
          link.accept("ACKN".bytes)
          heartbeat = "PING".bytes + M17.address("M17-M17 C")
        } else {
          link.accept(link.hello)
          link.accept([8, 192, 4, 0] + "OKRW".bytes)
          link.accept(peer.dplus(77, 0))
          let opening = link.openingForTest
          precondition(opening > 0 && opening <= RadioDeadline.dplusIdle)
          link.accept(peer.dplus(77, 0))
          precondition(link.openingForTest <= opening && received == 0)
          heartbeat = [3, 96, 0]
        }
        link.ageForTest(12)
        link.checkFreshness()
        precondition(stale && link.writable)
        for i in 0..<4 {
          let frame =
            dmr
            ? server.frame(0x920, Bytes(0..<27))
            : mode == "M17"
              ? M17(peer.call, "M17-M17 C").packet(77, UInt32(i), Bytes(0..<16), false)
              : peer.dplus(77, UInt32(i + 1), Bytes(0..<9))
          link.accept(frame)
          link.accept(frame)
        }
        precondition(link.openingForTest == 0)
        precondition(received == 4 && stale, "Speech changed control readiness: " + mode)
        if dmr {
          link.accept(heartbeat)
          precondition(stale)
          precondition(link.openingForTest == 0)
          link.simulateRadioSleepForTest()
          link.accept(heartbeat)
          precondition(stale)
          link.expectRewindReplyForTest()
          link.accept(heartbeat, receivedAt: 1)
          precondition(stale, "queued reply restored REWIND PTT")
        }
        link.accept(heartbeat)
        precondition(!stale)
        if dmr {
          link.checkPollReturnForTest(heartbeat)
          link.delayedDMRReplyForTest(heartbeat)
          link.ageForTest(12)
          link.checkFreshness()
          link.accept(heartbeat)
          precondition(stale)
        }
        link.close()
      }
    }
    private static func checkLoginBoundary(_ station: Station) {
      let bm = station.profile == nil
      let peer = Terminal()
      let challenge = bm ? peer.frame(2, [1, 2, 3, 4]) : "RPTACK".bytes + [1, 2, 3, 4]
      let ack = bm ? peer.frame(0) : "RPTACK".bytes + station.address
      let refusal = bm ? peer.frame(1) : "MSTNAK".bytes
      for phase in 0...2 {
        let slept = Link(station)
        var expired = false
        slept.failed = { _ in expired = true }
        if phase > 0 { slept.accept(challenge) }
        if phase > 1 { slept.accept(ack) }
        slept.sleepDuringLoginForTest()
        slept.accept(phase == 0 ? challenge : ack)
        precondition(expired && !slept.writable, "DMR login survived sleep")
        let link = Link(station)
        var failures = [String]()
        link.failed = { failures.append($0) }
        link.online = { preconditionFailure("Expired login connected") }
        if phase >= 1 { link.accept(challenge) }
        if phase == 2 { link.accept(ack) }
        link.ageForTest(19)
        if phase == 0 {
          link.accept(challenge)
          precondition(failures.count == 1 && failures[0].contains("expired"))
        } else {
          link.accept(refusal)
          precondition(failures.count == 1 && failures[0].contains("declined"))
        }
        precondition(!link.writable)
        link.close()
      }
    }
    private static func checkRewindTimeouts() {
      let s = Station(dmr: true, call: "N0ABC", radioID: "1234567", group: "91", secret: "fixture")
      checkLoginBoundary(s)
      let subscription = Link(s)
      let server = Terminal()
      subscription.accept(server.frame(2, [1, 2, 3, 4]))
      subscription.accept(server.frame(0))
      let joined = server.frame(0x901, s.subscription)
      subscription.accept(joined, receivedAt: 1)
      precondition(!subscription.writable, "Queued subscription enabled PTT")
      subscription.accept(joined)
      precondition(subscription.writable)
      subscription.checkQueuedSwitchForTest()
      subscription.close()
      for waitForSubscription in [false, true] {
        let peer = Terminal()
        let link = Link(s)
        var failures = 0
        link.failed = { _ in failures += 1 }
        link.online = { preconditionFailure("Late REWIND login accepted") }
        link.accept(peer.frame(2, [1, 2, 3, 4]))
        if waitForSubscription { link.accept(peer.frame(0)) }
        link.ageForTest(19)
        link.accept(peer.frame(0))
        link.accept(peer.frame(0x901, s.subscription))
        precondition(failures == 1 && !link.writable)
      }
    }

    static var clients = [Link]()
    static func run() {
      checkLoginReceipt()
      checkMediaIsolation()
      checkRewindTimeouts()
      if CommandLine.arguments.contains("-rewindOpening") {
        let client = Link(Station(dmr: true, call: "N0ABC", dmrHost: "127.0.0.1",
          radioID: "1234567", group: "91", secret: "fixture"))
        clients.append(client)
        precondition(client.checkPreferredDigital())
        return
      }
      var ids = Set<String>()
      for (index, network) in [RadioNetwork.tgif, .freedmr, .systemx, .adn].enumerated() {
        let favorite = Favorite.parse("9990", network: network)!
        precondition(ids.insert(favorite.id).inserted && favorite.title == "TG 9990")
        var s = Station(
          dmr: true, call: "N0ABC", radioID: "1234567", group: "9990", secret: "wrong-network")
        s.profile = DMRProfile(
          network: network, server: network == .tgif ? network.defaultHost : "127.0.0.1",
          port: String(62031 + index), suffix: "0" + String(index), key: network.rawValue)
        precondition(s.valid && !s.parrot && s.config.count == 302)
        checkLoginBoundary(s)
        rapidReplies(s)
        var rx = HomebrewReceiver()
        var source = s
        source.radioID = "1987654"
        let sample = Bytes(0..<27)
        let head = source.packet(23, 0)
        let first = source.packet(23, 1, sample)
        let second = source.packet(23, 2, sample)
        precondition(rx.parse(head, s, now: 1).isEmpty)
        precondition(rx.parse(second, s, now: 1.01).isEmpty)
        precondition(rx.drain(1.08).isEmpty && rx.drain(1.09).count == 1)
        precondition(rx.parse(first, s, now: 1.11).isEmpty)
        precondition(rx.parse(source.packet(23, 3, end: true), s, now: 1.12).isEmpty)
        precondition(rx.parse(first, s, now: 1.15).isEmpty)
        var other = first
        other[10] ^= 1
        precondition(rx.parse(other, s, now: 3).isEmpty)
        var privateCall = first
        privateCall[15] |= 64
        precondition(rx.parse(privateCall, s, now: 3).isEmpty)
        var wrap = first
        wrap[4] = 255
        precondition(rx.parse(wrap, s, now: 3.1).count == 1)
        wrap[4] = 0
        precondition(rx.parse(wrap, s, now: 3.16).count == 1)
        // With a real end marker, delayed speech cannot resurrect a call.
        var gap = HomebrewReceiver()
        func burst(_ serial: UInt32, _ time: Double) -> [HomebrewReceiver.Speech] {
          gap.parse(source.packet(32, serial, sample), s, now: time)
        }
        precondition(burst(1, 1).count == 1)
        precondition(burst(3, 1.12).isEmpty)
        precondition(gap.drain(1.19).isEmpty)
        let one = gap.drain(1.20)
        precondition(
          one.count == 4 && one.prefix(3).allSatisfy { $0.1.isEmpty } && one.last?.1 == sample)
        precondition(burst(2, 1.21).isEmpty)
        precondition(burst(6, 1.30).isEmpty && gap.drain(1.38).count == 7)
        precondition(burst(20, 2.14).count == 1)
        precondition(burst(19, 3.1).isEmpty)
        precondition(burst(40, 3.2).count == 1)
        precondition(gap.parse(source.packet(32, 41, end: true), s, now: 3.26).isEmpty)
        precondition(burst(42, 4.1).isEmpty)
        gap = HomebrewReceiver()
        precondition(burst(1, 5).count == 1 && burst(3, 5.01).isEmpty)
        var delayed = HomebrewReceiver()
        _ = delayed.parse(source.packet(32, 1, sample), s, now: 1)
        _ = delayed.parse(source.packet(32, 3, sample), s, now: 1.01, age: 1.15)
        _ = delayed.parse(source.packet(32, 4, sample), s, now: 1.02)
        precondition(delayed.drain(1.1).count == 1 && delayed.due == nil)
        gap.skipBufferedSpeech(5.02)
        precondition(gap.due == nil && burst(2, 5.03).isEmpty && burst(4, 5.04).count == 1)
        // A late header or unrelated end must not evict the quiet successor.
        var turns = HomebrewReceiver()
        precondition(turns.parse(first, s, now: 10).count == 1)
        let next = source.packet(24, 0)
        precondition(turns.parse(next, s, now: 10.1).isEmpty && turns.newStreamOffset == 0)
        let fresh = source.packet(24, 1, sample)
        precondition(turns.parse(fresh, s, now: 10.2).count == 1)
        precondition(turns.parse(head, s, now: 11).isEmpty && turns.newStreamOffset == nil)
        precondition(turns.parse(source.packet(25, 3, end: true), s, now: 11.01).isEmpty)
        precondition(!turns.turnClosed && turns.parse(fresh, s, now: 11.02).isEmpty)
        precondition(turns.parse(source.packet(24, 2, sample), s, now: 11.03).count == 1)
        // A delayed end and its queued speech can drain alongside a headerless reply.
        precondition(turns.parse(source.packet(24, 4, sample), s, now: 11.04).isEmpty)
        precondition(turns.parse(source.packet(24, 5, end: true), s, now: 11.05).isEmpty)
        let mixed = turns.parse(source.packet(26, 1, sample), s, now: 11.14)
        precondition(mixed.count == 5 && turns.newStreamOffset == 4)
        let reject = Link(s)
        var declined = false
        reject.failed = { _ in declined = true }
        reject.online = { preconditionFailure("Wrong endpoint accepted") }
        reject.accept("RPTACK".bytes + [1, 2, 3, 4])
        reject.accept("RPTACK".bytes + [0, 0, 0, 0])
        reject.accept("RPTACK".bytes + s.address)
        reject.accept("MSTNAK".bytes)
        precondition(declined)
        let ack = "RPTACK".bytes + s.address
        let pong = "MSTPONG".bytes + s.address
        let pending = Link(s)
        var readyCount = 0
        pending.online = { readyCount += 1 }
        pending.accept("RPTACK".bytes + [1, 2, 3, 4])
        pending.accept(ack)
        pending.accept(pong)
        for _ in 0..<4 { pending.accept(ack) }
        pending.accept("MSTPONG".bytes + [0, 0, 0, 0])
        pending.accept(pong, receivedAt: 1)
        precondition(!pending.writable && readyCount == 0)
        pending.accept(pong)
        pending.accept(pong)
        precondition(pending.writable && readyCount == 1)
        var blocked = false
        pending.freshnessChanged = { blocked = $0 }
        pending.checkPollReturnForTest(pong)
        pending.simulateRadioSleepForTest()
        precondition(blocked)
        pending.accept(pong)
        precondition(blocked)
        pending.pollHomebrewForTest()
        pending.accept(pong, receivedAt: 1)
        precondition(blocked, "queued reply restored Homebrew PTT")
        pending.accept(pong, receivedAt: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW))
        precondition(!blocked && readyCount == 1)
        pending.simulateRadioSleepForTest(age: 12)
        pending.delayedDMRReplyForTest(pong)
        precondition(!blocked && readyCount == 1)
        pending.close()
        for proofOnly in [true, false] {
          let late = Link(s)
          var failures = 0
          late.failed = { _ in failures += 1 }
          late.online = { preconditionFailure("Late DMR response accepted") }
          late.accept("RPTACK".bytes + [1, 2, 3, 4])
          if !proofOnly {
            late.accept(ack)
            late.accept(ack)
          }
          late.ageForTest(19)
          late.accept(proofOnly ? ack : pong)
          late.accept(ack)
          late.accept(pong)
          precondition(failures == 1 && !late.writable)
        }
        let client = Link(s)
        clients.append(client)
        if client.checkPreferredDigital() { continue }
        let voice = Bytes(0..<27)
        var received = 0
        var boundaries = [Int]()
        client.online = { [weak client] in
          DispatchQueue.main.asyncAfter(deadline: .now() + 6) {
            client?.speak(voice)
            client?.speak(Array(voice.reversed()))
            client?.finish()
          }
        }
        client.receive = { [weak client] b in
          precondition(client?.terminal.caller == (received < 8 ? "66051" : "66052"))
          let expected: [Bytes] = [
            voice, Array(voice.reversed()), [], [], [], voice,
            voice, Array(voice.reversed()), voice,
          ]
          precondition(received < expected.count && b == expected[received])
          received += 1
        }
        client.turnEnded = { [weak client] in
          boundaries.append(received)
          precondition(boundaries == Array([6, 8, 9].prefix(boundaries.count)))
          if boundaries.count == 3 { client?.close() }
        }
        client.failed = { _ in preconditionFailure("Homebrew loop failed") }
        client.start()
      }
    }
  }
#endif

#if targetEnvironment(simulator)
  extension Checks {
    private static func checkQuietTails() -> String {
      // Exercise all partial final bursts, including the 7-bit YSF wrap.
      for count in [1, 2, 3, 4, 5, 641] {
        let source = (0..<(count * 160)).map { i in Int16((i * 71) % 26000 - 13000) }
        let reference = VoiceComparison.dmr.pair(source, db: -12)!
        for mode in [VoiceComparison.fusion, .nxdn] {
          let result = mode.pair(source, db: -12)!
          precondition(result.filtered == reference.filtered && result.decoded == reference.decoded)
        }
      }
      // Same voiced input and 800 ms of silence through the actual comparison buttons.
      let tone = (0..<8000).map { i in Int16(18000 * sin(2 * Double.pi * 180 * Double(i) / 8000)) }
      let input = tone + [Int16](repeating: 0, count: 6400)
      var report = ""
      var dmr = [Float]()
      for mode in [VoiceComparison.dmr, .fusion, .nxdn, .p25, .m17, .m17Low] {
        let output = mode.render(input, db: -12)!
        let tail = output.suffix(3200)
        let peak = tail.map { abs($0) }.max()!
        let rms = sqrt(tail.reduce(0.0) { $0 + Double($1 * $1) } / Double(tail.count))
        precondition(peak < 0.01 && rms < 0.002)
        report += mode.rawValue + String(format: " final silence RMS %.1f peak %.1f dBFS\n",
          20 * log10(max(1e-6, rms)), 20 * log10(max(1e-6, Double(peak))))
        if mode == .dmr { dmr = output }
        if mode == .fusion || mode == .nxdn {
          let diff = zip(output, dmr).map { abs($0 - $1) }.max()!
          report += mode.rawValue + " max difference vs DMR " + String(diff) + "\n"
        }
      }
      return report
    }
    static func noise() -> String {
      var report = ""
      // A constant boundary followed by a loud syllable should stay smooth.
      for index in 0..<160 {
        let p = Speech(rate: 8000)
        let quiet = [Float](repeating: 0.06, count: 160)
        var prior: Int16 = 0
        for _ in 0..<18 { prior = p.normalize(quiet).last! }
        var loud = quiet
        loud[index] = index.isMultiple(of: 2) ? 1 : -1
        let frame = p.normalize(loud)
        if index > 0 { precondition(abs(Int(frame[0]) - Int(prior)) <= 10) }
        let trimmed = TransmitGain.apply(frame, scale: TransmitGain.scale(-12))
        precondition(trimmed.allSatisfy { abs(Int($0)) <= 5600 })
      }
      report += "PASS 160 mic gain transitions and peak limits\n"
      let leveling = Speech(rate: 8000)
      let loud = [Float](repeating: 0.8, count: 160)
      let soft = [Float](repeating: 0.08, count: 160)
      _ = leveling.normalize(loud)
      var previous = Int(leveling.normalize(soft).last!)
      for i in 0..<45 {
        let value = Int(leveling.normalize(soft).last!)
        if i == 0 { precondition(value == previous) }
        precondition(value >= previous && Double(value) <= Double(previous) * 1.05926 + 1)
        previous = value
      }
      precondition(previous > 14000)
      report += "PASS mic recovery rate and sustained quiet speech\n"
      report += checkQuietTails()
      for hz in [140, 150, 200] {
        let codec = Codec(false, p25: true)
        var output = [Float]()
        for frame in 0..<40 {
          var pcm = [Int16]()
          for i in 0..<160 {
            let angle = Double(frame * 160 + i) * Double(hz) * .pi / 4000
            var sample = 0.0
            for h in 1...7 { sample += sin(angle * Double(h)) / Double(h) }
            pcm.append(Int16((sample * 32767 * 0.16 / 1.8).rounded()))
          }
          output += codec.decode(codec.encode(pcm))
        }
        // A sustained vowel should repeat at its own period, not two or
        // three periods later. Allow for quantized pitch and synthesis.
        let lag = Int((8000.0 / Double(hz)).rounded())
        var difference = 0.0, energy = 0.0
        for i in 1600..<output.count {
          let x = Double(output[i]), y = Double(output[i - lag])
          difference += (x - y) * (x - y)
          energy += x * x + y * y
        }
        report += "P25 \(hz) Hz periodic error \(difference / energy)\n"
        precondition(energy > 0 && difference < 0.15 * energy)
      }
      for hz in [300, 600, 1000, 1600, 2400, 3000, 3200] {
        let speech = Speech(rate: 48000)
        let input = (0..<4800).map { Float(sin(Double($0) * 2 * Double.pi * Double(hz) / 48000)) }
        let data = speech.resample(input).dropFirst(160)
        let db = 10 * log10(2 * data.reduce(0.0) { $0 + Double($1 * $1) } / Double(data.count))
        precondition(abs(db) < 2)
        report += "Mic filter " + String(hz) + " Hz " + String(format: "%.2f", db) + " dB\n"
      }
      for volume: Float in [0.016, 0.08] {
        var measurements = [[Double]]()
        var reference = [Int16]()
        for cleanup in [false, true] {
          let processor = Speech(rate: 48000, cleanup: cleanup)
          let codec = Codec(true)
          var seed: UInt32 = 1234
          var sums = [Double](repeating: 0, count: 4)
          for block in 0..<150 {
            var input = [Float]()
            for i in 0..<960 {
              seed = seed &* 1_664_525 &+ 1_013_904_223
              let noise = (Float(seed) / Float(UInt32.max) - 0.5) * 0.07
              let x = Float(2 * Double.pi * 175) * Float(block * 960 + i) / 48000
              let voice = volume * (sin(x) + 0.4 * sin(x * 2) + 0.2 * sin(x * 4))
              input.append(noise + ((30..<90).contains(block) ? voice : 0))
            }
            let pcm = processor.normalize(processor.resample(input))
            if (30..<100).contains(block) {
              if !cleanup {
                reference += pcm
              } else {
                precondition(pcm.elementsEqual(reference[(block - 30) * 160..<(block - 29) * 160]))
              }
            }
            let decoded = codec.decode(codec.encode(pcm))
            if (50..<85).contains(block) || (110..<145).contains(block) {
              let i = block < 90 ? 0 : 2
              sums[i] += pcm.reduce(0.0) { $0 + pow(Double($1) / 32768, 2) }
              sums[i + 1] += decoded.reduce(0.0) { $0 + pow(Double($1), 2) }
            }
          }
          measurements.append(sums)
        }
        let change = (0..<4).map {
          10 * log10((measurements[1][$0] + 1e-10) / (measurements[0][$0] + 1e-10))
        }
        precondition(abs(change[0]) < 2 && abs(change[1]) < 2 && change[2] < -12 && change[3] < -10)
        report += "DMR synthetic \(volume) dB change voice pre/post, noise pre/post \(change)\n"
      }
      return report
    }
  }
#endif

#if targetEnvironment(simulator)
  enum FusionCheckLocal {
    static var client: Link?
    static func run() {
      let item = Favorite.parse("YSF 22022", network: .ysf)!
      precondition(!item.dmr && item.id != Favorite.parse("22022", network: .bm)?.id)
      let table = FusionDirectory.parse(
        Data(
          """
          22022;Echo;test;example.org;42101;000;
          00011;A;test;example.org;42101;000;
          00011;B;test;example.org;42101;000;
          00012;C;test;192.168.0.1;42101;000;
          """.utf8))
      precondition(table.count == 1 && table["22022"]?.port == 42101)
      var s = Station(call: "N0ABC")
      s.fusionID = "22022"
      precondition(s.valid && s.framesPerPacket == 5 && s.halfRate)
      let link = Link(s)
      client = link
      if link.checkPreferredDigital() { return }
      let codec = Codec(true)
      var blocks = [Bytes]()
      for j in 0..<15 {
        let pcm = (0..<160).map { i in Int16(10000 * sin(Double(j * 160 + i) * 0.17)) }
        blocks.append(codec.encode(pcm))
      }
      var gap = FusionStream()
      func feed(_ n: Int, _ now: Double, _ kind: Fusion.Kind = .voice, _ caller: String = "N0ABC")
        -> [FusionStream.Speech]
      {
        gap.accept(
          Fusion.Frame(
            caller: caller, kind: kind, sequence: n, bits: Bytes(repeating: 0, count: 245)), now)
      }
      for base in [10, 126, 127] {
        for end in [false, true] {
          for distance in 2...4 {
            for fill in 1..<distance {
              for ms in [0, 12, 124, 125] {
                gap = FusionStream()
                precondition(feed(base, 0).count == 1)
                precondition(feed((base + distance) % 128, 0.1, end ? .end : .voice).isEmpty)
                let deadline = gap.due!
                let got = feed((base + fill) % 128, deadline + Double(ms) / 1000)
                let speech = got.filter { $0.1.count == 45 }
                precondition(speech.count == (end ? 0 : 1) + (ms < 125 ? 1 : 0),
                  "Fusion repair base \(base) distance \(distance) fill \(fill) delay \(ms) end \(end)")
                precondition(gap.due == nil && gap.turnClosed == end, "close \(base) \(distance) \(fill) \(ms) \(end)")
              }
            }
          }
        }
      }
      for ms in 0...126 {
        gap = FusionStream()
        precondition(feed(2, 0).isEmpty)
        let due = gap.due!
        let got = feed(1, due + Double(ms) / 1000)
        precondition(got.count == (ms < 125 ? 2 : 1) && gap.due == nil)
      }
      for base in [10, 126, 127] {
        for offset in [-0.001, 0.0, 0.012] {
          gap = FusionStream()
          precondition(feed(base, 0).count == 1)
          precondition(feed((base + 2) % 128, 0.1, .end).isEmpty)
          let deadline = gap.due!
          let result = feed((base + 1) % 128, deadline + offset)
          precondition(result.count == 1 && result[0].1.count == 45, "Fusion final audio at \(offset) got \(result.count)")
          precondition(gap.turnClosed && gap.due == nil)
        }
      }
      gap = FusionStream()
      _ = feed(10, 0)
      _ = feed(12, 0.1)
      let middle = feed(11, gap.due!)
      precondition(middle.count == 2 && middle.allSatisfy { $0.1.count == 45 })
      precondition(!gap.turnClosed && gap.due == nil)
      for kind in 0...2 {
        gap = FusionStream()
        _ = feed(10, 0)
        _ = feed(12, 0.1, .end)
        let deadline = gap.due!
        if kind == 0 { precondition(gap.drain(deadline).isEmpty) }
        let late = feed(11, deadline + (kind == 1 ? 0.13 : 0), .voice, kind == 2 ? "N0XYZ" : "N0ABC")
        precondition(late.allSatisfy { $0.0 == "N0XYZ" })
        precondition(kind == 2 || gap.turnClosed)
      }
      gap = FusionStream()
      precondition(feed(126, 0).count == 1 && feed(0, 0.01).isEmpty)
      _ = gap.drain(0.02, flush: true)
      precondition(gap.due == nil && feed(127, 0.03).isEmpty && feed(1, 0.04).count == 1)
      gap = FusionStream()
      precondition(feed(126, 1).count == 1)
      precondition(feed(0, 1.2).isEmpty && gap.drain(1.32).isEmpty)
      let fill = gap.drain(1.33)
      precondition(
        fill.count == 6 && fill.prefix(5).allSatisfy { $0.1.isEmpty } && fill.last?.1.count == 45)
      precondition(feed(127, 1.34).isEmpty && feed(3, 1.5).isEmpty && gap.drain(1.64).count == 1)
      precondition(feed(5, 1.7, .end).isEmpty && gap.drain(1.84).isEmpty)
      precondition(feed(0, 2, .header).isEmpty && feed(1, 2.1).count == 1)
      precondition(feed(3, 2.2).isEmpty && feed(4, 2.21, .end).isEmpty)
      let replaced = feed(0, 2.22, .header)
      precondition(replaced.count == 6 && gap.newTurnOffset == 6)
      precondition(replaced.prefix(5).allSatisfy { $0.1.isEmpty } && replaced.last?.1.count == 45)
      precondition(feed(1, 2.25).count == 1 && feed(2, 2.26, .end).isEmpty)
      precondition(feed(1, 2.27).isEmpty && gap.turnClosed)
      precondition(feed(0, 2.28, .header).isEmpty && feed(1, 2.29).count == 1)
      // The new header can arrive while the old end still awaits its last voice.
      for base in [10, 126, 127] {
        for ms in 0...125 {
          for reversed in [false, true] {
            gap = FusionStream()
            precondition(feed(base, 0).count == 1)
            precondition(feed((base + 2) % 128, 0.1, .end).isEmpty)
            let deadline = gap.due!
            precondition(feed(0, 0.1, .header, "N0XYZ").isEmpty)
            precondition(gap.newTurnOffset == nil && gap.due == deadline, "Fusion header cut off previous caller")
            precondition(feed(reversed ? 2 : 1, 0.1, .voice, "N0XYZ").isEmpty)
            precondition(feed(1, 0.1, .voice, "N0DEF").isEmpty)
            precondition(feed(0, 0.1, .header, "N0XYZ").isEmpty)
            precondition(feed(reversed ? 1 : 2, 0.1, .voice, "N0XYZ").isEmpty)
            let heard = feed((base + 1) % 128, deadline - Double(ms) / 1000)
            precondition(heard.map { $0.0 } == ["N0ABC", "N0XYZ", "N0XYZ"])
            precondition(gap.newTurnOffset == 1 && gap.due == nil)
          }
        }
      }
      gap = FusionStream()
      _ = feed(10, 0)
      _ = feed(12, 0.1, .end)
      _ = feed(0, 0.1, .header, "N0XYZ")
      _ = feed(2, 0.1, .voice, "N0XYZ")
      let onDeadline = feed(1, 0.225, .voice, "N0XYZ")
      precondition(onDeadline.map { $0.0 } == ["N0XYZ", "N0XYZ"] && gap.newTurnOffset == 0)
      for skip in [false, true] {
        gap = FusionStream()
        _ = feed(10, 0)
        _ = feed(12, 0.1, .end)
        _ = feed(0, 0.12, .header, "N0XYZ")
        _ = feed(1, 0.13, .voice, "N0XYZ")
        if skip { gap.skipBufferedSpeech(0.14) }
        let heard = gap.drain(0.225)
        precondition(heard.map { $0.0 } == (skip ? [] : ["N0XYZ"]))
        precondition(gap.turnClosed == skip && gap.due == nil)
      }
      func stageReply(_ seq: Int = 1) {
        gap = FusionStream()
        precondition(feed(1, 0).count == 1)
        precondition(feed(seq, 0.01, .voice, "N0XYZ").isEmpty && gap.due == nil)
      }
      stageReply()
      precondition(feed(0, 0.02, .header, "N0DEF").isEmpty)
      stageReply()
      precondition(feed(1, 0.12, .voice, "N0XYZ").isEmpty)
      precondition(feed(0, 0.14, .header, "N0XYZ").isEmpty)
      stageReply()
      gap.skipBufferedSpeech(0.02)
      precondition(feed(0, 0.03, .header, "N0XYZ").isEmpty)
      stageReply()
      precondition(feed(2, 0.02, .end).isEmpty && gap.turnClosed)
      let reply = feed(2, 0.03, .voice, "N0XYZ")
      precondition(
        reply.count == 2 && reply.allSatisfy { $0.0 == "N0XYZ" } && gap.newTurnOffset == 0)
      precondition(feed(0, 0.04, .header, "N0XYZ").isEmpty && gap.newTurnOffset == nil)
      stageReply(2)
      precondition(feed(0, 0.11, .header, "N0XYZ").isEmpty)
      precondition(gap.drain(0.13).isEmpty && gap.drain(0.14).count == 1)
      for first in [1, 2] {
        for delay in 0..<100 {
          stageReply(first)
          let late = 0.135 + Double(delay) / 1000
          precondition(feed(2, late, .end).isEmpty && gap.turnClosed)
          precondition(feed(2, late, .end).isEmpty)
          var voice = feed(3, late, .voice, "N0XYZ")
          precondition(gap.newTurnOffset == 0)
          voice += gap.drain(late + 0.126)
          precondition(voice.allSatisfy { $0.0 == "N0XYZ" })
          precondition(voice.map { $0.1.count } == (first == 1 ? [45, 0, 0, 0, 0, 0, 45] : [45, 45]))
          precondition(feed(4, late + 0.14, .end, "N0XYZ").isEmpty && gap.turnClosed)
        }
        stageReply(first)
        precondition(feed(2, 0.2, .end).isEmpty)
        precondition(feed(3, 0.236, .voice, "N0XYZ").count == 1 && gap.due == nil)
      }
      func pair() {
        stageReply(2)
        precondition(feed(1, 0.11, .voice, "N0XYZ").isEmpty && gap.due == 0.2)
      }
      pair()
      precondition(gap.drain(0.19).isEmpty && gap.drain(0.21).count == 2)
      precondition(gap.newTurnOffset == 0 && gap.due == nil)
      precondition(feed(1, 0.22).isEmpty && feed(2, 0.23).isEmpty && gap.due == nil)
      precondition(feed(3, 0.24, .voice, "N0XYZ").count == 1)
      pair()
      precondition(feed(2, 0.14).count == 1 && gap.due == nil)
      pair()
      precondition(feed(2, 0.14, .end).count == 2 && gap.newTurnOffset == 0)
      pair()
      gap.skipBufferedSpeech(0.15)
      precondition(gap.due == nil && gap.drain(0.22).isEmpty)
      stageReply()
      precondition(feed(2, 0.1, .end, "N0XYZ").isEmpty)
      precondition(gap.drain(0.21).count == 1 && gap.turnClosed)
      stageReply()
      precondition(feed(2, 0.1, .voice, "N0DEF").isEmpty && gap.due == nil)
      stageReply()
      precondition(feed(3, 0.21, .voice, "N0XYZ").count == 1 && gap.newTurnOffset == 0)
      precondition(feed(3, 0.31, .voice, "N0XYZ").isEmpty && gap.drain(0.33).isEmpty)
      let repaired = gap.drain(0.34)
      precondition(
        repaired.count == 6 && repaired.prefix(5).allSatisfy { $0.1.isEmpty }
          && repaired.last?.1.count == 45 && gap.newTurnOffset == nil)
      stageReply()
      precondition(feed(3, 0.21, .voice, "N0XYZ").count == 1)
      precondition(feed(2, 0.25, .voice, "N0XYZ").count == 2 && gap.due == nil)
      stageReply(2)
      precondition(feed(3, 0.1, .voice, "N0XYZ").isEmpty)
      precondition(feed(4, 0.15, .end, "N0XYZ").isEmpty)
      precondition(gap.drain(0.21).count == 2 && gap.turnClosed && gap.due == nil)
      stageReply()
      precondition(feed(3, 0.21, .voice, "N0DEF").isEmpty && gap.due == nil)
      stageReply()
      precondition(feed(3, 0.24, .voice, "N0XYZ").isEmpty && gap.due == nil)
      stageReply()
      precondition(feed(3, 0.2, .end, "N0XYZ").isEmpty && gap.due == nil)
      var index = 0
      var boundaries = [Int]()
      let expected = [
        0, 1, 2, 0, -1, -1, -1, -1, -1, 2, 0, 1, 0, 1, 2, 0, 1, 2, 0, 1, 2,
        0, 1, 2, 1, 2, 0, -1, -1, -1, -1, -1, 2, 0, 1, 2, 0, 1, 2,
      ]
      let stops = [3, 10, 12, 15, 18, 21, 24, 26, 33, 36, 39]
      let callers = [
        "N0ABC", "N0ABC", "N0XYZ", "N0XYZ", "N0DEF", "N0GHI", "N0JKL", "N0MNO", "N0PQR",
        "N0STU", "N0VWX",
      ]
      link.online = {
        for n in 0..<3 { link.speak(blocks[n * 5..<n * 5 + 5].flatMap { $0 }) }
        link.finish()
      }
      link.receive = { payload in
        precondition(index < expected.count)
        precondition(
          link.terminal.caller
            == callers[boundaries.count])
        let n = expected[index]
        if n < 0 {
          precondition(payload.isEmpty)
        } else {
          precondition(payload == blocks[n * 5..<n * 5 + 5].flatMap { $0 })
        }
        index += 1
      }
      link.turnEnded = {
        boundaries.append(index)
        precondition(boundaries == Array(stops.prefix(boundaries.count)))
        guard index == expected.count else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { link.close() }
      }
      link.start()
    }
  }
#endif

#if targetEnvironment(simulator)
  enum P25Check {
    static var client: Link?
    static func run() {
      let fav = Favorite.parse("P25 10200", network: .p25)!
      precondition(
        !fav.dmr && fav.title == "P25 10200" && Favorite.parse("65536", network: .p25) == nil)
      let directory = FusionDirectory.parse(Data("10200\texample.org\t41000\n".utf8), p25: true)
      precondition(directory["10200"]?.port == 41000)
      var station = Station(call: "N0ABC", radioID: "1234567")
      station.p25ID = "12345"
      precondition(station.valid)
      let codec = Codec(false, p25: true)
      var speech = [Bytes]()
      for j in 0..<18 {
        let pcm = (0..<160).map { i in Int16(9600 * sin(Double(j * 160 + i) * 0.16)) }
        speech.append(codec.encode(pcm))
      }
      precondition(Set(speech).count > 6)
      let link = Link(station)
      client = link
      if link.checkPreferredDigital() { return }
      if CommandLine.arguments.contains("-lostPolls") {
        var logins = 0
        var stale = false
        var heardWhileStale = 0
        link.freshnessChanged = { stale = $0 }
        link.receive = { bits in
          precondition(link.terminal.caller == "7654321")
          if stale { heardWhileStale += bits.count / 11 }
        }
        link.online = {
          logins += 1
          if logins == 2 {
            precondition(stale && heardWhileStale > 300)
            DispatchQueue.main.async { link.close() }
          }
        }
        link.start()
        return
      }
      var count = 0
      var peak = 0
      var boundaries = [Int]()
      link.turnEnded = { boundaries.append(count) }
      link.online = {
        for bits in speech { link.speak(bits) }
        link.finish()
      }
      var deliveries = 0
      link.receive = { packet in
        precondition(link.terminal.caller == "7654321")
        precondition(packet.count <= 55 && packet.count % 11 == 0)
        deliveries += 1
        for i in stride(from: 0, to: max(1, packet.count), by: 11) {
          let bits = packet.isEmpty ? [] : Array(packet[i..<i + 11])
          precondition(count < 108 && (count == 28 ? bits.isEmpty : bits == speech[count % 18]))
          let pcm = codec.decodePCM(bits)
          peak = max(peak, pcm.map { abs(Int($0)) }.max()!)
          count += 1
        }
        if count == 108 {
          precondition(deliveries == 25)
          precondition(peak > 100)
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
            precondition(boundaries == [18, 36, 54, 72, 90, 108])
            link.close()
          }
        }
      }
      link.start()
    }
  }
#endif
#if targetEnvironment(simulator)
  enum M17Check {
    static var client: Link?
    static func run() {
      let fav = Favorite.parse("M17-M17 C", network: .m17)!
      precondition(!fav.dmr && M17Site.find(fav.code)?.port == 17000 && M17Site.all.count >= 150)
      var s = Station(call: "N0ABC")
      s.m17Code = CommandLine.arguments.contains("-parrotOverlap") ? "M17-M17 A#PARROT" : fav.code
      precondition(s.valid && s.framesPerPacket == 2)
      let link = Link(s)
      client = link
      if link.checkPreferredDigital() { return }
      if s.m17Echo {
        let console = Console()
        let audio = Bytes(repeating: 12, count: 16)
        var received = 0
        link.online = {
          console.simulateReflectorPress(s, on: link, cue: false)
          link.speak(audio)
          // A valid echo arriving early must leave the current press intact.
          let echo = M17(s.call, s.m17Code!)
          var early = echo.packet(40, 0, audio, false)
          early.replaceSubrange(6..<12, with: Bytes(repeating: 255, count: 6))
          early = Array(early.prefix(52)) + M17.crc(Array(early.prefix(52)))
          precondition(echo.parse(early) != nil)
          link.accept(early)
          precondition(console.held && !console.reflectorBusy && received == 0)
          link.speak(audio, final: true)
          console.held = false
        }
        link.receive = { bytes in
          precondition(bytes == audio && !console.reflectorBusy)
          received += 1
          if received == 2 { DispatchQueue.main.async { link.close() } }
        }
        link.start()
        return
      }
      if CommandLine.arguments.contains("-m17ExpiredWake") {
        var attempts = 0
        var blocked = false
        link.failed = { preconditionFailure($0) }
        link.freshnessChanged = { blocked = $0 }
        link.recovering = { _ in
          precondition(attempts == 1 && blocked && !link.writable)
        }
        link.online = {
          attempts += 1
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            if attempts == 1 {
              link.simulateRadioSleepForTest(age: 31)
              link.checkOnWake()
              precondition(blocked && !link.writable)
            } else {
              precondition(attempts == 2 && link.writable)
              link.close()
            }
          }
        }
        link.start()
        return
      }
      if CommandLine.arguments.contains("-m17Idle") {
        var locked = false
        link.failed = { preconditionFailure($0) }
        link.recovering = { _ in preconditionFailure("unexpected retry") }
        link.freshnessChanged = { [weak link] stale in
          guard let link else { preconditionFailure() }
          precondition(link.m17DeadlineFires == 1 && stale != locked)
          precondition(link.m17DeadlineStarts == (stale ? 1 : 2))
          locked = stale
          if !stale { link.close() }
        }
        link.start()
        return
      }
      var original = [Int16](repeating: 7500, count: 160)
      original[0] = .min
      original[159] = .max
      var playback = original
      rx_soften_m17(&playback)
      precondition(original[0] == .min && original[159] == .max)
      precondition(playback[0] >= -13500 && playback[159] <= 13500 && playback[1] == 7500)
      let codec = Codec(false, m17: true)
      var speech = [Bytes]()
      for j in 0..<20 {
        let pcm = (0..<160).map { i in Int16(9000 * sin(Double(j * 160 + i) * 0.15)) }
        speech.append(codec.encode(pcm))
      }
      var i = 0
      var peak = 0
      let console = Console()
      link.online = {
        for n in 0..<10 { link.speak(speech[n * 2] + speech[n * 2 + 1], final: n == 9) }
        link.finish()
        console.simulateReflectorPress(s, on: link, cue: false)
        let audio = speech[0] + speech[1]
        link.speak(audio)
        let remote = M17("AB1CD", fav.code)
        let tail = remote.packet(44, 9, audio, true)
        precondition(M17(s.call, fav.code).parse(tail)?.last == true)
        link.accept(tail)
        link.accept(M17(s.call, fav.code).packet(45, 0, audio, false))
        link.accept(M17("AB1CD", "M17-M17 B").packet(46, 0, audio, false))
        var corrupt = remote.packet(47, 0, audio, false)
        corrupt[36] ^= 1
        link.accept(corrupt)
        precondition(console.held && !console.reflectorBusy)
      }
      var ends = [Int]()
      link.turnEnded = { ends.append(i) }
      link.receive = { bytes in
        if i == 0 { precondition(console.yieldedToReflector) }
        precondition(link.terminal.caller == "AB1CD")
        if i < 10 {
          precondition(i == 6 ? bytes.isEmpty : bytes == speech[2 * i] + speech[2 * i + 1])
        } else if i < 13 {
          precondition(bytes.count == 8)
        } else if i < 21 {
          let n = 2 * (i < 16 ? i - 12 : i < 19 ? i - 16 : i - 19)
          precondition(bytes == speech[n] + speech[n + 1])
        } else {
          let n = 2 * [0, 1, 2, 3, 0, 1, 2, 0, 1, 2, 3, 4, 0, 1, 2, 0, 1][i - 21]
          precondition(bytes == speech[n] + speech[n + 1])
        }
        let decoded = codec.decodeM17(bytes).flatMap { $0 }
        precondition(decoded.count == 320)
        peak = max(peak, decoded.map { abs(Int($0)) }.max()!)
        i += 1
        if i == 38 {
          precondition(peak > 50)
          DispatchQueue.main.async {
            precondition(ends == [10, 13, 16, 19, 21, 25, 28, 33, 36, 38])
            link.close()
          }
        }
      }
      link.start()
    }
  }
#endif

#if targetEnvironment(simulator)
  enum IAXCheck {
    static func checkLoginSpacing() async throws {
      let portal = ASLPortal()
      let start = ContinuousClock.now
      try await portal.reserveLogin(registered: true)
      try await portal.reserveLogin(registered: false)
      let cancelled = Task { try await portal.reserveLogin(registered: true) }
      try await Task.sleep(for: .milliseconds(30))
      cancelled.cancel()
      do { try await cancelled.value; preconditionFailure("Cancelled login acquired a slot") }
      catch is CancellationError {}
      try await portal.reserveLogin(registered: true)
      precondition(start.duration(to: .now) >= .seconds(1))
      try await portal.reserveLogin(registered: false)
      precondition(start.duration(to: .now) >= .milliseconds(1100))
      try "PASS".write(to: URL.documentsDirectory.appendingPathComponent("login-spacing.txt"),
                       atomically: true, encoding: .utf8)
    }
    static func checkNodeRefresh() async throws {
      let host = "12345.nodes.allstarlink.org."
      let labels: Bytes = host.split(separator: ".").flatMap { [UInt8($0.utf8.count)] + Array($0.utf8) } + [0]
      for missing in [Int32(1), 33] {
        let pair = try await ASLRoute.endpoints(host) { name, type, pass in
          precondition(name == (type == 1 ? host : "_iax._udp." + host))
          if pass == 0 && type == missing {
            if type == 1 { throw ASLError.directoryUnavailable }
            return []
          }
          if type == 1 { return [[192, 0, 2, UInt8(pass + 1)]] }
          return [[0, 1, 0, 0, 17, UInt8(217 + pass)] + labels]
        }
        precondition(pair.ips == ["192.0.2.2"] && pair.ranked.map(\.port) == [4570])
      }
      for invalid in [Int32(1), 33] {
        do {
          _ = try await ASLRoute.endpoints(host) { _, type, pass in
            precondition(pass == 0)
            return type == invalid ? [[1]] : []
          }
          preconditionFailure()
        } catch let error as ASLError { precondition(!error.temporaryLookup) }
      }
    }
    static var active: Link?
    static func run() {
      var station = Station(call: "N0ABC")
      let ipv6 = CommandLine.arguments.contains("-iaxIPv6")
      for invalid in ["[::]", "[ff02::1]", "[fe80::1]", "[::ffff:7f00:1]", "[::1]:0",
                      "[::1]:65536", "[::1]extra", "[::1]:", "[::1", "::1", "[test]"] {
        precondition(IAXNode.splitEndpoint(invalid) == nil)
      }
      precondition(IAXNode.splitEndpoint("[::1]")?.port == "4569")
      let node = IAXNode(
        number: "12345", host: ipv6 ? "::1" : "127.0.0.1", port: "14569", user: "test", ext: "12345",
        context: "radio", password: "fixture")
      IAXCall(node, "N0ABC").checkSilentRoute()
      IAXCall(node, "N0ABC").checkVoiceTiming()
      IAXCall(node, "N0ABC").checkPingGrace()
      IAXCall(node, "N0ABC").checkQuietTurns()
      IAXCall(node, "N0ABC").checkStalledKey()
      let f = Favorite.parse("12345", network: .iax)!
      precondition(f.network == .iax && !f.dmr && f.title == "IAX 12345")
      precondition(node.save(station.call))
      station.iax = IAXNode.load(node.number, station.call)
      precondition(
        station.valid && station.iax?.endpoint == node.endpoint && station.iax?.password == node.password
          && IAXNode.load(node.number, "N0XYZ").password.isEmpty)
      Link(station).checkLocalDenial()
      let dualDirect = CommandLine.arguments.contains("-dualDirect")
      if dualDirect { station.iax?.host = "route.invalid" }
      let registered = CommandLine.arguments.contains("-nodeTest")
      if registered {
        precondition(Favorite.parse("NODE 12345", network: .node)?.title == "NODE 12345")
        precondition(Favorite.parse("123", network: .node) == nil)
        let dedicated = DedicatedNode(number: "54321", password: "synthetic-node")
        let request = try! NodeRegistry.request(dedicated, port: 4569)
        let portalRequest = URLRequest(
          url: URL(string: "https://api.allstarlink.org/v1/appauth/request")!)
        let optional = ASLPortal.configuration(optionalStats: true)
        let required = ASLPortal.configuration(optionalStats: false)
        precondition(optional.timeoutIntervalForResource == 3 && optional.timeoutIntervalForRequest == 3)
        precondition(required.timeoutIntervalForResource == 10 && required.timeoutIntervalForRequest == 7)
        for status in [401, 403, 408, 429, 500, 502, 503, 504] {
          for target in [request, portalRequest] {
            for headers in [[:], ["Retry-After": "30"]] {
              var gate = ASLPauses()
              let response = HTTPURLResponse(
                url: target.url!, statusCode: status, httpVersion: nil, headerFields: headers)!
              do {
                try gate.validate(target, response, now: 1)
                preconditionFailure("Unexpected successful HTTP status")
              } catch {
                let retry = target.url == request.url && headers.isEmpty && [408, 502, 503, 504].contains(status)
                precondition(NodeRegistry.transient(error) == retry)
                precondition(((error as? ASLError)?.refused == true) == [401, 403].contains(status))
              }
            }
          }
        }
        for status in [408, 502, 504] {
          var gate = ASLPauses()
          let url = portalRequest.url!
          for fields in [[:], ["Retry-After": " 45 "]] {
            let response = HTTPURLResponse(
              url: url, statusCode: status, httpVersion: nil, headerFields: fields)!
            let received = (try? gate.observe(response, now: 10)) != nil
            precondition(received == fields.isEmpty)
            precondition(((try? gate.check(url.host!, now: 54)) != nil) == fields.isEmpty)
            precondition((try? gate.check(url.host!, now: 55)) != nil)
          }
        }
        let statsRequest = URLRequest(url: URL(string: "https://stats.allstarlink.org/api/stats/12345")!)
        for status in [401, 403, 408, 429, 502, 503, 504] {
          for fields in [[:], ["Retry-After": "45"]] {
            var gate = ASLPauses()
            let reply = HTTPURLResponse(
              url: statsRequest.url!, statusCode: status, httpVersion: nil, headerFields: fields)!
            do {
              try gate.validate(statsRequest, reply, now: 1)
              preconditionFailure()
            } catch {
              let failure = error as! ASLError
              precondition(!failure.refused)
              precondition(failure.temporaryLookup == (fields.isEmpty && [408, 502, 503, 504].contains(status)))
              let optional = try! ASLPortal.missingStats(error, required: false)
              precondition(optional == nil)
            }
          }
        }
        for code in [URLError.Code.timedOut, .networkConnectionLost, .cancelled, .secureConnectionFailed] {
          do {
            _ = try ASLPortal.missingStats(URLError(code), required: true)
            preconditionFailure()
          } catch {
            let retry = (error as? ASLError)?.temporaryLookup == true
            precondition(retry == (code == .timedOut || code == .networkConnectionLost))
          }
        }
        var pauses = ASLPauses()
        func pause(_ url: URL, _ status: Int, _ seconds: String, at now: TimeInterval) {
          let reply = HTTPURLResponse(
            url: url, statusCode: status, httpVersion: nil, headerFields: ["Retry-After": seconds])!
          precondition((try? pauses.observe(reply, now: now)) == nil)
        }
        func allowed(_ registered: Bool, _ srv: Bool, _ now: TimeInterval) -> Bool {
          (try? pauses.checkRoute(registered: registered, hasService: srv, now: now)) != nil
        }
        pause(portalRequest.url!, 429, "90", at: 10)
        pause(portalRequest.url!, 503, "5", at: 11)
        precondition(allowed(true, false, 20) && !allowed(false, true, 99))
        precondition((try? pauses.check(request.url!.host!, now: 20)) != nil)
        pause(URL(string: "https://stats.allstarlink.org/api/stats/12345")!, 503, "120", at: 20)
        precondition(allowed(true, true, 21) && !allowed(true, false, 21))
        precondition((try? pauses.check("stats.allstarlink.org", now: 100)) == nil)
        precondition(allowed(false, true, 100) && !allowed(false, false, 139))
        pause(request.url!, 429, "NaN", at: 130)
        precondition(allowed(false, false, 140))
        precondition((try? pauses.check(request.url!.host!, now: 189)) == nil)
        precondition((try? pauses.check(request.url!.host!, now: 190)) != nil)
        for code in [401, 403] {
          precondition(ASLPortal.rejection(request, status: code).reason.contains("node password"))
          precondition(
            ASLPortal.rejection(portalRequest, status: code).reason.contains("portal login"))
        }
        precondition(!ASLPortal.rejection(request, status: 502).reason.contains("password"))
        precondition(dedicated.save(station.call))
        precondition(
          DedicatedNode(number: "45678", password: "sample").save(station.call, onlyMissing: true))
        precondition(DedicatedNode.read(station.call) == dedicated)
        station.iax = nil
        station.registered = true
        station.aslID = "54321"
        precondition(!station.valid)
        station.aslID = "12345"
        precondition(station.valid)
        func refresh(_ message: String, ip: String = "192.0.2.1", number: String = "54321") -> Int?
        {
          let json: [String: Any] = ["ipaddr": ip, "refresh": 45, "data": [number: message]]
          return try? NodeRegistry.refresh(JSONSerialization.data(withJSONObject: json), "54321")
        }
        precondition(refresh("Successfully registered") == 45)
        precondition(refresh("Successfully registered", ip: "127.0.0.1") == nil)
        precondition(refresh("Successfully registered", number: "11111") == nil)
        precondition(
          refresh("not successfully registered") == nil
            && refresh("unsuccessfully registered") == nil)
      }
      let portal = CommandLine.arguments.contains("-aslTest")
      if portal {
        precondition(Favorite.parse("WT 12345", network: .asl)?.title == "ASL 12345")
        precondition(ASLLogin.save(station.call, "synthetic"))
        precondition(ASLLogin.save(station.call, "other", missingOnly: true))
        precondition(ASLLogin.read(station.call) == "synthetic")
        station.iax = nil
        station.aslID = "12345"
        precondition(station.valid)
        let host = "12345.nodes.allstarlink.org."
        var target = Bytes()
        for part in host.split(separator: ".") {
          target.append(UInt8(part.utf8.count))
          target += Array(part.utf8)
        }
        target.append(0)
        let valid: Bytes = [0, 1, 0, 0, 17, 217] + target
        let backup: Bytes = [0, 2, 0, 0, 17, 218] + target
        let duplicate: Bytes = [0, 3, 0, 0, 17, 217] + target
        let records = try! ASLRoute.services([duplicate, backup, valid], host)
        precondition(records.map(\.port) == [4569, 4570] && records.map(\.priority) == [1, 2])
        precondition((try? ASLRoute.ports([valid], host)) == [4569])
        precondition((try? ASLRoute.ports([valid], "99999.nodes.allstarlink.org.")) == nil)
        for n in 0..<valid.count {
          precondition((try? ASLRoute.ports([Array(valid.prefix(n))], host)) == nil)
        }
        let stats = Data(
          #"{"stats":{"node":12345,"data":{"apprptvers":"HamVoIP 1.5"}},"node":{"Status":"Active","node_remotebase":false,"ipaddr":"192.0.2.1","port":4569}}"#
            .utf8)
        precondition((try? ASLRoute.routes("12345", ["192.0.2.1"], [], stats))?.first?.ham == true)
        precondition((try? ASLRoute.routes("12345", ["192.0.2.2"], [], stats)) == nil)
        precondition(
          (try? ASLRoute.routes("12345", ["192.0.2.1"], [], stats, serviceUnavailable: true))?.count
            == 1)
        for unavailable in [false, true] {
          do {
            _ = try ASLRoute.routes(
              "12345", ["192.0.2.1"], [], nil, serviceUnavailable: unavailable)
            preconditionFailure()
          } catch { precondition((error as? ASLError)?.temporaryLookup == unavailable) }
        }
        for ip in [
          "127.0.0.1", "192.168.2.3", "10.0.0.2", "100.65.1.2", "169.254.1.2", "224.0.0.1",
        ] { precondition(!ASLRoute.usable(ip)) }
        let key = String(repeating: "a", count: 64)
        let body = Data(("{\"status\":true,\"auth-token\":\"" + key + "\"}").utf8)
        precondition((try? ASLPortal.token(body)) == key)
        precondition(
          (try? ASLPortal.token(Data(#"{"status":true,"auth-token":"short"}"#.utf8))) == nil)
      }
      let report = URL.documentsDirectory.appendingPathComponent("iax.txt")
      func result(_ text: String) { try! text.write(to: report, atomically: true, encoding: .utf8) }
      let client = Link(station)
      active = client
      var blocks = 0
      var boundaries = [Int]()
      client.turnEnded = { boundaries.append(blocks) }
      let codec = Codec(false, linear: true)
      let options = CommandLine.arguments
      let preferred = options.contains("-preferNetwork")
      let reuse = options.contains("-reuseASL")
      let directory = options.contains("-directoryRecovery")
      let persistent = options.contains("-persistentDNS")
      let invalid = options.contains("-invalidDirectory")
      let retryCount = reuse || dualDirect ? 2 : 1
      if reuse {
        // Same production directory selection for WT and registered nodes.
        let addresses = ["192.0.2.1", "192.0.2.2", "192.0.2.3", "192.0.2.4"]
        func resolve(
          _ host: String = "192.0.2.4", port: Int = 4569, status: String = "Active",
          number: Int = 12345, remote: Bool = false
        ) throws -> [ASLRoute] {
          let data = try JSONSerialization.data(withJSONObject: [
            "stats": ["node": number, "data": ["apprptvers": "HamVoIP 1.5"]],
            "node": ["ipaddr": host, "port": port, "Status": status, "node_remotebase": remote],
          ])
          return try ASLRoute.routes(
            "12345", addresses + ["10.0.0.1", addresses[0]], [4569, 4570], data)
        }
        var multi = try! resolve(port: 4570)
        let failed: Set<String> = [multi[0].id]
        precondition((try! ASLRoute.select(multi, excluding: [], preferred: nil)) == multi[4])
        precondition((try! ASLRoute.select(multi, excluding: [], preferred: multi[1].id)) == multi[1])
        precondition((try! ASLRoute.select(multi, excluding: [multi[4].id], preferred: nil)) == multi[0])
        precondition((try! ASLRoute.plan(multi, excluding: [], preferred: nil)).hasAlternate)
        precondition(!(try! ASLRoute.plan([multi[0],multi[0]], excluding: [], preferred: nil)).hasAlternate)
        precondition(!(try! ASLRoute.plan(multi, excluding: [multi[0].id,multi[1].id], preferred: nil)).hasAlternate)
        precondition((try! ASLRoute.select(multi, excluding: failed, preferred: nil)) == multi[4])
        for i in multi.indices where multi[i].port == 4570 { multi[i].priority = 2 }
        precondition((try! ASLRoute.select(multi, excluding: [], preferred: nil)) == multi[0])
        precondition(
          (try! ASLRoute.select(multi, excluding: failed, preferred: multi[4].id)) == multi[1])
        let exhausted = Set(multi.prefix(4).map(\.id))
        precondition(
          (try! ASLRoute.select(multi, excluding: exhausted, preferred: nil)) == multi[4])
        let ranked = try! resolve()
        let promoted = [addresses[3]] + addresses.prefix(3)
        precondition(ranked.map(\.host) == Array(promoted) + addresses && ranked.allSatisfy(\.ham))
        precondition((try! resolve(port: 4570)).map(\.host) == addresses + Array(promoted))
        for stale in [
          try! resolve("10.0.0.1"), try! resolve("192.0.2.5"),
          try! resolve(number: 12346), try! resolve(status: "Offline"), try! resolve(port: 4571),
        ] {
          precondition(
            stale.map(\.host) == addresses + addresses && !stale.contains(where: \.active))
        }
        precondition((try? resolve(remote: true)) == nil)
        let alternate = try! ASLRoute.select(ranked, excluding: [ranked[0].id], preferred: nil)
        precondition(alternate == ranked[4])
        let noStats = try! ASLRoute.routes("12345", addresses, [4569, 4570, 4571], nil)
        var silent = Set<String>()
        for index in [0, 4, 9, 1] {
          let next = try! ASLRoute.select(noStats, excluding: silent, preferred: nil)
          precondition(next == noStats[index])
          silent.insert(next.id)
        }
        let missed: Set<String> = [noStats[0].id, noStats[4].id]
        let single = noStats.filter { $0.host == addresses[0] }
        precondition((try! ASLRoute.select(single, excluding: missed, preferred: nil)) == noStats[8])
        var lower = noStats
        for i in 8..<12 { lower[i].priority = 20 }
        precondition((try! ASLRoute.select(lower, excluding: missed, preferred: nil)) == noStats[1])
        var verified = noStats
        verified[8].active = true
        precondition((try! ASLRoute.select(verified, excluding: missed, preferred: nil)) == verified[8])
        let migrated = try! ASLRoute.select(
          noStats, excluding: ["192.0.2.200:4569"], preferred: nil)
        precondition(migrated == noStats[4])
        let remembered = try! ASLRoute.select(ranked, excluding: [], preferred: ranked[2].id)
        precondition(remembered == ranked[2])
        let first = ASLRoute(host: "192.0.2.1", port: 4569, ham: false)
        let prior = ASLRoute(host: "192.0.2.2", port: 4569, ham: true)
        let changed = ASLRoute(host: prior.host, port: 4570, ham: true)
        let updated = ASLRoute(host: prior.host, port: prior.port, ham: false)
        func pick(_ rows: [ASLRoute], skip: Set<String> = []) -> ASLRoute? {
          try? ASLRoute.select(rows, excluding: skip, preferred: prior.id)
        }
        precondition(pick([first, updated]) == updated)
        precondition(pick([first, changed]) == first)
        precondition(pick([first, prior], skip: [prior.id]) == first)
        precondition(pick([prior], skip: [prior.id]) == nil && pick([]) == nil)
      }
      let older = options.contains("-olderDenied")
      let twice = options.contains("-twiceDenied")
      let overlap = twice || options.contains("-overlapDenied")
      let nodeMove =
        registered
        && (overlap || older || options.contains(where: {
          ["-moveRetry", "-moveDenied", "-lateDenied", "-moveTimeout", "-moveCancel", "-moveChanged"].contains($0)
        }))
      var answers = 0
      var retries = 0
      client.failed = { reason in
        if options.contains("-iaxAuthExpiry") || options.contains("-iaxAcceptExpiry") {
          precondition(!client.canKey && !client.writable && retries == 0)
          precondition(reason == (portal || registered
            ? "AllStarLink node did not complete login." : "IAX node replied but did not complete login."))
          client.close()
          result("EXPIRED")
          return
        }
        if directory {
          precondition(answers == 1 && !client.canKey && !client.writable)
          precondition(
            (persistent && retries == 3 && reason == ASLError.directoryUnavailable.reason)
              || (invalid && retries == 1 && reason == "Invalid AllStarLink DNS record."))
          client.close()
          result("STOPPED")
          return
        }
        if registered {
          precondition(!client.writable)
          if options.contains("-initialTimeout") || nodeMove {
            let initial = options.contains("-initialTimeout")
            let changed = options.contains("-moveChanged")
            let denied = overlap || options.contains("-moveDenied") || options.contains("-lateDenied")
            precondition(initial || changed || denied || options.contains("-moveTimeout"))
            precondition(answers == (initial ? 0 : 1))
            let expected =
              changed
              ? "Assigned node changed. Reconnect to use the new number."
              : (denied ? "Registration declined." : "AllStarLink registration interrupted.")
            if options.contains("-drainPost") && denied {
              precondition(reason == "Registration declined. Check your assigned node and node password.")
            } else {
              precondition(reason == expected)
            }
            Task {
              let count = await ASLPortal.shared.testRegistrations
              let expectedCount = overlap ? (twice ? 4 : 3) : (initial || changed ? 1 : (denied ? 2 : 3))
              precondition(count == expectedCount)
              result("STOPPED")
            }
          } else if CommandLine.arguments.contains("-offlineRenewal") {
            precondition(reason == "AllStarLink registration interrupted.")
            Task {
              let count = await ASLPortal.shared.testRegistrations
              precondition(count == 3)
              result("OFFLINE")
            }
          } else if reason == "Registration declined." {
            Task {
              let count = await ASLPortal.shared.testRegistrations
              precondition(count == (CommandLine.arguments.contains("-denyRegistration") ? 1 : 2))
              result("DENIED")
            }
          } else if reason.contains("another access method") {
            result("CHALLENGE")
          } else {
            result("FAIL " + reason)
          }
          active?.close()
          return
        }
        if (CommandLine.arguments.contains("-decline")
          || CommandLine.arguments.contains("-earlyBye")) && reason.contains("declined")
        {
          result("REFUSED")
        } else {
          result("FAIL " + reason)
        }
        active?.close()
      }
      let moving = CommandLine.arguments.contains("-routeMove")
      let routeOutage = CommandLine.arguments.contains("-routeOutage")
      var outageCount = 0
      client.waitingForNetwork = {
        outageCount += 1
        precondition(routeOutage && outageCount == 1 && !client.writable)
      }
      client.recovering = { delay in
        if nodeMove {
          retries += 1
          precondition(delay == retries && retries <= (twice || older ? 2 : 1) && !client.writable && !client.canKey)
          client.speak(Bytes(repeating: 0, count: 320))
          if options.contains("-moveCancel") {
            Task { @MainActor in
              while await ASLPortal.shared.testRegistrations < 2 {
                try? await Task.sleep(for: .milliseconds(10))
              }
              if options.contains("-drainPost") {
                while await ASLPortal.shared.testDrainWaiters == 0 {
                  try? await Task.sleep(for: .milliseconds(10))
                }
              }
              client.close()
              try? await Task.sleep(for: .milliseconds(500))
              let count = await ASLPortal.shared.testRegistrations
              precondition(count == 2)
              result("STOPPED")
            }
          }
          return
        }
        if directory {
          retries += 1
          precondition(
            !client.canKey && !client.writable && retries <= 3 && delay == (1 << (retries - 1)))
          return
        }
        if routeOutage || moving || preferred {
          retries += 1
          precondition(delay == retries && retries <= retryCount && !client.writable)
          return
        }
        if CommandLine.arguments.contains("-cascade") { return }
        result("unexpected retry")
        active?.close()
      }
      client.online = {
        guard let peer = active else { return }
        precondition(peer.canKey && peer.writable && peer.hamVoIP == (portal || registered))
        precondition(peer.networkDetail == (portal || registered ? "HamVoIP" : nil))
        if preferred {
          answers += 1
          if answers == 1 {
            if options.contains("-nodeRelease") {
              peer.speak(codec.encode(Array(repeating: 1200, count: 160)))
              peer.pathPreference(true)
              // The test node releases us. No local finish() should be needed.
              return
            }
            let advisory = options.contains("-advisoryMove")
            let withdraw = options.contains("-withdrawMove")
            if advisory && !withdraw { peer.pathPreference(true) }
            peer.speak(codec.encode(Array(repeating: 1200, count: 160)))
            if advisory {
              if withdraw { peer.pathPreference(true) }
              DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) {
                precondition(peer.writable && retries == 0)
                peer.speak(codec.encode(Array(repeating: 1800, count: 160)))
                peer.finish()
                if withdraw {
                  peer.pathPreference(false)
                  DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) {
                    precondition(peer.writable && retries == 0)
                    peer.pathPreference(true)
                  }
                }
              }
              return
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
              peer.preferredPathChanged(true)
              peer.preferredPathChanged(true)
              precondition(!peer.canKey && !peer.writable && retries == retryCount)
              peer.speak(codec.encode(Array(repeating: 1800, count: 160)))
            }
          } else {
            precondition(answers == 2 && retries == (directory ? 3 : retryCount))
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
              peer.close()
              result("REJOINED")
            }
          }
          return
        }
        if nodeMove {
          answers += 1
          if answers == 1 && (overlap || older || options.contains("-lateDenied") || options.contains("-drainPost")) {
            Task { @MainActor in
              while await ASLPortal.shared.testRegistrations < 2 {
                try? await Task.sleep(for: .milliseconds(10))
              }
              peer.transportLost(routeChanged: true)
              if twice {
                while await ASLPortal.shared.testRegistrations < 3 {
                  try? await Task.sleep(for: .milliseconds(10))
                }
                peer.transportLost(routeChanged: true)
              }
            }
          } else if answers == 1 || (answers == 2 && older) {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
              peer.transportLost(routeChanged: true)
              if options.contains("-moveChanged") {
                precondition(DedicatedNode(number: "45678", password: "sample").save(station.call))
              }
            }
          } else {
            precondition((options.contains("-moveRetry") && answers == 2 && retries == 1)
              || (older && answers == 3 && retries == 2))
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
              peer.close()
              Task {
                let count = await ASLPortal.shared.testRegistrations
                precondition(count == (older ? 4 : 3))
                result("REJOINED")
              }
            }
          }
          return
        }
        if CommandLine.arguments.contains("-cancelRenewal") {
          Task { @MainActor in
            while await ASLPortal.shared.testRegistrations < 2 {
              try? await Task.sleep(for: .milliseconds(10))
            }
            peer.close()
            try? await Task.sleep(for: .milliseconds(600))
            let count = await ASLPortal.shared.testRegistrations
            precondition(count == 2)
            result("STOPPED")
          }
          return
        }
        if routeOutage { precondition(retries == 1 && outageCount == 1) }
        if moving { precondition(retries == 1 && outageCount == 0) }
        for x: Int16 in [1200, 1800] { peer.speak(codec.encode(Array(repeating: x, count: 160))) }
        peer.finish()
      }
      client.receive = { b in
        precondition(active?.canKey == false && b.count == 320)
        let samples = codec.decodePCM(b)
        precondition(samples.count == 160)
        blocks += 1
        if !CommandLine.arguments.contains("-gsm") {
          let law: IAXFormat = CommandLine.arguments.contains("-alaw") ? .aLaw : .muLaw
          precondition(samples[0] == law.unpack(law.pack(Int16(blocks * 1000))))
        }
        if blocks == 4 { precondition(boundaries == [3]) }
        let total = registered ? 3 : 4
        if blocks == total {
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
            precondition(active?.canKey == true && blocks == total)
            precondition(boundaries == (registered ? [3] : [3, 4]))
            active?.close()
            if registered {
              Task {
                let n = await ASLPortal.shared.testRegistrations
                try? await Task.sleep(for: .milliseconds(550))
                let after = await ASLPortal.shared.testRegistrations
                let minimum = CommandLine.arguments.contains("-dropRenewal") ? 3 : 2
                precondition(n >= minimum && after == n)
                result("PASS")
              }
            } else {
              result("PASS")
            }
          }
        }
      }
      if options.contains("-iaxKeyMove") {
        client.online = {}
        client.activity = {
          guard let peer = active, !peer.handoffPendingForTest else { return }
          peer.preferredPathChanged(true)
          precondition(peer.handoffPendingForTest && !peer.canKey)
        }
        client.receive = { bytes in
          precondition(active?.handoffPendingForTest == true && bytes.count == 320)
          blocks += 1
        }
        client.turnEnded = {}
        client.recovering = { delay in
          precondition(blocks == 1 && delay == 1 && active?.canKey == false)
          result("MOVED")
          active?.close()
        }
      }
      if CommandLine.arguments.contains("-iaxResume") {
        client.online = {
          // Let the next NWConnection receive arm, then queue a full frame
          // behind the simulated interruption. Only the next mini may play.
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            result("PAUSED")
            Thread.sleep(forTimeInterval: 0.4)
            active?.discardBufferedSpeech()
          }
        }
        client.receive = { bytes in
          let samples = codec.decodePCM(bytes)
          let law = IAXFormat.aLaw
          precondition(samples.count == 160 && samples.allSatisfy { $0 == law.unpack(law.pack(2000)) })
          blocks += 1
        }
        client.turnEnded = {
          precondition(blocks == 1)
          result("RESUMED")
          active?.close()
        }
      }
      if CommandLine.arguments.contains("-iaxQuiet") {
        client.online = {}
        client.receive = { bytes in
          let samples = codec.decodePCM(bytes)
          let law = IAXFormat.muLaw
          let target = law.unpack(law.pack(blocks < 2 ? 1000 : 2000))
          let valid = blocks == 1 ? 80 : 160
          precondition(
            samples.count == 160 && samples.prefix(valid).allSatisfy { $0 == target }
              && samples.dropFirst(valid).allSatisfy { $0 == 0 })
          blocks += 1
        }
        client.turnEnded = {
          boundaries.append(blocks)
          if boundaries.count == 1 {
            precondition(blocks == 2)
            result("FIRST")
          } else {
            precondition(boundaries == [2, 3])
            result("BOTH")
            active?.close()
          }
        }
      }
      if options.contains("-iaxRetained") {
        client.online = {
          precondition(active?.canKey == true)
          result("READY")
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
            active?.setupPath(available: false, primary: nil)
            precondition(active?.canKey == false && active?.reportedStale == true)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.075) {
              active?.setupPath(available: true, primary: .wifi)
              precondition(active?.canKey == false && active?.reportedStale == true)
              result("RETURNED")
            }
          }
        }
        client.freshnessChanged = { blocked in
          if !blocked {
            precondition(active?.canKey == true)
            result("CONFIRMED")
            active?.close()
          }
        }
      }
      if CommandLine.arguments.contains("-iaxWake") {
        var stale = false
        client.online = {
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            precondition(active?.canKey == true)
            precondition(active?.timestampedRadioForTest == true)
            active?.simulateIAXSleepForTest()
            precondition(active?.canKey == false)
            active?.checkOnWake()
            precondition(stale)
          }
        }
        client.freshnessChanged = { blocked in
          precondition(stale != blocked && active?.canKey == !blocked)
          stale = blocked
          if !blocked {
            result("AWAKE")
            active?.close()
          }
        }
      }
      if CommandLine.arguments.contains("-iaxStall") {
        client.online = {
          precondition(active?.canKey == true)
          answers += 1
          if answers == 2 {
            precondition(retries == 1)
            result("REJOINED")
            active?.close()
          }
        }
        client.recovering = { delay in
          precondition(answers == 1 && retries == 0 && delay == 1)
          precondition(active?.canKey == false && active?.writable == false)
          retries += 1
        }
      }
      if CommandLine.arguments.contains("-iaxSilence") {
        var stale = false
        var afterLock = 0
        let drop = CommandLine.arguments.contains("-iaxDrop")
        client.online = {
          precondition(active?.canKey == true)
          if retries != 0 {
            precondition(drop && retries == 1)
            result("REJOINED")
            active?.close()
          }
        }
        client.recovering = { delay in
          precondition(drop && stale && afterLock >= 350 && delay == 1 && retries == 0)
          precondition(active?.canKey == false && active?.writable == false)
          retries += 1
        }
        client.receive = { block in
          precondition(block.count == 320)
          blocks += 1
          if stale { afterLock += 1 }
          if blocks == 800 && !stale { result("PTT open on unanswered probe") }
        }
        client.freshnessChanged = { value in
          precondition(value != stale)
          stale = value
          if value {
            precondition(active?.canKey == false)
          } else {
            precondition(active?.canKey == true && blocks >= 1050 && afterLock >= 350)
            result("RESTORED")
            active?.close()
          }
        }
      }
      if options.contains("-dnsHandoff") {
        precondition(dualDirect && options.contains("-simulateOutage"))
        client.setupPath(available: true, primary: .wifi)
        client.start()
        // No actor yield. The initial Wi-Fi lookup is still queued.
        client.setupPath(available: true, primary: .cellular)
        precondition(!client.canKey && !client.writable)
        return
      }
      if options.contains("-loginPath") {
        precondition(options.contains("-simulateOutage"))
        client.setupPath(available: true, primary: .wifi)
        client.waitingForNetwork = {
          outageCount += 1
          precondition(outageCount == 1 && !client.writable && !client.canKey)
          result("offline")
        }
        client.recovering = { delay in
          retries += 1
          precondition(outageCount == 1 && retries == 1 && delay == 1)
          precondition(!client.writable && !client.canKey)
          result("retry")
        }
        client.failed = { reason in result(reason); client.close() }
        client.online = {
          precondition(client.writable && client.canKey && retries == outageCount)
          result("ANSWERED")
        }
        // The peer signals only after it receives our response to its first
        // message. Keep the same UDP endpoint through the remaining exchange.
        _ = Timer.scheduledTimer(withTimeInterval: 0.02, repeats: true) { timer in
          guard let step = try? String(contentsOf: report, encoding: .utf8),
            ["move", "prefer", "sustain", "drop", "restore"].contains(step) else { return }
          if step == "drop" {
            client.setupPath(available: false, primary: nil)
            return
          }
          if step == "restore" {
            timer.invalidate()
            client.setupPath(available: true, primary: .cellular)
            return
          }
          timer.invalidate()
          precondition(!client.writable && !client.canKey)
          result("observed")
          if step == "move" {
            client.setupPath(available: true, primary: .cellular)
          } else {
            client.pathPreference(true)
            if step == "prefer" { client.pathPreference(false) }
          }
        }
      }
      client.start()
      if routeOutage || moving {
        Task { @MainActor in
          while await ASLPortal.shared.testRoutes == 0 {
            try? await Task.sleep(for: .milliseconds(10))
          }
          if moving {
            client.setupPath(available: true, primary: .wifi)
            client.setupPath(available: true, primary: nil)
            client.setupPath(available: true, primary: .wifi)
            precondition(retries == 0)
            client.setupPath(available: true, primary: .cellular)
            client.setupPath(available: true, primary: .wifi)
            client.setupPath(available: true, primary: .cellular)
            precondition(retries == 1)
            return
          }
          client.pathUnavailable(true)
          client.pathUnavailable(true)
          client.start()
          client.pathUnavailable(false)
          client.pathUnavailable(false)
        }
      }
    }
  }
#endif
#if targetEnvironment(simulator)
  enum VoiceOnlyCheck {
    static var clients = [Link]()
    private static func checkStarTurns() {
      for name in ["REF001", "XRF001"] {
        let s = Station(dmr: false, call: "N0ABC", reflector: name)
        var peer = s
        peer.call = "N0XYZ"
        func frame(_ packet: Bytes) -> Bytes {
          s.xrf ? s.dextraFrame(Array(packet.dropFirst(2)))! : packet
        }
        let voice = Bytes(0..<9)
        for other in ["", s.call] {
          var reflected = s
          reflected.call = other
          let t = Terminal()
          let header = frame(peer.dplus(77, 0))
          let audio = frame(peer.dplus(77, 1, voice))
          _ = t.star(header, s, at: 10)
          precondition(t.star(audio, s, at: 10.1) == voice)
          _ = t.star(frame(reflected.dplus(78, 0)), s, at: 11)
          precondition(t.stream == 77 && t.caller == peer.call && t.boundary == nil)
          precondition(t.star(audio, s, at: 11.299) == voice)
          _ = t.star(header, s, at: 11.4)
          precondition(t.boundary == .header && t.starOpening(11.4) == 0)
          _ = t.star(header, s, at: 12.601)
          precondition(t.boundary == .restart && t.starOpening(12.601) > 1.19)
          _ = t.star(frame(reflected.dplus(77, 0)), s, at: 12.7)
          precondition(t.stream == nil && t.caller == nil && t.starOpening(12.7) == 0)
          precondition(t.star(audio, s, at: 12.8) == nil)
        }
      }
    }

    static func run() {
      checkStarTurns()
      let routerMove = CommandLine.arguments.contains("-wifiSession")
      let move = routerMove || CommandLine.arguments.contains("-stalePath")
      let late = CommandLine.arguments.contains("-lateSpeech")
      for mode in (late ? ["REWIND", "DPlus"] : move ? ["M17"] : ["REWIND", "DPlus", "M17"]) {
        var s = Station(
          dmr: mode == "REWIND", call: "N0ABC", dmrHost: "127.0.0.1", starHost: "127.0.0.1",
          reflector: "REF001", radioID: "1234567", group: "91", secret: "fixture")
        if mode == "M17" { s.m17Code = "M17-M17 C" }
        let link = Link(s)
        clients.append(link)
        var stale = false
        var recovered = false
        var frames = 0
        var overdue = 0
        if late {
          link.failed = { preconditionFailure($0) }
          link.receive = { [weak link] bytes in
            guard let link, !bytes.isEmpty else { return }
            frames += 1
            if frames == 1 {
              link.preferredPathChanged(true)
              precondition(link.handoffPendingForTest && !link.canKey)
            }
          }
          link.recovering = { _ in
            let expected = CommandLine.arguments.contains("-nextCaller") ? 3 : 2
            precondition(frames == expected && !recovered, mode + " dropped late voice")
            recovered = true
          }
          link.online = { [weak link] in if recovered { link?.close() } }
          link.start()
          continue
        }
        if CommandLine.arguments.contains("-preferDuringSpeech") {
          let withdraw = CommandLine.arguments.contains("-withdrawPreference")
          link.freshnessChanged = { flag in stale = flag }
          link.receive = { [weak link] bytes in
            guard let link, !bytes.isEmpty else { return }
            frames += 1
            if frames == 4 {
              link.preferredPathChanged(true)
              link.preferredPathChanged(true)
              if routerMove {
                link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(1))
                link.setupPath(available: false, primary: nil)
                link.setupPath(available: true, primary: .wifi)
                for id in [2, 2, 3] {
                  link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(id))
                }
                link.preferredPathChanged(false)
              }
              precondition(stale && link.handoffPendingForTest && !link.canKey)
              link.speak(Bytes(repeating: 1, count: 16))
            }
            let overlap = CommandLine.arguments.contains("-overlapRouter")
            if overlap && frames == 7 {
              // The original returns alongside either the last observed
              // replacement or an entirely new router.
              let companion = withdraw ? 3 : 4
              link.setupPath(available: true, primary: .wifi,
                gateways: WiFiRoute.fixture(1) + WiFiRoute.fixture(companion))
              precondition(!stale && !link.handoffPendingForTest && link.canKey)
            }
            if overlap && frames == 8 {
              link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(withdraw ? 1 : 4))
              precondition(stale == !withdraw && link.handoffPendingForTest == !withdraw && link.canKey == withdraw)
            }
            if withdraw && frames == 9 {
              if routerMove {
                link.preferredPathChanged(true)
                link.setupPath(available: true, primary: .wifi, gateways: WiFiRoute.fixture(1))
                precondition(stale && !link.canKey)
              }
              link.preferredPathChanged(false)
              precondition(!stale && !link.handoffPendingForTest && link.canKey)
              DispatchQueue.main.asyncAfter(deadline: .now() + 3) {
                precondition(!recovered && frames >= 18 && link.canKey)
                link.close()
              }
            }
          }
          link.recovering = { [weak link] _ in
            precondition(!withdraw && !recovered && stale && frames >= 18)
            precondition(link?.handoffPendingForTest == false)
            recovered = true
          }
          link.online = { [weak link] in if recovered { link?.close() } }
          link.start()
          continue
        }
        link.receive = { bytes in
          if !bytes.isEmpty {
            frames += 1
            if stale { overdue += 1 }
          }
        }
        link.failed = { _ in preconditionFailure("Unexpected login failure " + mode) }
        link.freshnessChanged = { [weak link] flag in
          stale = flag
          if move {
            precondition(flag && link?.handoffPendingForTest == true)
          } else if !flag {
            precondition(mode != "M17" && overdue >= 60 && frames >= 190)
            link?.close()
          }
        }
        link.recovering = { [weak link] _ in
          if move {
            precondition(stale && overdue >= 15 && frames >= 130 && !recovered)
            precondition(link?.handoffPendingForTest == false)
            recovered = true
            return
          }
          precondition(mode == "M17" && stale && overdue >= 150 && frames >= 300 && !recovered)
          recovered = true
        }
        link.online = { [weak link] in
          if recovered { link?.close() }
          else if move {
            link?.setupPath(available: true, primary: .cellular)
            link?.setupPath(available: true, primary: .wifi)
          }
        }
        link.start()
      }
    }
  }
#endif

#if targetEnvironment(simulator)
  enum DMRRouteCheck {
    static var links = [Link]()
    static var stopped = Set<Int>()
    static func run() {
      for (index, network) in [RadioNetwork.bm, .tgif, .freedmr, .systemx, .adn].enumerated() {
        var station = Station(
          dmr: true, call: "N0ABC", dmrHost: "master.invalid", radioID: "1234567", group: "91",
          secret: "fixture")
        if index > 0 {
          station.profile = DMRProfile(
            network: network, server: network == .tgif ? network.defaultHost :
              (CommandLine.arguments.contains("-dmrLiteral") ? "::1" : "master.invalid"),
            port: String(62030 + index), suffix: "01", key: "fixture")
        }
        precondition(station.valid)
        // Literal addresses connect immediately. The dual-stack fixture
        // deliberately ignores the first address until the client retries.
        let initialRetries = station.host == "::1" ? 0 : 1
        let link = Link(station)
        links.append(link)
        var retries = 0
        var answers = 0
        let wake = CommandLine.arguments.contains("-dmrWake")
        var transitions = [Bool]()
        if wake { link.freshnessChanged = { transitions.append($0) } }
        let stop = CommandLine.arguments.contains("-dmrStop")
        let expiredPath = CommandLine.arguments.contains("-dmrExpiredPath")
        if stop && expiredPath {
          _ = Timer.scheduledTimer(withTimeInterval: 0.025, repeats: true) { [weak link] timer in
            guard let link else { timer.invalidate(); return }
            guard link.awaitingProofForTest else { return }
            timer.invalidate()
            link.pathPreference(true)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) { link.pathPreference(false) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.25) {
              precondition(link.awaitingProofForTest && !link.writable && retries == 0)
              link.ageForTest(19)
              link.pathUnavailable(true)
              link.pathUnavailable(false)
            }
          }
        }
        link.failed = { [weak link] reason in
          precondition(stop && answers == 0 && retries == 0 && link?.writable == false)
          precondition(
            !expiredPath && index.isMultiple(of: 2)
              ? reason.contains("declined") : reason.contains("Authentication timed out"))
          link?.close()
          precondition(stopped.insert(index).inserted)
          if stopped.count == 5 {
            try! "STOPPED".write(
              to: URL.documentsDirectory.appendingPathComponent("dmr-stop.txt"), atomically: true,
              encoding: .utf8)
          }
        }
        link.recovering = { [weak link] delay in
          retries += 1
          precondition(!stop && retries <= initialRetries + 1 && delay == retries && link?.writable == false)
        }
        link.online = { [weak link] in
          answers += 1
          precondition(answers == retries + 1 - initialRetries && answers <= 2 && link?.writable == true)
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            if answers == 1 {
              if wake {
                precondition(link?.timestampedRadioForTest == true, "No UDP arrival timestamp")
                link?.simulateRadioSleepForTest()
                for _ in 0..<10 { link?.checkOnWake() }
                precondition(transitions == [true])
              } else {
                link?.pathPreference(true)
                link?.pathPreference(false)
              }
              let settle = CommandLine.arguments.contains("-lostWake") ? 6.2 : 1.2
              DispatchQueue.main.asyncAfter(deadline: .now() + settle) {
                precondition(link?.writable == true && answers == 1 && retries == initialRetries)
                if wake { precondition(transitions == [true, false]) }
                let withdraw = CommandLine.arguments.contains("-dmrWithdrawTX")
                if !withdraw { link?.pathPreference(true) }
                if CommandLine.arguments.contains("-dmrDuringTX") {
                  link?.speak(Bytes(repeating: 0, count: 27))
                  if withdraw { link?.pathPreference(true) }
                  DispatchQueue.main.asyncAfter(deadline: .now() + 1.25) {
                    precondition(link?.writable == true && answers == 1 && retries == initialRetries)
                    link?.speak(Bytes(repeating: 1, count: 27))
                    if withdraw { link?.pathPreference(false) }
                    link?.finish()
                    if withdraw {
                      DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) {
                        precondition(link?.writable == true && answers == 1 && retries == initialRetries)
                        link?.pathPreference(true)
                      }
                    }
                  }
                }
              }
            } else { link?.close() }
          }
        }
        link.start()
      }
    }
  }
#endif

#if targetEnvironment(simulator)
  enum ReflectorAddressCheck {
    private static func checkXRF() {
      let table = FusionDirectory.parseXRF(Data("""
        XRF001 8.8.8.8
        XRF002 127.0.0.1
        XRF003 10.0.0.1
        XRF004 8.8.4.4
        XRF004 1.1.1.1
        XRF005 example.invalid
        """.utf8))
      precondition(table.count == 1 && table["XRF001"]?.port == 30001)
      let item = Favorite.parse("xrf001 c", network: .ref)!
      precondition(item.title == "XRF001 C" && !item.dmr && item.network == .ref)
      precondition(Favorite.parse("001C", network: .ref)?.code == "REF001C")
      precondition(Favorite.parse("XRF000C", network: .ref) == nil)
      let s = Station(call: "N0ABC", reflector: "XRF001", module: "C")
      precondition(s.valid)
      let link = Link(s)
      var joins = 0, ends = 0, audio = [UInt8]()
      link.online = { joins += 1 }
      link.turnEnded = { ends += 1 }
      link.receive = { audio.append($0.first ?? 255) }
      link.failed = { preconditionFailure($0) }
      let ack = Array(s.login.prefix(10)) + "ACK".bytes + [0]
      var mismatch = ack
      mismatch[9] = 68
      link.accept(mismatch)
      precondition(joins == 0)
      link.accept(ack)
      link.accept(ack)
      precondition(joins == 1 && !link.writable && !link.canKey)
      var peer = s
      peer.call = "N0XYZ"
      let first = peer.packet(77, 1, Bytes(repeating: 1, count: 9))
      link.accept(first)
      peer.module = "D"
      link.accept(peer.packet(77, 0))
      link.accept(first)
      precondition(audio.isEmpty && link.openingForTest == 0)
      peer.module = "C"
      peer.reflector = "XLX001"
      link.accept(peer.packet(77, 0))
      link.accept(peer.packet(78, 1, Bytes(0..<9)))
      link.accept(first)
      link.accept(first)
      link.accept(peer.packet(77, 3, Bytes(repeating: 3, count: 9)))
      link.accept(peer.packet(77, 2, Bytes(repeating: 2, count: 9)))
      precondition(audio == [1, 2, 3] && link.terminal.caller == "N0XYZ")
      link.accept(peer.packet(77, 4, end: true))
      link.accept(first)
      precondition(ends == 1 && audio.count == 3 && link.terminal.caller == nil)
      link.close()
    }
    static var links = [Link]()
    static func run() {
      if CommandLine.arguments.contains("-preferNetwork") {
        let xrf = CommandLine.arguments.contains("-xrfOpening")
        if xrf { checkXRF() }
        let link = Link(Station(call: "N0ABC", starHost: "127.0.0.1",
          reflector: xrf ? "XRF001" : "REF001", module: "C"))
        links.append(link)
        if xrf && CommandLine.arguments.contains("-xrfWire") {
          var received = [UInt8]()
          link.failed = { preconditionFailure($0) }
          link.online = { [weak link] in
            precondition(link?.writable == false && link?.canKey == false)
            link?.speak(Bytes(0..<9))
          }
          link.receive = { [weak link] bytes in
            precondition(link?.terminal.caller == "N0XYZ")
            received.append(bytes.first ?? 255)
          }
          link.turnEnded = { [weak link] in
            precondition(received == [1, 2, 3])
            DispatchQueue.main.async { link?.close() }
          }
          link.start()
          return
        }
        precondition(link.checkPreferredDigital())
        return
      }
      for name in ["REF001", "XRF001", "p25", "m17", "ysf", "nx"] {
        var s = Station(
          call: "N0ABC", starHost: "reflector.invalid", reflector: name, module: "C",
          radioID: "1234567")
        switch name {
        case "p25": s.p25ID = "10200"
        case "m17": s.m17Code = "M17-M17 C"
        case "ysf": s.fusionID = "22022"
        case "nx":
          s.nxdnGroup = "31313"
          s.nxdnID = "12345"
        default: break
        }
        precondition(s.valid)
        let link = Link(s)
        links.append(link)
        var retries = 0
        var answers = 0
        let wake = CommandLine.arguments.contains("-reflectorWake")
        var changes = [Bool]()
        if wake { link.freshnessChanged = { changes.append($0) } }
        link.failed = { fatalError($0) }
        link.recovering = { delay in
          retries += 1
          precondition(retries <= 2 && delay == retries)
        }
        link.online = { [weak link] in
          answers += 1
          precondition(answers == retries && answers <= 2)
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            guard answers == 1 else { link?.close(); return }
            if wake {
              guard let link else { preconditionFailure() }
              precondition(link.timestampedRadioForTest, "No reflector UDP arrival timestamp")
              let beat: Bytes
              switch name {
              case "REF001": beat = [3, 96, 0]
              case "XRF001": beat = "N0ABC   ".bytes + [0]
              case "m17": beat = "PING".bytes + Bytes(repeating: 0, count: 6)
              default: beat = link.hello
              }
              if ["p25", "ysf", "nx"].contains(name) {
                link.checkPollReturnForTest(beat)
                precondition(changes == [true, false, true, false])
                changes.removeAll()
                link.setupPath(available: false, primary: nil)
                link.setupPath(available: true, primary: .wifi)
                link.accept(beat)
                precondition(changes == [true], name + " unsolicited reply granted PTT")
              } else {
                link.setupPath(available: false, primary: nil)
                let queued = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
                link.setupPath(available: true, primary: .wifi)
                precondition(changes == [true], name + " reported recovery without fresh control")
                link.accept(beat) // No arrival timestamp.
                link.accept(beat, receivedAt: queued)
                precondition(changes == [true], name + " queued heartbeat released hold")
              }
              link.simulateRadioSleepForTest()
              link.accept(beat, receivedAt: 1)
              precondition(changes == [true], name + " accepted expired heartbeat")
              let beforePoll = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) - 1_000_000
              for _ in 0..<10 { link.checkOnWake() }
              if ["p25", "ysf", "nx"].contains(name) {
                link.accept(beat, receivedAt: beforePoll)
              }
              precondition(changes == [true], name + " allowed stale control")
              DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) {
                precondition(changes == [true, false], name + " failed to recover")
                link.preferredPathChanged(true)
              }
            } else { link?.preferredPathChanged(true) }
          }
        }
        link.start()
      }
    }
  }
#endif
