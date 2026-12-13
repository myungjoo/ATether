# Requirements: ATether

Status: v0.4 (2026-12-11). All decisions in §10 are taken; the design is in [design.md](design.md) and the wire protocol in [protocol.md](protocol.md).

## 1. Background

Korean carriers (SKT, KT, LG U+) meter "shared data" (공유 데이터: tethering and hotspot traffic) as a separate quota, much smaller than the regular data allowance, even on "unlimited" plans. Traffic that a PC sends through Android's built-in USB tethering or Mobile Hotspot is charged against that shared quota.

The reference environment for this project is SKT on a Samsung Galaxy Z Fold8. KT and LG U+ are expected to behave similarly, but each must be verified separately (D-9).

What is known about how the split is made. These are community reports, not verified (see §11):

- When Android system tethering turns on, the firmware switches the tethered traffic to a separate tethering (DUN) APN, which the network meters separately.
- Editing APN types (adding `dun` to the default APN) used to avoid this. One UI 8.5 firmware reportedly counts that case as tethering too, so detection is at least partly on the device and tied to the system tethering function.
- Some users suspect hop-count (TTL) detection as an extra signal. Unconfirmed.
- Desktop-plus-APK tools that "make the PC's traffic look like the phone app's own traffic" (ADB-based) are reported to work. At least one report says Every Proxy-type workarounds do not work on SKT. Those proxy apps are usually used *with the system hotspot turned on*, which by itself would move traffic onto the tethering path (hypothesis H2 below).

## 2. Goal

Share the phone's cellular internet connection with other devices (v1: a PC over USB; v2: devices over Wi-Fi) so that the traffic is carried as the app's own traffic on the phone's regular internet APN and is not counted as shared data.

### Working hypotheses (to be proven in Phase 0)

- **H1**: Traffic that a user-space app on the phone originates from its own sockets, while no system tethering function is active, is metered as regular data.
- **H2**: Turning on any system tethering function (USB tethering, Mobile Hotspot, Bluetooth tethering) moves metering to the shared quota, whichever app generates the traffic.
- **H3**: A Wi-Fi Direct group or a Local-Only Hotspot created by an app does not count as system tethering for metering.

If H1 fails, the project stops: no design can meet the goal without root or changes on the network side. If H3 fails, v2 needs a different Wi-Fi approach (D-5).

## 3. Principles and hard constraints

- **C-1 Never use Android system tethering.** Do not turn on USB tethering, Mobile Hotspot or Bluetooth tethering, and do not call the tethering APIs.
- **C-2 Re-originate, do not forward.** The phone app terminates each client connection or flow and opens its own socket upstream. Client IP packets are never forwarded as they are, so TTL, IP ID, TCP options and window behaviour are the phone's own.
- **C-3 Upstream is cellular only.** The app requests the cellular network explicitly and binds every upstream socket to it, even when the phone is also on Wi-Fi.
- **C-4 No root and no privileged permissions.**
- **C-5 Open source, side-loaded APK.** Source code and release builds (APK, host client installers) are published in this repository under AGPL-3.0. Google Play distribution is not a goal; its policies would likely block the app.
- **C-6 Not an open proxy.** The relay accepts clients only on the USB link or the local Wi-Fi link, and only after authentication.

## 4. Scope and phases

| Phase | Content | Exit criterion |
|---|---|---|
| Phase 0: feasibility spike | Measure metering behaviour on the real phone and plan with throwaway prototypes (§8) | H1 confirmed; transport throughput measured |
| v1: USB | Phone app and PC host client connected by a USB cable | All v1 MUST requirements met; NFR-1 acceptance test passes over USB |
| v2: Wi-Fi | Add a Wi-Fi link: devices join a Wi-Fi network created by the phone app | All v2 MUST requirements met; NFR-1 passes over Wi-Fi |

Out of scope: root-based solutions, APN editing, changes on the carrier side, iOS, running the relay as a service for other people's devices. Devices that can neither run the host client nor use a proxy (TVs, game consoles) are out of scope (D-6). An encrypted tunnel to an exit server is out of scope (D-4).

## 5. Environment

