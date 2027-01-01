#!/bin/bash
# Keep one development identity across local rebuilds. Distribution is signed separately.
set -eu
app=${1:?Expected a packaged Conduit.app}
here=$(cd "$(dirname "$0")" && pwd)
identity=${CONDUIT_MAC_IDENTITY:-}
if [[ -z "$identity" && -f "$here/build/local-signing-identity" ]]; then
    identity=$(cat "$here/build/local-signing-identity")
    [[ -n "$identity" ]] || { echo "Empty local signing identity" >&2; exit 1; }
fi
home="$app/Contents/app"
if [[ -z "$identity" || "$identity" == - ]]; then
    codesign --force -s - "$home/Bluetooth/ConduitBluetooth" "$home/librelay.dylib"
    codesign --force --deep -s - "$app"
else
    sign=(codesign --force --options runtime --timestamp=none -s "$identity")
    while IFS= read -r -d '' file; do
        "${sign[@]}" "$file"
    done < <(find "$app/Contents" -type f \( -name '*.dylib' -o -name jspawnhelper -o -name jexec -o -name ConduitBluetooth \) -print0)
    "${sign[@]}" "$app/Contents/runtime"
    "${sign[@]}" --entitlements "$here/local.entitlements" "$app"
fi
codesign --verify --deep --strict "$app"
