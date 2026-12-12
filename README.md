# ATether

Share your Android phone's mobile data with a PC over USB or Wi-Fi as the **phone app's own traffic**, without turning on Android's USB tethering or Mobile Hotspot.

Korean carriers (SKT, KT, LG U+) meter tethering and hotspot traffic as "shared data" (공유 데이터), a separate quota that is much smaller than the regular allowance, even on "unlimited" plans. Community reports say the split is made when the phone's own tethering function is switched on. ATether never switches it on: an app on the phone opens every connection itself, over the regular cellular connection.

> **Status: early development.** Everything builds and passes its automated tests, but nothing has been verified yet on a real phone or carrier. Whether carriers really count ATether traffic as regular data is exactly what the Phase 0 tests in [docs/testing.md](docs/testing.md) find out.

> **Warning.** Your carrier's terms of service may forbid using phone data this way. Possible consequences include throttling, extra charges or restrictions on your line. You use ATether at your own risk.

## How it works

```
PC: apps ──> atether (TUN or SOCKS5) ══ USB (Android Open Accessory) or Wi-Fi Direct ══> ATether app ──> cellular
```

- **No system tethering.** USB tethering, Mobile Hotspot and Bluetooth tethering stay off.
- **Re-origination.** The PC client ends each connection locally and asks the phone app to open a new one, so TTL, TCP options and the rest of the IP/TCP fingerprint are the phone's own. PC packets never leave the phone as they are.
- **Cellular only.** The app binds every upstream socket to the cellular network, even when the phone is also on Wi-Fi. DNS is resolved by the phone.
- **USB without developer mode.** The USB link uses the Android Open Accessory protocol, so USB debugging stays off and banking apps keep working.
- **Paired hosts only.** Every PC is approved once on the phone, after comparing a 6-digit code shown on both sides.

Details: [requirements](docs/requirements.md), [design](docs/design.md), [link protocol](docs/protocol.md), [testing](docs/testing.md).

## Components

| Path | What | Built with |
|---|---|---|
| `android/app` | The phone app (relay service, USB accessory, Wi-Fi Direct, UI) | Kotlin, Jetpack Compose; Android 10 (API 29) or newer |
| `android/relay-core` | The relay engine, pure JVM, also runnable on a desktop (`DevServer`) for tests | Kotlin |
| `host` | The PC client `atether` for Windows and macOS | Rust |

## Quick start

### Phone

1. Install the APK (built from source, or the `atether-debug-apk` artifact of a CI run). On Samsung phones, Auto Blocker must be off while installing apps from outside the store (Settings → Security and privacy → Auto Blocker).
2. Open ATether, allow notifications, and set battery use to "Unrestricted" (the app has a button for this).

### PC

Set up `atether` as described in [host/README.md](host/README.md): on Windows, install UsbDk once (restart afterwards, and read the blue screen warning there) and put `wintun.dll` next to `atether.exe`; on macOS, run it with `sudo`.

### USB

1. Connect the phone with a USB cable and run `atether`.
2. The phone asks to open ATether for the "ATether Host" accessory. Tick "Always" and confirm.
3. The first time, the phone shows a pairing request with a 6-digit code. Check that `atether` shows the same code, then allow it.
4. The PC's traffic now goes through the phone. The tray icon shows the state and throughput.

### Wi-Fi

1. In the app, start Wi-Fi sharing. It creates a Wi-Fi Direct network (`DIRECT-AT-ATether`) and shows its password. You can edit both in the app; Wi-Fi Direct requires the name to start with `DIRECT-` and two letters or digits.
2. On a PC: join that network, then run `atether --link wifi`.
3. On phones, tablets and other devices without `atether`: join the network and set the Wi-Fi proxy to `192.168.49.1` port `28901`, or the automatic proxy (PAC) URL shown in the app. This mode carries TCP only.

## Build from source

```
cd android && ./gradlew :app:assembleDebug      # JDK 21, Android SDK 36
cd host && cargo build --release                # Rust stable; MSVC Build Tools on Windows
```

Tests: `./gradlew :relay-core:test`, `cargo test`, and `python scripts/interop_test.py` (the Rust host against the Kotlin relay). See [docs/testing.md](docs/testing.md).

## Reporting results

Results from real phones and carriers are the most useful contribution right now. Please open an issue using the table in [docs/testing.md §5](docs/testing.md#5-reporting-results).

## License

[GNU Affero General Public License v3.0](LICENSE). The host client statically links libusb (LGPL-2.1-or-later); Wintun and UsbDk are separate downloads under their own licences.
