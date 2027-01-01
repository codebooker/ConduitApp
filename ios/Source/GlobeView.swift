import SwiftUI

struct GlobePin: Identifiable, Equatable {
  let id: String
  let grid: Maidenhead
}
struct GlobeSurface: UIViewRepresentable {
  @Binding var camera: GlobeCamera
  @Binding var rotating: Bool
  let minuteTick: Int
  var pins: [GlobePin]
  var home: Maidenhead?
  var selected: String?
  var pick: ([String]) -> Void
  func makeUIView(context: Context) -> EarthView { EarthView() }
  func updateUIView(_ v: EarthView, context: Context) {
    v.update = {
      camera = $0
      rotating = false
    }
    v.pick = pick
    guard
      v.camera != camera || v.minute != minuteTick || v.home != home
        || v.selected != selected || v.spinning != rotating || v.pins != pins
    else { return }
    v.minute = minuteTick
    v.spinning = rotating
    v.pins = pins
    v.home = home
    v.selected = selected
    v.camera = camera
    v.setNeedsDisplay()
  }
}

final class EarthView: UIView {
  var minute = -1
  var spinning = false
  var camera = GlobeCamera()
  var update: ((GlobeCamera) -> Void)?
  var pick: (([String]) -> Void)?
  var pins = [GlobePin]()
  var selected: String?
  var home: Maidenhead?
  private var anchor: GlobeCamera.Anchor?
  private var initialZoom = 1.0
  private var centerPoint: CGPoint { CGPoint(x: bounds.midX, y: bounds.midY) }
  private var radius: Double { min(bounds.midX, bounds.midY) * 0.93 * camera.zoom }
  nonisolated static let coast: [UInt8] = {
    guard let u = Bundle.main.url(forResource: "coast", withExtension: "dat"),
      let data = try? Data(contentsOf: u), data.count == 720 * 2880
    else { return [] }
    return Array(data)
  }()
  override init(frame: CGRect) {
    super.init(frame: frame)
    isOpaque = false
    contentMode = .redraw
    let pan = UIPanGestureRecognizer(target: self, action: #selector(turnGlobe(_:)))
    pan.maximumNumberOfTouches = 1
    let pinch = UIPinchGestureRecognizer(target: self, action: #selector(turnGlobe(_:)))
    let tap = UITapGestureRecognizer(target: self, action: #selector(tapped(_:)))
    for g in [pan, pinch, tap] { addGestureRecognizer(g) }
  }
  required init?(coder: NSCoder) { nil }
  @objc private func turnGlobe(_ gesture: UIGestureRecognizer) {
    guard radius > 0, gesture.state == .began || gesture.state == .changed else { return }
    let p = gesture.location(in: self)
    let x = p.x - bounds.midX
    let y = p.y - bounds.midY
    if gesture.state == .began {
      anchor = GlobeCamera.Anchor(camera, x: x / radius, y: y / radius)
      initialZoom = camera.zoom
    }
    if let pinch = gesture as? UIPinchGestureRecognizer {
      guard pinch.numberOfTouches == 2 else { return }
      camera.zoom = max(1, min(32, initialZoom * pinch.scale))
    }
    anchor?.move(&camera, x: x / radius, y: y / radius)
    update?(camera)
    setNeedsDisplay()
  }
  private func project(_ lat: Double, _ lon: Double) -> CGPoint? {
    let (x, y, z) = camera.project(lat, lon)
    guard z > 0 else { return nil }
    return CGPoint(x: bounds.midX + x * radius, y: bounds.midY + y * radius)
  }
  private func visiblePins() -> [(id: String, point: CGPoint)] {
    pins.compactMap { pin in
      guard let point = project(pin.grid.latitude, pin.grid.longitude), bounds.contains(point)
      else { return nil }
      return (pin.id, point)
    }
  }
  func stations(at point: CGPoint) -> [String] {
    visiblePins().compactMap { pin in
      hypot(pin.point.x - point.x, pin.point.y - point.y) <= 19 ? pin.id : nil
    }
  }
  @objc private func tapped(_ g: UITapGestureRecognizer) {
    let hits = stations(at: g.location(in: self))
    if !hits.isEmpty { pick?(hits) }
  }
  // The overview uses the same geographic samples as the Android logbook.
  private static let land = GlobeLand(Bundle.main.url(forResource: "earth", withExtension: "dat")
    .flatMap { try? Data(contentsOf: $0) } ?? Data())

  private func surface(_ ctx: CGContext, sphere: CGRect) {
    ctx.saveGState()
    ctx.addEllipse(in: sphere)
    ctx.clip()
    let center = centerPoint
    let ocean = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: [
      UIColor(red: 0.10, green: 0.34, blue: 0.45, alpha: 1).cgColor,
      UIColor(red: 0.055, green: 0.20, blue: 0.31, alpha: 1).cgColor,
      UIColor(red: 0.024, green: 0.082, blue: 0.13, alpha: 1).cgColor,
    ] as CFArray, locations: nil)!
    let source = CGPoint(x: center.x - 0.34 * radius, y: center.y - 0.46 * radius)
    ctx.drawRadialGradient(ocean, startCenter: source, startRadius: 0, endCenter: source,
                           endRadius: radius * 1.48, options: .drawsAfterEndLocation)
    let side = min(bounds.width, bounds.height)
    let diameter = camera.zoom < 2 ? radius * 0.0094 : max(3.6, side / 180) * 0.72
    let points = Self.land.dots(camera: camera, coast: Self.coast, side: side, radius: radius)
    ctx.saveGState()
    ctx.translateBy(x: center.x - side / 2, y: center.y - side / 2)
    ctx.setFillColor(UIColor(red: 0.33, green: 0.74, blue: 0.66, alpha: 1).cgColor)
    for p in points {
      ctx.fillEllipse(in: CGRect(x: p.x - diameter / 2, y: p.y - diameter / 2,
                                 width: diameter, height: diameter))
    }
    ctx.restoreGState()
    let sun = GlobeCamera.sun(Date())
    let (x, y, z) = camera.project(sun.0, sun.1)
    ctx.saveGState()
    ctx.translateBy(x: center.x, y: center.y)
    ctx.rotate(by: atan2(y, x))
    let night = CGMutablePath()
    night.move(to: CGPoint(x: 0, y: -radius))
    for i in 1...180 {
      let angle = Double(i) * GlobeCamera.rad
      night.addLine(to: CGPoint(x: -z * radius * sin(angle), y: -radius * cos(angle)))
    }
    ctx.setLineWidth(1.1)
    ctx.setStrokeColor(UIColor(red: 1, green: 0.8, blue: 0.5, alpha: 0.72).cgColor)
    ctx.addPath(night)
    ctx.strokePath()
    night.addArc(center: .zero, radius: radius, startAngle: .pi/2, endAngle: 1.5 * .pi, clockwise: false)
    night.closeSubpath()
    ctx.setFillColor(UIColor(red: 0.01, green: 0.06, blue: 0.15, alpha: 0.6).cgColor)
    ctx.addPath(night)
    ctx.fillPath()
    ctx.restoreGState()
    grid(ctx)
    ctx.restoreGState()
  }

  private func grid(_ ctx: CGContext) {
    let step = camera.zoom >= 11 ? 1 : 10
    let reach = asin(min(1, hypot(bounds.midX, bounds.midY) / radius)) / GlobeCamera.rad + 2
    let south = max(-90, floor(camera.latitude - reach))
    let north = min(90, ceil(camera.latitude + reach))
    let spacing = camera.zoom >= 11 ? 0.5 : 1.0
    let path = CGMutablePath()
    // Each curve is stroked once at screen resolution, never joined across the far side.
    func curve(from: Double, to: Double, point: (Double) -> CGPoint?) {
      var connected = false
      for angle in stride(from: from, through: to, by: spacing) {
        guard let p = point(angle) else { connected = false; continue }
        if connected { path.addLine(to: p) } else { path.move(to: p) }
        connected = true
      }
    }
    for lat in stride(from: -90 + step, to: 90, by: step) where (south...north).contains(Double(lat)) {
      curve(from: -180, to: 180) { project(Double(lat), $0) }
    }
    for lon in stride(from: -180, to: 180, by: step * 2) {
      curve(from: south, to: north) { project($0, Double(lon)) }
    }
    if camera.zoom >= 1.7 {
      ctx.setLineWidth(2.2)
      ctx.setStrokeColor(UIColor.black.withAlphaComponent(0.32).cgColor)
      ctx.addPath(path)
      ctx.strokePath()
    }
    ctx.setLineWidth(camera.zoom >= 1.7 ? 1.1 : 0.9)
    ctx.setStrokeColor(UIColor(red: 0.61, green: 0.87, blue: 0.95,
                               alpha: camera.zoom >= 1.7 ? 0.52 : 0.33).cgColor)
    ctx.addPath(path)
    ctx.strokePath()
  }
  override func draw(_ rect: CGRect) {
    guard let ctx = UIGraphicsGetCurrentContext(), radius > 0 else { return }
    let sphere = CGRect(
      x: bounds.midX - radius, y: bounds.midY - radius, width: 2 * radius, height: 2 * radius)
    ctx.saveGState()
    ctx.setShadow(offset: .zero, blur: 15, color: UIColor.cyan.withAlphaComponent(0.45).cgColor)
    ctx.setFillColor(UIColor(red: 0.04, green: 0.16, blue: 0.25, alpha: 1).cgColor)
    ctx.fillEllipse(in: sphere)
    ctx.restoreGState()
    surface(ctx, sphere: sphere)
    let stations = visiblePins()
    if camera.zoom >= 1.7 {
      let step = camera.zoom >= 11 ? 1 : 10
      var used = [CGRect]()
      for pin in stations {
        let size = pin.id == selected ? 12.0 : 9.0
        used.append(CGRect(x: pin.point.x - size, y: pin.point.y - size,
                           width: 2 * size, height: 2 * size))
      }
      if let home, let p = project(home.latitude, home.longitude) {
        used.append(CGRect(x: p.x - 12, y: p.y - 12, width: 24, height: 24))
      }
      for j in stride(from: 0, to: 180, by: step) {
        let lat = Double(j - 90) + Double(step) / 2
        if abs(lat - camera.latitude) > 100 / camera.zoom { continue }
        for i in stride(from: 0, to: 180, by: step) {
          let lon = Double(2 * i - 180 + step)
          guard let point = project(lat, lon), bounds.contains(point) else { continue }
          let span = step == 1 ? 38.0 : 24.0
          let center = CGRect(x: point.x - span / 2, y: point.y - 8, width: span, height: 16)
          let room = radius * GlobeCamera.rad * Double(step) / 2
          let offsets: [Double] = room >= 29 ? [0, -20, 20] : [0]
          guard let box = offsets.map({ center.offsetBy(dx: 0, dy: $0) }).first(where: { candidate in
            bounds.contains(candidate) && !used.contains(where: { $0.intersects(candidate) })
          }) else { continue }
          used.append(box)
          UIColor(red: 0.035, green: 0.125, blue: 0.196, alpha: 0.9).setFill()
          UIBezierPath(roundedRect: box, cornerRadius: 4).fill()
          let letters = String(UnicodeScalar(65 + i / 10)!) + String(UnicodeScalar(65 + j / 10)!)
          let code = letters + (step == 1 ? "\(i%10)\(j%10)" : "")
          let attributes: [NSAttributedString.Key: Any] = [
            .font: UIFont.monospacedSystemFont(ofSize: 11, weight: .semibold),
            .foregroundColor: UIColor(red: 0.81, green: 0.95, blue: 1, alpha: 1),
          ]
          let width = (code as NSString).size(withAttributes: attributes).width
          (code as NSString).draw(
            at: CGPoint(x: box.midX - width / 2, y: box.midY - 6.5), withAttributes: attributes)
        }
      }
    }
    func dot(_ p: CGPoint, _ color: UIColor, ring: Bool = false) {
      func circle(_ r: CGFloat) -> CGRect {
        CGRect(x: p.x - r, y: p.y - r, width: r * 2, height: r * 2)
      }
      ctx.setFillColor(color.withAlphaComponent(0.27).cgColor)
      ctx.fillEllipse(in: circle(ring ? 12 : 8))
      if ring {
        ctx.setStrokeColor(color.cgColor)
        ctx.setLineWidth(1.2)
        ctx.strokeEllipse(in: circle(10))
      }
      ctx.setFillColor(UIColor(red: 0.09, green: 0.14, blue: 0.2, alpha: 1).cgColor)
      ctx.fillEllipse(in: circle(5))
      ctx.setFillColor(color.cgColor)
      ctx.fillEllipse(in: circle(3.6))
      ctx.setFillColor(UIColor.white.cgColor)
      ctx.fillEllipse(in: circle(1.4))
    }
    if let home, let point = project(home.latitude, home.longitude) {
      dot(point, UIColor(red: 0.56, green: 0.85, blue: 1, alpha: 1), ring: true)
    }
    let amber = UIColor(red: 1, green: 0.73, blue: 0.32, alpha: 1)
    for pin in stations where pin.id != selected { dot(pin.point, amber) }
    if let chosen = stations.first(where: { $0.id == selected }) {
      dot(chosen.point, UIColor(red: 1, green: 0.84, blue: 0.45, alpha: 1), ring: true)
    }
  }
}

// Keep the Home map local. Only the full logbook globe manages lookup requests.
struct StationMap: View {
  @ObservedObject var book: Library
  let owner: String
  let homeCode: String
  let caller: String?
  let hint: Maidenhead?
  @Environment(\.accessibilityReduceMotion) private var reduced
  @State private var camera = GlobeCamera()
  @State private var picked: String?
  @State private var contacts = [GlobePin]()
  @State private var estimates = [String:String]()
  @State private var cities = [String:String]()
  @AppStorage private var cache: Data
  @AppStorage private var cityCache: Data

  init(book: Library, owner: String, homeCode: String, caller: String?, hint: Maidenhead?) {
    self.book = book
    self.owner = owner.uppercased()
    self.homeCode = homeCode
    self.caller = caller
    self.hint = hint
    let prefix = "globe." + owner.uppercased()
    _cache = AppStorage(wrappedValue: Data(), prefix + ".estimates")
    _cityCache = AppStorage(wrappedValue: Data(), prefix + ".cities")
  }
  private func grid(_ call: String) -> Maidenhead? {
    if let grid = (book.grids[call] ?? estimates[call]).flatMap(Maidenhead.init) { return grid }
    guard var city = cities[call].flatMap(Maidenhead.init) else { return nil }
    city.city = true
    return city
  }
  private func refresh() {
    estimates = (try? JSONDecoder().decode([String:String].self, from: cache)) ?? [:]
    cities = (try? JSONDecoder().decode([String:String].self, from: cityCache)) ?? [:]
    var seen = Set<String>()
    contacts = book.logs.compactMap { row in
      guard !owner.isEmpty, row.stationCall?.uppercased() == owner,
            let call = PreferredName.key(row.call), call != owner, seen.insert(call).inserted,
            let location = grid(call) else { return nil }
      return GlobePin(id: call, grid: location)
    }
  }
  private var live: GlobePin? {
    guard let caller else { return nil }
    let saved = grid(caller)
    guard let location = saved?.city == false ? saved : (hint ?? saved) else { return nil }
    return GlobePin(id: caller, grid: location)
  }
  @State private var original: GlobeCamera?
  private func focus(_ target: Maidenhead?) async {
    let start = camera
    let end: GlobeCamera
    if let target {
      if original == nil { original = start }
      end = .receiving(home: Maidenhead(homeCode), speaker: target,
                       scale: min(32, (original ?? start).zoom * 1.28))
    } else if let original {
      end = original
    } else { return }
    let begin = ProcessInfo.processInfo.systemUptime
    while !Task.isCancelled {
      let t = reduced ? 1 : min(1, (ProcessInfo.processInfo.systemUptime - begin) / 0.52)
      let ease = t*t*(3-2*t)
      camera = GlobeCamera(latitude: start.latitude + ease * (end.latitude - start.latitude),
        longitude: start.longitude + ease * (end.longitude - start.longitude).remainder(dividingBy: 360),
        zoom: start.zoom + ease * (end.zoom - start.zoom))
      if t >= 1 {
        if target == nil { original = nil }
        return
      }
      let last = camera
      try? await Task.sleep(for: .milliseconds(25))
      if camera != last { return }
    }
  }
  var body: some View {
    let current = live
    let pins = current.map { pin in contacts.filter { $0.id != pin.id } } ?? contacts
    VStack(spacing: 0) {
      HStack {
        Text("Globe").font(.headline)
        Spacer()
        NavigationLink("Open") {
          GlobePage(book: book, logs: book.logs, owner: owner)
        }.frame(minHeight: 44).accessibilityLabel("Open contact globe")
      }.padding(.horizontal, 16)
      TimelineView(.everyMinute) { time in
        GlobeSurface(camera: Binding(get: { camera }, set: { camera = $0; original = nil }), rotating: .constant(false),
          minuteTick: Int(time.date.timeIntervalSince1970 / 60), pins: pins,
          home: Maidenhead(homeCode), selected: picked, pick: { picked = $0.first })
      }.overlay {
        if let current {
          ReceivingOverlay(camera: camera, speaker: current.grid, home: Maidenhead(homeCode), reduced: reduced)
            .id(current.id + current.grid.code + homeCode)
        }
      }.clipped()
      Text(picked ?? current.map { $0.id + " · " + $0.grid.mapLabel } ?? caller ?? "Logged contacts")
        .font(.subheadline.bold()).foregroundStyle(current == nil ? radioMuted : mint)
        .frame(height: 36)
    }
    .onAppear {
      refresh()
      if let home = Maidenhead(homeCode) {
        camera = GlobeCamera(latitude: home.latitude, longitude: home.longitude)
      }
    }
    .onChange(of: cache) { refresh() }.onChange(of: cityCache) { refresh() }
    .onReceive(book.$logs.dropFirst()) { _ in DispatchQueue.main.async { refresh() } }
    .onChange(of: book.grids) { refresh() }
    .task(id: current) {
      picked = nil
      await focus(current?.grid)
    }
  }
}

// Animate only the transparent layer while the underlying globe is stationary.
private struct ReceivingOverlay: View {
  let camera: GlobeCamera
  let speaker: Maidenhead
  let home: Maidenhead?
  let reduced: Bool
  @State private var visibleAt: TimeInterval?
  @State private var drawAt: TimeInterval?

  private func ease(_ value: Double) -> Double {
    let t = max(0, min(1, value))
    return t * t * (3 - 2 * t)
  }
  var body: some View {
    GeometryReader { box in
      let size = box.size
      let radius = min(size.width, size.height) * 0.465 * camera.zoom
      let source = point(speaker, size, radius)
      let end = home.flatMap { point($0, size, radius) }
      TimelineView(.animation(minimumInterval: 1.0 / 30, paused: reduced || source == nil)) { _ in
        Canvas { context, _ in
          guard let source else { return }
          let now = ProcessInfo.processInfo.systemUptime
          let elapsed = max(0, now - (visibleAt ?? now))
          if let end, let home, hypot(end.x - source.x, end.y - source.y) >= 12 {
            let start = max(drawAt ?? now, (visibleAt ?? now) + 0.22)
            let t = reduced ? 1 : ease((now - start) / 0.68)
            let bend = (speaker.longitude - home.longitude).remainder(dividingBy: 360).sign == .minus ? -0.32 : 0.32
            drawRoute(&context, source, end, bend, t)
          }
          context.opacity = reduced ? 1 : ease(elapsed / 0.22)
          let phase = reduced ? 0.2 : (elapsed / 1.45).truncatingRemainder(dividingBy: 1)
          let mint = Color(red: 0.325, green: 1, blue: 0.812)
          let halo = Color(red: 0.216, green: 0.937, blue: 0.761)
          context.fill(circle(source, 22), with: .radialGradient(
            Gradient(colors: [halo.opacity(0.72), halo.opacity(0.38), halo.opacity(0)]),
            center: source, startRadius: 0, endRadius: 22))
          context.stroke(circle(source, 9 + 14 * phase), with: .color(mint.opacity(0.86 * (1 - phase))), lineWidth: 2)
          context.fill(circle(source, 8), with: .color(Color(red: 0.024, green: 0.17, blue: 0.204)))
          context.fill(circle(source, 6), with: .color(mint))
          context.fill(circle(source, 3), with: .color(.white))
        }
      }
      .onChange(of: source != nil, initial: true) { _, visible in
        if visible && visibleAt == nil { visibleAt = ProcessInfo.processInfo.systemUptime }
      }
      .onChange(of: source != nil && end != nil, initial: true) { _, ready in
        if ready && drawAt == nil { drawAt = ProcessInfo.processInfo.systemUptime }
      }
    }.allowsHitTesting(false)
  }
  private func point(_ grid: Maidenhead, _ size: CGSize, _ radius: Double) -> CGPoint? {
    let (x, y, z) = camera.project(grid.latitude, grid.longitude)
    guard z >= -1e-6, abs(x * radius) <= size.width / 2, abs(y * radius) <= size.height / 2 else { return nil }
    return CGPoint(x: size.width / 2 + radius * x, y: size.height / 2 + radius * y)
  }
  private func circle(_ p: CGPoint, _ r: Double) -> Path {
    Path(ellipseIn: CGRect(x: p.x - r, y: p.y - r, width: 2*r, height: 2*r))
  }
  private func drawRoute(_ context: inout GraphicsContext, _ a: CGPoint, _ b: CGPoint, _ bend: Double, _ t: Double) {
    guard t > 0 else { return }
    let c = CGPoint(x: (a.x+b.x)/2 + (a.y-b.y)*bend, y: (a.y+b.y)/2 - (a.x-b.x)*bend)
    func mix(_ x: CGPoint, _ y: CGPoint) -> CGPoint {
      CGPoint(x: x.x + (y.x-x.x)*t, y: x.y + (y.y-x.y)*t)
    }
    let control = mix(a, c), tip = mix(control, mix(c, b))
    var path = Path()
    path.move(to: a)
    path.addQuadCurve(to: tip, control: control)
    context.stroke(path, with: .color(.black.opacity(0.34)), lineWidth: 3.5)
    context.stroke(path, with: .color(Color(red: 0.337, green: 0.902, blue: 0.82).opacity(0.88)), lineWidth: 1.45)
    if t < 1 {
      let glow = Color(red: 0.365, green: 1, blue: 0.867)
      context.opacity = min(1, (1-t)*7)
      context.fill(circle(tip, 9), with: .radialGradient(
        Gradient(colors: [.white, glow, glow.opacity(0)]), center: tip, startRadius: 0, endRadius: 9))
    }
  }
}

extension GlobeCamera {
  // Same shorter-arc midpoint and speaker bias as Earth.frame on desktop.
  static func receiving(home: Maidenhead?, speaker: Maidenhead, scale: Double) -> Self {
    guard let home else {
      return Self(latitude: speaker.latitude, longitude: speaker.longitude, zoom: scale)
    }
    func unit(_ grid: Maidenhead) -> SIMD3<Double> {
      let lat = grid.latitude * rad, lon = grid.longitude * rad
      return SIMD3(cos(lat) * sin(lon), sin(lat), cos(lat) * cos(lon))
    }
    let a = unit(home), b = unit(speaker)
    var p = a + b
    let length = sqrt((p * p).sum())
    guard length > 1e-6 else {
      return Self(latitude: 0, longitude: (speaker.longitude + 90).remainder(dividingBy: 360))
    }
    let half = acos(min(1, length / 2)), extent = sin(half)
    let zoom = max(1, min(scale, 1.01 / max(0.001, extent)))
    let offset = min(0.22 * half, max(0, asin(min(1, 1.01 / zoom)) - half))
    if extent > 1e-6 { p += (b - a) * (length * tan(offset) / (2 * extent)) }
    return Self(latitude: atan2(p.y, hypot(p.x, p.z)) / rad,
                longitude: atan2(p.x, p.z) / rad, zoom: zoom)
  }
}
