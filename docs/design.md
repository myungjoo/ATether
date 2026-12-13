# ATether design

Status: v1 (2026-12-11). Implements [requirements.md](requirements.md) v0.4; wire format in [protocol.md](protocol.md).

## 1. Overview

```
 PC (host client, Rust)                              Phone (relay, Kotlin)
+--------------------------------+                  +-------------------------------------+
| apps -> TUN (Wintun / utun)    |                  |  RelayService (foreground)          |
|        -> ipstack (TCP/UDP)  --+-- ALP over USB --+->  Session -> UpstreamIo (NIO)  ----+--> cellular
| apps -> SOCKS5 127.0.0.1:1080 -+   (AOA bulk)     |            DNS -> DnsResolver       |    (bound to the
|                                |   or TCP over    |  ProxyServer (HTTP/SOCKS5, Wi-Fi) --+     cellular Network)
| tray / menu bar UI             |   Wi-Fi Direct   |  UI, usage, pairing, Wi-Fi Direct   |
+--------------------------------+                  +-------------------------------------+
```

Every client flow ends at the host client or the phone's proxy server; the phone opens a new socket for it (re-origination, C-2). Client IP packets never leave the phone.

## 2. Decisions taken here

| ID | Decision |
|---|---|
| D-3 | Host captures system-wide through a TUN interface; a local SOCKS5 proxy is the fallback (`--mode socks`). |
| D-5 | v2 Wi-Fi uses a Wi-Fi Direct group with the phone as group owner. Local-Only Hotspot is not implemented. |
| D-7 | minSdk 29 (needed for `DnsResolver.rawQuery` and `WifiP2pConfig.Builder`); targetSdk 36. |
| D-8 | Phone: Kotlin, with the relay engine in a pure-JVM module (`relay-core`) so it is unit-testable on the desktop. Host: Rust (tokio, rusb/libusb, tun-rs, ipstack, tray-icon). |
| D-9 | Nothing in the code is carrier-specific. SKT is the reference test environment. |

## 3. Repository layout

```
android/                 Gradle project (AGP 8.7, Kotlin 2.1, Gradle 8.11)
  relay-core/            pure JVM library: ALP codec, sessions, NIO relay, proxy server
  app/                   Android app: service, AOA, Wi-Fi Direct, UI, storage
host/                    Rust crate "atether-host", binary "atether"
docs/                    requirements, design, protocol, testing
scripts/                 interop and end-to-end test helpers
```

## 4. Phone app

### 4.1 relay-core (pure JVM)

- `proto`: frame codec (incremental decoder with `SYNC` scanning, encoder), address encoding, auth helpers (HMAC-SHA256, pairing code).
- `Session`: one per link. A reader thread decodes frames and dispatches them without blocking; a writer thread drains a fair output queue (control frames first, then data round-robin across streams), batches frames into one write and applies the USB transfer rule (protocol §7) when the link is USB.
- `UpstreamIo`: one selector thread for all upstream `SocketChannel`s and `DatagramChannel`s of all sessions. Credit-based flow control per stream (protocol §4): it reads from an upstream socket only while the host has granted credit, and grants the host credit as bytes are written upstream.
- `Platform` interface: binds a channel to the upstream network, resolves names, runs raw DNS queries, reports upstream availability. The Android implementation uses the cellular `Network`; the JVM implementation (tests and the dev server) uses the default network.
- `PairingStore` and approval callback: looked up during the handshake.
- `ProxyServer` (v2): one listening port that serves HTTP proxy requests (CONNECT and absolute-URI requests), SOCKS5 (detected by the first byte `0x05`), and `GET /proxy.pac`. Upstream connections go through `UpstreamIo` and the same `Platform`.
- `Stats`: byte counters per session and in total; a listener receives deltas for usage accounting.
- `DevServer` (main class): the relay on a TCP port with auto-approved pairing, for interop tests on the desktop.

### 4.2 app (Android)

- `UsbAccessoryActivity`: receives `USB_ACCESSORY_ATTACHED` (accessory filter: manufacturer `ATether`, model `ATether Host`), hands the accessory to `RelayService` and finishes.
- `RelayService`: foreground service, type `connectedDevice`. Owns the cellular network request (`TRANSPORT_CELLULAR` + `NET_CAPABILITY_INTERNET`), `UpstreamIo`, the USB session, the Wi-Fi listeners and the proxy server; updates the notification (clients, throughput) every second while in use; sends `NOTICE` frames when the cellular network is lost or comes back.
- USB link: `UsbManager.openAccessory` gives a file descriptor; reads use a 16384-byte buffer. When the cable is unplugged the session ends; the service waits 2 minutes for the next accessory, then stops.
- Power (FR-C13): the partial wake lock, the Wi-Fi lock, the cellular request and the one-second tick are held only while a client uses the relay (a signed-in host client, a pairing request or an open proxy connection) and for 60 s after that. The next client brings the cellular network back (`Platform.awaitUpstream`, up to 5 s). Wi-Fi sharing stops after 10 minutes (5, 30 or never, set by the user) without a host client or proxy traffic. With neither Wi-Fi sharing nor a USB link the service stops after 2 minutes. An idle USB link keeps the service, without those locks: a phone already in accessory mode would not reopen the app. An inexact alarm ends the waiting when the phone sleeps. Starting Wi-Fi sharing again takes a tap in the app.
- Wi-Fi Direct (v2): `WifiP2pManager.createGroup` with `WifiP2pConfig.Builder` (stored network name and passphrase, both editable by the user; `DIRECT-AT-ATether` and a random passphrase by default; 5 GHz preferred, falls back to automatic band). The relay listens on the group owner address only: ALP on port 28900, proxy on 28901. Never on the cellular interface (NFR-6).
- Pairing: approval through a notification and an in-app dialog that shows the host name and the 6-digit code. Paired hosts are listed in the app and can be removed.
- Proxy access control (FR-W4, FR-W7): by default the Wi-Fi Direct passphrase is the access control (only group members can reach the proxy). Optionally the user sets a username and password; SOCKS5 then requires username/password authentication and HTTP requires `Proxy-Authorization: Basic`.
- Usage: per-day byte totals in `SharedPreferences` (key `yyyy-MM-dd`), saved every 10 s and on stop; month totals are sums. Optional daily and monthly limits: notification at 90 %, sharing stops at 100 % when auto-stop is on.
- Diagnostics (FR-C12): a log on disk in at most 2 MB (`LogFiles`: 256 KB segments, gzip once full, oldest deleted first), exported as a zip through the share sheet. It holds state changes and errors as they happen, one line a minute while in use (bytes, flows, failures by reason, clients, battery, temperature), what each standby or off period cost the battery and how much of it the CPU slept, Doze and screen changes, crashes, and why earlier processes ended. Nothing is logged on a timer in standby. A message that repeats more than 5 times a minute is counted instead (`RepeatFilter`). Destination addresses are logged only with verbose logging on, in a file of their own within the 2 MB.
- Debug builds only: an ALP listener on `127.0.0.1:28900` for testing through `adb forward` (emulator end-to-end tests).

