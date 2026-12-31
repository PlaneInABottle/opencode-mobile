# OpenCode for Android

The OpenCode app for Android, in Kotlin with Jetpack Compose and Material 3
Expressive. The iOS app is the spec: same features, flows, copy and server contract, with
Android-native visuals. Contributor and agent rules are in [AGENTS.md](AGENTS.md); parity with
iOS is tracked file by file in [docs/parity](docs/parity/README.md).

## Contributing

We don't accept pull requests from outside contributors. Open an
[issue](https://github.com/anomalyco/opencode-mobile/issues) instead: our agent triages every
issue automatically and the team picks up the work.

## Android 12 fork (m51)

This unofficial build targets Android 12 and newer. Download the single APK from
[the fork’s latest release](https://github.com/PlaneInABottle/opencode-mobile/releases/latest)
or add `https://github.com/PlaneInABottle/opencode-mobile` in Obtainium.
Check the package name: `com.planeinabottle.opencodemobile`. It has its own signing key
and installs alongside the upstream app. Use this fork for updates; no uninstall is needed.

On Android 12, the app follows the system language, uses simpler graphics for shader
effects and supports offline Turkish dictation on arm64-v8a and x86_64. Hold the mic
and release to insert text, slide left to cancel, or tap / slide up to record hands-free
and press Stop. Review the draft and tap Send. Dictation audio stays in memory on the device;
voice calls are separate. Android 13+ keeps the platform recognizer.

The APK includes [TinyASR](https://github.com/dkaraush/tinyasr/tree/c2e03f26442ab2e4b9e14c3919a85eede2f86d84)
and its Turkish/Azerbaijani pack (Apache 2.0), plus Silero VAD (MIT). No model download
or Rust toolchain is needed for normal builds. See `scripts/tinyasr/build.sh` for the JNI rebuild.

Push notifications remain opt-in; delivery with the fork’s package and signing key
is unverified. Use QR pairing or manual server entry.

## Try the upstream app (not the Android 12 fork)

**From Google Play (Anomaly team):** open
https://play.google.com/apps/internaltest/4698009188042349382 with your @anoma.ly Google
account, tap **Become a tester**, then install OpenCode from Play. Every release (an `android/v*` GitHub
Release) arrives as a Play update. Details in [docs/releasing.md](docs/releasing.md).

**Sideload instead:** every release has an APK on its
[GitHub release](https://github.com/anomalyco/opencode-mobile/releases/latest). It runs on
Android 13 or newer.

1. On your phone, open
   [opencode-android.apk](https://github.com/anomalyco/opencode-mobile/releases/latest/download/opencode-android.apk).
2. Open the downloaded file. Android asks to allow installing apps from your browser: tap
   **Settings**, turn on **Allow from this source**, then go back and tap **Install**.
3. Open **OpenCode** and pair with your computer: run `opencode pair --remote` there (works from
   any network) or type `/pair` in OpenCode, then scan the code. **Enter a Server Manually**
   works too.

To update, install a newer release's APK over it. The APK and the Google Play build are signed
with different keys, so to switch from one to the other, uninstall first.

To install from a computer instead: `adb install -r opencode-android.apk`.

Every push to `dev` that changes `android/` also publishes a debug build as the rolling
[`android/dev-latest` pre-release](https://github.com/anomalyco/opencode-mobile/releases/tag/android/dev-latest).
It installs beside the release app, and its version (Settings, at the bottom) ends with the
commit it was built from (for example `0.1.0-6be3053`). Each one is signed with a new debug key,
so uninstall the previous debug build before installing the next.

## Build

```sh
scripts/check.sh                 # assemble, lint and unit tests for every module (what CI runs)
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
```

Needs JDK 17 and the Android SDK with platform 37.

## License

OpenCode Android is licensed under the [MIT License](../LICENSE).
