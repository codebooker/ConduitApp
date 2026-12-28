# Conduit checks

[View the latest runs](https://github.com/codebooker/ConduitApp/actions/workflows/checks.yml). Checks run on pull requests, main, CI development branches and manual dispatch. The jobs have read-only repository access. They use disposable build identities and profiles. They never publish an app.

| Check | What a failure can catch |
| --- | --- |
| Rust | Channel round trips, pitch, speech synthesis and receiver regressions across three crates |
| Android | Hardware PTT and Bluetooth edge cases, packet reordering, DMR ping, receiver levels, gaps and underruns. An API 35 emulator runs first launch, setup navigation, RadioID toggling, settings search and offline EQ controls. |
| iPhone | The AndroidLayout scheme runs RadioLayoutTests on the simulator. Swift tests also check DMR ping and exact call sign matches. Examples of UI checks include duplicate favorites, simulated radio state, on-screen PTT preferences, diagnostics, drafts, globe and Direct Tune. |
| Windows and macOS | Each Java source tree runs separately under a virtual Linux display. Checks cover four tabs, ten settings paths, Back, caller cache, opt-outs, delayed lookup results, DMR ping, offline mode selection, packet loss arithmetic and the Stats dialog. |

## Running locally

Run from the repository root. Each desktop check requires a graphical session, Python 3, curl and JDK 25 or newer. Maven dependencies are verified against the Windows build hashes. Use a temporary display on Linux, for example `xvfb-run -a python3 ci/desktop.py windows`.

```sh
python3 ci/desktop.py macos
python3 ci/desktop.py windows
# After the Android build has fetched ZXing, with JDK 17 and ANDROID_HOME set
bash ci/android_tests.sh
```

The workflow contains the Rust and Xcode commands. Keep the Android UI driver on a fresh hosted emulator. It changes emulator display settings and connectivity.

## Adding a control

Exercise a real gesture or button from a known state and assert the visible result or stored value. Include the return path. For a toggle, verify both directions. Add a regression case when a reported button breaks. Use fixture accounts, loopback peers and synthetic caller data. Keep real PTT, credential entry, external uploads, account changes and destructive actions outside automated exploration.

A green run covers the listed flows. It does not certify every control, the native Windows and Mac installers, hardware audio routes, live radio networks, iPad hardware or real Bluetooth accessories.
