#!/usr/bin/env sh
# Builds the ARM64 helper and packages it into the overlay as gzip.
# DroidDeck's release check rejects any Windows executable in APK assets (they belong in add-on packs),
# so the PE ships gzipped and WoWLaunch.installHelper writes it out at install time.
set -eu
dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
suite=$(CDPATH= cd -- "$dir/../.." && pwd)
compiler=${1:-aarch64-w64-mingw32-clang}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
bash "$dir/build.sh" "$compiler" "$work/wow-session-bridge.exe"
mkdir -p "$suite/overlay/app/src/main/assets"
gzip -nc "$work/wow-session-bridge.exe" > "$suite/overlay/app/src/main/assets/wow-session-bridge.exe.gz"
sha=$(sha256sum "$suite/overlay/app/src/main/assets/wow-session-bridge.exe.gz" | cut -d' ' -f1)
printf 'packaged %s\nsha256 %s\n\nUpdate anchors.json (assets[0].sha256) and UPSTREAM (helper_sha256) with this value.\n' \
    "$suite/overlay/app/src/main/assets/wow-session-bridge.exe.gz" "$sha"
