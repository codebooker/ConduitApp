#!/bin/bash
set -eu
sdk=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}
export PATH="$JAVA_HOME/bin:$sdk/build-tools/35.0.1:$PATH"
if [ ! -f libs/core-3.5.3.jar ]; then
    curl -fsSL https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar -o libs/core-3.5.3.jar
fi
echo '8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82  libs/core-3.5.3.jar' | shasum -a 256 -c -
jar="$sdk/platforms/android-35/android.jar"
crate="$PWD/../rust/mobile"
(cd "$crate" && cargo build --features voice-650-654 --locked --offline --release --target aarch64-linux-android)
cmake "-DCONDUIT_VOICE_ARCHIVE=$crate/target/aarch64-linux-android/release/libconduit_mobile_voice.a" -S . -B build/native -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME:-/opt/homebrew/share/android-ndk}/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static
cmake --build build/native -j8
# Keep the NDK cache and signing identity across builds, but never reuse Java
# classes, resources or DEX files left by a removed or renamed source.
stage=$(mktemp -d "$PWD/build/apk.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
mkdir -p "$stage/classes" "$stage/lib/arm64-v8a" build/lib/arm64-v8a
cp build/native/relay-apk.so "$stage/lib/arm64-v8a/librelay.so"
cp build/native/relay-apk.so build/lib/arm64-v8a/librelay.so
javac --release 11 -cp "$jar:libs/core-3.5.3.jar" -d "$stage/classes" src/*.java
d8 --min-api 29 --lib "$jar" --output "$stage" "$stage"/classes/local/relay/voice/*.class libs/core-3.5.3.jar
aapt2 compile --dir res -o "$stage/res.zip"
cp -R assets "$stage/assets"
mkdir "$stage/assets/notices"
ndk=${ANDROID_NDK_HOME:-/opt/homebrew/share/android-ndk}
cp "$ndk/NOTICE" "$stage/assets/notices/ndk.txt"
cp "$ndk/NOTICE.toolchain" "$stage/assets/notices/ndk-toolchain.txt"
cp COPYING "$stage/assets/notices/gpl.txt"
cp Voice/gsm/COPYRIGHT "$stage/assets/notices/gsm.txt"
cp ../shared/whisper/LICENSE "$stage/assets/notices/whisper.txt"
cat libs/NOTICE.txt libs/Apache-2.0.txt > "$stage/assets/notices/zxing.txt"
aapt2 link -0 bin "$stage/res.zip" -A "$stage/assets" -I "$jar" --manifest AndroidManifest.xml -o "$stage/raw.apk"
(cd "$stage" && zip -q raw.apk classes*.dex lib/arm64-v8a/librelay.so)
zipalign -f 4 "$stage/raw.apk" "$stage/aligned.apk"
cd build
if [ ! -e test.jks ]; then
keytool -genkeypair -alias test -keystore test.jks -storepass android -keypass android -dname CN=Relay-Local -keyalg RSA -validity 3650
fi
apksigner sign --ks test.jks --ks-pass pass:android --out "$stage/Relay.apk" "$stage/aligned.apk"
apksigner verify "$stage/Relay.apk"
mv -f "$stage/Relay.apk" Relay.apk
if [ -f "$stage/Relay.apk.idsig" ]; then
    mv -f "$stage/Relay.apk.idsig" Relay.apk.idsig
fi
