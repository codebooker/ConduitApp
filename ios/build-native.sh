#!/bin/bash
set -eu
cd "$(dirname "$0")"
out="$PWD/Generated/Native"
cd ../rust/mobile
export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
export IPHONEOS_DEPLOYMENT_TARGET=17.0
for platform in iphoneos iphonesimulator; do
    target=aarch64-apple-ios
    if [[ $platform == iphonesimulator ]]; then target=aarch64-apple-ios-sim; fi
    cargo build --features voice-650-654 --locked --release --offline --target "$target"
    mkdir -p "$out/$platform"
    cp "target/$target/release/libconduit_mobile_voice.a" "$out/$platform/"
done
