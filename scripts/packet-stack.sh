#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../rust-core"
bin="$ANDROID_HOME/ndk/30.0.14904198/toolchains/llvm/prebuilt/linux-x86_64/bin"
build_stack() {
    local target="$1-linux-android" out="../main/build/packetLibs/$2"
    mkdir -p "$out"
    cargo build --locked --release --target "$target"
    "$bin/${target}24-clang" -shared -Wl,-z,max-page-size=16384,-z,defs,--exclude-libs,ALL \
        -Wl,-soname,libpacket.so -o "$out/libpacket.so" bridge.c \
        "target/$target/release/libopenvpn_proxy.a" -ldl -llog -lm -lc
}
build_stack aarch64 arm64-v8a
build_stack x86_64 x86_64
