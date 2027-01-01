import Foundation

struct HelpTopic: Identifiable {
  let group: String, title: String, answer: String
  var id: String { title }
  private let heading: String, terms: String
  static func normalize(_ input: String) -> String {
    input.lowercased().replacing(/[-‐‑–—_]/, with: "").split(whereSeparator: {
      !$0.isLetter && !$0.isNumber
    }).joined(separator: " ")
  }
  init(_ section: String, _ text: String, _ body: String, _ aliases: String = "") {
    group = section
    title = text
    answer = body
    heading = Self.normalize(text)
    terms = Self.normalize(body + " " + aliases)
  }
  static func search(_ query: String) -> [HelpTopic] {
    let q = normalize(query)
    guard !q.isEmpty else { return topics }
    let words = q.split(separator: " ").map(String.init)
    return topics.enumerated().compactMap { i, t -> (Int, Int, HelpTopic)? in
      var score = t.heading == q ? 100 : t.heading.contains(q) ? 20 : 0
      for word in words {
        if t.heading.contains(word) { score += 8 } else if !t.terms.contains(word) { return nil }
      }
      return (score, i, t)
    }.sorted { $0.0 == $1.0 ? $0.1 < $1.1 : $0.0 > $1.0 }.map { $0.2 }
  }
  static let topics: [HelpTopic] = [
    .init(
      "Getting started", "Set up your station",
      "Open Settings → Station → Call sign & radio IDs. Save your amateur call sign, then enter the IDs for the networks you use. You can return here later to add another ID. Disconnect before changing station details.",
      "callsign setup license"),
    .init(
      "Getting started", "Set up your other device",
      "Put both devices on the same Wi-Fi. Open Settings → Tools → Device sync. Choose Send to another device on the original device and unlock it. Choose Receive from another device on the new device and scan the QR code. Compare the numbers before approving. Review logins and automatic uploads before finishing. Existing logins stay in place.",
      "migration qr copy"),
    .init(
      "Getting started", "Listen without transmitting",
      "Keep Listen only on under Settings → Radio → Push to talk. Choose a destination and tap Connect. To talk, confirm you’re authorized for the network and turn off Listen only. Linked repeaters may put your voice on the air.",
      "ptt locked disabled"),
    .init(
      "Getting started", "Direct Tune",
      "Tap the dial beside Help on Home. Enter the destination, check the network and tap Select while offline or Switch while connected. For Parrot, open Browse BrandMeister talkgroups or enter 9990. For example, enter 3100 for BrandMeister DMR or 10200 for P25. Your favorites stay unchanged.",
      "go to talkgroup"),
    .init(
      "Getting started", "Favorites and switching",
      "Tap the current destination on Home to choose a favorite. The arrows step through your saved list. Choose Favorites → Edit → Add favorite. Tap a row in Edit to change it, or swipe left to remove it. Undo restores a removal before you leave Favorites. Check the network name before talking because different networks can share a number."
    ),
    .init(
      "Getting started", "Get help on Discord",
      "Open Settings → Support → Join Conduit Discord. Include your phone model, the Conduit version shown under Support, the network and what went wrong. Keep passwords, API keys and setup QR codes private.",
      "community report bug"),
    .init(
      "Getting started", "Test your microphone offline",
      "Open Settings → Tools → Audio tests → Offline voice test to record once and compare every mode, including both M17 rates. Hold the test button, say a short phrase, release and tap a mode to hear it. The test stops after 30 seconds. No voice goes to the network.",
      "audio playback"),
    .init(
      "Networks", "BrandMeister DMR",
      "Go to Settings → Station → DMR networks → BrandMeister DMR. Enter your seven-digit DMR ID, choose a nearby master by country and number, then enter your hotspot security password. Choose Custom hostname for an unlisted master. Use the hotspot password for your ID, which can differ from your website login. If authentication times out, check connectivity and retry before changing the password.",
      "bm 3102"),
    .init(
      "Networks", "TGIF, FreeDMR, System X and ADN",
      "Save your DMR ID first. Under Settings → Station → DMR networks, select the network and enter its server and login details. In Direct Tune choose that same network before entering a talkgroup.",
      "homebrew"),
    .init(
      "Networks", "BrandMeister Direct",
      "Select BrandMeister Direct in Direct Tune and enter the other operator’s seven-digit DMR ID. For a group conversation choose BrandMeister DMR instead.",
      "private call"),
    .init(
      "Networks", "D-STAR reflectors",
      "In Direct Tune, choose D-STAR and enter 001C for REF001 Charlie. To listen on an XRF reflector, enter the full destination, such as XRF001 C. XRF is receive only. Check the module if the connection is quiet. Your BrandMeister password is optional for D-STAR.",
      "dstar xrf"),
    .init(
      "Networks", "P25 talkgroups",
      "Use your seven-digit DMR ID in Station setup. Choose P25 in Direct Tune and enter the talkgroup, for example 10200. A quiet reflector can still be connected. P25 noise reduction is on by default. Tap its label on Home to hear a live call without the filter before giving an audio report. You can also change it in Sound. It leaves recordings and transmitted audio unchanged.",
      "project 25"),
    .init(
      "Networks", "NXDN reflectors",
      "Enter a talkgroup such as 31313. Conduit checks the Pi-Star list when connecting. You can listen without an NXDN ID. To talk, save the separate NXDN ID assigned to your call sign in Station setup. The tone means your mic is ready. It cannot guarantee the channel is clear. If Conduit detects another station while you talk, it stops sending. Release and press again in a gap."
    ),
    .init(
      "Networks", "System Fusion · YSF",
      "Choose System Fusion in Direct Tune and enter a classic YSF reflector number. Conduit uses DN voice and looks up the reflector when you connect.",
      "c4fm"),
    .init(
      "Networks", "M17 reflectors",
      "Use your call sign. Browse reflectors in Direct Tune and check the module letter. If voices sound too heavy, try Settings → Radio → Sound → Lighter M17 voices.",
      "codec2"),
    .init(
      "Networks", "EchoLink",
      "Set up EchoLink under Settings → Station. Try the EchoLink test server first. If Direct works on Wi-Fi but fails on mobile data, try Automatic or a trusted proxy. EchoLink voice and password travel unencrypted.",
      "cellular login"),
    .init(
      "Networks", "AllStarLink · Web Transceiver",
      "Choose AllStarLink AppAuth under Settings → Station and use your portal login. Select WT in Direct Tune. A node can refuse Web Transceiver access even when your login works elsewhere.",
      "wt iax refusal"),
    .init(
      "Networks", "AllStarLink · Node Mode",
      "Enter your own registered node under Settings → Station → AllStarLink Node. In Direct Tune choose Node and enter the number you want to reach. Use WT for a portal login."
    ),
    .init(
      "Networks", "IAX Direct",
      "Tune to the node and tap Connect. Enter the login supplied by that node’s operator. Use a server name, IPv4 address or IPv6 address and enter the UDP port separately. For a node on your Wi-Fi, allow Local Network access for Conduit in Settings. To save or edit a login without tuning, open Settings → Station → IAX Direct and enter the node number.",
      "iax2"),
    .init(
      "Audio and controls", "Echo tests and Parrot",
      "Under Settings → Tools → Audio tests, choose BrandMeister private Parrot 9990, M17 Parrot, EchoLink test server or YSF 22022. Connect and give a short test. BrandMeister and M17 tests stop after ten seconds. Other users may hear YSF tests. In Offline voice test, record once and tap a mode. Tap Filtered to hear the same phrase at that mode’s transmit gain before encoding. Tap Original to hear the microphone recording. Last PTT timing shows how long your phone took to capture audio and hand the first packet to the network code. It excludes network travel time.",
      "echotest"),
    .init(
      "Audio and controls", "Radio meter and gaps",
      "The RX meter measures incoming peaks before leveling and speaker volume. Tap Underruns for a Receive snapshot. DMR server ping shows the latest heartbeat round trip in milliseconds. It excludes audio buffering. Compare Average RX with After leveling to see how playback changed. Both use the same audible samples before speaker volume and exclude quiet pauses and gap fills. Packet loss estimates gaps filled after reordering. Underruns estimate how often audio reached the playback queue over 5 ms late. On P25, ≈ includes estimated pauses when the same caller returns. Delays can resemble loss. A zero reading can still include poor audio upstream.",
      "packet loss clipping dbfs"),
    .init(
      "Audio and controls", "Talk permit tone",
      "In Settings → Radio → Sound, open Audio device to select Built-in speaker & mic or Headset only, then open Talk permit tone. Choose Regular for a short beep, Motorola style for four notes, or None for silent PTT. Hold the button through the tone before speaking. Try it with Offline voice test. The tone signals local readiness and cannot guarantee a clear channel.",
      "chirp beep push to talk"),
    .init(
      "Audio and controls", "Volume and transmit gain",
      "Under Settings → Radio → Sound, turn on Level incoming voices to balance speakers. Choose Auto or use Target peak to set the playback ceiling in dBFS. The RX meter shows the original level. If other people say you’re loud, lower Transmit gain for that mode. The default is −12 dB. After a voice test, see Settings → Tools → Audio tests → Last voice peaks. Aim for −15 dBFS or lower before encoding. If your speech sounds muffled, compare a test with Reduce mic noise off.",
      "quiet microphone"),
    .init(
      "Audio and controls", "Headset or built-in speaker",
      "Select your headset in Control Center, then choose Headset only in Sound → Audio device. Talking requires a headset mic. Audio pauses if the headset disconnects. Enable Resume when headset returns to use the same headset again.",
      "bluetooth routing earphones"),
    .init(
      "Audio and controls", "Pair a TID-MIC or AINA button",
      "Open Settings → Radio → Push to talk → Bluetooth PTT. Wake the button, tap Find nearby buttons and select yours. After the TID-MIC connects, tap and release once to enable the button. You can do this while locked if Home already prepared the mic. Choose Headset only in Sound and turn off Listen only. On Home, wait for Ready for locked PTT before locking or switching apps. A normal call allows 180 seconds per press. You can open menus during a TID-MIC transmission. With locked PTT ready, you can lock or unlock while talking, even in a menu. Release to listen, then return to Home before pressing again. If PTT stops responding, choose Reconnect button in Bluetooth PTT and tap and release once. The handset beep alone cannot confirm a clear channel. If a car takes over, return to Home while parked and select TID-MIC in Control Center. To save battery, turn off Keep mic ready while locked in Bluetooth PTT.",
      "pairing accessory ble tidradio"),
    .init(
      "Audio and controls", "Skip or mute a caller",
      "Tap Skip to silence the current transmission. Tap Mute to silence incoming audio until you unmute. Both keep the connection open. If you enabled recording, muted and skipped calls can still be saved."
    ),
    .init(
      "Audio and controls", "PTT buttons",
      "Open Settings → Radio → Push to talk. Use Bluetooth PTT for TID-MIC or AINA, or Keyboard PTT → Identify my PTT key for an accessory that sends a keyboard function key. Under On-screen PTT, Auto brings the talk button back when the last physical button disconnects. Choose Always show to keep it visible or Hide for physical controls only. Test offline first.",
      "external keyboard"),
    .init(
      "Audio and controls", "Time & temperature",
      "Open Settings → Radio → Push to talk → Time & temperature. Turn on Local time to see your clock above the TX meter while talking. Local temperature uses approximate location while Conduit is open. Choose Fahrenheit or Celsius and check the preview here before transmitting.",
      "weather clock degrees local temperature"),
    .init(
      "Audio and controls", "Transmit timer",
      "Hold PTT while speaking and release to listen. The one-minute reminder gives you time to wrap up. Live calls have a three-minute safety stop. Leaving the app releases PTT.",
      "countdown"),
    .init(
      "Audio and controls", "Lock Screen and interruptions",
      "Turn on Live Activity in Settings → Radio → Live Activity. It shows the caller during speech and the destination between calls. If audio stays paused after a phone call, return to Home and tap Resume audio. Press PTT again to talk.",
      "background dynamic island"),
    .init(
      "Callers and maps", "Caller names and RadioID",
      "Caller lookups start on. Change them in Settings → Radio → RadioID lookup. D-STAR, System Fusion and M17 send call signs for exact matches. DMR and P25 send seven-digit IDs to RadioID.net. NXDN uses a separate downloaded roster. Unresolved callers keep their ID.",
      "callsign number"),
    .init(
      "Callers and maps", "Preferred names",
      "Open Settings → Station → Preferred names and save a nickname against a call sign. Conduit uses it in place of the directory first name, including on identified recordings.",
      "alias contact"),
    .init(
      "Callers and maps", "Caller compass",
      "In Settings → Radio → Caller compass, enable the compass and set My grid manually or use GPS once. Saved grids take priority. HamDB lookup is on by default for missing grids. Numeric callers also need a call sign. Choose Compass or Globe. Turn on Every transmission to show each call. Otherwise each station appears once per connection. Globe needs only the caller’s grid.",
      "maidenhead location"),
    .init(
      "Callers and maps", "Contact globe",
      "Open Logbook → Globe → Stations to find missing locations. Add the station grid to its contact or enable the globe’s HamDB lookup. If HamDB has no grid, you can enable RadioID city lookup separately. City pins show approximate city centers. Six-character grids narrow the location. Directory estimates may still differ from the operating site.",
      "map pins"),
    .init(
      "Logbook and recordings", "Save a contact",
      "Tap Log on Home. Check the call sign and band before saving. Logbook filters by UTC date, call sign, preferred name, destination or status. Choose All, Saved or Drafts. Turn on reply suggestions in Log options if desired. Drafts stay on this phone until you save them. Export includes all saved contacts.",
      "qso log caller"),
    .init(
      "Logbook and recordings", "Record and replay calls",
      "Enable Record incoming calls in Settings → Logbook → Recording & transcripts where permitted. Muted and skipped calls are included. On digital radio calls, Conduit smooths brief gaps in new recordings. Missing words can’t be recovered. Long calls split at three minutes. Open Logbook → Recordings to play, stop or delete a clip.",
      "storage audio"),
    .init(
      "Logbook and recordings", "Call signs on recordings",
      "Conduit uses known callers first. Turn on Look up recorded callers in the recordings list to check unfamiliar IDs, including older clips. An ID remains when no match is available. Only directory requests leave the phone.",
      "callsign number dmr"),
    .init(
      "Logbook and recordings", "Whisper transcripts",
      "In Recording & transcripts, download Whisper English once. Turn on Transcribe new recordings or tap Transcribe on an existing clip. Processing runs on this device. Check call signs against the audio.",
      "speech to text"),
    .init(
      "Logbook and recordings", "Monitor your own P25 radio",
      "Disconnect, enable Listen only, then turn on Hear my other P25 radio in Recording & transcripts. Connect and mute live playback to prevent feedback. With recording on you can listen afterward.",
      "echo"),
    .init(
      "Logbook and recordings", "QRZ subscription and API key",
      "Under Settings → Logbook → QRZ Logbook, enter the Logbook API key and check access. A 403 can mean the subscription lacks API access or the key belongs to another logbook. Check both before retrying.",
      "forbidden login"),
    .init(
      "Logbook and recordings", "QRZ automatic uploads",
      "Tap Log on Home to save the caller immediately. Tap a name in Recently Heard to review the band or save a draft. Enable Send on Log caller to queue new saves for QRZ. QRZ needs a band. For internet contacts the default 70 cm is a placeholder. If a reply was lost, check QRZ for the contact before trying again.",
      "duplicate log band"),
    .init(
      "Logbook and recordings", "DigiQSL cards",
      "In Settings → Logbook → DigiQSL, paste your personal token or scan a private code from Conduit on desktop. Enable logging, then optionally enable automatic cards. Log on Home sends the contact to each enabled service. Open the saved contact to request a card manually or refresh a queued card. DigiQSL uses its address on file for the recipient. Never share your token or QR code.",
      "automatic qsl token"),
    .init(
      "Logbook and recordings", "World Radio League sync",
      "Open World Radio League Logbook, check your live API key, choose a book and enable Automatic sync. Conduit reads before sending new contacts and imports matching Conduit entries. Use Sync now to check on demand. Internet entries use 70 cm and 440 MHz placeholders.",
      "wrl upload"),
    .init(
      "Logbook and recordings", "Export a spreadsheet",
      "Tap Export logbook in Settings → Logbook and save the CSV to Files. It includes all logged contacts, even when search hides some. Audio, transcripts and account keys are excluded.",
      "csv excel"),
  ]
}
#if os(iOS)
  import SwiftUI
  struct HelpGuide: View {
    @FocusState private var typing: Bool
    @State private var query = ""
    @State private var expanded: String?
    var body: some View {
      let results = HelpTopic.search(query)
      Section {
        HStack {
          Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
          TextField("Search Help", text: $query).focused($typing).textInputAutocapitalization(
            .never
          ).submitLabel(
            .search)
          if !query.isEmpty {
            Button {
              query = ""
            } label: {
              Image(systemName: "xmark.circle.fill")
            }.buttonStyle(.borderless).accessibilityLabel("Clear search")
          }
        }
      }.listRowBackground(card).onChange(of: query) { _, _ in expanded = nil }
      if results.isEmpty {
        ContentUnavailableView(
          "No matching topics", systemImage: "magnifyingglass",
          description: Text("Try DMR, recording or QRZ."))
      } else if HelpTopic.normalize(query).isEmpty {
        ForEach(
          results.map(\.group).reduce(into: [String]()) { if $0.last != $1 { $0.append($1) } },
          id: \.self
        ) { group in
          Section(group) { rows(results.filter { $0.group == group }) }
        }
      } else {
        Section("\(results.count) matching topics") { rows(results) }
      }
    }
    func rows(_ topics: [HelpTopic]) -> some View {
      ForEach(topics) { topic in
        let open = expanded == topic.id
        VStack(alignment: .leading, spacing: 0) {
          Button {
            typing = false
            withAnimation(.easeInOut(duration: 0.16)) { expanded = open ? nil : topic.id }
          } label: {
            HStack(spacing: 12) {
              Image(systemName: open ? "minus" : "plus").font(.subheadline.bold()).frame(width: 18)
                .foregroundStyle(mint).accessibilityHidden(true)
              Text(topic.title).font(.body.weight(.medium)).foregroundStyle(.primary)
                .multilineTextAlignment(.leading)
              Spacer(minLength: 0)
            }.frame(minHeight: 46).contentShape(Rectangle())
          }.buttonStyle(.plain).accessibilityValue(open ? "Expanded" : "Collapsed")
          if open {
            Text(topic.answer).font(.callout).fixedSize(horizontal: false, vertical: true)
              .textSelection(.enabled).padding(.bottom, 14).padding(.leading, 30)
          }
        }.listRowInsets(EdgeInsets(top: 0, leading: 14, bottom: 0, trailing: 14)).listRowBackground(
          card)
      }
    }
  }
#endif
