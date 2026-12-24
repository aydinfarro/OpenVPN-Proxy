#!/usr/bin/env bash
# Source this in Codex Cloud. All mutable tool state stays in /workspace.
export JAVA_HOME=/workspace/toolchains/jdk-21.0.9+10
export ANDROID_HOME=/workspace/toolchains/android-sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_USER_HOME=/workspace/toolchains/android-user
export ANDROID_AVD_HOME=/workspace/toolchains/avd
export GRADLE_USER_HOME=/workspace/toolchains/gradle
export PATH="$JAVA_HOME/bin:/workspace/toolchains/host-tools/bin:$ANDROID_HOME/cmdline-tools/19.0/bin:$ANDROID_HOME/platform-tools:$PATH"

# Java does not consume HTTP(S)_PROXY by itself. Preserve the platform's proxy
# route and trust its provided CA without exposing authentication values.
export JAVA_TOOL_OPTIONS="$(python3 - <<'PY'
import os, urllib.parse
args=['-Djavax.net.ssl.trustStore=/workspace/toolchains/java-cacerts']
proxy=urllib.parse.urlsplit(os.environ.get('HTTPS_PROXY', os.environ.get('https_proxy','')))
if proxy.hostname:
    for scheme in ('http','https'):
        args += [f'-D{scheme}.proxyHost={proxy.hostname}', f'-D{scheme}.proxyPort={proxy.port or 80}']
args += ['-Dhttp.nonProxyHosts=localhost|127.*|[::1]']
print(' '.join(args))
PY
)"
export PATH="/workspace/toolchains/go/bin:$PATH"
export GOPATH=/workspace/toolchains/gopath
export GOCACHE=/workspace/toolchains/gocache
export GOTELEMETRY=off
