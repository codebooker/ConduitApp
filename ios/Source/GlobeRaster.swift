import Foundation

// Longitude changes while the globe spins. Latitude, depth and longitude
// offsets depend only on the projection. Keep one bounded rotating view.
struct GlobeRaster {
  private struct Point {
    let z, latitude, offset: Double
  }
  private var points = [Point]()
  private var cachedScale = 0.0
  private var cachedLatitude = 0.0
  var cachedCount: Int { points.count }

  mutating func render(_ camera: GlobeCamera, _ n: Int, _ scale: Double, _ mask: [UInt8],
                       _ date: Date, rotating: Bool) -> [UInt32] {
    precondition((2...480).contains(n) && mask.count == 720 * 2880)
    let reuse = rotating && points.count == n * n && cachedScale == scale
      && cachedLatitude == camera.latitude
    if !reuse {
      points.removeAll(keepingCapacity: rotating)
      if rotating { points.reserveCapacity(n * n) }
      cachedScale = scale
      cachedLatitude = camera.latitude
    }
    let a = camera.latitude * GlobeCamera.rad
    let c = cos(a)
    let s = sin(a)
    let sun = GlobeCamera.sun(date)
    let light = camera.project(sun.0, sun.1)
    var pixels = [UInt32](repeating: 0, count: n * n)
    for j in 0..<n {
      let y = (Double(j) + 0.5 - Double(n) / 2) * scale
      for i in 0..<n {
        let x = (Double(i) + 0.5 - Double(n) / 2) * scale
        let index = j * n + i
        let point: Point
        if reuse {
          point = points[index]
        } else {
          let zz = 1 - x * x - y * y
          if zz < 0 {
            point = Point(z: -1, latitude: 0, offset: 0)
          } else {
            let z = sqrt(zz)
            point = Point(z: z,
              latitude: asin(max(-1, min(1, z * s - y * c))) / GlobeCamera.rad,
              offset: atan2(x, y * s + z * c) / GlobeCamera.rad)
          }
          if rotating { points.append(point) }
        }
        let z = point.z
        if z < 0 { continue }
        let lat = point.latitude
        let lon = (camera.longitude + point.offset).remainder(dividingBy: 360)
        let row = min(2879, max(0, Int((lat + 90) * 16)))
        let col = min(5759, max(0, Int((lon + 180) * 16)))
        let land = mask[row * 720 + (col >> 3)] & (1 << (col & 7)) != 0
        let dot = x * light.0 + y * light.1 + z * light.2
        let day = min(1, max(0, (dot + 0.11) * 5))
        let glow = pow(1 - z, 4)
        let lum = (0.35 + day * 0.65) * (0.75 + 0.25 * z)
        var r = (land ? 58.0 : 11.0) * lum + glow * 32
        var g = (land ? 163.0 : 69.0) * lum + glow * 110
        var b = (land ? 145.0 : 104.0) * lum + glow * 126
        let step = camera.zoom >= 11 ? 1.0 : 10.0
        let threshold = 0.32 * scale / GlobeCamera.rad
        if abs(lat.remainder(dividingBy: step)) < threshold
          || abs(lon.remainder(dividingBy: step * 2)) < threshold
        {
          r += 14
          g += 21
          b += 22
        }
        pixels[j * n + i] =
          0xff00_0000 | (UInt32(min(255, b)) << 16) | (UInt32(min(255, g)) << 8) | UInt32(r)
      }
    }
    return pixels
  }
}
