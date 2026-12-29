#!/bin/bash
set -eu
cd "$(dirname "$0")"
export JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 27)}
export MACOSX_DEPLOYMENT_TARGET=14.0
root=$(cd .. && pwd)
export CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$root=."$'\x1f'"--remap-path-prefix=$HOME/.cargo=cargo"
export CFLAGS="${CFLAGS:-} -ffile-prefix-map=$root=."
export CXXFLAGS="${CXXFLAGS:-} -ffile-prefix-map=$root=."
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p build
model=${CONDUIT_MODEL:-build/tiny.en.bin}
if [[ ! -f "$model" ]]; then
  curl -fsSL --retry 2 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin?download=true' -o "$model"
fi
echo "921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f  $model" | shasum -a 256 -c -
voice="$PWD/build/rust"
cargo build --locked --offline --release --manifest-path ../rust/mobile/Cargo.toml --target-dir "$voice"
cmake -S . -B build/native -DCMAKE_OSX_DEPLOYMENT_TARGET=14.0 -DCMAKE_BUILD_TYPE=Release -DCONDUIT_VOICE_ARCHIVE="$voice/release/libconduit_mobile_voice.a"
cmake --build build/native --target relay -j4
swiftc -target arm64-apple-macosx14.0 -O Button.swift -o build/ConduitBluetooth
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
# FlatLaf's optional platform helpers are unsigned inside the upstream JAR.
# Filter a packaging copy so the pinned download stays intact for the next build.
mkdir "$out/jars"
cp build/jars/{Conduit,zxing,flatlaf,jsvg,json,gson}.jar "$out/jars/"
zip -qd "$out/jars/flatlaf.jar" 'com/formdev/flatlaf/natives/*'
jpackage --type app-image --name Conduit --app-version "$(cat VERSION)" --mac-package-identifier app.conduitradio.desktop --dest "$out" --icon build/Conduit.icns \
  --input "$out/jars" --main-jar Conduit.jar --main-class local.relay.voice.Conduit \
  --add-modules java.desktop,jdk.management,java.prefs,jdk.unsupported,java.logging,java.naming,jdk.crypto.ec,jdk.naming.dns,java.net.http,java.sql,jdk.charsets,jdk.localedata \
  --java-options '-Dflatlaf.useNativeLibrary=false' --java-options '-Djava.library.path=$APPDIR' --java-options '--enable-native-access=ALL-UNNAMED'
app="$out/Conduit.app"
home="$app/Contents/app"
mkdir -p "$home/Bluetooth" "$app/Contents/Resources/licenses"
cp build/ConduitBluetooth "$home/Bluetooth/"
cp build/native/radio/librelay.dylib "$home/"
cp "$model" "$home/tiny.en.bin"
cp ../android/{libs/NOTICE.txt,libs/Apache-2.0.txt,COPYING,Voice/gsm/COPYRIGHT,assets/Codec2-notices.txt,assets/Additional-notices.txt,assets/RustNotices.html,assets/m17.tsv} ../shared/whisper/LICENSE ../DEPENDENCIES.md "$app/Contents/Resources/licenses/"
cp ../LICENSE-SCOPE.md ../PolyForm-Noncommercial-1.0.0.txt "$app/Contents/Resources/licenses/"
cp ../android/Voice/codec2/COPYING "$app/Contents/Resources/licenses/Codec2-LGPL.txt"
cp ../android/Voice/imbe/README.md "$app/Contents/Resources/licenses/P25.md"
info="$app/Contents/Info.plist"
plutil -replace LSMinimumSystemVersion -string 14.0 "$info"
plutil -replace CFBundleVersion -string "$(cut -d. -f2 VERSION)" "$info"
plutil -replace CFBundleShortVersionString -string "$(cat VERSION)" "$info"
plutil -replace NSMicrophoneUsageDescription -string 'Use your microphone for push to talk and offline voice tests.' "$info"
plutil -replace NSBluetoothAlwaysUsageDescription -string 'Connect a TID-MIC button for push to talk.' "$info"
plutil -replace NSLocalNetworkUsageDescription -string 'Transfer your Conduit setup between your Mac and phone on the same network.' "$info"
if find "$app" -type f \( -name '*.dylib' -o -perm +111 \) -exec otool -L {} + | grep -E '^[[:space:]]+/(opt/homebrew|Users/|usr/local/)'; then
    echo 'Use a self-contained JDK such as Temurin 27 for distribution.' >&2
    exit 1
fi
codesign --force -s - "$home/Bluetooth/ConduitBluetooth" "$home/librelay.dylib"
codesign --force --deep -s - "$app"
codesign --verify --deep --strict "$app"
echo "$app" >build/current
echo "$app"
