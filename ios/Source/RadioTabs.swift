import SwiftUI

// Keep the 24-unit geometry, rounded 1.8 stroke and tab order of Android RadioTabs.Symbol.
enum RadioGlyph: Int, CaseIterable, View {
  case home, favorites, logbook, settings, tune

  var title: String { ["Home", "Favorites", "Logbook", "Settings", "Direct Tune"][rawValue] }

  var drawing: Path {
    var p = Path()
    func line(_ x: CGFloat, _ y: CGFloat, _ a: CGFloat, _ b: CGFloat) {
      p.move(to: CGPoint(x: x, y: y))
      p.addLine(to: CGPoint(x: a, y: b))
    }
    func circle(_ x: CGFloat, _ y: CGFloat, _ r: CGFloat) {
      p.addEllipse(in: CGRect(x: x - r, y: y - r, width: 2 * r, height: 2 * r))
    }
    switch self {
    case .home:
      line(2, 11, 12, 2.5)
      p.addLine(to: CGPoint(x: 22, y: 11))
      line(4.5, 9, 4.5, 21)
      for (x, y): (CGFloat, CGFloat) in [
        (10, 21), (10, 14), (14, 14), (14, 21), (19.5, 21), (19.5, 9),
      ] {
        p.addLine(to: CGPoint(x: x, y: y))
      }
    case .favorites:
      for i in 0..<10 {
        let a = CGFloat(i) * .pi / 5 - .pi / 2
        let r: CGFloat = i.isMultiple(of: 2) ? 10.5 : 5.4
        let point = CGPoint(x: 12 + r * cos(a), y: 12.5 + r * sin(a))
        if i == 0 { p.move(to: point) } else { p.addLine(to: point) }
      }
      p.closeSubpath()
    case .logbook:
      p.addRoundedRect(
        in: CGRect(x: 4, y: 3, width: 16, height: 18),
        cornerSize: CGSize(width: 2, height: 2))
      line(8, 3, 8, 21)
      line(11, 8, 17, 8)
      line(11, 12, 15, 12)
    case .settings:
      for i in 0..<3 {
        let y = CGFloat(5 + 7 * i)
        let x: CGFloat = i == 1 ? 16 : 8
        line(2, y, x - 2.5, y)
        circle(x, y, 2.5)
        line(x + 2.5, y, 22, y)
      }
    case .tune:
      circle(12, 12, 7)
      line(13, 11, 16.7, 7.3)
      for i in 0...12 {
        let angle = CGFloat(i - 6) * .pi / 8
        let x = sin(angle)
        let y = -cos(angle)
        let tick = i.isMultiple(of: 2)
        let from: CGFloat = tick ? 11 : 10.7
        let to: CGFloat = tick ? 9.5 : 10.69
        line(12 + from * x, 12 + from * y, 12 + to * x, 12 + to * y)
      }
    }
    return p
  }

  var body: some View {
    let size: CGFloat = self == .tune ? 30 : 22
    drawing.applying(CGAffineTransform(scaleX: size / 24, y: size / 24))
      .stroke(style: StrokeStyle(lineWidth: 1.8 * size / 24, lineCap: .round, lineJoin: .round))
      .frame(width: size, height: size).accessibilityHidden(true)
  }
}

