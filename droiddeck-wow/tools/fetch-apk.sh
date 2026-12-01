#!/usr/bin/env bash
# Downloads a workflow artifact through the GitHub accelerator.
#
#   TOKEN=<pat> ./tools/fetch-apk.sh hyylanlian/DroidDeck <run-id> [artifact-name] [out.zip]
#
# api.github.com answers with a pre-signed Azure blob URL; gh-proxy.com proxies such URLs
# (release/raw downloads work the same way), which is far faster than the direct transfer
# when GitHub is throttled. The token is only sent to api.github.com, never to the proxy.
set -euo pipefail
repo=${1:?usage: fetch-apk.sh <owner/repo> <run-id> [artifact-name] [out.zip]}
run=${2:?}
name=${3:-droiddeck-apk}
out=${4:-droiddeck-$run.zip}
proxy=${GITHUB_PROXY:-https://gh-proxy.com}
api="https://api.github.com/repos/$repo/actions/runs/$run/artifacts"
url=$(curl -fsS -H "Authorization: token ${TOKEN:?set TOKEN}" "$api?per_page=100" \
    | python3 -c 'import json,sys; a=[x for x in json.load(sys.stdin)["artifacts"] if x["name"]==sys.argv[1]]; print(a[0]["archive_download_url"] if a else "")' "$name")
[ -n "$url" ] || { echo "artifact $name not found in run $run" >&2; exit 1; }
for attempt in 1 2 3; do
    blob=$(curl -fsS -D - -o /dev/null -H "Authorization: token $TOKEN" "$url" \
        | tr -d '\r' | awk 'tolower($1)=="location:"{print $2}')
    [ -n "$blob" ] || { sleep 5; continue; }
    curl -fL -C - --max-time 1800 "$proxy/$blob" -o "$out" || true
    if unzip -tq "$out" >/dev/null 2>&1; then
        echo "downloaded $out ($(stat -c%s "$out") bytes)"
        exit 0
    fi
    echo "attempt $attempt incomplete; retrying" >&2
    sleep 3
done
echo "download failed" >&2
exit 1
