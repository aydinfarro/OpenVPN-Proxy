#!/usr/bin/env bash
# Run only on a disposable Android emulator. Keep installed profiles and app data.
set -euo pipefail
if [[ $# != 2 ]]; then
    echo "Usage: $0 previous.apk update.apk" >&2
    exit 2
fi
tools="${ANDROID_HOME:?}/build-tools/36.0.0"
package=io.github.aydinfarro.openvpnproxy.rust
check_apk() {
    local apk=$1 metadata
    "$tools/zipalign" -c 4 "$apk" || return 1
    metadata=$("$tools/aapt" dump badging "$apk") || return 1
    [[ "$metadata" == "package: name='$package' "* ]] || return 1
    [[ "$metadata" != *"application-testOnly"* ]] || return 1
    "$tools/apksigner" verify --print-certs "$apk" |
        sed -n 's/^Signer #1 certificate SHA-256 digest: //p'
}
old=$(check_apk "$1")
new=$(check_apk "$2")
[[ -n "$old" && "$old" == "$new" ]] || { echo "Signing identity mismatch" >&2; exit 1; }
code() {
    "$tools/aapt" dump badging "$1" | sed -n "s/^package: .*versionCode='\([0-9]*\)'.*/\1/p"
}
before=$(code "$1")
after=$(code "$2")
(( after > before )) || { echo "Version code must increase" >&2; exit 1; }
echo "Verified signatures, alignment and package for $before -> $after"
adb -e wait-for-device
until [[ $(adb -e shell getprop sys.boot_completed | tr -d '\r') == 1 ]]; do sleep 8; done
install_apk() {
    adb -e install --no-streaming -r "$1"
    adb -e shell dumpsys package "$package" | grep -F "versionCode=$2 "
}
install_apk "$1" "$before"
install_apk "$2" "$after"
launch=$(adb -e shell am start -W -n "$package/de.blinkt.openvpn.activities.MainActivity")
printf "%s\n" "$launch"
grep -q "^Status: ok" <<< "$launch"
