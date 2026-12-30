# OpenVPN Proxy for Android

An Android OpenVPN client with **phone-local SOCKS5 and HTTP proxies**, based on
[OpenVPN for Android](https://github.com/schwabe/ics-openvpn) v0.7.69.

The native client remains available: `.ovpn` import, multiple profiles, certificate
and username/password authentication, OpenVPN 2/3 engines, DNS and route settings,
per-app VPN selection, connection logs, traffic graphs, reconnect, and Android VPN
controls. This fork adds a **Home** tab and its own application ID, so it can
be installed beside the upstream app. Proxy mode does not occupy Android’s VPN slot.

## Android 2.1 Preview 3 · Map and profile picker

[Download the signed preview APK](https://github.com/aydinfarro/OpenVPN-Proxy/releases/download/v2.1.0-preview03/OpenVPN-Proxy-2.1.0-preview03.apk) · [Release notes](https://github.com/aydinfarro/OpenVPN-Proxy/releases/tag/v2.1.0-preview03)

**Using 2.1 Preview 1 or 2?** Install Preview 3 directly over it to keep your profiles. While disconnected, tap the server row on Home to search and select a profile without switching tabs. Tap Connect to start.

<img src="docs/preview03/proxy.png" alt="Proxy with speed gauges in dark mode" width="30%"> <img src="docs/preview03/home.png" alt="VPN Home in light mode" width="30%"> <img src="docs/preview03/import.png" alt="Profile import in dark mode" width="30%">

Android UI renders with simulated connection status, sample profiles and example speeds. The map uses [Natural Earth](https://www.naturalearthdata.com/) public domain outlines stored on the phone. It highlights a country inferred from the profile name. The marker is illustrative and does not verify server location. The gauges show live throughput in Mbps on a nonlinear scale.

**Coming from RC3?** Install OpenVPN Proxy 2.1 alongside RC3. This debug build uses a different signing key and a separate package ID. Leave RC3 installed to keep its profiles. Stop RC3 before testing, import your original `.ovpn` file in 2.1 and enter credentials on the phone. Requires Android 7+ on ARM64 or x86_64.

- **Home** lets you choose VPN or Proxy, then connect. In Proxy mode, configure a phone app to use SOCKS5 at `127.0.0.1:10808` or HTTP CONNECT at `127.0.0.1:10809` by default. Other apps keep their normal route.
- **Servers** searches imported profiles. Tap a star to save a favorite or the gear to edit. Flags are hints from country names in profile titles. **Fastest → Measure** opens direct TCP connections to eligible servers while disconnected. It measures connection time to the first enabled endpoint, skips UDP and configured upstream proxies, and sends no VPN credentials. **Use fastest** selects the quickest measured match for Home.
- **Check public IP** asks before contacting api.ipify.org via the VPN or the local HTTP proxy. It is unavailable in SOCKS-only Proxy mode.
- **Stats** shows elapsed time, traffic and local blocking totals. Sessions count connected intervals, so a reconnect starts another interval. Counts are estimates and an abrupt process exit can lose the current session.

Build this preview with `./gradlew -PsideBySide :main:assembleUiOvpn23Debug`. Keep your own signing key for subsequent upgrades.

## Android 2.0 RC3 · Optional ad blocking

[Download the signed Android APK](https://github.com/aydinfarro/OpenVPN-Proxy/releases/download/v2.0.0-rc03/OpenVPN-Proxy-2.0.0-rc03.apk) · [Release](https://github.com/aydinfarro/OpenVPN-Proxy/releases/tag/v2.0.0-rc03) · [Previous 0.4.0 build](https://github.com/aydinfarro/OpenVPN-Proxy/releases/tag/v0.4.0)

Install over RC2 to keep your profiles. This test build uses the same debug packaging and development signing certificate. [Previous RC2 build](https://github.com/aydinfarro/OpenVPN-Proxy/releases/tag/v2.0.0-rc02).

For a fresh install, add **OpenVPN Proxy 2** alongside the original app on a 64-bit ARM64 or x86_64 device running Android 7 or later. OpenVPN Proxy 2 has separate storage. Import the profile again and enter credentials on the device. Stop the original app's connection before using the same ports in both apps.

SHA-256 `9be2ea32f858ca1ffd7ca5db0a63fa2e8a380879dda8539510645f82f0379306`

This development branch replaces the Go packet stack with Rust and smoltcp. The phone's Connect screen uses Kotlin and Jetpack Compose. Profile editing, Activity, Settings, Android VPN integration, the Quick Settings tile and OpenVPN 2/3 are retained. The standalone SOCKS5 and HTTP listeners, DNS and byte counters run in Rust. VPN mode's optional local listeners use the existing Java adapter bound to Android's VPN network.

The Connect screen shows live proxy download and upload rates. A connected OpenVPN tunnel alone no longer triggers the proxy ready indicator. The app checks whether the local listeners have started. Status checks and settings saves run off the UI thread.

The Rust proxy allows up to eight 512 KiB receive windows. Other sessions use 256 KiB. Together with 256 KiB send windows, this caps TCP buffer allocations at 18 MiB across 32 sessions, up 2 MiB from alpha02. A busy client no longer causes repeated parsing of other clients’ partial requests.

In a local SOCKS5 benchmark with a simulated peer serviced every 12 ms, median throughput increased from 14.18 MiB/s on alpha02 to 24.00 MiB/s on RC1. Each version ran three sets of five 4 MiB downloads on the same host. These figures measure the proxy stack. Phone speed depends on the network, encryption and provider.

Run the synthetic benchmark from `rust-core` with `cargo test --release --locked throughput -- --ignored --nocapture`. The timing test runs separately from the correctness tests.

DNS uses UDP inside the tunnel with up to four addresses per query. Large replies requiring TCP may fail. There is no system DNS fallback for proxy requests.

## Ad blocking

While disconnected, choose **Connect → VPN or Proxy → Ad blocking** and select a filter. Tap **Save settings** or **Connect**. The choice applies to every profile. Filtering is off by default.

| Filter | Where it works | How it works |
| --- | --- | --- |
| Off | Both | Retains the normal DNS configuration. |
| On device | Proxy | Rejects names in a [60-domain starter list](rust-core/src/ad_domains.txt) and their subdomains before DNS. The counter shows requests blocked since the listener started. Switching to VPN clears this choice. |
| AdGuard DNS | Both | Sends DNS queries to AdGuard’s public ad and tracker filtering resolvers through the VPN. |
| AdGuard Family DNS | Both | Adds adult domain filtering and SafeSearch where supported. |

For local filtering, send domain names with SOCKS5 remote DNS or HTTP CONNECT. Direct IP requests bypass local matching. AdGuard receives DNS queries instead of the usual resolver. Private names may fail and some providers block external DNS. The DNS modes rely on the VPN tunnel for transport protection and do not add DNS-over-HTTPS. Apps using independent DNS can bypass DNS filtering. Domain blocking cannot reliably remove ads served from the same domain as the content. No HTTPS inspection or certificate installation is required.

The proxy checks listening sockets only when a connection is ready. The disconnected Connect screen polls every three seconds, while active status and speed updates remain once per second.

## Use on your phone

1. Install the APK. Tap **Import .ovpn file** on first launch or use **Profiles** to add another server.
2. Open **Connect** and choose **VPN** for normal profile routing, or
   **Proxy** to tunnel only traffic sent to this app’s local proxy ports.
   VPN mode can also offer local ports. Disconnect before switching modes.
3. Select your profile. For a fresh login on a username/password profile,
   open **Connection options** and check **Ask for login each time**. Leaving **Save password**
   unchecked clears the previously saved password when you submit the dialog.
4. Tap **Connect**. Only VPN mode requests Android VPN permission.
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

The local ports start when OpenVPN finishes connecting. In **Proxy** mode,
the client exchanges IP packets with OpenVPN through a private socket pair.
It installs no Android network interface, routes, or DNS settings. Proxy requests
use the internal stack for TCP and DNS, including lookups for HTTP CONNECT.
With DNS filtering disabled, the stack uses DNS addresses supplied by the profile or server. If none are
supplied, it uses Cloudflare DNS (1.1.1.1 or 2606:4700:4700::1111) through
OpenVPN. There is no direct network fallback. The provider must allow the
requested destinations. Android per-app and split-route rules apply in VPN mode.

In **VPN** mode, optional local listeners use the Android VPN network for TCP
and DNS. Both modes stop listeners on disconnect. Any app on the phone can
access enabled ports without authentication.

## If the connection stalls

A log ending at `TCP_CONNECT` means the TCP connection has yet to complete.
Leave it running until a timeout, retry, or explicit error appears. Compare
Wi-Fi and mobile data, and confirm the profile’s transport and port with your
provider. A management `signal SIGINT` means the client received a stop request.
Check for `AUTH_FAILED` before assuming a login issue. Never share credentials,
keys, or unredacted logs.

## Check proxy-only routing on Android

Use a full-tunnel profile with a different public IP from your normal connection.
Select **Proxy** while disconnected and tap **Connect**.
The Connect tab should show **Local proxy is running**.
With curl in Termux on the same phone, compare these three requests.

```sh
curl -4 --max-time 15 https://api.ipify.org
curl --max-time 15 --proxy socks5h://127.0.0.1:10808 https://api.ipify.org
curl --max-time 15 --proxy http://127.0.0.1:10809 https://api.ipify.org
```

The first request should use your regular connection. Both proxy requests should
show a VPN exit IP and increase the traffic counters. Disconnect OpenVPN and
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
git clone --branch v2-rust --recurse-submodules https://github.com/aydinfarro/OpenVPN-Proxy.git
cd OpenVPN-Proxy
```

Build on Linux x86_64 with Rust 1.90.0 (rustup), JDK 21, Android SDK command-line tools, SWIG 4.3.1, and the packages
installed by `scripts/setup-android.sh`. SDK/NDK downloads retain Google's license
and integrity checks. Set `ANDROID_HOME` and have `sdkmanager`, `swig`, and Java on
`PATH`; Android Studio can also open the root project.

```sh
rustup toolchain install 1.90.0 --profile minimal --target aarch64-linux-android,x86_64-linux-android
(cd rust-core && cargo test --locked)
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

`LocalProxyController` runs inside the existing `OpenVPNService`, owns the local
listeners and persists settings. The Rust static library is linked with a small JNI bridge in
`scripts/packet-stack.sh`. A bounded poll loop handles proxy sessions over the
private packet socket. Run `(cd rust-core && cargo test --locked)` for the
paired IPv4 and IPv6, protocol and DNS tests. After building, run
`bash scripts/smoke/packet.sh [path-to-apk]` with a disposable x86_64 emulator to exercise
the packaged library. See [dependency licenses](main/src/main/assets/packet-stack-licenses.txt).
The UI uses a UID-checked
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


## Check an Android upgrade

Run `scripts/smoke/upgrade.sh previous.apk update.apk` on a disposable Android emulator with Android SDK Build Tools 36.0.0. The script verifies both APKs, checks package and signing identity, installs both in order without clearing data and starts the app. A failed installation prints the Android package manager error.
