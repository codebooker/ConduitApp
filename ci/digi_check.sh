#!/bin/bash
set -eu
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# Compile the real client with no app UI, credentials or live transport.
awk 'BEGIN {print "import Foundation"} /^enum LogBand / {show=1} /^final class Library/ {exit} show' ios/Source/Library.swift >"$tmp/Model.swift"
awk '/^struct WRLRow/ {skip=1}
     /^struct LogReply / {skip=0}
     /^  func qrz\(/ {skip=1;print "}"}
     /^extension LogAPI / {skip=0}
     !skip' ios/Source/CloudLog.swift >"$tmp/Client.swift"
swiftc -enable-bare-slash-regex ios/Source/{PreferredNames,LogCSV}.swift "$tmp/Model.swift" "$tmp/Client.swift" ci/DigiCheck.swift -o "$tmp/test"
"$tmp/test"
