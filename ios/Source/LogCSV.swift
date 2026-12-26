import Foundation

enum LogCSV {
  static func field(_ text: String) -> String {
    // Protect spreadsheets even when imported labels begin with whitespace.
    let first = text.unicodeScalars.first {
      !$0.properties.isWhitespace && $0.value > 31 && $0.properties.generalCategory != .format
    }
    let guardPrefix = first.map { "=+-@".unicodeScalars.contains($0) } == true ? "'" : ""
    return "\"" + guardPrefix + text.replacingOccurrences(of: "\"", with: "\"\"") + "\""
  }

  static func mode(_ destination: String) -> String {
    let text = destination.uppercased()
    for (prefix, submode) in [
      ("REF", "DSTAR"), ("XRF", "DSTAR"), ("DCS", "DSTAR"), ("M17", "M17"), ("YSF ", "C4FM"),
      ("EL ", "EchoLink"), ("ECHOLINK ", "EchoLink"), ("ASL ", "AllStarLink"),
      ("NODE ", "AllStarLink"),
      ("IAX ", "IAX"), ("NXDN ", "NXDN"), ("P25 ", "P25"),
    ] where text.hasPrefix(prefix) { return submode }
    return [
      "TG ", "PRIVATE ", "DMR ", "PC ", "DIRECT ", "TGIF ", "FREEDMR ", "SYSTEM X ", "ADN ",
      "BRANDMEISTER ",
    ].contains(where: { text.hasPrefix($0) }) ? "DMR" : ""
  }

  static func encode(_ contacts: [Contact]) -> Data {
    let clock = DateFormatter()
    clock.locale = Locale(identifier: "en_US_POSIX")
    clock.calendar = Calendar(identifier: .gregorian)
    clock.timeZone = TimeZone(secondsFromGMT: 0)
    clock.dateFormat = "yyyy-MM-dd HH:mm:ss"
    var csv =
      "Date UTC,Time UTC,Station,Contact,Mode,Submode,Destination,Band,Source,QRZ upload\r\n"
    for row in contacts {
      let stamp = clock.string(from: row.when)
      let fields = [
        String(stamp.prefix(10)), String(stamp.suffix(8)), row.stationCall ?? "", row.call,
        "DIGITALVOICE", mode(row.destination), row.destination, row.band ?? "", row.source ?? "",
        row.qrzStatus ?? "",
      ]
      csv += fields.map(field).joined(separator: ",") + "\r\n"
    }
    return Data(csv.utf8)
  }
}
