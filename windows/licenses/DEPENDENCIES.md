# Conduit desktop dependencies

See LICENSE-SCOPE.md for coverage of original work. Third-party components retain their own licenses.

* Both desktops use rust/mobile and rust/independent-speech for digital voice. See android/assets/RustNotices.html for Cargo dependencies.
* Native radio sources live in android/Voice. See android/assets/Additional-notices.txt, android/Voice/imbe/README.md, android/Voice/gsm/COPYRIGHT, android/assets/Codec2-notices.txt and android/Voice/codec2/COPYING.
* Local transcription uses shared/whisper (MIT, see shared/whisper/LICENSE) and OpenAI Whisper model weights (https://github.com/openai/whisper/blob/main/LICENSE).
* See windows/GEONAMES.txt for geographic data. The build downloads pinned Java dependencies from Maven Central. See windows/build.ps1 for versions and SHA-256 values.
* ZXing Core and FlatLaf use Apache 2.0. See android/libs for the license and ZXing notice. Gson uses Apache 2.0, JSVG uses MIT and JSON-java uses the JSON-java project license for its pinned release.