| Item | Value | Status |
|---|---|---|
| Phone | Samsung Galaxy Z Fold8, Korean SKT model (reference device) | given |
| Phone OS | One UI 9; Android base version to be checked on the device | TBC |
| Carrier and plan | SKT (reference); plan name, regular-data allowance, shared-data quota, fair-use speed limit | TBC |
| Other carriers | KT, LG U+ (D-9) | to be verified |
| Host (PC) | Windows 11 x64 and macOS (D-2) | given |
| macOS host details | Apple Silicon assumed; minimum macOS version | TBC |
| Cable | USB-C, USB 3.x capable | assumed |

## 6. Functional requirements

Priorities: MUST, SHOULD, MAY.

### 6.1 Common (phone app)

- **FR-C1** MUST: Start and stop sharing from the app and from its persistent notification.
- **FR-C2** MUST: Run as a foreground service that keeps working with the screen off and the app in the background. The app guides the user through Samsung battery-optimisation exemptions.
- **FR-C3** MUST: Bind every upstream socket to the cellular network (C-3) and follow network changes (5G/LTE switch, IP change, handover) without user action. Existing connections may drop; new ones must work within 5 s.
- **FR-C4** MUST: Relay TCP to any port, to IPv4 and IPv6 destinations.
- **FR-C5** MUST: Relay UDP (DNS, QUIC/HTTP3, games, voice and video calls).
- **FR-C6** MUST: Resolve DNS on the phone over cellular. Host DNS queries never reach a resolver chosen by the host OS without passing through the relay.
- **FR-C7** SHOULD: Relay ICMP echo (ping) where Android allows unprivileged ICMP sockets; otherwise report it as unsupported. Deferred: not in the first release.
- **FR-C8** MUST: Show live status: link state, connected clients, upload and download throughput, bytes this session.
- **FR-C9** MUST: Keep usage totals per day and per month (bytes up and down), stored on the phone.
- **FR-C10** SHOULD: Optional daily and monthly usage limits with a warning and an automatic stop, so the user stays within the plan's regular-data or fair-use limits.
- **FR-C11** MUST: Authenticate clients: pairing on first connection, a token afterwards. Unauthenticated clients are rejected.
- **FR-C13** MUST: While nobody uses the relay it holds no wake lock, Wi-Fi lock or cellular request, and sharing turns itself off after a short time. Turning it on again may need a user action on the phone.
- **FR-C12** SHOULD: Diagnostics log (connection counts, errors) exportable as a file. It contains no payload and, by default, no visited host names.

### 6.2 v1: USB

- **FR-U1** MUST: Phone and PC communicate over the USB cable without system USB tethering (C-1), using the **Android Open Accessory (AOA)** protocol (D-1): the host client switches the phone into accessory mode and talks to the phone app over USB bulk endpoints. The product never needs Developer options, USB debugging or adb.
- **FR-U2** MUST: The host client captures all host traffic system-wide through a virtual network interface (Wintun on Windows, utun on macOS) and carries it over the USB link, so the experience matches USB tethering with no per-app proxy setup.
- **FR-U3** SHOULD: The host client also offers a local SOCKS5/HTTP proxy that works without the virtual interface, as a fallback and for debugging.
- **FR-U4** MUST: Plugging in the cable with the host client running is enough to connect. Unplugging and replugging recovers automatically within 10 s.
- **FR-U5** MUST: The host client has a tray (Windows) or menu bar (macOS) UI: connect and disconnect, status, throughput.
- **FR-U6** MUST: When sharing stops or the link drops, the host's original network configuration (routes, DNS) is restored; no dead default route is left behind.
- **FR-U7** SHOULD: The phone charges while connected.
- **FR-U8** MUST: The phone app opens automatically when the host client puts the phone into accessory mode (accessory filter in the manifest). The user approves "always open with this app" once; after that no tap on the phone is needed.
- **FR-U9** MUST: One-time host setup is documented and minimal. To switch the phone into accessory mode, the host must send USB control requests to the phone while Windows has it bound to the MTP driver. On Windows the host client therefore uses the UsbDk filter driver (signed, Apache-2.0), installed once with administrator rights; it reaches the phone in both modes without replacing the MTP driver. The setup guide must tell users to restart after installing UsbDk and warn about the blue screen seen once on reconnecting a phone (cause not confirmed). Without UsbDk, the fallback is binding WinUSB with Zadig to the phone's interface and to the accessory IDs (`18D1:2D00`, `18D1:2D01`), which disables MTP file transfer on that PC. On macOS no driver is needed; the virtual interface and route changes need administrator rights (`sudo`).
- **FR-U10** MUST: The USB link multiplexes all flows over one bulk pipe with per-flow flow control, so a bulk download does not stall interactive flows (no head-of-line blocking across flows).

