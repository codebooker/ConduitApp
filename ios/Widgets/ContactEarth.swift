import SwiftUI
import WidgetKit
import AppIntents

struct ToggleGlobePins: AppIntent {
  static var title: LocalizedStringResource = "Show or hide globe pins"
  static var isDiscoverable: Bool { false }
  func perform() async throws -> some IntentResult {
    let prefs = UserDefaults.standard
    prefs.set(!prefs.bool(forKey: "hidePins"), forKey: "hidePins")
    WidgetCenter.shared.reloadTimelines(ofKind: GlobeSnapshot.kind)
    return .result()
  }
}

private struct EarthEntry: TimelineEntry {
  let date: Date
  let snapshot: GlobeSnapshot?
  let hide: Bool
}
private struct EarthProvider: TimelineProvider {
  func placeholder(in context: Context) -> EarthEntry {
    EarthEntry(date: Date(), snapshot: GlobeSnapshot(latitude: 30, longitude: -70,
      mapped: 4, dots: [0x7645, 0x50bb, 0xa785, 0x6272]), hide: false)
  }
  func getSnapshot(in context: Context, completion: @escaping (EarthEntry) -> Void) {
    completion(context.isPreview ? placeholder(in: context) :
      EarthEntry(date: Date(), snapshot: .read(), hide: UserDefaults.standard.bool(forKey: "hidePins")))
  }
  func getTimeline(in context: Context, completion: @escaping (Timeline<EarthEntry>) -> Void) {
    let now = Date(), snapshot = GlobeSnapshot.read(), hide = UserDefaults.standard.bool(forKey: "hidePins")
    let entries = (0..<6).map { EarthEntry(date: now.addingTimeInterval(Double($0) * 1800),
      snapshot: snapshot, hide: hide) }
    completion(Timeline(entries: entries, policy: .after(now.addingTimeInterval(10800))))
  }
}

private struct EarthView: View {
  let entry: EarthEntry
  static let coast = Bundle.main.url(forResource: "coast", withExtension: "dat")
    .flatMap { try? Data(contentsOf: $0) }.map { [UInt8]($0) } ?? []
  func image(_ view: GlobeSnapshot) -> UIImage? {
    guard Self.coast.count == 720 * 2880 else { return nil }
    var raster = GlobeRaster()
    let pixels = raster.render(view.camera, 256, 2.0/256, Self.coast, entry.date, rotating: false)
    guard let provider = CGDataProvider(data: pixels.withUnsafeBytes { Data($0) } as CFData),
      let sphere = CGImage(width: 256, height: 256, bitsPerComponent: 8, bitsPerPixel: 32,
        bytesPerRow: 1024, space: CGColorSpaceCreateDeviceRGB(),
        bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
        provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent) else { return nil }
    let format = UIGraphicsImageRendererFormat()
    format.scale = 1
    return UIGraphicsImageRenderer(size: CGSize(width: 256, height: 256), format: format).image { ctx in
      UIImage(cgImage: sphere).draw(at: .zero)
      guard !entry.hide else { return }
      let c = ctx.cgContext
      c.setFillColor(UIColor.systemYellow.cgColor)
      c.setStrokeColor(UIColor.black.withAlphaComponent(0.7).cgColor)
      for dot in view.dots {
        let rect = CGRect(x: Int(dot & 255)-4, y: Int(dot >> 8)-4, width: 8, height: 8)
        c.fillEllipse(in: rect)
        c.strokeEllipse(in: rect)
      }
    }
  }
  var body: some View {
    VStack(spacing: 4) {
      if let view = entry.snapshot, let globe = image(view) {
        Button(intent: ToggleGlobePins()) {
          Image(uiImage: globe).resizable().scaledToFit().privacySensitive()
        }.buttonStyle(.plain)
          .accessibilityLabel("Contact globe, \(view.mapped) mapped")
          .accessibilityHint(entry.hide ? "Show contact pins" : "Hide contact pins")
        Image("Wordmark").resizable().scaledToFit().frame(height: 20)
          .accessibilityLabel("Conduit logbook")
      } else {
        Image(systemName: "globe.americas.fill").font(.largeTitle).foregroundStyle(.mint)
        Text("Set your station grid in Conduit").font(.caption.bold()).multilineTextAlignment(.center)
      }
    }.foregroundStyle(.white).padding(8)
      .containerBackground(for: .widget) { Color(red: 0.036, green: 0.095, blue: 0.132) }
      .widgetURL(RadioShortcut.logbook.url)
  }
}
struct ContactEarth: Widget {
  var body: some WidgetConfiguration {
    StaticConfiguration(kind: GlobeSnapshot.kind, provider: EarthProvider()) { EarthView(entry: $0) }
      .configurationDisplayName("Contact globe")
      .description("Day and night centered on your grid. Tap the globe to hide or show contact pins.")
      .supportedFamilies([.systemSmall, .systemLarge]).contentMarginsDisabled()
  }
}
