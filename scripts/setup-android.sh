#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK directory}"
command -v java >/dev/null
command -v swig >/dev/null
command -v sdkmanager >/dev/null
git submodule update --init --recursive
printf 'y\n%.0s' {1..30} | sdkmanager --licenses > /dev/null
sdkmanager 'platform-tools' 'platforms;android-37.0' 'build-tools;36.0.0' 'ndk;30.0.14904198' 'cmake;3.22.1'
./gradlew --version
