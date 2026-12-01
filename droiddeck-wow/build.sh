#!/usr/bin/env bash
# Fetch the pinned DroidDeck tag through the GitHub mirror, integrate the overlay, build.
#   ./build.sh                 # uses UPSTREAM's tag
#   ./build.sh 0.7.11 /tmp/x   # explicit tag and checkout directory
set -euo pipefail
suite=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
tag=${1:-$(sed -n 's/^tag=//p' "$suite/UPSTREAM")}
tree=$(sed -n 's/^tree=//p' "$suite/UPSTREAM")
dir=${2:-/tmp/DroidDeck-$tag}
mirror=${GITHUB_MIRROR:-https://gh-proxy.com/https://github.com}
repo=${DROIDDECK_REPO:-Droid-Deck/DroidDeck.git}
gradle_task=${GRADLE_TASK:-:app:assembleRelease}

if [ ! -d "$dir/.git" ]; then
    echo "== clone $repo@$tag into $dir via $mirror"
    rm -rf "$dir"
    git clone --depth 1 --branch "$tag" "$mirror/$repo" "$dir"
fi

python3 "$suite/integrate.py" --upstream-dir "$dir" --check --expect-tree "$tree"
python3 "$suite/integrate.py" --upstream-dir "$dir" --report --expect-tree "$tree"

echo "== gradle $gradle_task"
# GRADLE_BIN skips the wrapper, e.g. when services.gradle.org is blocked: GRADLE_BIN=/opt/gradle-8.12.1/bin/gradle
(cd "$dir" && if [ -n "${GRADLE_BIN:-}" ]; then "$GRADLE_BIN" -PskipRust=true "$gradle_task"; else ./gradlew -PskipRust=true "$gradle_task"; fi)
echo "APK: $dir/app/build/outputs/apk/release/app-release.apk"
