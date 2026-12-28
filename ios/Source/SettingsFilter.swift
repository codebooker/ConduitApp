import Foundation

// Index labels and task names only. Never include station data, keys or saved logins.
struct SettingsFilter {
  private let terms: [String]
  private static func words(_ text: String) -> [String] {
    text.lowercased().split { !$0.isLetter && !$0.isNumber }.map(String.init)
  }
  init(_ text: String) { terms = Self.words(text) }
  private static let aliases = [
    "Interface size": "bigger text font zoom scale accessibility large",
    "Call sign": "callsign station identity operator",
    "Favorites": "saved channels destinations favourites",
    "Preferred names": "nickname contacts aliases",
    "DMR networks": "brandmeister brand meister bm tgif freedmr free dmr system x adn password hotspot security login",
    "AllStarLink Node": "asl registered node login password",
    "AllStarLink AppAuth": "asl web transceiver wt login password",
    "EchoLink": "login password proxy",
    "IAX Direct": "iax2 node login password",
    "DMR & P25 radio ID": "dmr id p25 id radioid",
    "NXDN radio ID": "nxdn id",
    "RadioID lookup": "directory callsign caller names dmr nxdn p25 pi star d star ysf fusion m17 first names",
    "Radio meter": "audio level rx stats packet loss gaps underruns dbfs ping latency dmr server rtt",
    "Caller compass": "caller globe gps location map grid locator bearing distance direction every transmission",
    "Sound": "audio equalizer eq calibration microphone usb mic gain speaker headset headphones bluetooth volume automatic leveling level incoming voices too quiet playback lighter m17 reduce mic noise transmit gain boost talk permit tone beep chirp",
    "Push to talk": "ptt receive only listen only rx lock transmit limit timer device buttons keyboard on screen bluetooth ble tid mic tidmic aina",
    "Radio notifications": "alerts background lock screen live activity watch dynamic island",
    "Recording & transcripts": "recordings transcription whisper audio files",
    "QRZ Logbook": "key upload automatic log caller band",
    "World Radio League Logbook": "wrl key upload automatic sync qr",
    "Export logbook": "csv spreadsheet",
    "Guided setup": "start fresh wizard",
    "Device sync": "transfer migrate copy phone qr code",
    "Audio tests": "radio check offline voice test parrot echo playback",
    "Help": "troubleshooting support",
    "Join Conduit Discord": "community support bugs",
    "Third-party notices": "licenses licences copyright attribution open source",
    "Conduit": "version build",
  ]
  static let sections = [
    "Station": ["Call sign", "Favorites", "Preferred names", "DMR networks", "AllStarLink Node", "AllStarLink AppAuth", "EchoLink", "IAX Direct", "DMR & P25 radio ID", "NXDN radio ID"],
    "Radio": ["RadioID lookup", "Radio meter", "Caller compass", "Sound", "Push to talk", "Radio notifications"],
    "Logbook": ["Recording & transcripts", "QRZ Logbook", "World Radio League Logbook", "Export logbook"],
    "Tools": ["Interface size", "Guided setup", "Device sync", "Audio tests"],
    "Support": ["Help", "Join Conduit Discord", "App privacy", "Third-party notices", "Conduit"],
  ]
  func matches(_ label: String) -> Bool {
    if terms.isEmpty { return true }
    let text = Self.words(label + " " + (Self.aliases[label] ?? "")).joined(separator: " ")
    return terms.allSatisfy { text.contains($0) }
  }
  func includes(_ section: String) -> Bool {
    Self.sections[section]?.contains(where: matches) == true
  }
  var empty: Bool { !Self.sections.keys.contains(where: includes) }
}
