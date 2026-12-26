import SwiftUI

struct TalkClock {
  let limit: Int
  let start: ContinuousClock.Instant
  var stopAt: ContinuousClock.Instant { start.advanced(by: .seconds(limit)) }
  init(online: Bool, echo: Bool, start: ContinuousClock.Instant = .now) {
    limit = online ? (echo ? 10 : 180) : 30
    self.start = start
  }
  func elapsed(_ now: ContinuousClock.Instant) -> Int {
    min(limit, max(0, Int(start.duration(to: now).components.seconds)))
  }
  func label(_ seconds: Int) -> String {
    if seconds >= limit { return "Release PTT" }
    if limit < 60 { return "Auto stop in \(limit - seconds)s" }
    if seconds < 60 { return "Wrap up in \(60 - seconds)s" }
    if seconds == 60 { return "One minute" }
    return "Overtime +\(seconds - 60)s"
  }
  func warning(_ seconds: Int) -> Bool { seconds >= (limit == 180 ? 50 : limit - 3) }
}

struct TalkTime: View {
  let clock: TalkClock
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @AppStorage("flashWarning") private var flashWarning = true
  var body: some View {
    TimelineView(.periodic(from: .now, by: 0.5)) { _ in
      let now = ContinuousClock.now
      let elapsed = clock.elapsed(now)
      let warning = clock.warning(elapsed)
      let dark =
        warning && elapsed < 60 && !reduceMotion && flashWarning
        && Int(clock.start.duration(to: now) / .milliseconds(500)) % 2 == 1
      VStack(spacing: 2) {
        Text(clock.label(elapsed)).font(.title3.bold())
        Text(clock.limit == 180 ? "Auto stop in \(clock.limit - elapsed)s" : "Release to stop")
          .font(.subheadline)
      }.monospacedDigit().foregroundStyle(warning ? Color.white : Color.black)
        .frame(maxWidth: .infinity, minHeight: 70)
        .background(
          warning ? Color(red: dark ? 0.46 : 0.72, green: 0.09, blue: 0.18) : Color.orange,
          in: RoundedRectangle(cornerRadius: 20))
    }
  }
}