struct RadioTabs: View {
  @Binding var page: Int
  var body: some View {
    HStack(spacing: 0) {
      ForEach(RadioGlyph.allCases.dropLast(), id: \.rawValue) { glyph in
        let selected = page == glyph.rawValue
        Button {
          page = glyph.rawValue
        } label: {
          VStack(spacing: 3) {
            glyph
            Text(glyph.title).font(.footnote.bold()).lineLimit(1).minimumScaleFactor(0.75)
          }
          .frame(maxWidth: .infinity, minHeight: 52)
          .foregroundStyle(
            selected ? mint : Color(red: 191 / 255, green: 208 / 255, blue: 220 / 255)
          )
          .background(
            selected ? Color(red: 19 / 255, green: 61 / 255, blue: 58 / 255) : card,
            in: RoundedRectangle(cornerRadius: 14)
          )
          .contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityLabel(glyph.title)
          .accessibilityAddTraits(selected ? .isSelected : [])
      }
    }.padding(.horizontal, 4).padding(.vertical, 3).background(card.ignoresSafeArea(edges: .bottom))
  }
}

struct RadioSearch: View {
  let title: String
  @Binding var text: String
  var body: some View {
    HStack {
      TextField(title, text: $text, prompt: Text(title).foregroundColor(radioMuted))
        .autocorrectionDisabled().textInputAutocapitalization(.never)
        .submitLabel(.search).padding(.leading, 13)
      if !text.isEmpty {
        Button {
          text = ""
        } label: {
          Image(systemName: "xmark").frame(width: 44, height: 44)
        }.accessibilityLabel("Clear search")
      }
    }.frame(minHeight: 48).background(
      Color(red: 17 / 255, green: 35 / 255, blue: 49 / 255),
      in: RoundedRectangle(cornerRadius: 14))
  }
}

enum InterfaceSize: String, CaseIterable {
  case compact = "Compact"
  case large = "Large"
  case extra = "Extra large"
  func adjusted(_ system: DynamicTypeSize) -> DynamicTypeSize {
    switch self {
    case .compact: return system
    case .large: return max(system, .xLarge)
    case .extra: return max(system, .xxLarge)
    }
  }
}

struct RadioGroup<Content: View>: View {
  let title: String
  @ViewBuilder let content: () -> Content
  init(_ title: String, @ViewBuilder content: @escaping () -> Content) {
    self.title = title
    self.content = content
  }
  var body: some View {
    VStack(alignment: .leading, spacing: 5) {
      Text(title).font(.subheadline.bold()).foregroundStyle(mint)
        .padding(.leading, 4).accessibilityAddTraits(.isHeader)
      VStack(spacing: 0, content: content).background(card, in: RoundedRectangle(cornerRadius: 11))
    }
  }
}

struct RadioRow: View {
  let title: String
  var detail: String
  let state: Bool?
  init(_ title: String, _ detail: String = "", state: Bool? = nil) {
    self.title = title
    self.detail = detail
    self.state = state
  }
  var body: some View {
    let name = Text(title).font(.callout.bold()).foregroundStyle(
      Color(red: 238 / 255, green: 247 / 255, blue: 250 / 255))
    let value = Text(detail).font(.subheadline).foregroundStyle(radioMuted)
    HStack(spacing: 9) {
      ViewThatFits(in: .horizontal) {
        HStack(spacing: 16) {
          name.fixedSize()
          Spacer(minLength: 0)
          if !detail.isEmpty { value.fixedSize() }
        }
        VStack(alignment: .leading, spacing: 2) {
          name
          value
        }.frame(maxWidth: .infinity, alignment: .leading)
      }
      if let state {
        Text(state ? "On" : "Off").font(.subheadline.bold())
          .padding(.horizontal, 12).padding(.vertical, 5).foregroundStyle(state ? card : .white)
          .background(state ? mint : Color.gray.opacity(0.4), in: Capsule())
      } else {
        Image(systemName: "chevron.right").font(.caption.bold()).foregroundStyle(mint)
      }
    }.multilineTextAlignment(.leading).padding(.horizontal, 12).padding(.vertical, 6)
      .frame(minHeight: 49).contentShape(Rectangle())
      .overlay(alignment: .bottom) {
        Rectangle().fill(Color(red: 43 / 255, green: 64 / 255, blue: 80 / 255)).frame(height: 1)
          .padding(.horizontal, 16)
      }
      .accessibilityElement(children: .combine)
  }
}

let radioMuted = Color(red: 170 / 255, green: 191 / 255, blue: 206 / 255)

struct RadioToggle: View {
  let title: String
  let detail: String
  @Binding var enabled: Bool
  var body: some View {
    Button {
      enabled.toggle()
    } label: {
      RadioRow(title, detail, state: enabled)
    }
    .accessibilityAddTraits(.isToggle).accessibilityValue(enabled ? "On" : "Off")
  }
}

struct StationSummary: Sendable {
  var saved = Set<RadioNetwork>()
  var node = ""
  var asl = false
  var echo = false
  var networkCount: String {
    saved.isEmpty
      ? "Set up a network" : saved.count == 1 ? "1 saved login" : "\(saved.count) saved logins"
  }
  // Keep only labels and presence flags in UI state. Read once when Settings
  // opens or the user returns from editing, never on receive meter updates.
  static func read(_ station: Station) async -> Self {
    var result = Self()
    let call = station.call
    guard !call.isEmpty else { return result }
    result.node = DedicatedNode.read(call)?.number ?? ""
    result.asl = ASLLogin.read(call)?.isEmpty == false
    result.echo = EchoLogin.read(call) != nil
    if !Credentials.load(station).isEmpty { result.saved.insert(.bm) }
    for network in RadioNetwork.allCases where network.homebrew {
      if !DMRProfile.load(network, station).key.isEmpty { result.saved.insert(network) }
    }
    return result
  }
}

struct StationRail: View {
  @Binding var page: Int
  var body: some View {
    VStack(spacing: 8) {
      Image("Wordmark").resizable().scaledToFit().frame(width: 130, height: 50)
        .accessibilityLabel("Conduit")
      ForEach(RadioGlyph.allCases.dropLast(), id: \.rawValue) { glyph in
        let selected = page == glyph.rawValue
        Button { page = glyph.rawValue } label: {
          HStack(spacing: 10) {
            glyph
            Text(glyph.title).font(.headline).lineLimit(1).minimumScaleFactor(0.75)
          }
          .padding(.horizontal, 12)
          .frame(maxWidth: .infinity, minHeight: 54, alignment: .leading)
          .foregroundStyle(selected ? mint : radioMuted)
          .background(selected ? Color(red: 0.07, green: 0.24, blue: 0.23) : .clear,
                      in: RoundedRectangle(cornerRadius: 12))
          .contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityLabel(glyph.title)
          .accessibilityAddTraits(selected ? .isSelected : [])
          .keyboardShortcut(KeyEquivalent(Character(String(glyph.rawValue + 1))), modifiers: .command)
      }
      Spacer()
      TimelineView(.everyMinute) { context in
        VStack(alignment: .leading, spacing: 8) {
          Text(context.date, format: .dateTime.weekday().month().day()).foregroundStyle(radioMuted)
          Text(context.date, style: .time).font(.title2.bold())
          Text(utc.string(from: context.date))
        }.monospacedDigit().frame(maxWidth: .infinity, alignment: .leading)
      }.padding(12)
    }.padding(.horizontal, 10).frame(width: 180).background(card.ignoresSafeArea())
  }
}