### 6.3 v2: Wi-Fi

- **FR-W1** MUST: The phone provides a Wi-Fi network for clients without the system Mobile Hotspot (C-1). Default approach: a Wi-Fi Direct group with the phone as group owner, which clients join like a normal access point ("legacy client"). Alternative: Local-Only Hotspot (D-5).
- **FR-W2** SHOULD: The SSID and passphrase stay the same across sessions (Wi-Fi Direct allows a `DIRECT-xy…` name with a chosen passphrase), and the user can edit both; 5 GHz preferred.
- **FR-W3** MUST: Clients running the host client (PCs) get the same system-wide capture as in v1, carried over the Wi-Fi link.
- **FR-W4** MUST: Clients without the host client (phones, tablets, other laptops) can use the relay through a proxy setting (D-6): an HTTP proxy with CONNECT and a PAC file, which phones and tablets can set in their Wi-Fi settings, and SOCKS5 for desktop apps. Known limits of this mode: TCP only (no UDP, so no QUIC or most games and calls), and apps that ignore the system proxy do not work. Devices that support neither the host client nor a proxy are out of scope. Access control for this mode: by default the Wi-Fi passphrase (only group members reach the proxy); optionally a username and password (SOCKS5 username/password, HTTP `Proxy-Authorization: Basic`) for clients that support it.
- **FR-W5** MUST: At least 4 clients at the same time.
- **FR-W6** SHOULD: USB and Wi-Fi links can be used at the same time.
- **FR-W7** MUST: The Wi-Fi link uses WPA2 or WPA3. Host clients still authenticate (FR-C11); proxy-mode clients are controlled as described in FR-W4.
- **FR-W8** MUST: The host client's routes exclude the Wi-Fi link's own subnet, so the tunnel does not loop into itself.

## 7. Non-functional requirements

