# Conduit voice codec

Both apps link the static library built from [mobile](mobile/). Start with [the native interface](mobile/src/lib.rs) and [mobile frame handling](mobile/src/mobile.rs). The [independent-speech](independent-speech/) crate provides channel coding and speech analysis. Its [private-evaluation](independent-speech/private-evaluation/) subdirectory contains the speech models used by the apps. The historical crate name is speech_private. All three crates are included here.

Run the library tests from the repository root with a Rust toolchain supporting edition 2024.

```sh
for crate in rust/independent-speech rust/independent-speech/private-evaluation rust/mobile; do
  cargo test --locked --offline --release --lib --manifest-path "$crate/Cargo.toml" || exit 1
done
```

## Coefficient provenance

The [integer banks](independent-speech/private-evaluation/src/measured/data.rs) are build inputs. Half-rate measurements used synthetic frames and a separate mbelib decoder. Three voicing masks and one gain value were calibrated against earlier Conduit output. The D-STAR fit used synthetic audio measurements from a separate DroidStar comparison program. Earlier reference values were available during calibration. The mobile builds do not require the reference programs, recordings or fitting environment.

See [component notices](../android/assets/Additional-notices.txt) and [license scope](../LICENSE-SCOPE.md). The Rust implementation is separate from the P25, Codec2 and GSM libraries under each platform’s Voice directory.
