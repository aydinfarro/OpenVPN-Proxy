# OpenVPN Proxy for Android

An Android OpenVPN client with **phone-local SOCKS5 and HTTP proxies**, based on
[OpenVPN for Android](https://github.com/schwabe/ics-openvpn) v0.7.69.

The native client remains available: `.ovpn` import, multiple profiles, certificate
and username/password authentication, OpenVPN 2/3 engines, DNS and route settings,
per-app VPN selection, connection logs, traffic graphs, reconnect, and Android VPN
controls. This fork adds a **Connection** tab and its own application ID, so it can
be installed beside the upstream app. Android allows only one active VPN per user.

## Download the Android test build

[Download OpenVPN Proxy 0.2.0 APK](https://github.com/aydinfarro/OpenVPN-Proxy/releases/download/v0.2.0/OpenVPN-Proxy-0.2.0-debug.apk)
([GitHub release](https://github.com/aydinfarro/OpenVPN-Proxy/releases/tag/v0.2.0) → **Assets** → **OpenVPN-Proxy-0.2.0-debug.apk**).

This debug build requires 64-bit Android 7.0 or later (ARM64 or x86_64).
It was built from [d89f263](https://github.com/aydinfarro/OpenVPN-Proxy/tree/d89f263).
The APK signature and 51 automated tests passed. Live provider testing is pending.

SHA-256 `1049f5725894621c586fd3042f2b2767f06d3517f64d79fa579d06a3a08a0ef3`

## Use on your phone

1. Install the APK, then import your provider's `.ovpn` file on **Profiles**.
2. Open **Connection** and choose **VPN** for normal profile routing, or
   **Proxy** to tunnel only traffic sent to this app’s local proxy ports.
   VPN mode can also offer local ports. Disconnect before switching modes.
3. Select your profile. For a fresh login on a username/password profile,
   check **Ask for username and password on connect**. Leaving **Save password**
   unchecked clears the previously saved password when you submit the dialog.
4. Tap **Connect** and accept Android’s VPN permission prompt in either mode.
   Enter credentials on your phone. If the connection fails, open the log and
   look for the first error. Remove identifying information before sharing it.
5. In a proxy-aware app on the **same phone**, configure:

| Protocol | Address | Default port |
| --- | --- | --- |
| SOCKS5 TCP | `127.0.0.1` | `10808` |
| HTTP / HTTPS CONNECT | `127.0.0.1` | `10809` |

Use remote/proxy-side DNS in SOCKS5 clients (`socks5h://` in clients that support
that URI). An app that resolves names before sending a SOCKS request controls its
own DNS lookup. There is no system-wide Android SOCKS setting; configure each
client app. Loopback ports cannot be reached by other Wi-Fi devices.

The proxy starts only after this client's VPN connects. Both outbound sockets and
DNS requests are explicitly bound to Android's VPN `Network`; there is no direct
network fallback. Existing sessions close on VPN disconnect, pause, network loss,
or proxy stop. Listeners restart after reconnection. Routing mode changes require
a disconnected VPN. The fork always includes its own package in the VPN so proxy
traffic cannot be excluded through the profile's app list. Server/profile route
restrictions still apply.

## Check proxy-only routing on Android

Use a full-tunnel profile with a different public IP from your normal connection.
Select **Proxy** while disconnected and tap **Connect**.
The Connection tab should show **Running through your VPN**.
With curl in Termux on the same phone, compare these three requests.

```sh
curl -4 --max-time 15 https://api.ipify.org
curl --max-time 15 --proxy socks5h://127.0.0.1:10808 https://api.ipify.org
curl --max-time 15 --proxy http://127.0.0.1:10809 https://api.ipify.org
```

The first request should use your regular connection. Both proxy requests should
show a VPN exit IP and increase the traffic counters. Disconnect the VPN and
repeat. The two proxy requests should fail while the direct request still works.
If the ports were changed, use the saved numbers shown in the app.

## Current scope

- Android **7.0 / API 24 or newer**; ARM64 and x86_64 builds.
- Configurable independent SOCKS5 and HTTP ports, enable/stop controls, copyable
  endpoints, active connection count, and upload/download counters.
- Up to 32 simultaneous TCP sessions; 15-second handshake and 5-minute socket
  idle timeouts. Counters reset when listeners restart.
- SOCKS5 CONNECT supports domain names, IPv4, and IPv6 destinations. UDP ASSOCIATE
  and BIND are explicitly rejected. This is not a V2Ray/Xray protocol client.
- HTTPS CONNECT relays TLS unchanged. Plain HTTP supports absolute-form requests
  with fixed-length bodies and closes each connection after its response.
  Chunked request uploads and `Expect: 100-continue` are explicitly rejected;
  chunked responses and traffic inside CONNECT tunnels are passed through.
- Loopback listeners use no authentication: **any app on the phone** can use them
  while enabled. There is no LAN sharing option.
- Use normal VPN mode plus Android's “Block connections without VPN” if you need
  device-wide blocking. Proxy-only mode intentionally leaves other apps outside
  the VPN and should not be combined with device-wide lockdown.

## Build

Clone with native source dependencies:

```sh
git clone --recurse-submodules https://github.com/aydinfarro/OpenVPN-Proxy.git
cd OpenVPN-Proxy
```

Requirements: JDK 21, Android SDK command-line tools, SWIG 4.3.1, and the packages
installed by `scripts/setup-android.sh`. SDK/NDK downloads retain Google's license
and integrity checks. Set `ANDROID_HOME` and have `sdkmanager`, `swig`, and Java on
`PATH`; Android Studio can also open the root project.

```sh
./scripts/setup-android.sh
./gradlew :proxy-core:test :main:testUiOvpn23DebugUnitTest
./gradlew :main:assembleUiOvpn23Debug
```

The APK is under `main/build/outputs/apk/`; `output-metadata.json` lists its exact
filename. A debug build is installable but is not a production/store-signed
release. Keep a private release keystore outside Git when preparing distribution.

For a faster ARM64-only build:

```sh
./gradlew :main:assembleUiOvpn23Debug -Pabis=arm64-v8a
```

The default includes `arm64-v8a,x86_64`. Gradle and all native submodule
revisions are pinned. The chart library is built from its pinned source rather
than requiring JitPack. Four Gradle workers limit resource usage.

In this Codex Cloud workspace, run `./scripts/cloud-setup.sh` to refresh the
workspace-local toolchain, then `source scripts/cloud-env.sh` before Gradle or
ADB commands. The helper keeps proxy routing and certificate verification
enabled and does not store credentials. Use the existing checkout; no extra
worktree is needed.

## Tests and architecture

`proxy-core` contains the platform-independent proxy engine and real loopback
socket tests: SOCKS domain/IPv4/IPv6 addressing, HTTP rewriting, CONNECT and TCP
half-close, protocol rejection, failed VPN connector behavior, bind rollback, and
shutdown. No VPN credentials or external endpoints are used by these tests.

`LocalProxyController` runs inside the existing `OpenVPNService`, binds outgoing
sockets/DNS to the VPN, and owns persistent settings. The UI uses a UID-checked
internal AIDL API; it does not depend on cross-process shared-preference caches.
No additional foreground service is needed. Native OpenVPN protocol and crypto
implementations are unchanged. Existing upstream tests exercise profile parsing,
configuration, and other client behavior.

An emulator/UI smoke check and JVM tests do not establish interoperability with
your VPN provider. Before relying on the app, test profile import, authentication,
TCP and UDP OpenVPN transports, both IP families, device sleep, reconnection,
network changes, and proxy traffic on your physical phone. Confirm that proxied
requests fail during disconnect and that the observed egress is the VPN server.

## License and provenance

This is an independent fork, not an official OpenVPN product. See
[UPSTREAM.md](UPSTREAM.md), [LICENSE](LICENSE), [doc/LICENSE.txt](doc/LICENSE.txt),
and the retained in-app library notices. OpenVPN for Android is GPL-2.0-or-later
with the upstream linking exceptions/additional terms. Corresponding source,
including this fork's changes and pinned native dependencies, must accompany
distribution as required by those licenses. The original documentation remains
in [README.upstream.md](README.upstream.md).