## 5. Host client (Rust)

- `proto`: frame codec, the same test vectors as the Kotlin side.
- `mux`: the ALP client session. A reader task and a writer task over a `Link` (a pair of byte channels); stream objects implement `AsyncRead`/`AsyncWrite` (TCP) or send/receive datagrams (UDP); DNS queries return the raw response. `PING` every 5 s; 20 s of silence ends the session.
- `usb` (AOA): libusb through `rusb`. On Windows it uses the UsbDk backend when UsbDk is installed, so it can reach a phone that is bound to Windows' MTP driver; otherwise the default WinUSB backend. It probes only devices of known Android vendors (or `--usb-vid`): `GET_PROTOCOL` (51), the six identifying strings (52), `START` (53); then opens `18D1:2D00`/`2D01`, claims interface 0 and runs blocking bulk reads and writes on two threads. Bulk transfers call `libusb_bulk_transfer` directly so that data received before a timeout is not lost.
- `tcp` link: Wi-Fi mode, connects to `192.168.49.1:28900` (configurable).
- `tun` front-end: tun-rs creates the interface (`198.18.99.1/24`, MTU 1500); ipstack turns packets into TCP streams and UDP flows. TCP opens an ALP stream to the destination IP; UDP to port 53 goes through `DNS_QUERY`; other UDP opens a UDP stream. ICMP is not relayed (FR-C7 deferred).
- Routes and DNS: routes `0.0.0.0/1` and `128.0.0.0/1` (and `::/1`, `8000::/1` when the relay reports IPv6) through the TUN interface, so they win over any existing default route without deleting it. DNS: on Windows, the TUN adapter gets DNS server `198.18.99.53` and interface metric 1; on macOS, a `scutil` service entry with `OverridePrimary`. Every UDP/53 packet that reaches the TUN interface is answered through the phone, whatever DNS server it was sent to. On exit everything is removed (the Windows adapter is deleted; macOS routes and the `scutil` entry are removed), also on Ctrl+C.
- `socks` front-end: SOCKS5 `CONNECT` on `127.0.0.1:1080`; domain names are sent to the phone unresolved.
- Hygiene (NFR-2): optional blocklist (off by default) of host-OS probe and update domains, applied to DNS answers (NXDOMAIN) and to SOCKS domain requests.
- Identity: `client_id` and `secret` in `%APPDATA%\ATether\identity.json` or `~/Library/Application Support/ATether/identity.json`.
- UI: tray icon (Windows) or menu bar item (macOS) through `tray-icon`, showing state, pairing code, throughput and session totals, with Connect/Disconnect and Quit. `--headless` runs without it.
- Privileges: TUN mode needs administrator rights. On Windows the client relaunches itself elevated; on macOS it is started with `sudo`.

## 6. Failure handling

| Event | Behaviour |
|---|---|
| Cable unplugged | Both sides drop the session; the host polls for the phone every second and switches it to accessory mode again (FR-U4). |
| Host client restarted | New `SYNC` and `CLIENT_HELLO`; the relay drops the old session. |
| Cellular lost | Relay answers `OPEN` with status 2 and sends `NOTICE(1)`; existing upstream sockets fail on their own. |
| Network change (5G/LTE, new IP) | The relay binds new sockets to the new cellular `Network` (FR-C3). |
| Phone app killed | Host sees I/O errors or 20 s of silence and reconnects. |

## 7. Testing

- relay-core unit tests (JUnit): codec and test vectors, handshake and pairing, TCP and UDP relay to local servers over an in-memory link, flow control, resync after garbage, proxy server.
- Host unit tests (`cargo test`): codec and test vectors, mux against an in-process fake relay.
- Interop: `scripts/interop-test` starts `DevServer` (JVM) and the host client in SOCKS mode, and fetches through it.
- Emulator end-to-end: debug APK on the emulator, `adb forward tcp:28900 tcp:28900`, host client with `--link tcp:127.0.0.1:28900 --mode socks`.
- On the phone: Phase 0 metering tests (requirements §8) and NFR-1 with the real app.
