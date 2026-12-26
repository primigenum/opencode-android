# Releasing

The only release channel is the signed `sideload` build published as GitHub release `vX.Y.Z`,
which the app's own Settings › Update installs. There is no Google Play pipeline.

## Branches

Feature branch → squash-merged PR into `dev`, the default branch. CI (`ci.yml`) must pass to
merge. `production` only moves by fast-forward (`git push origin dev:production`) and releases
nothing; both branches block deletion and force pushes.

## What a push to dev does

`ci.yml` runs the checks `scripts/check.sh` performs as parallel jobs (translations and
assemble, unit tests, lint), and also builds and signs the `sideload` APK in parallel. When both
pass, the `release` job publishes it as release `vX.Y.Z` with the asset `opencode-android.apk` and
its `opencode-android.apk.sha256`. The app's **Settings › Update** reads `releases/latest` from
the GitHub API and installs it; when that call fails (rate limit, server or network error), it
resolves the tag from the web `releases/latest` redirect and downloads
`https://github.com/primigenum/opencode-android/releases/download/<tag>/opencode-android.apk`.
The automatic check on app launch runs at most once every 15 minutes (the last attempt is
persisted on device); the manual check in Settings › Update runs immediately.

The version is the latest `vX.Y.Z` tag bumped by a patch by default; `workflow_dispatch` on `dev`
takes a `bump` of patch, minor or major. A push whose commit already has a tag reuses that tag
instead of bumping again.

## Versions

`versionCode = 100000 + X*1000000 + Y*1000 + Z` (`X <= 2000`, `Y` and `Z` in 0..999), from tag
`vX.Y.Z`, from `v0.3.0`; `versionName` is the tag's `X.Y.Z`. `scripts/version.sh` is the single
source of truth and Android rejects codes above 2100000000. Every other build is
`0.1.0-<short sha>`. Never bump either by hand.

## Local builds

For a local sideload build, `scripts/sideload-local.sh` stamps the `versionCode` already
installed on the device (or the last release's without a device) and a `-local.<sha>`
`versionName`, so it reinstalls over the app without blocking the next release. A local build is
never published.

## Credentials

The `sideload` job reads `SIDELOAD_KEYSTORE_BASE64` (the stable sideload keystore) and runs on
`ubuntu-24.04`. Keep that key stable: changing it breaks every installed app's updates. If it is
lost, everyone who installed from GitHub has to uninstall before they can update. The job fails
before building when the keystore's certificate SHA-256 is not the expected sideload one.
