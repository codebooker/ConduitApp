import ActivityKit
import SwiftUI
import WidgetKit

private let sea = Color(red: 0.036, green: 0.095, blue: 0.132)
private let accent = Color(red: 0.40, green: 0.94, blue: 0.78)

private struct MenuEntry: TimelineEntry { let date = Date() }
private struct MenuProvider: TimelineProvider {
  func placeholder(in context: Context) -> MenuEntry { MenuEntry() }
  func getSnapshot(in context: Context, completion: @escaping (MenuEntry) -> Void) {
    completion(MenuEntry())
  }
  func getTimeline(in context: Context, completion: @escaping (Timeline<MenuEntry>) -> Void) {
    completion(Timeline(entries: [MenuEntry()], policy: .never))
  }
}
private struct MenuView: View {
  @Environment(\.widgetFamily) var family
  var body: some View {
    VStack(alignment: .leading, spacing: 10) {
      HStack {
        Image(systemName: "waveform").foregroundStyle(accent)
        Text("Conduit").font(.headline.bold())
        Spacer()
      }
      if family == .systemSmall {
        Spacer()
        Image(systemName: RadioShortcut.radio.symbol).font(.largeTitle).foregroundStyle(accent)
        Label("Open radio", systemImage: "arrow.up.right").font(.subheadline.bold())
      } else {
        HStack(spacing: 6) {
          ForEach(RadioShortcut.allCases, id: \.rawValue) { item in
            Link(destination: item.url) {
              VStack(spacing: 8) {
                Image(systemName: item.symbol).font(.title2)
                Text(item.title).font(.caption.bold()).lineLimit(1).minimumScaleFactor(0.7)
              }.frame(maxWidth: .infinity, maxHeight: .infinity)
                .foregroundStyle(item == .radio ? sea : Color.white)
                .background(
                  item == .radio ? accent : Color.white.opacity(0.09),
                  in: RoundedRectangle(cornerRadius: 14))
            }
          }
        }
      }
    }.foregroundStyle(.white).containerBackground(for: .widget) { sea }
      .widgetURL(RadioShortcut.radio.url)
  }
}
private struct RadioLauncher: View {
  @Environment(\.widgetFamily) private var family
  var body: some View {
    Group {
      switch family {
      case .accessoryCircular:
        ZStack {
          AccessoryWidgetBackground()
          Image(systemName: RadioShortcut.radio.symbol).font(.title2)
        }.accessibilityLabel("Open Conduit radio")
      case .accessoryRectangular:
        VStack(alignment: .leading, spacing: 2) {
          Label("Conduit", systemImage: RadioShortcut.radio.symbol).font(.headline)
          Text("Open radio").font(.subheadline)
        }
      default:
        Label("Conduit", systemImage: RadioShortcut.radio.symbol)
      }
    }.containerBackground(for: .widget) { Color.clear }
      .widgetURL(RadioShortcut.radio.url)
  }
}
private struct LockRadio: Widget {
  var body: some WidgetConfiguration {
    StaticConfiguration(kind: "ConduitLockRadio", provider: MenuProvider()) { _ in RadioLauncher() }
      .configurationDisplayName("Open Conduit")
      .description("Go straight to the radio. Hold to talk inside Conduit.")
      .supportedFamilies([.accessoryCircular, .accessoryRectangular, .accessoryInline])
  }
}
private struct ConduitMenu: Widget {
  var body: some WidgetConfiguration {
    StaticConfiguration(kind: "ConduitMenu", provider: MenuProvider()) { _ in MenuView() }
      .configurationDisplayName("Conduit radio")
      .description("Open the radio or jump to your favorites, logbook and settings.")
      .supportedFamilies([.systemSmall, .systemMedium])
  }
}
private struct ListenButton: View {
  let state: RadioActivity.ContentState
  var body: some View {
    if let action = state.action {
      Button(intent: SetListeningMute(action, muted: !state.muted)) {
        Image(systemName: state.speakerSymbol)
          .font(.headline).foregroundStyle(sea).frame(width: 44, height: 44).background(
            accent, in: Circle())
      }.buttonStyle(.plain).accessibilityLabel(
        state.muted ? "Unmute incoming audio" : "Mute incoming audio")
        .accessibilityValue(state.muted ? "Muted" : "Sound on")
    }
  }
}
private struct OnAir: Widget {
  var body: some WidgetConfiguration {
    ActivityConfiguration(for: RadioActivity.self) { context in
      let state = context.state
      HStack(spacing: 10) {
        if state.action == nil {
          Image(systemName: state.transmitting ? "mic.fill" : "waveform")
            .font(.title).foregroundStyle(state.transmitting ? Color.orange : accent)
        }
        VStack(alignment: .leading, spacing: 3) {
          Text("Conduit · " + (context.isStale ? "Open to check connection" : state.status)).font(.subheadline.bold()).foregroundStyle(accent)
          if !context.isStale, let detail = state.detail {
            Text(detail).font(.subheadline)
          }
          Text(state.destination).font(.title3.bold()).lineLimit(1).minimumScaleFactor(0.7)
            .privacySensitive()
        }
        Spacer()
        if state.showTimer {
          Text(state.started, style: .timer).monospacedDigit().multilineTextAlignment(.trailing)
            .frame(width: 78)
        }
        ListenButton(state: state)
      }.padding(16).foregroundStyle(.white).activityBackgroundTint(sea)
        .activitySystemActionForegroundColor(accent).widgetURL(RadioShortcut.radio.url)
    } dynamicIsland: { context in
      let state = context.state
      return DynamicIsland {
        DynamicIslandExpandedRegion(.leading) {
          Label("Conduit", systemImage: "waveform").foregroundStyle(accent)
        }
        DynamicIslandExpandedRegion(.trailing) {
          if state.showTimer {
            Text(state.started, style: .timer).monospacedDigit().frame(width: 83)
          }
        }
        DynamicIslandExpandedRegion(.bottom) {
          HStack {
            Text(state.destination).font(.headline).lineLimit(1).privacySensitive()
            Spacer()
            VStack(alignment: .trailing, spacing: 2) {
              Text(context.isStale ? "Open Conduit" : state.status).font(.subheadline.bold())
                .foregroundStyle(state.transmitting ? Color.orange : accent)
              if !context.isStale, let detail = state.detail {
                Text(detail).font(.caption)
              }
            }
            ListenButton(state: state)
          }
        }
      } compactLeading: {
        Image(systemName: state.transmitting ? "mic.fill" : "waveform").foregroundStyle(
          state.transmitting ? Color.orange : accent)
      } compactTrailing: {
        Text(context.isStale ? "Open" : state.compactStatus).font(.caption2.bold()).lineLimit(1)
          .minimumScaleFactor(0.7)
          .accessibilityLabel(Text(context.isStale ? "Open Conduit" : state.spokenStatus))
      } minimal: {
        Image(systemName: state.transmitting ? "mic.fill" : "waveform").foregroundStyle(
          state.transmitting ? Color.orange : accent)
      }.widgetURL(RadioShortcut.radio.url).keylineTint(accent)
    }
  }
}
@main struct ConduitWidgets: WidgetBundle {
  var body: some Widget {
    ContactEarth()
    ConduitMenu()
    LockRadio()
    OnAir()
  }
}
