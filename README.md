# Conduit Radio

Conduit connects amateur radio operators to digital voice networks over Wi-Fi or cellular data. This repository contains the mobile and desktop apps and the Rust voice codec they share.

**Looking for the beta?** Join the [Conduit Discord](https://discord.gg/qA8uEFPEtJ), open **#beta-access** and select **Request beta access**. The Beta Tester role unlocks the platform channels.

- **Android 10+ (ARM64)** — Install the APK from [#android-beta-downloads](https://discord.com/channels/1582193610764320915/1586229600457859173).
- **iPhone and iPad (iOS or iPadOS 17+)** — Install Apple’s TestFlight app, then open the invitation in [#ios-beta-downloads](https://discord.com/channels/1582193610764320915/1586942035930251425) on your device. Tap **Accept**, then **Install**. Places are limited.
- **Mac (Apple silicon, macOS 14+)** — Download the DMG from [#macos-beta-downloads](https://discord.com/channels/1582193610764320915/1586942103454482646), open it and drag Conduit into Applications. The beta app is signed and notarized.
- **Windows (x64)** — Choose the MSI installer or extract the entire portable ZIP from [#windows-beta-downloads](https://discord.com/channels/1582193610764320915/1586942154284994580). Both downloads are unsigned. Check your download against `SHA256SUMS.txt`.

See [platform availability](https://conduitradio.app/#beta) and [beta terms](BETA-TERMS.md).

| Directory | Contents |
| --- | --- |
| [android](android/) | Android 0.1159.0 (1183), Java and native audio code for ARM64 |
| [ios](ios/) | iPhone and iPad 0.584 (584), Swift app and widget extension |
| [windows](windows/) | Windows 1.0.60, x64 beta |
| [macos](macos/) | macOS 0.105.0, Apple silicon beta |
| [rust](rust/) | Voice processing for DMR, D-STAR, System Fusion, NXDN and P25 |
| [shared/whisper](shared/whisper/) | whisper.cpp 1.9.6 source subset for on-device transcription |

Live caller lookups start enabled on all four platforms. RadioID receives heard IDs or call signs. NXDN uses a downloaded list. Search Settings for RadioID to change lookup preferences. Existing opt-outs are preserved. While connected to DMR, open the receive stats to see server ping in milliseconds.

All four apps include an optional setup mic check targeting speech peaks near −15 dBFS. In the offline audio test, record one phrase and compare transmit EQ settings across modes without transmitting.

## Automated tests

See [Conduit checks](ci/README.md) for UI coverage, radio regression tests and local commands.

## Build locally

The mobile commands below assume macOS on Apple silicon, a recent Rust toolchain supporting edition 2024, and CMake. Clone the entire repository. All apps use relative paths to the shared code. Some project names and output files still use the original internal name Relay.

### Android

Install JDK 17, Android SDK platform 35, Build Tools 35.0.1 and the Android NDK (tested with r30). Set ANDROID_HOME, ANDROID_NDK_HOME and JAVA_HOME if installed outside the Homebrew defaults.

```sh
rustup target add aarch64-linux-android
cd android
bash build.sh
```

The script downloads ZXing Core from Maven Central on first use and checks its SHA-256 digest. It creates a local test key in the build directory and signs `build/Relay.apk` with it. The test credentials are intentionally public. Never use this key for distribution. A local APK cannot update an official build. Use a separate test device to preserve your logbook.

### iPhone and iPad

Install Xcode with the iOS SDK and XcodeGen. The deployment target is iOS 17. These commands build the app and widget without signing.

```sh
rustup target add aarch64-apple-ios aarch64-apple-ios-sim
cd ios
bash build-native.sh
bash build-whisper.sh iphoneos
xcodegen generate
xcodebuild -project Relay.xcodeproj -scheme Relay -configuration Release \
  -destination 'generic/platform=iOS' -derivedDataPath ../build/apple CODE_SIGNING_ALLOWED=NO build
```

For an Apple silicon simulator, also run `bash build-whisper.sh iphonesimulator` and select the simulator in Xcode. For a personal device, configure your own development team, distinct bundle IDs and shared keychain group for the app and widget in `project.yml`, then regenerate the project.

### Desktop

See the [Windows build instructions](windows/README.md#rebuild-from-source) and [macOS build instructions](macos/README.md#build-locally). Both use the same [Rust voice library](rust/mobile/) and [shared dependencies](DEPENDENCIES.md) as the mobile apps. Desktop version numbers track development snapshots.

## Licensing

This is a source-available project. The independent Conduit application code and original Rust codec code owned by Jack (W3PTT) in this snapshot are covered by [PolyForm Noncommercial 1.0.0](PolyForm-Noncommercial-1.0.0.txt). See [license scope and additional permissions](LICENSE-SCOPE.md) for exclusions and relinking rights.

Required Notice: Copyright 2026 Jack (W3PTT), Conduit Radio App, https://conduitradio.app/

Third-party code, library adaptations and data retain their own terms. See the [Android notices](android/assets/Additional-notices.txt), [iOS notices](ios/Source/ThirdPartyNotices.txt), [Codec2 license](android/Voice/codec2/COPYING), [P25 notes](android/Voice/imbe/README.md), [GSM notice](android/Voice/gsm/COPYRIGHT), [Whisper license](shared/whisper/LICENSE), [ZXing notice](android/libs/NOTICE.txt) and [GeoNames attribution](android/assets/GEONAMES.txt).

For bug reports, include your device, OS, Conduit version, radio mode and steps to reproduce. Keep passwords, setup QR codes, API keys, recordings and private logs out of public issues.
