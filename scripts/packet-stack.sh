#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../netstack"
export CGO_ENABLED=1 GOOS=android
bin="$ANDROID_HOME/ndk/30.0.14904198/toolchains/llvm/prebuilt/linux-x86_64/bin"
build_stack() {
    GOARCH="$1" CC="$bin/${2}-linux-android24-clang" go build -mod=readonly -buildmode=c-shared \
        -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" \
        -o "../main/build/packetLibs/$3/libpacket.so" .
}
build_stack arm64 aarch64 arm64-v8a
build_stack amd64 x86_64 x86_64
