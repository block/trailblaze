#!/usr/bin/env bash
#
# Installs one exact AXe release (https://github.com/cameroncooke/AXe) into <root>/<version>/ and
# prints the path of its `axe` on stdout; progress and errors go to stderr.
#
# Usage: install-axe.sh <version> <url> <sha256> <root>
#
# Run by `trailblaze axe install` and by CI, both with the values in axe-pin.properties beside this
# script. It downloads AXe's own release archive, refuses it unless its sha256 matches, and signs it
# the way AXe's Homebrew formula does, since the archive ships unsigned. An install already in place
# that reports <version> is kept, so running it again costs nothing. Installs of one version run one
# at a time, under a lock, and every step that could hang has a deadline, so a caller that treats
# AXe as optional is never held past them. AXE_INSTALL_CODESIGN replaces /usr/bin/codesign, for this
# script's tests only.
set -euo pipefail

if [[ $# -ne 4 ]]; then
  printf '%s\n' "usage: $0 <version> <url> <sha256> <root>" >&2
  exit 2
fi
version="$1" url="$2" sha256="$3" root="$4"
dest="$root/$version"
codesign="${AXE_INSTALL_CODESIGN:-/usr/bin/codesign}"

# The whole install runs under a per-version lock, so two installers never publish over each other.
# Waits at most LOCK_WAIT_SECONDS for another install of the same version to finish.
LOCK_WAIT_SECONDS=300
if [[ -z "${AXE_INSTALL_LOCK_HELD:-}" ]]; then
  mkdir -p "$root"
  lock="$root/.install-$version.lock"
  export AXE_INSTALL_LOCK_HELD=1
  if command -v lockf >/dev/null 2>&1; then
    exec lockf -k -t "$LOCK_WAIT_SECONDS" "$lock" bash "$0" "$@"
  elif command -v flock >/dev/null 2>&1; then
    exec flock -w "$LOCK_WAIT_SECONDS" "$lock" bash "$0" "$@"
  fi
  printf '%s\n' "ERROR: neither lockf nor flock is available to serialize the AXe install." >&2
  exit 1
fi

# Runs a command, killing it after $1 seconds.
bounded() {
  local seconds="$1"
  shift
  perl -e 'alarm shift; exec @ARGV or die "exec $ARGV[0]: $!\n"' "$seconds" "$@"
}

# The first version number `axe --version` prints, or nothing.
axe_version() {
  bounded 15 "$1" --version 2>/dev/null | grep -oE '[0-9]+(\.[0-9]+){1,2}' | head -1 || true
}

installed() {
  [[ -x "$dest/axe" && "$(axe_version "$dest/axe")" == "$version" ]]
}

if installed; then
  printf '%s\n' "AXe $version is already installed at $dest" >&2
  printf '%s\n' "$dest/axe"
  exit 0
fi

mkdir -p "$root"
work="$(mktemp -d "$root/.install-$version.XXXXXX")"
trap 'rm -rf "$work"' EXIT

printf '%s\n' "Downloading AXe $version from $url" >&2
curl -fsSL --connect-timeout 15 --max-time 180 --retry 2 --retry-delay 2 -o "$work/axe.tar.gz" "$url"
actual="$(shasum -a 256 "$work/axe.tar.gz" | awk '{print $1}')"
if [[ "$actual" != "$sha256" ]]; then
  printf '%s\n' "ERROR: the AXe $version download does not match its pinned checksum." >&2
  printf '%s\n' "  expected sha256 $sha256" >&2
  printf '%s\n' "  got      sha256 $actual" >&2
  exit 1
fi

mkdir "$work/axe"
tar -xzf "$work/axe.tar.gz" -C "$work/axe"
bounded 60 "$codesign" --force --sign - --timestamp=none \
  "$work/axe/Frameworks/FBControlCore.framework" \
  "$work/axe/Frameworks/FBSimulatorControl.framework" \
  "$work/axe/axe" >&2

found="$(axe_version "$work/axe/axe")"
if [[ "$found" != "$version" ]]; then
  printf '%s\n' "ERROR: the downloaded axe reports version '${found:-none}', not $version." >&2
  exit 1
fi

# The lock means nothing else has published since the check above; replace a broken install.
rm -rf "$dest"
mv "$work/axe" "$dest"
printf '%s\n' "Installed AXe $version at $dest" >&2
printf '%s\n' "$dest/axe"
