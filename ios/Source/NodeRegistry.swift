import Foundation

enum NodeRegistry {
  struct TemporaryFailure: Error {}
  static func transient(_ error: Error) -> Bool {
    if error is TemporaryFailure { return true }
    guard let url = error as? URLError else { return false }
    return [
      URLError.Code.timedOut, .networkConnectionLost, .cannotFindHost, .dnsLookupFailed,
      .cannotConnectToHost, .notConnectedToInternet,
    ].contains(url.code)
  }

  static func request(_ node: DedicatedNode, port: UInt16) throws -> URLRequest {
    guard node.valid, port > 0 else { throw ASLError("Check your assigned AllStarLink node.") }
    var request = URLRequest(url: URL(string: "https://register.allstarlink.org/")!)
    request.httpMethod = "POST"
    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    let account: [String: Any] = ["node": node.number, "passwd": node.password, "remote": 0]
    request.httpBody = try JSONSerialization.data(withJSONObject: [
      "port": Int(port), "data": ["nodes": [node.number: account]],
    ])
    return request
  }
  static func refresh(_ body: Data, _ number: String) throws -> Int {
    guard body.count <= 8192,
      let json = try? JSONSerialization.jsonObject(with: body) as? [String: Any]
    else {
      throw ASLError("Invalid AllStarLink registration reply.")
    }
    let records = json["data"] as? [String: Any]
    let message = (records?[number] as? String) ?? (json["data"] as? String) ?? ""
    let status = message.lowercased()
    guard status.contains("successfully registered"),
      !["unsuccessfully", "not successfully", "failed", "denied"].contains(where: status.contains)
    else { throw ASLError("Registration declined. Check your assigned node and node password.", refused: true) }
    guard let ip = json["ipaddr"] as? String, ASLRoute.usable(ip) else {
      throw ASLError("Registration requires a public IPv4 address.")
    }
    let seconds = Int(String(describing: json["refresh"] ?? "")) ?? 60
    return seconds <= 0 ? 60 : max(30, min(60, seconds))
  }
}
extension ASLPortal {
  // Retry only transient failures of a renewal or an established node rejoining.
  // Refusals, server backoff, bad replies and initial setup stay terminal.
  func register(_ call: String, _ number: String, port: UInt16, mayRetry: Bool) async throws
    -> Double
  {
    try Task.checkCancellation()
    guard let node = DedicatedNode.read(call), node.number == number else {
      throw ASLError("AllStarLink node login changed.")
    }
    do {
      return try await submitRegistration(call, node, port: port)
    } catch where mayRetry && NodeRegistry.transient(error) {
      try Task.checkCancellation()
      var delay: Duration = .seconds(2)
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-nodeTest") { delay = .milliseconds(250) }
      #endif
      try await Task.sleep(for: delay)
      return try await submitRegistration(call, node, port: port)
    }
  }
  private func submitRegistration(_ call: String, _ node: DedicatedNode, port: UInt16) async throws
    -> Double
  {
    try Task.checkCancellation()
    guard DedicatedNode.read(call) == node else {
      throw ASLError("AllStarLink node login changed.")
    }
    let request = try NodeRegistry.request(node, port: port)
    #if targetEnvironment(simulator)
      // Older fixtures inject failures above the HTTP transport, including
      // deliberately concurrent callbacks from already retired routes.
      if CommandLine.arguments.contains("-nodeTest") && !CommandLine.arguments.contains("-drainPost") {
        return try await registrationReply(request, call, node, port)
      }
    #endif

    // Registration changes the advertised port. A late success on the old
    // path must not overwrite a newer mapping, and a denial must stop redial.
    while let previous = pendingNodePost {
      #if targetEnvironment(simulator)
        if CommandLine.arguments.contains("-drainPost") { testDrainWaiters += 1 }
      #endif
      let result = await previous.task.result
      if pendingNodePost?.task == previous.task { pendingNodePost = nil }
      try Task.checkCancellation()
      if previous.node == node, case .failure(let error) = result,
        !NodeRegistry.transient(error) { throw error }
    }
    try await reserveLogin(registered: true)
    try Task.checkCancellation()
    guard DedicatedNode.read(call) == node else {
      throw ASLError("AllStarLink node login changed.")
    }
    guard pendingNodePost == nil else { throw ASLError("Please wait before registering again.") }
    // The ephemeral session bounds this one request to ten seconds. Await
    // its result even after cancellation so a refusal reaches the old Link.
    let post = Task { try await self.registrationReply(request, call, node, port) }
    pendingNodePost = (node, post)
    defer { if pendingNodePost?.task == post { pendingNodePost = nil } }
    let interval = try await post.value
    try Task.checkCancellation()
    guard DedicatedNode.read(call) == node else {
      throw ASLError("AllStarLink node login changed.")
    }
    return interval
  }

