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
    "Call sign & radio IDs": "callsign station identity operator dmr id p25 id nxdn id radioid",
    "Preferred names": "nickname contacts aliases",
    "DMR networks": "master server country region brandmeister brand meister bm tgif freedmr free dmr system x adn password hotspot security login",
    "AllStarLink Node": "asl registered node login password",
    "AllStarLink AppAuth": "asl web transceiver wt login password",
    "EchoLink": "login password proxy",
    "IAX Direct": "iax2 node login password",
    "RadioID lookup": "directory callsign caller names dmr p25 d star dstar ysf system fusion m17 first names",
    "NXDN lookup": "nxdn pi star local directory",
    "Radio meter": "audio level rx stats packet loss gaps underruns dbfs ping latency dmr server rtt",
    "Caller compass": "hamdb ham db caller globe gps location map grid locator bearing distance direction every transmission",
    "Sound": "audio equalizer eq calibration microphone usb mic gain speaker headset headphones bluetooth volume automatic leveling level incoming voices target peak dbfs too quiet playback p25 noise reduction audio report lighter m17 reduce mic noise transmit gain boost talk permit tone beep chirp",
    "Push to talk": "ptt receive only listen only rx lock transmit limit timer local time temperature weather clock fahrenheit celsius device buttons keyboard on screen bluetooth ble tid mic tidmic aina",
    "Live Activity": "radio notifications alerts background lock screen live activity watch dynamic island",
    "Recording & transcripts": "recordings transcription whisper audio files",
    "QRZ Logbook": "key upload automatic log caller band",
    "DigiQSL": "qsl card token qr automatic send",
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
    "Station": ["Call sign & radio IDs", "Preferred names", "DMR networks", "AllStarLink Node", "AllStarLink AppAuth", "EchoLink", "IAX Direct"],
    "Radio": ["RadioID lookup", "NXDN lookup", "Radio meter", "Caller compass", "Sound", "Push to talk", "Live Activity"],
    "Logbook": ["Recording & transcripts", "QRZ Logbook", "World Radio League Logbook", "DigiQSL", "Export logbook"],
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
