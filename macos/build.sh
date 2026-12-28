#!/bin/bash
set -eu
cd "$(dirname "$0")"
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@27/libexec/openjdk.jdk/Contents/Home}
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p build
model=${CONDUIT_MODEL:-build/tiny.en.bin}
if [[ ! -f "$model" ]]; then
  curl -fsSL --retry 2 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin?download=true' -o "$model"
fi
echo "921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f  $model" | shasum -a 256 -c -
voice="$PWD/build/rust"
cargo build --locked --offline --release --manifest-path ../rust/mobile/Cargo.toml --target-dir "$voice"
cmake -S . -B build/native -DCMAKE_BUILD_TYPE=Release -DCONDUIT_VOICE_ARCHIVE="$voice/release/libconduit_mobile_voice.a"
cmake --build build/native --target relay -j4
swiftc -O Button.swift -o build/ConduitBluetooth
bash compile.sh
CONDUIT_MODEL="$model" bash test.sh
nm -gU build/native/radio/librelay.dylib >build/voice-symbols.txt
for symbol in conduit_encode49 conduit_pack49 conduit_r2_rx_init conduit_r2_rx_frame conduit_r2_star_word; do
    grep -q " T _${symbol}$" build/voice-symbols.txt || exit 1
done
if grep -Eiq 'ambe_(encode|decode)|mbe_processAmbe|_ZN.*MBE(Encoder|Decoder)' build/voice-symbols.txt; then
    echo "Unexpected legacy voice implementation" >&2; exit 1
fi
mkdir -p build/Conduit.iconset
for size in 16 32 128 256 512; do
    for scale in 1 2; do
        suffix=""
        if [[ $scale = 2 ]];then suffix="@2x";fi
        sips -z $((size*scale)) $((size*scale)) build/classes/icon.png --out "build/Conduit.iconset/icon_${size}x${size}$suffix.png" >/dev/null
    done
done
iconutil -c icns build/Conduit.iconset -o build/Conduit.icns
out=$(mktemp -d "$PWD/build/package.XXXXXX")
jpackage --type app-image --name Conduit --app-version 1.0 --mac-package-identifier app.conduitradio.desktop --dest "$out" --icon build/Conduit.icns \
  --input build/jars --main-jar Conduit.jar --main-class local.relay.voice.Conduit \
  --add-modules java.desktop,jdk.management,java.prefs,jdk.unsupported,java.logging,java.naming,jdk.crypto.ec,jdk.naming.dns,java.net.http,java.sql,jdk.charsets,jdk.localedata \
  --java-options '-Djava.library.path=$APPDIR' --java-options '--enable-native-access=ALL-UNNAMED'
app="$out/Conduit.app"
home="$app/Contents/app"
mkdir -p "$home/Bluetooth" "$app/Contents/Resources/licenses"
cp build/ConduitBluetooth "$home/Bluetooth/"
cp build/native/radio/librelay.dylib "$home/"
cp "$model" "$home/tiny.en.bin"
cp ../android/{libs/NOTICE.txt,libs/Apache-2.0.txt,COPYING,Voice/gsm/COPYRIGHT,assets/Codec2-notices.txt,assets/Additional-notices.txt,assets/RustNotices.html,assets/m17.tsv} ../shared/whisper/LICENSE ../DEPENDENCIES.md "$app/Contents/Resources/licenses/"
info="$app/Contents/Info.plist"
plutil -replace CFBundleVersion -string 99 "$info"
plutil -replace CFBundleShortVersionString -string "$(cat VERSION)" "$info"
plutil -replace NSMicrophoneUsageDescription -string 'Use your microphone for push to talk and offline voice tests.' "$info"
plutil -replace NSBluetoothAlwaysUsageDescription -string 'Connect a TID-MIC button for push to talk.' "$info"
plutil -replace NSLocalNetworkUsageDescription -string 'Transfer your Conduit setup between your Mac and phone on the same network.' "$info"
codesign --force -s - "$home/Bluetooth/ConduitBluetooth" "$home/librelay.dylib"
codesign --force --deep -s - "$app"
codesign --verify --deep --strict "$app"
echo "$app" >build/current
echo "$app"