  private func registrationReply(_ request: URLRequest, _ call: String, _ node: DedicatedNode,
                                 _ port: UInt16) async throws -> Double {
    let number = node.number
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-nodeTest") {
        guard call == "N0ABC", node.number == "54321", node.password == "synthetic-node" else {
          throw ASLError("Unknown test account.")
        }
        let object = try JSONSerialization.jsonObject(with: request.httpBody!) as! [String: Any]
        let data = object["data"] as! [String: Any]
        let nodes = data["nodes"] as! [String: [String: Any]]
        precondition(
          object["port"] as? Int == Int(port)
            && nodes[number]?["passwd"] as? String == node.password
            && nodes[number]?["remote"] as? Int == 0)
        try String(object["port"] as! Int).write(
          to: URL.documentsDirectory.appendingPathComponent("registered-port.txt"),
          atomically: true, encoding: .utf8)
        testRegistrations += 1
        let options = CommandLine.arguments
        if options.contains("-drainPost") {
          if testRegistrations == 2 {
            // Hold the simulated reply until the replacement reaches the gate.
            for _ in 0..<400 {
              if testDrainWaiters != 0 { break }
              try await Task.sleep(for: .milliseconds(10))
            }
            precondition(testDrainWaiters == 1 && testRegistrations == 2)
            try await Task.sleep(for: .milliseconds(150))
            if options.contains("-lateDenied") {
              if let i = options.firstIndex(of: "-registryHTTP"), i + 1 < options.count,
                let code = Int(options[i + 1]) {
                let reply = HTTPURLResponse(url: request.url!, statusCode: code,
                                            httpVersion: nil, headerFields: nil)!
                var pauses = ASLPauses()
                try pauses.validate(request, reply, now: 0)
              } else {
                _ = try NodeRegistry.refresh(Data(#"{"data":"registration denied"}"#.utf8), number)
              }
              preconditionFailure("Expected registration refusal")
            }
            if options.contains("-temporaryPost") { throw URLError(.timedOut) }
          }
          return 0.4
        }
        if let flag = options.firstIndex(of: "-registryHTTP"), flag + 1 < options.count,
          let status = Int(options[flag + 1]),
          options.contains("-initialTimeout") || testRegistrations == 2
            || (options.contains("-moveTimeout") && testRegistrations > 2)
        {
          var gate = ASLPauses()
          let response = HTTPURLResponse(url: request.url!, statusCode: status,
                                         httpVersion: nil, headerFields: nil)!
          try gate.validate(request, response, now: 0)
          preconditionFailure("Expected registration failure")
        }
        if options.contains("-initialTimeout")
          || (testRegistrations == 2
            && (options.contains("-moveRetry") || options.contains("-moveCancel")))
          || (testRegistrations > 1 && options.contains("-moveTimeout"))
        {
          throw URLError(.timedOut)
        }
        let older = options.contains("-olderDenied")
        if older || options.contains("-overlapDenied") || options.contains("-twiceDenied") {
          if testRegistrations == 2 {
            // The old renewal finishes after a new socket starts registering.
            // Detached sleeps model a response already delivered to the OS.
            let target = older || options.contains("-twiceDenied") ? 4 : 3
            for _ in 0..<600 {
              if testRegistrations >= target { break }
              await Task.detached { try? await Task.sleep(for: .milliseconds(10)) }.value
            }
            precondition(Task.isCancelled && testRegistrations == target)
            throw ASLError("Registration declined.", refused: true)
          }
          if testRegistrations > 2 && !(older && testRegistrations == 3) {
            try await Task.sleep(for: .seconds(1))
          }
        }
        if testRegistrations == 2 && options.contains("-lateDenied") {
          // Deliver a refusal already in flight when the old socket retires.
          try? await Task.sleep(for: .seconds(3))
          guard Task.isCancelled else { throw URLError(.timedOut) }
          throw ASLError("Registration declined.", refused: true)
        }
        if testRegistrations > 1 && options.contains("-moveDenied") {
          throw ASLError("Registration declined.")
        }
        if testRegistrations == 2 && CommandLine.arguments.contains("-dropRenewal") {
          throw URLError(.timedOut)
        }
        if testRegistrations > 1
          && (CommandLine.arguments.contains("-offlineRenewal")
            || CommandLine.arguments.contains("-cancelRenewal"))
        {
          throw URLError(.networkConnectionLost)
        }
        if CommandLine.arguments.contains("-denyRegistration")
          || (CommandLine.arguments.contains("-failRenewal") && testRegistrations > 1)
        {
          throw ASLError("Registration declined.")
        }
        return 0.4
      }
    #endif
    let response = try await data(request, 8192)
    let interval = try NodeRegistry.refresh(response, number)
    return Double(interval)
  }
}
