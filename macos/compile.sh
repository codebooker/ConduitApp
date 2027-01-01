#!/bin/bash
set -eu
cd "$(dirname "$0")"
python3 prepare.py
javac -encoding UTF-8 -cp 'build/jars/*' -d build/classes src/*.java ../android/src/SpeechEQ.java ../android/src/DigiQsl.java ../windows/DigiPanel.java
jar --create --file build/jars/Conduit.jar -C build/classes .
