#!/usr/bin/env bash
# Integrate the overlay into a newer DroidDeck tag.
#   ./update.sh 0.8.0
# Validates every anchor against the new tag before touching the build, builds the
# release APK, and only then replaces UPSTREAM. Anchor drift prints the expected
# anchor and the current file around its closest match; fix anchors.json, never
# the upstream files.
set -euo pipefail
suite=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
tag=${1:?usage: update.sh <tag>}
dir=${2:-/tmp/DroidDeck-$tag}
mirror=${GITHUB_MIRROR:-https://gh-proxy.com/https://github.com}
repo=${DROIDDECK_REPO:-Droid-Deck/DroidDeck.git}

rm -rf "$dir"
git clone --depth 1 --branch "$tag" "$mirror/$repo" "$dir"
commit=$(git -C "$dir" rev-parse HEAD)
tree=$(git -C "$dir" rev-parse 'HEAD^{tree}')
echo "== $tag -> $commit"

if ! python3 "$suite/integrate.py" --upstream-dir "$dir" --check; then
    echo "anchors.json needs updating for $tag; see integration-report.txt" >&2
    exit 2
fi
python3 "$suite/integrate.py" --upstream-dir "$dir" --report

(cd "$dir" && if [ -n "${GRADLE_BIN:-}" ]; then "$GRADLE_BIN" -PskipRust=true :app:assembleRelease; else ./gradlew -PskipRust=true :app:assembleRelease; fi)

cat > "$suite/UPSTREAM" <<EOF
tag=$tag
commit=$commit
tree=$tree
date=$(date -u +%Y-%m-%d)
mirror=$mirror
repo=$repo
EOF
echo "updated $(basename "$suite")/UPSTREAM for $tag"