- **NFR-1** MUST (primary): **Not counted as shared data.** Acceptance test: read the T world counters, transfer at least 2 GB through the app (mix of download and upload: browsing, a large file, video), wait until the counters settle (at least 24 h or until stable), read them again. The shared-data counter rises by less than 1% of the volume transferred and regular data rises by about the volume transferred. Run it for each transport (USB, Wi-Fi) and again after every One UI update. Results are recorded per carrier, phone model and One UI version, so users of other carriers and phones can contribute results.
- **NFR-2** SHOULD: **Traffic hygiene** (little observable difference from the phone's own traffic). Re-origination (C-2) covers the IP and TCP layers. In addition, the host client:
  - sends all DNS through the phone, with no DNS leaks from the host OS (optionally DNS over HTTPS);
  - can block host-OS connectivity probes and update or telemetry endpoints that reveal a desktop OS (for example Windows NCSI `msftconnecttest.com`, Windows Update). Off by default; the list is user-editable;
  - passes TLS and HTTP through unchanged (no interception), so desktop User-Agent strings and TLS fingerprints stay visible to deep packet inspection. Hiding those would need an encrypted tunnel to an exit server, which is out of scope for v1 and v2 (D-4) and is kept as a future option if R-2 happens.
- **NFR-3** MUST: **Performance.** Targets, to be confirmed after the Phase 0 measurements:
  - USB downlink at least 300 Mbit/s and uplink at least 100 Mbit/s when the cellular link allows. If S-6 shows that accessory mode runs only at USB 2.0 High Speed, the downlink target becomes 250 Mbit/s;
  - added round-trip latency at most 5 ms median over USB, 15 ms over Wi-Fi;
  - at least 1,000 concurrent TCP connections and 200 UDP flows.
- **NFR-4** MUST: **Reliability.** An 8-hour session runs without manual intervention, crashes or memory growth.
- **NFR-5** SHOULD: **Phone resources.** The relay uses at most 15% of one CPU core at 100 Mbit/s and causes no sustained thermal throttling at that rate.
- **NFR-6** MUST: **Security.** The relay listens only on the USB link or the local Wi-Fi interface, never on the cellular interface. Only authenticated clients; no remote management.
- **NFR-7** MUST: **Privacy.** No analytics, no third-party servers, no cloud dependency.
- **NFR-8** MUST: **Compatibility.** Android target SDK is the latest stable release; minSdk 29 (Android 10) unless D-7 changes it. Host client on Windows 11 x64 and macOS (Apple Silicon assumed; minimum version TBC). No paid code signing: on Windows only the WinUSB binding needs a driver install, and macOS builds are not notarised (users approve them in Gatekeeper).
- **NFR-10** MUST: **Licensing.** The project is AGPL-3.0. Every dependency and every bundled binary (for example the Wintun driver) must have a licence that allows redistribution with AGPL-3.0 code; check this before adding it.
- **NFR-9** MUST: **Coexistence.** Normal phone use (calls, other apps, Korean banking and security apps) keeps working while sharing is on. The AOA transport needs no Developer options or USB debugging, so it does not trigger the developer-mode checks of Korean financial apps. Side-loading the APK needs Samsung Auto Blocker off at install time; whether Auto Blocker also blocks AOA is checked in S-7.

## 8. Phase 0: verification plan

Read the shared-data and regular-data counters in T world before and after each test. Measure the counters' update lag first.

| ID | Test | Expected if the hypotheses hold |
|---|---|---|
| S-0 | Read the counters twice, 1 h apart, with no tethering and minimal phone use | Learn counter lag and granularity |
| S-1 | System USB tethering, transfer 1 GB | Shared data +1 GB (baseline; validates the measurement) |
| S-2 | System tethering off; PC to phone through `adb forward` to an off-the-shelf SOCKS5 server app on the phone; transfer 1 GB. ADB is a measurement shortcut only, turned off after the test; the product uses AOA | Regular data +1 GB, shared data about 0 (H1) |
| S-3 | System Mobile Hotspot on; the same SOCKS5 proxy used over the hotspot Wi-Fi | Shared data rises (H2); would explain the reported proxy-app failures |
| S-4 | Wi-Fi Direct group (no hotspot) and SOCKS5 proxy on the group owner address | Shared data about 0 (H3, Wi-Fi Direct) |
| S-5 | Local-Only Hotspot and proxy | Shared data about 0 (H3, Local-Only Hotspot) |
| S-6 | Throughput and latency of an AOA prototype (bulk loopback between host and app) and of Wi-Fi Direct; record whether accessory mode runs at USB 2.0 High Speed or SuperSpeed | Input to the NFR-3 targets |
| S-7 | AOA mode switch and app launch with Samsung Auto Blocker on and off, on Windows and macOS | AOA works with Auto Blocker on; otherwise document the needed setting |

During each test, also note whether the phone shows any tethering or hotspot indicator or notification.

## 9. Risks

- **R-1 Terms of service.** A carrier's terms may treat this as prohibited tethering. Possible outcomes include throttling, extra charges or line restrictions. Each user carries this risk; the README must say so plainly.
- **R-2 Network-side detection.** Detection may move to the network (deep packet inspection of desktop-OS traffic, TLS fingerprints, traffic patterns). Mitigation: NFR-2 hygiene; an exit tunnel later (D-4).
- **R-3 Firmware updates.** One UI updates may add device-side detection of app-level relays. Mitigation: re-run NFR-1 after every update.
- **R-4 Android platform restrictions.** Foreground-service type rules, background limits, Samsung app sleeping, local-network access permission in newer Android releases, and Samsung Auto Blocker blocking USB commands and side-loading.
- **R-5 AOA on this phone.** Samsung may restrict accessory mode (for example through Auto Blocker), and accessory mode may be limited to USB 2.0 speed (about 300 Mbit/s in practice), capping the USB link below the cellular speed. Checked in S-6 and S-7; the fallback is ADB, which conflicts with banking apps.
- **R-6 Fair-use limits.** Daily caps or speed limits on "unlimited" plans apply to regular data and may be reached sooner.

## 10. Decisions

| ID | Question | Options | Recommendation | Decision |
|---|---|---|---|---|
| D-1 | USB transport | ADB / AOA / both | ADB first, AOA before v1 is done | **AOA only, from the start** (2026-12-11) |
| D-2 | Host OSes | Windows / plus macOS / plus Linux | Windows only for v1 | **Windows and macOS** (2026-12-11) |
| D-3 | Host capture | System-wide (virtual interface) / proxy only | System-wide, with proxy as fallback | **System-wide (TUN), SOCKS5 fallback** (design) |
| D-4 | Stealth level | Re-origination only / plus traffic hygiene / plus encrypted exit tunnel | Plus hygiene | **Re-origination plus traffic hygiene**; exit tunnel out of scope (2026-12-11) |
| D-5 | v2 Wi-Fi method | Wi-Fi Direct group / Local-Only Hotspot | Wi-Fi Direct (stable SSID, 5 GHz), subject to S-4 | **Wi-Fi Direct group** (design) |
| D-6 | v2 clients | PCs with host client / plus proxy-capable devices / plus devices without proxy support | PCs plus proxy-capable devices | **PCs with host client plus proxy-capable devices** (2026-12-11) |
| D-7 | minSdk | 29 / 33 / latest | 29 | **29, targetSdk 36** (design) |
| D-8 | Implementation stack | Phone: Kotlin (optionally a Rust core). Host (Windows and macOS): Go (wireguard-go TUN + gVisor netstack + libusb) or Rust (tun + smoltcp + rusb) | Decide in the design phase | **Phone: Kotlin (pure-JVM relay core). Host: Rust** (design) |
| D-9 | Carrier scope | SKT only / SKT, KT and LG U+ | Carrier-independent design; SKT verified for each release; KT and LG U+ verified from user reports (NFR-1 results) | **Carrier-independent; SKT reference** (design) |

## 11. Sources

Community reports, unverified:

- chaegeon.com, "Tether: 테더링 용량 제한 없이 사용하기" (2020): tethering APN switch when tethering turns on; ADB-based desktop+APK tool. https://chaegeon.com/home/462
- Clien, "S25 One UI 8.5 테더링 우회 차단" (2026-05): `dun` APN workaround counted as tethering from One UI 8.5. https://www.clien.net/service/board/park/19192791
- Clien, "skt가 안드 최신펌부터 테더링 제한을 거네요" (2022-03): hop-count guess; limits arrived with firmware updates. https://www.clien.net/service/board/park/17139170
- Samsung Members, "SKT 만 테더링 공유데이터로 나간다???" (2023, edited 2025): firmware-side split, APN editing blocked. https://r1.community.samsung.com/t5/%EA%B0%A4%EB%9F%AD%EC%8B%9C-z/skt-%EB%A7%8C-%ED%85%8C%EB%8D%94%EB%A7%81-%EA%B3%B5%EC%9C%A0%EB%8D%B0%EC%9D%B4%ED%84%B0%EB%A1%9C-%EB%82%98%EA%B0%84%EB%8B%A4/td-p/22794091
- newjinlife.com, NetShare usage guide: Wi-Fi Direct proxy traffic counted as regular data (carrier not named). https://newjinlife.com/75

## 12. Glossary

- **Shared data (공유 데이터)**: the plan's separate quota for tethering and hotspot traffic.
- **DUN APN**: the access point name Android uses for tethered ("dial-up networking") traffic when the carrier requires one.
- **ADB**: Android Debug Bridge; needs Developer options and USB debugging.
- **AOA**: Android Open Accessory protocol; lets an app talk to a USB host over bulk endpoints without ADB.
- **Group owner (GO)**: the device that acts as access point in a Wi-Fi Direct group.
- **LOHS**: Local-Only Hotspot, an app-requested Wi-Fi access point without internet sharing.
- **Wintun**: a virtual network adapter driver for Windows, used to capture system-wide traffic.
- **Re-origination**: the relay ends the client's connection and opens a new one from the phone's own network stack, instead of forwarding packets.
