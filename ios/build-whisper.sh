#!/bin/bash
set -eu
cd "$(dirname "$0")"
src=${WHISPER_SOURCE:-../shared/whisper}
sdk=${1:?iphoneos or iphonesimulator}
case "$sdk" in iphoneos|iphonesimulator) ;; *) exit 1;; esac
dest="$PWD/Generated/Whisper/$sdk"
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
unset SDKROOT ARCHS
cmake -S "$src" -B "$dest" -G "Unix Makefiles" -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT="$(xcrun --sdk "$sdk" --show-sdk-path)" -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=17.0 -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DWHISPER_BUILD_IS_DEV=OFF -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_SERVER=OFF -DGGML_RPC=OFF -DGGML_METAL=OFF -DGGML_OPENMP=OFF -DGGML_NATIVE=OFF -DGGML_BLAS=OFF -DGGML_ACCELERATE=ON -DCMAKE_POLICY_VERSION_MINIMUM=3.5
cmake --build "$dest" --target whisper -j 5
xcrun libtool -static -o "$dest/libConduitWhisper.a" "$dest/src/libwhisper.a" "$dest/ggml/src/"libggml*.a
mkdir -p "$dest/include"
cp "$src/include/whisper.h" "$src/ggml/include/"*.h "$dest/include/"
