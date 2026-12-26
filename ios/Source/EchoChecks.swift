#if targetEnvironment(simulator)
  import Foundation
  enum EchoChecks {
    static func handoff(_ client: EchoSession) {
      let args = CommandLine.arguments
      let bounce = args.contains("-bounce")
      let moves = args.contains("-moves")
      let outages = moves && args.contains("-cooldown")
      if bounce {
        let marker = URL.documentsDirectory.appendingPathComponent("route-loss.txt")
        _ = Timer.scheduledTimer(withTimeInterval: 0.02, repeats: true) { [weak client] timer in
          guard let client else {
            timer.invalidate()
            return
          }
          guard (try? String(contentsOf: marker, encoding: .utf8)) == "drop" else { return }
          timer.invalidate()
          client.pathChanged(false, nil)
          precondition(!client.canKey)
          try! "offline".write(to: marker, atomically: true, encoding: .utf8)
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.9) {
            if args.contains("-stopOffline") {
              client.close()
              report("stopped")
            }
            client.pathChanged(true, .wifi)
            client.pathChanged(true, .wifi)
          }
        }
      }
      var answers = 0
      var stops = 0
      var pathUpdates: [Bool] = []
      client.recoveryPathChanged = { [weak client] offline in
        precondition(client?.canKey == false)
        pathUpdates.append(offline)
      }
      var speechEnds = 0
      func report(_ value: String) {
        try! value.write(
          to: URL.documentsDirectory.appendingPathComponent("handoff.txt"), atomically: true,
          encoding: .utf8)
      }
      client.interrupted = { [weak client] offline in
        if args.contains("-nextSpeaker") { precondition(speechEnds == 2) }
        stops += 1
        if (bounce && stops == 2) || (outages && answers == 3 && stops == 4) {
          precondition(offline && client?.canKey == false)
          return
        }
        let extra = outages && answers > 3 ? 1 : 0
        precondition(stops == (moves ? answers + extra : 1) && client?.canKey == false)
        if args.contains("-detourOffline") {
          precondition(offline && speechEnds == 1)
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            client?.pathChanged(true, .cellular)
          }
          return
        }
        precondition(
          offline == ((outages && answers == 4) || !(args.contains("-seamless") || moves)))
        client?.finish()
      }
      client.failure = { reason in report(reason) }
      client.online = { [weak client] in
        guard let client else { return }
        answers += 1
        if moves {
          if answers == 1 {
            client.pathChanged(true, .wifi)
            client.setListenOnly(false)
          }
          precondition(client.canKey && stops == answers - 1 + (outages && answers > 3 ? 1 : 0))
          if answers == 5 {
            if outages { precondition(pathUpdates == [true, false, false]) }
            // Let the answer event finish delivering the station info packet.
            DispatchQueue.main.async {
              client.close()
              report("repeated moves")
            }
            return
          }
          let nextWiFi = answers.isMultiple(of: 2)
          for _ in 0..<3 { client.speak([Int16](repeating: 1200, count: 160)) }
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
            func restore() {
              client.pathChanged(true, nextWiFi ? .wifi : .cellular)
              client.pathChanged(true, nextWiFi ? .wifi : .cellular)
            }
            if outages && answers == 4 {
              client.pathChanged(false, nil)
              DispatchQueue.main.asyncAfter(deadline: .now() + 3) { restore() }
            } else {
              restore()
              if outages && answers == 3 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
                  client.pathChanged(false, nil)
                }
                DispatchQueue.main.asyncAfter(deadline: .now() + 4.5) { restore() }
              }
            }
            precondition(!client.canKey)
          }
          return
        }
        if answers == 1 {
          client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(1))
          client.pathChanged(true, .wifi, gateways: WiFiRoute.unspecified)
          client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(1).reversed())
          client.pathChanged(true, .wifi)
          client.pathChanged(true, .wifi, gateways: [WiFiRoute.fixture(1)[0]])
          client.pathChanged(true, .wifi, gateways: [WiFiRoute.fixture(2)[1]])
          precondition(stops == 0)
          client.setListenOnly(false)
          if args.contains("-speechMove") {
            var packets = 0
            if args.contains("-splitProxyMove") {
              Task { @MainActor in
                let limit = ContinuousClock.now.advanced(by: .seconds(2))
                while client.canKey && ContinuousClock.now < limit {
                  try! await Task.sleep(for: .milliseconds(2))
                }
                precondition(!client.canKey && !client.checkPress() && packets == 0)
                client.speak([Int16](repeating: 1200, count: 640))
                client.pathChanged(true, .cellular)
                precondition(stops == 0 && !client.canKey)
                try! "moving".write(to: URL.documentsDirectory.appendingPathComponent("split.txt"),
                                   atomically: true, encoding: .utf8)
              }
            }
            // Let a local UDP fixture fill the queue before the path callback.
            func requestFreshReport() {
              let marker = URL.documentsDirectory.appendingPathComponent("login-move.txt")
              try! "heartbeat".write(to: marker, atomically: true, encoding: .utf8)
            }
            func waitForPackets() {
              let marker = URL.documentsDirectory.appendingPathComponent("login-move.txt")
              try! "ready".write(to: marker, atomically: true, encoding: .utf8)
              for _ in 0..<200 {
                if (try? String(contentsOf: marker, encoding: .utf8)) == "sent" { return }
                Thread.sleep(forTimeInterval: 0.01)
              }
              preconditionFailure("Local peer did not queue audio")
            }
            if args.contains("-queuedMove") {
              DispatchQueue.main.async {
                if args.contains("-txBye") {
                  precondition(client.checkPress())
                  // Three frames leave an unsent partial GSM packet.
                  for _ in 0..<3 { client.speak([Int16](repeating: 1200, count: 160)) }
                }
                waitForPackets()
                client.pathChanged(true, .cellular)
                if args.contains("-backlogMove") { precondition(stops == 0 && !client.canKey) }
              }
            }
            client.audio = { [weak client] samples, _, _ in
              guard let client else { return }
              precondition(samples.count == 640 && stops == 0)
              packets += 1
              if packets == 2 && !args.contains("-tailMove") && !args.contains("-queuedMove") {
                if args.contains("-lossFirst") {
                  client.pathChanged(false, nil)
                  client.pathChanged(false, nil)
                  precondition(stops == 0 && !client.canKey && !client.checkPress())
                  client.speak([Int16](repeating: 1200, count: 640))
                } else if args.contains("-routerMove") {
                  client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(1) + WiFiRoute.fixture(2))
                  precondition(stops == 0)
                  client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(2))
                  client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(2).reversed())
                } else {
                  client.pathChanged(true, .cellular)
                  client.pathChanged(true, .cellular)
                }
                precondition(stops == 0 && !client.canKey)
              }
              if packets == 3 && args.contains("-lossToCell") {
                client.pathChanged(true, .cellular)
                precondition(stops == 0 && !client.canKey)
              }
              if packets == 3 && args.contains("-dropDetour") {
                client.pathChanged(false, nil)
                client.pathChanged(false, nil)
                precondition(stops == 0 && !client.canKey && !client.checkPress())
                if !args.contains("-returnPath") && !args.contains("-detourOffline") {
                  client.pathChanged(true, .cellular)
                }
              }
              if packets == 3 && args.contains("-lateGateway") && !args.contains("-reverseOverlap") {
                client.pathChanged(true, .cellular)
                client.pathChanged(true, .wifi)
                client.pathChanged(true, .wifi)
                client.pathChanged(true, .wifi, gateways: WiFiRoute.unspecified)
                client.pathChanged(true, .wifi, gateways: [WiFiRoute.fixture(1)[1]])
                precondition(!client.canKey && stops == 0)
              }
              if packets == 4 && args.contains("-overlap") {
                client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(1) + WiFiRoute.fixture(2))
              }
              if packets == 5 && args.contains("-overlap") {
                client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(args.contains("-returnPath") ? 1 : 2))
              } else if packets == 4 && !args.contains("-overlap") && args.contains("-returnPath") {
                client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(1))
              } else if packets == 4 && args.contains("-otherWiFi") {
                client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(2))
              }
            }
            client.burstEnded = { [weak client] in
              guard let client else { return }
              if args.contains("-remoteBye") { return }
              speechEnds += 1
              precondition(packets == 10 * speechEnds && stops == 0)
              if args.contains("-nextSpeaker") { precondition(speechEnds <= 2 && !client.canKey) }
              if args.contains("-tailBacklog") {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.44) {
                  waitForPackets()
                  client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(2))
                  precondition(stops == 0 && !client.canKey)
                }
              }
              if args.contains("-tailMove") {
                if args.contains("-lossFirst") { client.pathChanged(false, nil) }
                else { client.pathChanged(true, .cellular) }
                precondition(!client.canKey && stops == 0)
              }
              if args.contains("-tailReturn") {
                if args.contains("-detourTail") { client.pathChanged(false, nil) }
                precondition(!client.canKey && stops == 0)
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
                  client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(1))
                  precondition(!client.canKey && !client.checkPress() && stops == 0, "EchoLink tail restored PTT early")
                  requestFreshReport()
                }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.75) {
                  precondition(client.canKey && answers == 1 && stops == 0)
                  client.close()
                  report("kept original")
                }
              } else if args.contains("-returnPath") {
                precondition(!client.canKey && !client.checkPress(), "EchoLink restored PTT before fresh SDES")
                requestFreshReport()
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.45) {
                  precondition(client.canKey && answers == 1 && stops == 0)
                  client.close()
                  report("kept original")
                }
              } else {
                precondition(!client.canKey)
              }
            }
            return
          }
          if args.contains("-manualTail") {
            var packets = 0
            client.setListenOnly(true)
            client.audio = { [weak client] samples, _, _ in
              guard let client else { return }
              packets += 1
              precondition(samples.count == 640 && stops == 0)
              if packets == 2 { precondition(!client.tryProxy()) }
            }
            client.burstEnded = { [weak client] in
              guard let client else { return }
              precondition(packets == 10 && !client.tryProxy() && stops == 0)
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.55) {
                precondition(client.tryProxy() && stops == 1 && !client.canKey)
              }
            }
            return
          }
          if args.contains("-manualProxy") {
            precondition(client.offersProxy)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
              client.speak([Int16](repeating: 1200, count: 160))
              precondition(!client.tryProxy())
              client.cancel()
              client.setListenOnly(true)
              precondition(client.tryProxy())
              precondition(!client.tryProxy() && !client.canKey)
            }
            return
          }
          precondition(client.offersProxy == args.contains("-auto"))
          // Deliberately interrupt a partially filled GSM packet.
          for _ in 0..<3 { client.speak([Int16](repeating: 1200, count: 160)) }
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
            if args.contains("-seamless") {
              if args.contains("-wifiRoam") {
                client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(2))
                client.pathChanged(true, .wifi, gateways: WiFiRoute.fixture(2))
              } else {
                client.pathChanged(true, .cellular)
              }
            } else {
              client.pathChanged(false, nil)
              client.pathChanged(false, nil)
              if args.contains("-cancelRecovery") {
                client.close()
                report("cancelled")
              }
              DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                client.pathChanged(true, .cellular)
                client.pathChanged(true, .cellular)
                if args.contains("-outage") { precondition(pathUpdates == [false]) }
                if args.contains("-cancelRecovery") { precondition(pathUpdates.isEmpty) }
              }
            }
          }
        } else {
          if args.contains("-manualProxy") {
            precondition(client.usingProxy && !client.offersProxy && !client.tryProxy())
            precondition(answers == 2 && stops == 1 && client.listenOnly && !client.canKey)
          } else {
            precondition(answers == 2 && stops == (bounce ? 2 : 1) && client.canKey)
          }
          client.finish()
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
            client.close()
            report("recovered")
          }
        }
      }
      client.start()
    }
    static var session: EchoSession?
    static func testSession() {
      let records: [Bytes] = [
        [10, 0, 0, 1], [127, 0, 0, 1], [1, 2], [192, 0, 2, 1], [192, 0, 2, 1], [192, 0, 2, 2],
        [192, 0, 2, 3], [192, 0, 2, 4],
      ]
      precondition(EchoDirectory.servers(records) == ["192.0.2.1", "192.0.2.2", "192.0.2.3"])
      Console().checkInterruptedSend()
      let target = Favorite.parse("*echotest*", network: .echo)!
      precondition(
        !target.dmr && target.title == "EchoLink *ECHOTEST*"
          && Favorite.parse(target.code, network: .echo) == target)
      precondition(Favorite.parse("9999", network: .echo)?.network == .echo)
      precondition(Favorite.parse("0000", network: .echo) == nil)
      let args = CommandLine.arguments
      var account = EchoAccount(password: "synthetic")
      precondition(EchoLogin.decode(Data("synthetic".utf8)) == account)
      if args.contains("-proxy") || args.contains("-auto") {
        account.route = args.contains("-auto") ? .auto : .proxy
        account.host = "127.0.0.1"
        account.port = 28100
        account.token = "ProxyKey"
        precondition(account.valid)
        let saved = try! JSONEncoder().encode(account)
        precondition(EchoLogin.decode(Data([0]) + saved) == account)
      }
      let key = "sim-" + UUID().uuidString
      precondition(EchoLogin.save(key, account))
      precondition(EchoLogin.save(key, "irrelevant", missingOnly: true))
      precondition(EchoLogin.read(key) == account)
      precondition(EchoLogin.remove(key))
      precondition(EchoLogin.read(key) == nil)
      let client = EchoSession(
        local: "N0ABC", target: "9999", account: account,
        listenOnly: true)
      session = client
      if args.contains("-loginMove") {
        let marker = URL.documentsDirectory.appendingPathComponent("login-move.txt")
        func report(_ s: String) { try! s.write(to: marker, atomically: true, encoding: .utf8) }
        if !args.contains("-observePath") {
          client.pathChanged(!args.contains("-initialOffline"), .wifi)
        }
        client.interrupted = { offline in
          precondition(!client.canKey)
          report(offline ? "waiting" : "moved")
        }
        client.failure = { report($0) }
        var waitingForRenewal = args.contains("-moveOnRenew")
        client.online = {
          precondition(!client.canKey)
          if waitingForRenewal {
            waitingForRenewal = false
            report("renewing")
            return
          }
          DispatchQueue.main.async {
            client.close()
            report("answered")
          }
        }
        _ = Timer.scheduledTimer(withTimeInterval: 0.02, repeats: true) { timer in
          guard let state = try? String(contentsOf: marker, encoding: .utf8) else { return }
          switch state {
          case "switch", "drop":
            report("observed")
            client.pathChanged(state == "switch", state == "switch" ? .cellular : nil)
          case "restore":
            report("restored")
            client.pathChanged(true, .cellular)
            client.pathChanged(true, .cellular)
          case "cancel":
            client.close()
            client.pathChanged(true, .cellular)
            report("cancelled")
            timer.invalidate()
          case "answered": timer.invalidate()
          default: break
          }
        }
        client.start()
        return
      }
      if args.contains("-cancelDirectory") {
        let marker = URL.documentsDirectory.appendingPathComponent("cancel-directory.txt")
        client.online = { preconditionFailure("Dial after cancellation") }
        client.failure = { _ in preconditionFailure("Stale failure") }
        client.start()
        let fixture = account
        _ = Timer.scheduledTimer(withTimeInterval: 0.02, repeats: true) { timer in
          guard (try? String(contentsOf: marker, encoding: .utf8)) == "cancel" else { return }
          timer.invalidate()
          client.close()
          client.close()
          precondition(!client.canKey)
          let next = EchoSession(local: "N0ABC", target: "9999", account: fixture, listenOnly: true)
          session = next
          next.failure = { reason in
            try! reason.write(to: marker, atomically: true, encoding: .utf8)
          }
          next.start()
          try! "cancelled".write(to: marker, atomically: true, encoding: .utf8)
        }
        return
      }
      if args.contains("-handoff") {
        handoff(client)
        return
      }
      var count = 0
      let rapid = args.contains("-rapidTurns")
      let checkStale = args.contains("-staleEcho")
      var transitions = [Bool]()
      if checkStale {
        client.freshnessChanged = { [weak client] stale in
          guard let client else { preconditionFailure() }
          transitions.append(stale)
          precondition(client.canKey == !stale)
          if stale {
            client.speak(Array(repeating: 1, count: 160))
            client.finish()
          } else {
            precondition(transitions == [true, false] && count == 3)
            client.close()
            session = nil
          }
        }
      }
      var boundaries = [Int]()
      client.burstEnded = { [weak client] in
        guard rapid || args.contains("-dropReceiving") else { return }
        boundaries.append(count)
        if boundaries.count == 2 {
          precondition(boundaries == [3, 6])
          client?.close()
          session = nil
        }
      }
      client.online = { [weak client] in
        guard let client else { return }
        precondition(!client.canKey)
        client.setListenOnly(false)
        precondition(client.canKey)
        precondition(!client.voiceStarted)
        func block(_ i: Int) -> [Int16] {
          (0..<160).map { Int16(9000 * sin(Double(i * 160 + $0) * 0.25)) }
        }
        Console().checkFirstEchoPacket(client, (0..<4).map(block))
        for i in 4..<12 { client.speak(block(i)) }
        if args.contains("-echoWake") {
          client.finish()
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            client.simulateSleep(9)
            client.wake()
            precondition(client.canKey)
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.6) {
              client.simulateSleep(17)
              precondition(!client.canKey && !client.checkPress())
              precondition(transitions == [true])
            }
          }
        } else if args.contains("-dropTalking") {
          // Leave a partial GSM packet and an active encoder at tunnel loss.
          client.speak([Int16](repeating: 1000, count: 160))
        } else {
          client.finish()
        }
      }
      if args.contains("-echoResume") {
        client.burstEnded = { [weak client] in
          precondition(count == 3)
          client?.close()
          session = nil
        }
        let start = client.online
        client.online = { [weak client] in
          start?()
          DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
            try! "queue".write(to: URL.documentsDirectory.appendingPathComponent("proxy-result.txt"),
                               atomically: true, encoding: .utf8)
            if args.contains("-echoStall") {
              Thread.sleep(forTimeInterval: 1.5)
            } else {
              Thread.sleep(forTimeInterval: 0.32)
              client?.skipBufferedSpeech()
            }
            try! "ready".write(to: URL.documentsDirectory.appendingPathComponent("proxy-result.txt"),
                               atomically: true, encoding: .utf8)
          }
        }
      }
      client.audio = { [weak client] pcm, id, _ in
        if args.contains("-echoResume") {
          let marker = URL.documentsDirectory.appendingPathComponent("proxy-result.txt")
          precondition((try? String(contentsOf: marker, encoding: .utf8)) == "ready")
        }
        if args.contains("-lostPacket") && count == 1 {
          precondition(pcm.isEmpty && id == "*ECHOTEST*")
          count += 1
          return
        }
        precondition(id == "*ECHOTEST*" && pcm.count == 640 && pcm.max()! > 300)
        count += 1
        if rapid && count == 4 { precondition(boundaries == [3]) }
        if checkStale {
          precondition(transitions == [true] && client?.canKey == false)
        } else if !rapid && count == 3 && !args.contains("-echoResume") {
          client?.close()
          precondition(client?.canKey == false)
          session = nil
        }
      }
      client.failure = { [weak client] reason in
        guard args.contains("-reject") else { fatalError(reason) }
        if args.contains("-dropReceiving") { precondition(count == 1 && boundaries == [1]) }
        if args.contains("-dropTalking") || args.contains("-dropReceiving") {
          guard let client else { preconditionFailure() }
          precondition(!client.canKey && !client.checkPress())
          client.finish()
          precondition(!client.canKey)
        }
        try! reason.write(
          to: URL.documentsDirectory.appendingPathComponent("proxy-result.txt"), atomically: true,
          encoding: .utf8)
      }
      client.start()
    }
    static func directory() {
      Task {
        do {
          let sample = "@@@\r\n1\r\n*ECHOTEST*\r\n+++ Example [ON]\r\n9999\r\n203.0.113.7\r\n+++"
          let data = Data(sample.utf8)
          for n in 0..<data.count {
            var reply = EchoDirectory.Reply(listing: true)
            let premature = try reply.append(data.prefix(n))
            let complete = try reply.append(data.dropFirst(n))
            precondition(!premature && complete)
            precondition((try? EchoDirectory.lookup(data.prefix(n), "9999")) == nil)
          }
          func reject(_ value: String, _ expected: EchoError) {
            do {
              _ = try EchoDirectory.lookup(Data(value.utf8), "9999")
              fatalError()
            } catch { precondition((error as? EchoError) == expected) }
          }
          reject(sample.replacingOccurrences(of: "[ON]", with: "[BUSY 12:00]"), .busy)
          reject(sample.replacingOccurrences(of: "9999", with: "1111"), .offline)
          reject(sample.replacingOccurrences(of: "203.0.113.7", with: "127.0.0.1"), .malformed)
          reject("@@@\n1\n\nBad password\n\n\n+++", .password)
          reject("@@@\n1\n\nBeing validated\n\n\n+++", .validation)
          reject(sample + "!", .malformed)
          func request(_ command: Data) async throws -> Data {
            try await EchoExchange.request(command, server: "127.0.0.1", port: 25200)
          }
          for status in [EchoDirectory.Status.online, .busy, .offline] {
            let cmd = try EchoDirectory.command("N0ABC", "synthetic", status)
            let ack = try await request(cmd)
            precondition(ack.starts(with: [79, 75]))
            if status == .online {
              let station = try await request(Data([115]))
              let byID = try EchoDirectory.lookup(station, "9999")
              let byName = try EchoDirectory.lookup(station, "*echotest*")
              precondition(byID == byName && byID.address == "203.0.113.7")
            }
          }
          do {
            _ = try await request(Data([115]))
            fatalError()
          } catch EchoError.malformed {}
          let pending = Task {
            try await EchoExchange.request(Data([115]), server: "127.0.0.1", port: 25200)
          }
          try await Task.sleep(nanoseconds: 300_000_000)
          pending.cancel()
          do {
            _ = try await pending.value
            fatalError()
          } catch is CancellationError {}
          try "PASS EchoLink directory".write(
            to: URL.documentsDirectory.appendingPathComponent("directory-pass.txt"),
            atomically: true, encoding: .utf8)
        } catch { fatalError("Unexpected directory result \(error)") }
      }
    }
    static var wire: EchoDirect?
    static func loop() {
      let peer = EchoPeer(
        local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: true, listenOnly: false)!
      let client = EchoDirect(peer: peer)
      wire = client
      let queued = CommandLine.arguments.contains("-queuedPress")
      // Hold the simulator main queue until the loopback peer has sent
      // its packets, forcing the button to beat the dispatch source.
      func waitForPacket(_ name: String) {
        let marker = URL.documentsDirectory.appendingPathComponent("echo-" + name)
        try! "ready".write(to: marker, atomically: true, encoding: .utf8)
        for _ in 0..<200 {
          if (try? String(contentsOf: marker, encoding: .utf8)) == "sent" { return }
          Thread.sleep(forTimeInterval: 0.01)
        }
        preconditionFailure("Loopback peer did not respond")
      }
      if CommandLine.arguments.contains("-echoWake") {
        client.event = { [weak client] item in
          guard case .answered = item, let client else { return }
          DispatchQueue.main.async {
            waitForPacket("voice")
            client.simulateSleep(51)
            precondition(!client.checkPress() && peer.state == .expired && !client.begin())
            try! "EXPIRED".write(to: URL.documentsDirectory.appendingPathComponent("echo-loop.txt"),
              atomically: true, encoding: .utf8)
            wire = nil
          }
        }
        try! client.open(address: "127.0.0.1", local: 15198, remote: 25198)
        return
      }
      // Force a write failure after a reply has reached the control port
      // but before its main-queue read callback can run.
      if CommandLine.arguments.contains("-echoLost") {
        let opening = CommandLine.arguments.contains("-opening")
        client.failLoopbackWrite = { control in
          guard control == opening else { return false }
          waitForPacket("bye")
          return true
        }
        client.event = { [weak client] item in
          if case .ended = item, let client {
            precondition(!client.canKey && !peer.transmitting)
            try! String(describing: peer.state).write(
              to: URL.documentsDirectory.appendingPathComponent("echo-loop.txt"),
              atomically: true, encoding: .utf8)
            wire = nil
          }
        }
        try! client.open(address: "127.0.0.1", local: 15198, remote: 25198, fallback: true)
        return
      }
      var packets = 0
      client.event = { [weak client] item in
        guard let client else { return }
        switch item {
        case .answered:
          precondition(client.checkPress() && client.begin())
          for i in 0..<12 {
            client.speak((0..<160).map { Int16(9000 * sin(Double(i * 160 + $0) * 0.25)) })
          }
          client.finish()
          if CommandLine.arguments.contains("-echoResume") {
            DispatchQueue.main.async {
              waitForPacket("voice")
              if CommandLine.arguments.contains("-echoStall") {
                Thread.sleep(forTimeInterval: 1.5)
              } else {
                client.skipBufferedSpeech()
                precondition(packets == 0 && peer.receiving && !client.canKey)
              }
              waitForPacket("fresh")
            }
          } else if queued {
            DispatchQueue.main.async {
              waitForPacket("voice")
              precondition(!client.checkPress() && peer.receiving && !peer.transmitting)
            }
          }
        case .audio(let samples, let gap, _):
          precondition(samples.count == 640 && samples.max()! > 300 && gap == 0)
          packets += 1
        case .endBurst:
          precondition(packets == 3)
          if queued {
            waitForPacket("bye")
            precondition(!client.checkPress() && peer.state == .left)
          } else {
            client.close()
          }
        case .ended:
          precondition(peer.state == (queued ? .left : .closed) && packets == 3)
          try! "PASS EchoLink UDP".write(
            to: URL.documentsDirectory.appendingPathComponent("echo-loop.txt"), atomically: true,
            encoding: .utf8)
          wire = nil
        default: break
        }
      }
      try! client.open(address: "127.0.0.1", local: 15198, remote: 25198)
      precondition(!client.begin())
    }
    // Mirror Android EchoPlayoutTest.dueBatches, including the sequence rollover.
    static func dueBatches(_ sample: EchoVoice) {
      for base: UInt16 in [0, 65532, 65533, 65534, 65535] {
        let packets = (0..<6).map { offset -> EchoVoice in
          var data = sample.wire
          let sequence = base &+ UInt16(offset)
          data[2] = UInt8(sequence >> 8)
          data[3] = UInt8(truncatingIfNeeded: sequence)
          return EchoVoice(data)!
        }
        for order in 0..<2401 {
          var previous = -1, seen = 0, expected = 17, value = order
          func record(_ frame: EchoVoice, _ lost: Int) {
            let index = Int(frame.sequence &- base)
            precondition(index <= 4 && index > previous && lost == index - previous - 1)
            previous = index
            seen |= 1 << index
          }
          var queue = EchoPlayout()
          queue.accept(packets[0], at: 0, direct: false, record)
          queue.accept(packets[4], at: 100, direct: false, record)
          var batch = [EchoVoice]()
          for _ in 0..<4 {
            let index = value % 7
            value /= 7
            if index < 6 { batch.append(packets[index]) }
            if index < 5 { expected |= 1 << index }
          }
          let repaired = queue.repairDue(&batch, at: 180, record)
          precondition(repaired == (expected != 17) && seen == expected && queue.deadline == nil)
        }
      }
    }
    static func peerChecks(_ sample: EchoVoice) {
      let answer = EchoControl.hello("*ECHOTEST*", name: "Test")!
      func peer(_ locked: Bool = false) -> EchoPeer {
        let p = EchoPeer(
          local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: true, listenOnly: locked)!
        p.start(0)
        precondition(p.takeEvents() == [.sendControl(EchoControl.hello("N0ABC", name: "Test")!)])
        return p
      }
      for direct in [true, false] {
        for bye in [false, true] {
          let retained = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
            direct: direct, listenOnly: false)!
          retained.start(0)
          retained.control([answer], at: 1)
          precondition(retained.canKey)
          retained.requireHeartbeat(after: 76)
          retained.reports([(answer, 50), (answer, 24)], at: 100)
          precondition(!retained.canKey && !retained.begin(101))
          if bye {
            retained.reports([(EchoControl.goodbye, 50000)], at: 102)
            precondition(retained.state == .left)
          } else {
            retained.reports([(answer, 25)], at: 102)
            precondition(retained.canKey)
          }
        }
        let delayed = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
          direct: direct, listenOnly: false)!
        delayed.start(0)
        delayed.reports([(answer, 18000)], at: 20000)
        precondition(delayed.mayStart(at: 26999) && !delayed.mayStart(at: 27000))
        delayed.tick(27000)
        delayed.reports([(answer, 26000)], at: 30000)
        precondition(!delayed.canKey && delayed.state == .online)
        delayed.reports([(answer, 100), (answer, 29000)], at: 30010)
        precondition(delayed.mayStart(at: 54909) && !delayed.mayStart(at: 54910))
        delayed.reports([(EchoControl.goodbye, 50000)], at: 55000)
        precondition(delayed.state == .left)
        let expiry = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
          direct: direct, listenOnly: false)!
        expiry.start(0)
        expiry.reports([(answer, 49999)], at: 49999)
        precondition(expiry.state == .online && !expiry.canKey)
        expiry.tick(50000)
        precondition(expiry.state == .expired)
        let paused = EchoPeer(
          local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: direct, listenOnly: false)!
        paused.start(0)
        paused.control([answer], at: 10)
        _ = paused.takeEvents()
        func packet(_ number: UInt8) -> Bytes {
          var bytes = sample.wire
          bytes[2] = 0
          bytes[3] = number
          return bytes
        }
        // A brief path interruption must preserve the burst without letting
        // queued pre-return SDES reports authorize a new press.
        for leave in [false, true] {
          let peer = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
            direct: direct, listenOnly: false)!
          peer.start(0)
          peer.control([answer], at: 1)
          precondition(peer.canKey)
          _ = peer.takeEvents()
          peer.receive(packet(22), at: 5)
          peer.tick(45)
          peer.requireHeartbeat(after: 120)
          peer.receive(packet(23), at: 120)
          for t in 121...132 { peer.reports([(answer, t - 45)], at: t) }
          peer.tick(450)
          peer.tick(951)
          var samples = 0, ends = 0, stale = 0
          for event in peer.takeEvents() {
            switch event {
            case .audio(let pcm, let missing, _):
              precondition(missing == 0 && ends == 0)
              samples += pcm.count
            case .endBurst: ends += 1
            case .freshnessChanged(true): stale += 1
            case .heartbeat, .freshnessChanged(false): preconditionFailure("Queued SDES accepted")
            default: break
            }
          }
          precondition(samples == 1280 && ends == 1 && stale == 1)
          precondition(peer.state == .online && !peer.canKey && !peer.begin(951))
          if leave {
            peer.reports([(EchoControl.goodbye, 50000)], at: 952)
            precondition(peer.state == .left && !peer.canKey)
          } else {
            peer.control([answer], at: 952)
            precondition(peer.canKey && peer.begin(953))
            peer.cancel()
          }
        }
        // A transport delay and a short repair wait share one budget.
        for route in ["timer", "repair", "bye", "failure"] {
          for age in [LiveQueue.maxBacklogMS - 1, LiveQueue.maxBacklogMS] {
            let peer = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: direct)!
            peer.start(0)
            peer.control([answer], at: 1)
            peer.receive(packet(1), at: 10)
            if direct {
              peer.reports([], at: 90, audio: [(packet(3), age - 80)])
            } else {
              peer.receive(packet(3), at: 90, ageMS: age - 80)
            }
            _ = peer.takeEvents()
            switch route {
            case "repair": peer.receive(packet(2), at: 170)
            case "bye": peer.control([EchoControl.goodbye], at: 170)
            case "failure": peer.failed(pending: [EchoControl.goodbye], at: 170)
            default: peer.tick(170)
            }
            let audio = peer.takeEvents().filter { if case .audio = $0 { return true }; return false }
            let fresh = route == "repair" ? 1 : 0
            precondition(audio.count == fresh + (age < LiveQueue.maxBacklogMS ? 1 : 0))
            if route == "bye" || route == "failure" {
              precondition(peer.state == .left)
            } else {
              peer.receive(packet(4), at: 180)
              precondition(peer.takeEvents().contains {
                if case .audio(_, missing: 0, _) = $0 { return true }
                return false
              })
            }
          }
        }
        for bye in [false, true] {
          for age in [LiveQueue.maxBacklogMS - 1, LiveQueue.maxBacklogMS] {
            let delayed = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
              direct: direct, listenOnly: false)!
            delayed.start(0)
            delayed.control([answer], at: 1)
            delayed.receive(packet(1), at: 10)
            delayed.receive(packet(3), at: 90)
            _ = delayed.takeEvents()
            if bye { delayed.control([EchoControl.goodbye], at: 90 + age) }
            else { delayed.tick(90 + age) }
            let events = delayed.takeEvents()
            let played = events.contains { if case .audio = $0 { return true }; return false }
            precondition(played == (age < LiveQueue.maxBacklogMS))
            precondition(events.contains(.endBurst) && delayed.state == (bye ? .left : .online))
          }
        }
        if direct {
          for offset in [40, 65] {
            for committed in [false, true] {
              let opening = peer()
              opening.control([answer], at: 1)
              var first = packet(255)
              first[2] = 255
              opening.receive(packet(0), at: 10)
              precondition(opening.deadline == 50)
              _ = opening.takeEvents()
              if committed { opening.tick(50) }
              opening.control([], at: 10 + offset, audio: [[1], packet(0), first, first])
              let gaps = opening.takeEvents().compactMap { event -> Int? in
                if case .audio(_, let count, _) = event { return count }
                return nil
              }
              precondition(gaps == (committed ? [0] : [0, 0]), "Echo opening at +\(offset)")
              precondition(opening.deadline == (committed ? 330 : 330 + offset))
            }
          }
        }
        for change in [3, 7, 11, 143, -1] {
          let late = EchoPeer(
            local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: direct, listenOnly: false)!
          late.start(0)
          late.control([answer], at: 1)
          let last = packet(42)
          late.receive(last, at: 10)
          late.tick(50)
          _ = late.takeEvents()
          for time in [330, 370, 489] {
            late.receive(last, at: time)
            precondition(late.mayStart(at: time), "Duplicate reopened EchoLink audio, direct=\(direct)")
            precondition(late.takeEvents() == (time == 330 ? [.endBurst] : []))
          }
          var next = last
          if change >= 0 { next[change] ^= 1 }
          late.receive(next, at: change < 0 ? 490 : 489)
          late.tick(530)
          precondition(late.receiving && late.takeEvents().contains {
            if case .audio(_, 0, _) = $0 { return true }
            return false
          })
        }
        for offset in [79, 80, 96] {
          for committed in [false, true] where !committed || offset >= 80 {
            let gap = EchoPeer(
              local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: direct)!
            gap.start(0)
            gap.control([answer], at: 1)
            var before = packet(254)
            before[2] = 255
            var missing = packet(255)
            missing[2] = 255
            gap.receive(before, at: 10)
            gap.tick(50)
            gap.receive(packet(0), at: 170)
            precondition(gap.deadline == 250)
            _ = gap.takeEvents()
            if committed { gap.tick(250) }
            if direct {
              gap.control([answer], at: 170 + offset, audio: [[0], packet(0), missing])
            } else {
              gap.receive(missing, at: 170 + offset)
            }
            let gaps = gap.takeEvents().compactMap { event -> Int? in
              if case .audio(_, let count, _) = event { return count }
              return nil
            }
            precondition(gaps == (committed ? [1] : [0, 0]), "Echo gap at +\(offset) direct=\(direct) got \(gaps)")
            precondition(gap.deadline == (committed ? 490 : 490 + offset))
          }
        }
        // One packet never arrives, but the following one is available
        // when the receiver is about to account for both as lost.
        let partial = EchoPeer(
          local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: direct)!
        partial.start(0)
        partial.control([answer], at: 1)
        partial.receive(packet(7), at: 10)
        partial.tick(50)
        partial.receive(packet(10), at: 250)
        _ = partial.takeEvents()
        if direct {
          partial.control([], at: 330, audio: [packet(10), packet(9), packet(9)])
        } else {
          partial.receive(packet(9), at: 330)
        }
        let missingCounts = partial.takeEvents().compactMap { event -> Int? in
          if case .audio(_, let count, _) = event { return count }
          return nil
        }
        precondition(missingCounts == [1, 0], "Partial gap direct=\(direct) got \(missingCounts)")
        precondition(partial.deadline == 650)
        if direct {
          for bye in [false, true] {
            let pending = peer()
            pending.control([answer], at: 1)
            pending.receive(packet(7), at: 10)
            pending.tick(50)
            pending.receive(packet(10), at: 250)
            _ = pending.takeEvents()
            pending.control(bye ? [EchoControl.goodbye] : [], at: 330,
                            audio: [packet(9), packet(8), packet(9)])
            let losses = pending.takeEvents().compactMap { event -> Int? in
              if case .audio(_, let count, _) = event { return count }
              return nil
            }
            precondition(losses == (bye ? [2] : [0, 0, 0]))
            precondition(pending.state == (bye ? .left : .online))
          }
        }
        // The audio-resume callback can beat the old speaker's tail timer.
        // A new speaker reset sequence numbers during the interruption.
        for resume in [330, 500] {
          let reset = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
                               direct: direct, listenOnly: false)!
          reset.start(0)
          reset.control([answer], at: 1)
          reset.receive(packet(99), at: 10)
          reset.tick(50)
          _ = reset.takeEvents()
          reset.skipBufferedSpeech()
          reset.skipQueuedVoice(packet(0), at: resume)
          reset.receive(packet(0), at: resume + 1)
          reset.tick(resume + 45)
          precondition(reset.takeEvents() == [.endBurst], "Replayed interrupted EchoLink opener")
          precondition(!reset.canKey)
          reset.receive(packet(1), at: resume + 80)
          let fresh = reset.takeEvents()
          precondition(fresh.count == 1 && fresh[0] == .audio(
            InternetVoice().decode(sample.payload, as: .gsm)!, missing: 0, ageMS: 0))
          reset.tick(resume + 400)
          precondition(reset.canKey && reset.takeEvents() == [.endBurst])
        }
        paused.receive(packet(10), at: 20)
        paused.skipBufferedSpeech()
        paused.tick(70)
        precondition(paused.takeEvents().isEmpty && !paused.canKey)
        paused.receive(packet(12), at: 80)
        paused.skipBufferedSpeech()
        paused.receive(packet(11), at: 90)
        paused.tick(180)
        precondition(paused.takeEvents().isEmpty && !paused.canKey)
        paused.receive(packet(13), at: 190)
        let fresh = paused.takeEvents()
        precondition(fresh.count == 1)
        guard case .audio(let resumed, 0, _) = fresh[0] else { preconditionFailure() }
        precondition(resumed == InternetVoice().decode(sample.payload, as: .gsm))
        paused.tick(510)
        precondition(paused.canKey && paused.takeEvents() == [.endBurst])
        // Match Android's controlGap clock. Only the opening packet arrives
        // before expiry. Direct can still be holding it for reordering.
        for outcome in [EchoPeer.State.expired, .left, .online] {
          let edge = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
            direct: direct, listenOnly: false)!
          edge.start(0, hasFallback: true)
          edge.control([answer], at: 1)
          for time in stride(from: 10000, through: 40000, by: 10000) { edge.tick(time) }
          _ = edge.takeEvents()
          edge.receive(packet(0), at: 49960)
          edge.tick(50001)
          precondition(edge.receiving && !edge.mayStart(at: 50001))
          edge.receive(packet(2), at: 50040)
          precondition(edge.deadline == 50120 && !edge.begin(50050))
          edge.receive(packet(1), at: 50060)
          let speech = edge.takeEvents().compactMap { event -> Int? in
            if case .audio(_, let missing, _) = event { return missing }
            return nil
          }
          precondition(speech == [0, 0, 0] && edge.deadline == 50380)
          if outcome == .left {
            edge.control([EchoControl.goodbye], at: 50300)
          } else if outcome == .online {
            edge.control([answer], at: 50300)
            precondition(!edge.canKey)
          } else {
            edge.receive(packet(2), at: 50200)
            edge.receive([0], at: 50300)
            precondition(edge.deadline == 50380)
          }
          edge.tick(50380)
          precondition(edge.state == outcome && edge.canKey == (outcome == .online))
          precondition(edge.takeEvents().filter { $0 == .endBurst }.count == 1)
        }
        for restore in [false, true] {
          let active = EchoPeer(
            local: "N0ABC", name: "Test", target: "*ECHOTEST*",
            direct: direct, listenOnly: false)!
          active.start(0)
          precondition(active.idleLeeway == 0)
          active.control([answer], at: 10)
          precondition(active.idleLeeway == 150)
          active.tick(25010)
          precondition(!active.canKey)
          active.receive(packet(30), at: 49900)
          active.receive(packet(31), at: 49980)
          precondition(active.idleLeeway == 0 && active.deadline == 50300)
          active.receive(packet(32), at: 50060)
          active.receive(packet(32), at: 50140)
          active.receive([0], at: 50220)
          precondition(active.state == .online && active.deadline == 50380 && !active.begin(50221))
          let audio = active.takeEvents().filter {
            if case .audio = $0 { return true }
            return false
          }
          precondition(audio.count == 3)
          if restore {
            active.control([answer], at: 50379)
            precondition(!active.canKey)
            active.tick(50380)
            precondition(active.state == .online && active.canKey && !active.transmitting)
            precondition(active.takeEvents() == [.freshnessChanged(false), .heartbeat, .endBurst])
          } else {
            active.tick(50380)
            precondition(active.state == .expired && active.deadline == nil)
            precondition(active.takeEvents() == [.endBurst, .ended])
          }
        }
        let slow = EchoPeer(
          local: "N0ABC", name: "Test", target: "*ECHOTEST*", direct: direct, listenOnly: false)!
        slow.start(0)
        slow.control([answer], at: 100)
        _ = slow.takeEvents()
        slow.tick(10000)
        slow.tick(20000)
        _ = slow.takeEvents()
        precondition(
          slow.deadline == 25100 && slow.mayStart(at: 25099) && !slow.mayStart(at: 25100))
        precondition(slow.begin(25099))
        slow.tick(25100)
        precondition(slow.transmitting && slow.takeEvents() == [.freshnessChanged(true)])
        slow.finish(25200)
        slow.control([EchoControl.hello("N0XYZ", name: "Wrong")!, [0, 1]], at: 25201)
        precondition(!slow.begin(25202) && slow.takeEvents().isEmpty)
        slow.receive(sample.wire, at: 25210)
        slow.tick(25600)
        let events = slow.takeEvents()
        precondition(
          events.contains {
            if case .audio = $0 { return true }
            return false
          })
        precondition(!slow.begin(25601) && slow.state == .online)
        slow.control([answer], at: 25602)
        precondition(slow.takeEvents() == [.freshnessChanged(false), .heartbeat])
        precondition(!slow.transmitting && slow.begin(25603))
        slow.finish(25604)
        slow.tick(75602)
        precondition(slow.state == .expired && slow.deadline == nil)
      }
      let p = peer()
      p.receive(sample.wire, at: 1)
      p.control([EchoControl.hello("N0XYZ", name: "Other")!], at: 2)
      precondition(!p.begin(3) && p.takeEvents().isEmpty)
      p.control([answer], at: 4)
      precondition(
        p.takeEvents() == [.heartbeat, .answered, .sendData(Array("oNDATA\rN0ABC\0".utf8))])
      p.receive(sample.wire, at: 5)
      precondition(!p.begin(6) && p.deadline == 45)
      p.tick(45)
      guard case .audio(let pcm, missing: 0, _) = p.takeEvents().first else { fatalError() }
      precondition(pcm.count == 640)
      p.receive(sample.wire, at: 325)
      precondition(p.takeEvents() == [.endBurst] && p.begin(326))
      let chunk = Array(pcm.prefix(160))
      for t in 0..<5 { p.speak(chunk, at: 350 + t * 20) }
      p.finish(450)
      let frames = p.takeEvents().compactMap { event -> EchoVoice? in
        if case .sendData(let wire) = event { return EchoVoice(wire) }
        return nil
      }
      precondition(frames.map(\.sequence) == [0, 1])
      precondition(p.begin(460))
      p.speak(chunk, at: 480)
      p.control([EchoControl.goodbye], at: 500)
      p.finish(520)
      precondition(
        p.state == .left && !p.transmitting && p.takeEvents() == [.ended] && p.deadline == nil)
      let rx = peer(true)
      rx.control([answer], at: 10)
      precondition(rx.state == .online && !rx.begin(11))
      rx.setListenOnly(false)
      precondition(rx.begin(12))
      rx.speak(chunk, at: 20)
      rx.setListenOnly(true)
      rx.finish(50)
      precondition(!rx.transmitting && !rx.canKey)
      rx.tick(10000)
      precondition(rx.deadline == 20000)
      rx.receive(sample.wire, at: 50009)
      _ = rx.takeEvents()
      rx.control([answer], at: 50010)
      precondition(rx.receiving && !rx.canKey && !rx.takeEvents().contains(.heartbeat))
      rx.tick(50049)
      rx.receive(sample.wire, at: 50328)
      precondition(rx.deadline == 50329 && !rx.canKey)
      rx.tick(50329)
      precondition(rx.state == .expired && !rx.canKey && rx.deadline == nil)
      // A second control read before expiry must block both queued audio
      // and an idle PTT press, without swallowing a valid heartbeat.
      for established in [false, true] {
        for verifyIdle in [false, true] {
          let session = peer()
          if established { session.control([answer], at: 10) }
          _ = session.takeEvents()
          var reads = 0
          session.control([], at: 20, audio: verifyIdle ? [] : [sample.wire, sample.wire],
                          verifyIdle: verifyIdle) {
            reads += 1
            return [[0], EchoControl.hello("N0XYZ", name: "Other")!, EchoControl.goodbye]
          }
          precondition(reads == 1 && session.state == (established ? .left : .refused))
          precondition(!session.begin(21) && !session.receiving && session.deadline == nil)
          precondition(session.takeEvents() == [.ended])
        }
      }
      let lateReport = peer()
      lateReport.control([answer], at: 10)
      _ = lateReport.takeEvents()
      lateReport.control([], at: 25009, verifyIdle: true) { [answer] }
      precondition(lateReport.takeEvents() == [.heartbeat, .sendControl(EchoControl.hello("N0ABC", name: "Test")!)])
      precondition(lateReport.mayStart(at: 25011))
      lateReport.control([EchoControl.goodbye], at: 25012, audio: [sample.wire]) {
        preconditionFailure("read after definitive departure")
      }
      precondition(lateReport.takeEvents() == [.ended])
      // The Direct reader drains a bounded batch before processing timers.
      // At and past expiry, only a valid departure can change the outcome.
      for established in [false, true] {
        for automatic in [false, true] {
          for late in [0, 1, 2000] {
            for goodbye in [false, true] {
              let session = EchoPeer(local: "N0ABC", name: "Test", target: "*ECHOTEST*",
                direct: true, listenOnly: false)!
              session.start(0, hasFallback: automatic)
              if established {
                session.control([answer], at: 10) { preconditionFailure("extra read before expiry") }
              }
              _ = session.takeEvents()
              let limit = established ? 50010 : (automatic ? 25000 : 50000)
              var batch = [answer, [0], EchoControl.hello("N0XYZ", name: "Other")!, answer]
              if goodbye { batch.append(EchoControl.goodbye) }
              let afterAudio = late == 1
              var reads = 0
              session.control(afterAudio ? [] : batch, at: limit + late, audio: [sample.wire]) {
                reads += 1
                return afterAudio ? batch : []
              }
              precondition(reads == (goodbye && !afterAudio ? 0 : 1))
              let expected: EchoPeer.State = goodbye
                ? (established ? .left : .refused) : (established ? .expired : .unanswered)
              precondition(session.state == expected && session.deadline == nil && !session.canKey)
              precondition(session.takeEvents() == [.ended])
            }
          }
        }
      }
      for established in [false, true] {
        for departure in [false, true] {
          let session = peer()
          if established { session.control([answer], at: 10) }
          _ = session.takeEvents()
          session.tick(50010)
          precondition(session.takeEvents() == [.ended])
          var finalPackets = [answer, Array(EchoControl.goodbye.dropLast()),
                              EchoControl.hello("N0XYZ", name: "Other")!]
          if departure { finalPackets.append(EchoControl.goodbye) }
          session.settleTimeout(finalPackets)
          let expected: EchoPeer.State = departure
            ? (established ? .left : .refused) : (established ? .expired : .unanswered)
          precondition(session.state == expected && session.deadline == nil)
          precondition(!session.begin(50011) && session.takeEvents().isEmpty)
        }
      }
      let denied = peer()
      denied.control([EchoControl.goodbye], at: 50000)
      precondition(denied.state == .refused && denied.takeEvents() == [.ended])
      let silent = peer()
      silent.tick(50000)
      precondition(silent.state == .unanswered)
      let closed = peer()
      closed.control([answer], at: 9)
      closed.close()
      closed.close()
      precondition(closed.takeEvents() == [.sendControl(EchoControl.goodbye), .ended])
      let lost = peer()
      lost.control([answer], at: 9)
      precondition(lost.begin(11))
      lost.failed()
      precondition(!lost.transmitting && !lost.canKey && lost.takeEvents() == [.ended])
    }
    static func run() throws {
      let dir = URL.documentsDirectory
      let file = dir.appendingPathComponent("echo-vectors.txt")
      let lines = try String(contentsOf: file, encoding: .utf8).split(separator: "\n")
      let hello = EchoControl.hello("N0ABC", name: "Test")!
      let bye = EchoControl.goodbye
      precondition(Data(hello).base64EncodedString() == lines[0])
      precondition(Data(bye).base64EncodedString() == lines[1])
      for msg in [hello, bye] {
        for n in 0..<msg.count { precondition(EchoControl.parse(Array(msg.prefix(n))) == nil) }
        precondition(EchoControl.parse(msg + [193, 203, 0, 9]) == nil)
      }
      precondition(EchoControl.parse(hello)?.call == "N0ABC" && EchoControl.parse(bye)?.bye == true)
      precondition(EchoControl.station("*echotest*") == "*ECHOTEST*")
      precondition(EchoControl.station("BAD\nCALL") == nil)
      let codec = InternetVoice()
      let source = (0..<640).map { Int16(8000 * sin(Double($0) * 0.2)) }
      let sample = EchoVoice(sequence: 1, pcm: source, codec: codec)!
      dueBatches(sample)
      peerChecks(sample)
      let decoded = codec.decode(sample.payload, as: .gsm)!
      let preview = Codec(false, echoPreview: true)
      let blocks = stride(from: 0, to: 640, by: 160).map {
        preview.encode(Array(source[$0..<($0 + 160)]))
      }
      precondition(preview.width == 33 && blocks.flatMap { $0 } == sample.payload)
      precondition(blocks.flatMap { preview.decodePCM($0) } == decoded)
      precondition(decoded.count == 640 && decoded.max()! > 1000)
      for i in stride(from: 12, to: 144, by: 33) {
        var bad = sample.wire
        bad[i] = 0
        precondition(EchoVoice(bad) == nil)
      }
      var q = EchoPlayout()
      var burst = 0
      var total = 0
      for line in lines.dropFirst(2) {
        let fields = line.split(separator: " ")
        var events = "x"
        func record(_ frame: EchoVoice, _ missing: Int) {
          events += "\(frame.sequence):\(missing),"
        }
        if fields[0] == "end" {
          q.end(record)
          burst += 1
        } else {
          var wire = sample.wire
          let n = UInt16(fields[1])!
          wire[2] = UInt8(n >> 8)
          wire[3] = UInt8(truncatingIfNeeded: n)
          let ok = q.accept(EchoVoice(wire)!, at: Int(fields[0])!, direct: burst % 2 == 0, record)
          precondition(ok == (fields[2] == "1") && (q.deadline ?? Int.max) == Int(fields[3])!)
          total += 1
        }
        precondition(events == fields.last!)
      }
      precondition(total == 10000 && burst == 100)
      try "PASS 10000 packets, Android control frames and GSM\n".write(
        to: dir.appendingPathComponent("echo-pass.txt"), atomically: true, encoding: .utf8)
      try FileManager.default.removeItem(at: file)
    }
  }
#endif
