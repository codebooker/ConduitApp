# Conduit for macOS

Version 0.105.0 for Apple silicon. Clone the whole repository. The Mac-specific Java sources are in src. The build uses shared native code, Windows map data and the iOS app icon.

## Build locally

On an Apple silicon Mac with Xcode command-line tools, CMake, an edition 2024 Rust toolchain, Python 3 and Eclipse Temurin JDK 27, run `cargo fetch --locked --manifest-path rust/mobile/Cargo.toml` and then `bash macos/build.sh` from the repository root. Set JAVA_HOME to the self-contained JDK. The build checks for dependencies on local Homebrew libraries and packages FlatLaf without its optional native helpers. Set CONDUIT_MODEL to an existing ggml-tiny.en.bin or let the script download and verify it. The script verifies dependencies against windows/build.ps1, runs offline tests and places the app path in macos/build/current. Local builds default to ad hoc signing. To keep a consistent identity across builds, set CONDUIT_MAC_IDENTITY to your Apple Development certificate fingerprint or save the fingerprint alone in the ignored macos/build/local-signing-identity file. The local signer uses hardened runtime with JIT and microphone access. Distribution signing remains separate. The signed beta is available in the Mac downloads channel on Discord.

## Station settings

Use Settings → Station → Call sign & radio IDs. Leaving P25 blank copies the DMR ID on save. Existing separate IDs can be kept. DMR networks lists BrandMeister masters by country and ID, with Custom hostname for other servers. Edit the IAX Direct login without changing the selected network. Manage destinations in Favorites.

Caller compass looks up missing live caller grids through HamDB by default. Disable this in Caller compass if you do not want heard call signs sent there. Logbook lookup and extra directories remain a separate choice in Globe → Layers.

## Microphone check

During setup, hold Space and speak normally for five seconds. Release to set the gain across all modes using the saved EQ. Choose Next to skip. To experiment later, disconnect and open Settings → Audio tests → Offline audio test. Compare the same recording across modes before saving EQ or applying the recommended gain.

## First use

Open Conduit.app. Acknowledge the operator prompt yourself. Select Transfer from another device or Start fresh. For phone transfers disconnect any radio sessions, use the same private LAN, enter the same call sign and choose Receive from phone. On mobile select Send to Mac or Windows in Device sync. The Mac speaks the existing desktop protocol. Verify the six digits before approving and review the imported data. QRZ and WRL credentials are optional. For BrandMeister, include the hotspot password on the sender and verify the master on review. Existing logins stay in place. Other radio passwords stay on their original device.

The optional global PTT uses Control + Option with Space or a function key. Pair TID-MIC audio in System Settings and use Bluetooth PTT in Conduit for the separate button connection. Test offline before connecting to any radio network. Saved logbook and station credentials use a random Keychain key and AES-GCM. Rebuilt ad hoc apps can trigger a new Keychain permission prompt. Recordings and contacts are under ~/Library/Application Support/Conduit.
