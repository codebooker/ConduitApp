#if targetEnvironment(simulator)
  import Foundation

  // Inject the directory body only. Link still performs its regular route changes,
  // parsing, cache reads, retries and UDP login against a loopback reflector.
  actor DirectoryProbe {
    static let shared = DirectoryProbe()
    private var requests = 0
    private var completed = 0
    private let args = CommandLine.arguments
    func fetch() async throws -> Data {
      requests += 1
      let attempt = requests
      defer { completed += 1 }
      if args.contains("-pathBaseline") {
        return Data("12345\tsite.example.org\t41000\n".utf8)
      }
      if args.contains("-rejoin") {
        if args.contains("-refreshRetry") && (attempt == 1 || attempt == 3 || attempt == 4) {
          throw URLError(.networkConnectionLost)
        }
        let original = attempt == (args.contains("-refreshRetry") ? 2 : 1)
        let port = original ? 41001 : 41000
        if !original && args.contains("-removed") {
          return Data("23456\tother.example.org\t41000\n".utf8)
        }
        let row =
          args.contains("-ysf")
          ? "12345;Site;;site.example.org;\(port);;\n" : "12345\tsite.example.org\t\(port)\n"
        return Data(row.utf8)
      }
      if args.contains("-invalidList") { return Data("not a directory".utf8) }
      if args.contains("-ambiguousList") {
        return Data(
          "12345\tone.example.org\t41000\n12345\ttwo.example.org\t41001\n23456\tother.example.org\t41000\n"
            .utf8)
      }
      if args.contains("-temporary") && attempt == 1 { throw URLError(.timedOut) }
      if args.contains("-persistent") { throw URLError(.networkConnectionLost) }
      if attempt == 1 {
        // A slow old request that completes even after cancellation.
        await Task.detached { try? await Task.sleep(for: .milliseconds(1600)) }.value
        if args.contains("-ysf") { return Data("12345;Old;;old.example.org;41001;;\n".utf8) }
        return Data("12345\told.example.org\t41001\n".utf8)
      }
      if args.contains("-ysf") { return Data("12345;New;;new.example.org;41000;;\n".utf8) }
      return Data("12345\tnew.example.org\t41000\n".utf8)
    }
    @MainActor static func run() {
      var station = Station(call: "N0ABC", radioID: "1234567")
      let directory: FusionDirectory
      if CommandLine.arguments.contains("-ysf") {
        station.fusionID = "12345"
        directory = .shared
      } else if CommandLine.arguments.contains("-nx") {
        station.nxdnGroup = "12345"
        directory = .nxdn
      } else {
        station.p25ID = "12345"
        directory = .p25
      }
      let link = Link(station)
      P25Check.client = link
      let args = CommandLine.arguments
      var retries = [Int]()
      var waits = 0
      let report = URL.documentsDirectory.appendingPathComponent("directory-route.txt")
      func log(_ text: String) {
        try! text.write(to: report, atomically: true, encoding: .utf8)
      }
      var logins = 0
      link.recovering = { delay in
        precondition(!link.writable)
        retries.append(delay)
      }
      link.waitingForNetwork = { waits += 1 }
      link.failed = { reason in
        link.close()
        if args.contains("-removed") && logins == 1 && retries == [1] && reason.contains("missing")
        {
          log("removed")
        } else if args.contains("-invalidList") && retries.isEmpty
          && reason.contains("directory unavailable")
        {
          log("invalid")
        } else if args.contains("-ambiguousList") && retries.isEmpty && reason.contains("ambiguous")
        {
          log("ambiguous")
        } else if args.contains("-persistent") && retries == [1, 2]
          && reason.contains("directory unavailable")
        {
          log("bounded")
        } else {
          log("failed " + reason)
        }
      }
      link.online = {
        Task { @MainActor in
          if args.contains("-rejoin") {
            logins += 1
            let fresh = args.contains("-fresh")
            if logins == 1 {
              if !fresh { await directory.expireForTest() }
              link.transportLost(routeChanged: true)
              return
            }
            let snapshot = try? await directory.resolve("12345")
            let count = await shared.requests
            let retry = args.contains("-refreshRetry")
            link.close()
            guard logins == 2, snapshot?.port == (fresh ? 41001 : 41000),
              count == (retry ? 5 : fresh ? 1 : 2), waits == 0,
              retries == (retry ? [1, 2, 4, 8] : [1])
            else {
              log("failed rejoin")
              return
            }
            log("rejoined")
            return
          }
          while await shared.completed < 2 { try? await Task.sleep(for: .milliseconds(20)) }
          try? await Task.sleep(for: .milliseconds(100))
          let cached = try? await directory.resolve("12345")
          let count = await shared.requests
          link.close()
          guard cached?.port == 41000, count == 2, retries == [1],
            waits == (args.contains("-outage") ? 1 : 0)
          else {
            log("failed stale cache or duplicate request")
            return
          }
          log("recovered")
        }
      }
      if args.contains("-pathBaseline") {
        let cancel = args.contains("-cancelBaseline")
        let outage = args.contains("-coldOffline")
        link.online = {
          link.close()
          Task { @MainActor in
            let count = await shared.requests
            precondition(!cancel && count == 1 && waits == (outage ? 1 : 0))
            precondition(retries == (outage ? [1] : []))
            log("recovered")
          }
        }
        link.start()
        link.start()
        Task { @MainActor in
          try? await Task.sleep(for: .milliseconds(250))
          let started = await shared.requests
          precondition(started == 0 && retries.isEmpty && waits == 0)
          if cancel { link.close() }
          if outage {
            link.setupPath(available: false, primary: nil)
            link.setupPath(available: false, primary: nil)
            link.start()
            try? await Task.sleep(for: .milliseconds(1250))
            let offline = await shared.requests
            precondition(offline == 0 && retries.isEmpty && waits == (cancel ? 0 : 1))
          }
          link.setupPath(available: true, primary: .cellular)
          link.setupPath(available: true, primary: .cellular)
          if cancel {
            try? await Task.sleep(for: .milliseconds(1200))
            let count = await shared.requests
            precondition(count == 0 && waits == 0 && retries.isEmpty)
            log("cancelled")
          }
        }
        return
      }
      link.setupPath(available: true, primary: .wifi)
      link.start()
      if args.contains("-move") || args.contains("-outage") || args.contains("-cancelLookup") {
        Task { @MainActor in
          while await shared.requests == 0 { try? await Task.sleep(for: .milliseconds(10)) }
          if args.contains("-cancelLookup") {
            link.close()
            while await shared.completed == 0 { try? await Task.sleep(for: .milliseconds(20)) }
            try? await Task.sleep(for: .milliseconds(100))
            let entry = try? await directory.resolve("12345")
            log(
              entry?.port == 41000 && retries.isEmpty
                ? "cancelled" : "failed cached cancelled lookup")
            return
          }
          if args.contains("-outage") { link.setupPath(available: false, primary: nil) }
          link.setupPath(available: true, primary: .cellular)
          link.setupPath(available: true, primary: .cellular)
        }
      }
    }
  }
#endif
