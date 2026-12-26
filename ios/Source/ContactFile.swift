import SwiftUI
import UniformTypeIdentifiers

struct ContactFile: FileDocument {
  static var readableContentTypes: [UTType] { [.commaSeparatedText] }
  let rows: [Contact]
  init(_ rows: [Contact]) { self.rows = rows }
  init(configuration: ReadConfiguration) throws { throw CocoaError(.fileReadUnsupportedScheme) }
  func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
    FileWrapper(regularFileWithContents: LogCSV.encode(rows))
  }
}
