#!/usr/bin/env bash
# The single source of truth for the sideload version contract:
#   versionCode = 100000 + major*1000000 + minor*1000 + patch   (major<=2000, minor,patch<=999)
# Usage:
#   scripts/version.sh next <latest-tag> <patch|minor|major>   # bump from the latest tag
#   scripts/version.sh code <tag>                              # code of an existing tag
# Prints OC_VERSION_NAME=... and OC_VERSION_CODE=... (GITHUB_ENV format) on stdout.
# Tags below v0.3.0 are rejected: the legacy v0.2.N codes are not monotonic with this formula.
set -euo pipefail

readonly MAX_MAJOR=2000
readonly MAX_COMPONENT=999
readonly BASE_CODE=100000
readonly ANDROID_MAX_CODE=2100000000

die() {
  echo "version.sh: $*" >&2
  exit 1
}

# Sets MAJOR/MINOR/PATCH from a vX.Y.Z tag, enforcing the formula's domain.
parse_tag() {
  local tag=$1
  [[ $tag =~ ^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] \
    || die "invalid tag '$tag' (expected vX.Y.Z)"
  MAJOR=$((10#${BASH_REMATCH[1]}))
  MINOR=$((10#${BASH_REMATCH[2]}))
  PATCH=$((10#${BASH_REMATCH[3]}))
  (( MAJOR <= MAX_MAJOR )) || die "tag '$tag' exceeds major $MAX_MAJOR"
  (( MINOR <= MAX_COMPONENT && PATCH <= MAX_COMPONENT )) \
    || die "tag '$tag' exceeds minor/patch $MAX_COMPONENT"
  # v0.2.N maps to non-monotonic legacy codes, so it is outside the contract.
  (( MAJOR > 0 || MINOR >= 3 )) || die "tag '$tag' is below v0.3.0"
}

version_code() {
  echo $((BASE_CODE + $1 * 1000000 + $2 * 1000 + $3))
}

emit() {
  local code
  code=$(version_code "$MAJOR" "$MINOR" "$PATCH")
  (( code <= ANDROID_MAX_CODE )) || die "versionCode $code exceeds the Android limit $ANDROID_MAX_CODE"
  echo "OC_VERSION_NAME=$MAJOR.$MINOR.$PATCH"
  echo "OC_VERSION_CODE=$code"
}

case "${1:-}" in
  next)
    (( $# == 3 )) || die "usage: version.sh next <latest-tag> <patch|minor|major>"
    parse_tag "$2"
    previous=$(version_code "$MAJOR" "$MINOR" "$PATCH")
    case $3 in
      major) MAJOR=$((MAJOR + 1)); MINOR=0; PATCH=0 ;;
      minor) MINOR=$((MINOR + 1)); PATCH=0 ;;
      patch) PATCH=$((PATCH + 1)) ;;
      *) die "invalid bump '$3' (expected patch, minor or major)" ;;
    esac
    # The formula is monotonic only while minor and patch stay in 0..999.
    if (( PATCH > MAX_COMPONENT )); then PATCH=0; MINOR=$((MINOR + 1)); fi
    if (( MINOR > MAX_COMPONENT )); then MINOR=0; MAJOR=$((MAJOR + 1)); fi
    (( MAJOR <= MAX_MAJOR )) || die "bumped major $MAJOR exceeds $MAX_MAJOR"
    next=$(version_code "$MAJOR" "$MINOR" "$PATCH")
    (( next > previous )) || die "bumped code $next is not greater than $previous"
    emit
    ;;
  code)
    (( $# == 2 )) || die "usage: version.sh code <tag>"
    parse_tag "$2"
    emit
    ;;
  *)
    die "usage: version.sh next <latest-tag> <patch|minor|major> | version.sh code <tag>"
    ;;
esac
