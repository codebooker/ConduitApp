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
