#!/usr/bin/env bash
set -euo pipefail
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
"${CXX:-c++}" -std=c++17 android/tests/VoiceEQTest.cpp -o "$temp/eq-test"
"$temp/eq-test"
mkdir -p "$temp/src/local/relay" "$temp/tests/local/relay"
ln -s "$PWD/android/src" "$temp/src/local/relay/voice"
ln -s "$PWD/android/tests" "$temp/tests/local/relay/voice"
tests=(SpeechEQ SettingsFilter ControlAccess BleMask P25Order ReflectorOrder RadioSignal ReceiveLevel)
sources=()
for test in "${tests[@]}"; do sources+=("android/tests/${test}Test.java"); done
javac -cp "$ANDROID_HOME/platforms/android-35/android.jar:android/libs/core-3.5.3.jar" -encoding UTF-8 -sourcepath "$temp/src:$temp/tests" -d "$temp/classes" "${sources[@]}" ci/DmrPingTest.java
for test in "${tests[@]}" DmrPing; do
  java -ea -cp "$temp/classes" "local.relay.voice.${test}Test"
done
