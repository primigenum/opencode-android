# OpenCode for Android

> [!IMPORTANT]
> **OpenCode for Android has moved to
> [anomalyco/opencode-mobile](https://github.com/anomalyco/opencode-mobile/tree/dev/android).**
> Development, issues and releases continue there, and v0.8.30 is the last release in this
> repo. Newer APKs are on
> [opencode-mobile's releases](https://github.com/anomalyco/opencode-mobile/releases/latest)
> and install over the one from here.

The OpenCode app for Android, in Kotlin with Jetpack Compose and Material 3
Expressive. The iOS app is the spec: same features, flows, copy and server contract, with
Android-native visuals. Contributor and agent rules are in [AGENTS.md](AGENTS.md); parity with
iOS is tracked file by file in [docs/parity](docs/parity/README.md).

## Contributing

We don't accept pull requests from outside contributors. Open an
[issue](https://github.com/anomalyco/opencode-mobile/issues) instead: our agent triages every
issue automatically and the team picks up the work.

## Try it on Android

**From Google Play (Anomaly team):** open
https://play.google.com/apps/internaltest/4698009188042349382 with your @anoma.ly Google
account, tap **Become a tester**, then install OpenCode from Play. Every Play release (a
`v0.x.y` GitHub Release) arrives as a Play update. Details in [docs/releasing.md](docs/releasing.md).

**Sideload instead:** every push to `dev` publishes a signed release `vX.Y.Z` with the
`sideload` build (`ai.opencode.mobilecode.debug`, R8, arm64 only). Every release is signed with
the same key, so one installs over the last, and the app updates itself: **Settings › Update**.
It runs on Android 13 or newer.

1. On your phone, open
   [opencode-android.apk](https://github.com/primigenum/opencode-android/releases/latest/download/opencode-android.apk).
2. Open the downloaded file. Android asks to allow installing apps from your browser: tap
   **Settings**, turn on **Allow from this source**, then go back and tap **Install**.
3. Open **OpenCode** and pair with your computer: run `opencode pair --remote` there (works from
   any network) or type `/pair` in OpenCode, then scan the code. **Enter a Server Manually**
   works too.

From then on **Settings › Update** checks the latest release and installs it in place; Android
asks once to allow OpenCode to install apps. The version (Settings, at the bottom) is the
release's `X.Y.Z`, with `versionCode = 100000 + X*1000000 + Y*1000 + Z` (`X <= 2000`, `Y` and `Z`
in 0..999, from `v0.3.0`); development builds are `0.1.0-<short sha>`. The sideload APK and the
Google Play build are signed with different keys, so to switch from one to the other, uninstall
first.

To install from a computer instead: `adb install -r opencode-android.apk`.

Every push to `dev` also publishes a debug build as the rolling
[`android/dev-latest` pre-release](https://github.com/anomalyco/opencode-mobile/releases/tag/android/dev-latest).
It installs beside the release app, and its version (Settings, at the bottom) ends with the
commit it was built from (for example `0.1.0-6be3053`). Each one is signed with a new debug key,
so uninstall the previous debug build before installing the next.

## Build

```sh
scripts/check.sh                 # assemble, lint and unit tests for every module (CI runs the same checks as parallel jobs)
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
scripts/sideload-local.sh        # sideload APK stamped with the installed versionCode (never the next release's); local builds are not published
```

Needs JDK 17 and the Android SDK with platform 37.

## License

OpenCode Android is licensed under the [MIT License](LICENSE).
