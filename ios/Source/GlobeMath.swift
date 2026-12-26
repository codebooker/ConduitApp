import Foundation

struct GlobeCamera: Equatable {
  var latitude: Double = 23
  var longitude: Double = -45
  var zoom: Double = 1
  static let rad = Double.pi / 180
  struct Anchor {
    let initial, latitude, longitude, side: Double
    init(_ camera: GlobeCamera, x: Double, y: Double) {
      initial = camera.latitude * rad
      let len = max(1, hypot(x, y))
      let x = x / len
      let y = y / len
      let z = sqrt(max(0, 1 - x * x - y * y))
      let f = z * cos(initial) + y * sin(initial)
      side = f < 0 ? -1 : 1
      latitude = atan2(z * sin(initial) - y * cos(initial), hypot(x, f))
      longitude = camera.longitude * rad + atan2(x, f)
    }
    func move(_ camera: inout GlobeCamera, x: Double, y: Double) {
      let len = max(1, hypot(x, y))
      let r = cos(latitude)
      guard r > 1e-7 else { return }
      let x = max(-r, min(r, x / len))
      let y = y / len
      let z = sqrt(max(0, 1 - x * x - y * y))
      let forward = side * sqrt(max(0, r * r - x * x))
      let tilt = atan2(y, z) + atan2(sin(latitude), forward)
      camera.latitude = max(
        -90, min(90, (initial + (tilt - initial).remainder(dividingBy: 2 * .pi)) / rad))
      camera.longitude = ((longitude - atan2(x, forward)) / rad).remainder(dividingBy: 360)
    }
  }
  // The globe occupies 93% of its square viewport. Exclude the back
  // hemisphere and points outside the cropped view when zoomed in.
  func visible(_ lat: Double, _ lon: Double) -> Bool {
    let (x, y, z) = project(lat, lon)
    return z > 0 && max(abs(x), abs(y)) * 0.93 * zoom <= 1
  }
  func project(_ lat: Double, _ lon: Double) -> (Double, Double, Double) {
    let a = latitude * Self.rad
    let b = lat * Self.rad
    let c = (lon - longitude) * Self.rad
    let f = cos(b) * cos(c)
    return (cos(b) * sin(c), f * sin(a) - sin(b) * cos(a), f * cos(a) + sin(b) * sin(a))
  }

  // Same UTC solar approximation as Android GlobeModel.
  static func sun(_ date: Date) -> (Double, Double) {
    var cal = Calendar(identifier: .gregorian)
    cal.timeZone = TimeZone(secondsFromGMT: 0)!
    let minutes = date.timeIntervalSince(cal.startOfDay(for: date)) / 60
    let day = Double(cal.ordinality(of: .day, in: .year, for: date) ?? 1)
    let year = Double(cal.range(of: .day, in: .year, for: date)?.count ?? 365)
    let a = 2 * Double.pi * (day - 1 + minutes / 1440 - 0.5) / year
    let correction =
      229.18
      * (0.000075 + 0.001868 * cos(a) - 0.032077 * sin(a) - 0.014615 * cos(2 * a) - 0.040849
        * sin(2 * a))
    let dec =
      0.006918 - 0.399912 * cos(a) + 0.070257 * sin(a) - 0.006758 * cos(2 * a) + 0.000907
      * sin(2 * a) - 0.002697 * cos(3 * a) + 0.00148 * sin(3 * a)
    return (dec / rad, 180 - (minutes + correction) / 4)
  }
}

// Android earth.dat stores pairs of signed, big-endian hundredths of a degree.
struct GlobeLand {
  struct Point {
    let x, y, z: Double
  }
  let points: [Point]
  init(_ data: Data) {
    guard data.count.isMultiple(of: 4), data.count <= 200_000 else { points = []; return }
    let bytes = Array(data)
    func angle(_ i: Int) -> Double {
      Double(Int16(bitPattern: UInt16(bytes[i]) << 8 | UInt16(bytes[i+1]))) * GlobeCamera.rad / 100
    }
    points = stride(from: 0, to: bytes.count, by: 4).map { i in
      let a = angle(i), b = angle(i+2)
      return Point(x: cos(a)*sin(b), y: sin(a), z: cos(a)*cos(b))
    }
  }

  func dots(camera: GlobeCamera, coast: [UInt8], side: Double, radius: Double) -> [CGPoint] {
    var result = [CGPoint]()
    let a = camera.latitude * GlobeCamera.rad, b = camera.longitude * GlobeCamera.rad
    let c = cos(a), s = sin(a), left = cos(b), right = sin(b)
    let mid = side / 2
    if camera.zoom < 2 || coast.count != 720 * 2880 {
      result.reserveCapacity(points.count / 2)
      for point in points {
        let forward = point.z * left + point.x * right
        guard forward * c + point.y * s > 0 else { continue }
        let x = mid + radius * (point.x * left - point.z * right)
        let y = mid + radius * (forward * s - point.y * c)
        result.append(CGPoint(x: x, y: y))
      }
    } else {
      // At close range sample the full coastline mask at the Android dot pitch.
      let pitch = max(3.6, side / 180)
      for y in stride(from: pitch / 2, to: side, by: pitch) {
        let v = (y - mid) / radius
        for x in stride(from: pitch / 2, to: side, by: pitch) {
          let u = (x - mid) / radius, depth = 1 - u*u - v*v
          if depth < 0 { continue }
          let z = sqrt(depth)
          let lat = asin(max(-1, min(1, z*s - v*c))) / GlobeCamera.rad
          let lon = (camera.longitude + atan2(u, v*s + z*c) / GlobeCamera.rad).remainder(dividingBy: 360)
          let row = min(2879, max(0, Int((lat + 90) * 16)))
          let col = min(5759, max(0, Int((lon + 180) * 16)))
          if coast[row * 720 + col / 8] & (1 << (col % 8)) != 0 {
            result.append(CGPoint(x: x, y: y))
          }
        }
      }
    }
    return result
  }
}
