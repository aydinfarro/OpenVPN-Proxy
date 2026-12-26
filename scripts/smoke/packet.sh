#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
d=main/build/smoke
mkdir -p "$d/classes" "$d/dex"
jar="$ANDROID_HOME/platforms/android-37.0/android.jar"
javac --release 11 -cp "$jar" -d "$d/classes" scripts/smoke/PacketSmoke.java main/src/main/java/de/blinkt/openvpn/proxy/PacketTunnel.java
"$ANDROID_HOME/build-tools/36.0.0/d8" --min-api 24 --lib "$jar" --output "$d/dex" "$d"/classes/de/blinkt/openvpn/proxy/*.class
apk="${1:-main/build/outputs/apk/uiOvpn23/debug/main-ui-ovpn23-debug.apk}"
unzip -p "$apk" lib/x86_64/libpacket.so >"$d/libpacket.so"
adb -e wait-for-device
remote="/data/local/tmp/packet-$RANDOM-$$"
adb -e shell mkdir "$remote"
adb -e push "$d/libpacket.so" "$d/dex/classes.dex" "$remote/"
adb -e shell "chmod 444 $remote/classes.dex; CLASSPATH=$remote/classes.dex app_process -Djava.library.path=$remote /system/bin de.blinkt.openvpn.proxy.PacketSmoke"
