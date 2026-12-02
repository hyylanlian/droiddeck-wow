#!/usr/bin/env sh
set -eu
bridge_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
compiler=${1:-aarch64-w64-mingw32-clang}
output=${2:-"$bridge_dir/build/wow-session-bridge.exe"}
build_dir=$(mktemp -d)
trap 'rm -rf "$build_dir"' EXIT HUP INT TERM
mkdir -p "$(dirname -- "$output")"
# Replaces the two ordinal-0 msvcrt imports this sysroot emits; see crt_shim.c.
"$compiler" -std=c11 -Os -Wall -Wextra -Werror -ffile-prefix-map="$bridge_dir"=. \
    -c "$bridge_dir/crt_shim.c" -o "$build_dir/crt_shim.o"
"$compiler" -std=c11 -Os -Wall -Wextra -Werror -ffile-prefix-map="$bridge_dir"=. \
    -c "$bridge_dir/chkstk.S" -o "$build_dir/chkstk.o"
# .incbin resolves against the assembler's working directory: embed the bundled pure-ARM64 DXVK.
( cd "$bridge_dir" && "$compiler" -c -ffile-prefix-map="$bridge_dir"=. dxvk_blob.S -o "$build_dir/dxvk_blob.o" )
# Writes what the prefix's D3D11 reports into wow-d3dprobe.txt; embedded in the helper so the APK carries no extra file.
"$compiler" -std=c11 -Os -Wall -Wextra -Werror -mconsole -static -s -Wl,--no-insert-timestamp \
    -Wl,--build-id=none "$bridge_dir/probe.c" "$build_dir/crt_shim.o" "$build_dir/chkstk.o" -luser32 \
    -o "$build_dir/wow-d3dprobe.exe"
xxd -i -n wow_d3dprobe_exe "$build_dir/wow-d3dprobe.exe" > "$build_dir/probe_blob.h"
# No PE timestamp, build ID, debug paths, random seed, or compiler-dependent
# link order: repeated builds with the same toolchain have identical bytes.
"$compiler" -std=c11 -Os -Wall -Wextra -Werror -ffile-prefix-map="$bridge_dir"=. -I "$build_dir" \
    -c "$bridge_dir/bridge.c" -o "$build_dir/bridge.o"
"$compiler" -std=c11 -Os -Wall -Wextra -Werror -ffile-prefix-map="$bridge_dir"=. \
    -c "$bridge_dir/protocol.c" -o "$build_dir/protocol.o"
"$compiler" -std=c11 -Os -Wall -Wextra -Werror -ffile-prefix-map="$bridge_dir"=. \
    -c "$bridge_dir/device_id.c" -o "$build_dir/device_id.o"
# -mwindows: a console program gets a console window in the Wine desktop that stays in front of the game.
"$compiler" -municode -mwindows -static -s -Wl,--no-insert-timestamp -Wl,--build-id=none \
    "$build_dir/bridge.o" "$build_dir/protocol.o" "$build_dir/device_id.o" "$build_dir/dxvk_blob.o" "$build_dir/chkstk.o" \
    "$build_dir/crt_shim.o" \
    -lws2_32 -lcrypt32 -ladvapi32 -liphlpapi -luser32 -o "$output"
printf 'Built %s\n' "$output"
