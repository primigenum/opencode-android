#!/usr/bin/env bash
# Builds a sideload APK that cannot block the next release: it is stamped with the versionCode
# the device already has (or the last release's when there is no device), never with the next
# release's. A local build is not published.
#   scripts/sideload-local.sh
# Needs JDK 17 and the Android SDK in the environment, like scripts/check.sh.
# ADB overrides the adb binary (default: $ANDROID_HOME/platform-tools/adb, then PATH).
set -euo pipefail
cd "$(dirname "$0")/.."

latest=$(git tag --list 'v*' | awk '/^v[0-9]+\.[0-9]+\.[0-9]+$/' | sort -V | tail -1)
test -n "$latest" || { echo "No vX.Y.Z tag to base a local build on" >&2; exit 1; }
latest_code=$(scripts/version.sh code "$latest" | sed -n 's/^OC_VERSION_CODE=//p')
test -n "$latest_code" || { echo "Cannot compute the versionCode of $latest" >&2; exit 1; }

adb=${ADB:-${ANDROID_HOME:+$ANDROID_HOME/platform-tools/adb}}
adb=${adb:-adb}
installed=''
if adb_path=$(command -v "$adb" 2>/dev/null); then
  # No device, unauthorized or offline all mean the installed code is unknown.
  dump=$("$adb_path" shell dumpsys package ai.opencode.mobilecode.debug 2>/dev/null || true)
  installed=$(printf '%s\n' "$dump" | sed -n 's/^ *versionCode=\([0-9][0-9]*\).*/\1/p' | head -1)
fi
[[ $installed =~ ^[0-9]+$ ]] || installed=''

if [ -n "$installed" ] && (( installed > latest_code )); then
  echo "Installed versionCode $installed is ahead of the last release $latest ($latest_code)." >&2
  echo "Publish a release above it or uninstall the app before building locally." >&2
  exit 1
fi

ceiling=${installed:-$latest_code}
name="${latest#v}-local.$(git rev-parse --short=7 HEAD)"
echo "Sideload $name with versionCode $ceiling (installed=${installed:-none}, latest=$latest/$latest_code)"
export OC_VERSION_CODE=$ceiling
export OC_VERSION_NAME=$name
exec ./gradlew :app:assembleSideload
