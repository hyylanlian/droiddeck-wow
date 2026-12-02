#!/usr/bin/env sh
# Release check for the helper: two builds must be byte-identical, the PE must be coff-arm64 and must have no
# nameless "ordinal 0" imports. This does not package or pin anything; package.sh still does that.
set -eu
dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
compiler=${1:-aarch64-w64-mingw32-clang}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
bash "$dir/build.sh" "$compiler" "$work/first.exe" >/dev/null
bash "$dir/build.sh" "$compiler" "$work/second.exe" >/dev/null
first=$(sha256sum "$work/first.exe" | cut -d' ' -f1)
second=$(sha256sum "$work/second.exe" | cut -d' ' -f1)
if [ "$first" != "$second" ]; then
    echo "helper is not reproducible: $first != $second" >&2
    exit 1
fi
objdump_bin=$(command -v llvm-objdump || command -v llvm-objdump-18 || true)
if [ -z "$objdump_bin" ]; then
    echo "llvm-objdump not found; cannot assert the PE format" >&2
    exit 1
fi
format=$("$objdump_bin" -f "$work/first.exe")
case "$format" in
    *"file format coff-arm64"*) ;;
    *)
        echo "unexpected PE format: $format" >&2
        exit 1
        ;;
esac
ordinals=$("$objdump_bin" -p "$work/first.exe" | grep -cE '^ +0  $' || true)
if [ "$ordinals" != 0 ]; then
    echo "helper has $ordinals nameless ordinal import(s); see crt_shim.c" >&2
    exit 1
fi
gzip_sha=$(gzip -nc "$work/first.exe" | sha256sum | cut -d' ' -f1)
printf 'helper reproducible\nPE sha256 %s\ngzip sha256 %s\n' "$first" "$gzip_sha"
