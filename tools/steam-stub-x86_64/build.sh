#!/bin/sh
# Build the x86_64 Linux libsteam_api.so stub with the NDK's clang (any clang that can target
# x86_64-unknown-linux-gnu will do). Freestanding: no glibc headers or libraries are needed; the
# few libc symbols it calls stay undefined and bind to the game's glibc when box64 loads it.
#
# usage: build.sh [output]   (default: ./libsteam_api.so next to this script)
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${1:-$HERE/libsteam_api.so}
NDK=${ANDROID_NDK_HOME:-$(ls -d "${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}"/ndk/* | tail -1)}
BIN=$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin | head -1)

"$BIN/clang" --target=x86_64-unknown-linux-gnu -ffreestanding -fPIC -O2 -Wall \
    -fvisibility=hidden -fno-stack-protector \
    -shared -nostdlib -fuse-ld=lld \
    -Wl,-soname,libsteam_api.so -Wl,-z,undefs -Wl,--hash-style=both \
    -o "$OUT" "$HERE/steam_api_stub.c"
echo "built $OUT"
