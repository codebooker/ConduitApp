import SwiftUI
import WidgetKit

struct GlobePublisher: View {
  @ObservedObject var book: Library
  let owner: String
  let home: String
  @AppStorage private var cities: Data
  @AppStorage private var estimates: Data
  init(book: Library, owner: String, home: String) {
    self.book = book
    self.owner = owner.uppercased()
    self.home = home
    _cities = AppStorage(wrappedValue: Data(), "globe." + self.owner + ".cities")
    _estimates = AppStorage(wrappedValue: Data(), "globe." + self.owner + ".estimates")
  }
  private static let worker = DispatchQueue(label: "Globe snapshot", qos: .utility)
  private func publish() {
    let grids = book.grids, logs = book.logs, data = estimates, hints = cities, call = owner, code = home
    Self.worker.async {
      var view: GlobeSnapshot?
      if !call.isEmpty, let center = Maidenhead(code) {
        let cache = (try? JSONDecoder().decode([String: String].self, from: data)) ?? [:]
        let cities = (try? JSONDecoder().decode([String:String].self, from: hints)) ?? [:]
        var result = GlobeSnapshot(latitude: center.latitude, longitude: center.longitude)
        var seen = Set<String>(), dots = Set<UInt16>()
        let camera = result.camera
        for log in logs where log.stationCall?.uppercased() == call {
          guard let id = PreferredName.key(log.call), id != call, seen.insert(id).inserted,
                let grid = (grids[id] ?? cache[id] ?? cities[id]).flatMap(Maidenhead.init) else { continue }
          result.mapped += 1
          let (x, y, z) = camera.project(grid.latitude, grid.longitude)
          if z > 0 {
            dots.insert(UInt16(clamping: Int((x + 1) * 127.5)) | (UInt16(clamping: Int((y + 1) * 127.5)) << 8))
          }
        }
        result.dots = dots.sorted()
        view = result
      }
      if GlobeSnapshot.store(view) { WidgetCenter.shared.reloadTimelines(ofKind: GlobeSnapshot.kind) }
    }
  }
  var body: some View {
    Color.clear.onAppear { publish() }
      .onChange(of: owner) { publish() }.onChange(of: home) { publish() }
      .onChange(of: cities) { publish() }
      .onChange(of: estimates) { publish() }
      .onReceive(book.$logs.dropFirst()) { _ in DispatchQueue.main.async { publish() } }
      .onReceive(book.$grids.dropFirst()) { _ in DispatchQueue.main.async { publish() } }
  }
}
