import SwiftUI

// Measure inside the navigation safe area, below the radio header. Changing
// layout keeps the same session, PTT gesture and navigation stack alive.
struct RadioSpace {
  let maximumWidth: CGFloat
  let leftWidth: CGFloat?
  let topHeight: CGFloat?
  let gap: CGFloat
  let separateActivity: Bool
  var sideBySide: Bool { leftWidth != nil }

  #if targetEnvironment(simulator)
    static let fixture: CGSize? = {
      let args = CommandLine.arguments
      guard let i = args.firstIndex(of: "-radioWindow"), i + 2 < args.count,
        let w = Int(args[i + 1]), let h = Int(args[i + 2]), w > 0, h > 0 else { return nil }
      return CGSize(width: w, height: h)
    }()
  #endif

  init(_ proxy: GeometryProxy, singleColumn: Bool = false) {
    var fold: CGRect?
    if #available(iOS 27.1, *) {
      fold = proxy.reservedRegions(kind: .division).first?.frame
    }
    #if targetEnvironment(simulator)
      if CommandLine.arguments.contains("-verticalDivision") {
        fold = CGRect(x: proxy.size.width / 2 - 20, y: 0, width: 40, height: proxy.size.height)
      } else if CommandLine.arguments.contains("-horizontalDivision") {
        fold = CGRect(x: 0, y: proxy.size.height / 2 - 20, width: proxy.size.width, height: 40)
      }
    #endif
    self.init(size: proxy.size, fold: fold, singleColumn: singleColumn)
  }

  init(size: CGSize, fold: CGRect?, singleColumn: Bool = false) {
    let width = size.width
    let short = size.height < 340
    maximumWidth = fold == nil ? min(width, 1100) : width
    if let fold, fold.height > fold.width, fold.minX >= 306, width - fold.maxX >= 306 {
      leftWidth = fold.minX - 24
      topHeight = nil
      gap = fold.width + 16
    } else if let fold, fold.width > fold.height, fold.minY > 140, size.height - fold.maxY > 250 {
      leftWidth = nil
      topHeight = fold.minY - 8
      gap = fold.height + 16
    } else if !singleColumn, width >= (short ? 520 : 720), fold == nil {
      gap = short ? 12 : 20
      leftWidth = floor((maximumWidth - 32 - gap) / 2)
      topHeight = nil
    } else {
      gap = 6
      leftWidth = nil
      topHeight = nil
    }
    separateActivity = topHeight != nil || (leftWidth != nil && !short)
  }
}
