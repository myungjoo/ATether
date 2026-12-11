# Testing ATether

## 1. Automated tests

| What | Command | Needs |
|---|---|---|
| Relay core (Kotlin, JVM) | `cd android && ./gradlew :relay-core:test` | JDK 21 |
| Android app build and lint | `cd android && ./gradlew :app:assembleDebug :app:lintDebug` | JDK 21, Android SDK 36 |
| Host client (Rust) | `cd host && cargo test` | Rust stable |
| Interop (Rust host against the Kotlin relay) | `python scripts/interop_test.py` | both of the above |

CI runs the first three on every push (`.github/workflows/ci.yml`), for the host on Windows and macOS.

### Emulator end-to-end test

The debug build of the app also listens for the link protocol on `127.0.0.1:28900` inside the phone, so the whole path can be tested without USB accessory mode:

1. Start an emulator, install the debug APK, open the app and start sharing.
2. `adb forward tcp:28900 tcp:28900`
3. `atether --link tcp:127.0.0.1:28900 --mode socks --headless`
4. Approve the pairing request in the app (compare the 6-digit codes).
5. `curl --socks5-hostname 127.0.0.1:1080 https://example.com/`

## 2. Phase 0: metering tests on the real phone

These tests decide whether the project can meet its goal (requirements §2, §8). They need the real phone, the real SIM and plan, and patience: carrier counters can lag by hours.

### Reading the counters

Use the T world app (or the carrier's equivalent) and write down, with the time:

- regular data used or remaining;
- shared data (테더링/쉐어링 데이터) used or remaining.

Read them twice, about an hour apart, with the phone otherwise idle (S-0), to learn how often they update.

### Making a known amount of traffic

On the PC, download a known amount, for example 10 × 100 MB:

```
for i in 1 2 3 4 5 6 7 8 9 10; do curl -s -o /dev/null -w "%{size_download}\n" "https://speed.cloudflare.com/__down?bytes=100000000"; done
```

(On Windows PowerShell use `curl.exe` and `-o NUL`.) Add up the printed sizes. Keep other phone use minimal during the test.

### Tests

| ID | Setup | Pass if |
|---|---|---|
| S-1 | Android USB tethering (system), 1 GB | shared data rises by about 1 GB (confirms that the counters can be read) |
| S-2 | ATether over USB, system tethering off, 1 GB | regular data rises by about 1 GB, shared data by less than 1 % of it |
| S-3 (optional) | System Mobile Hotspot on, PC on the hotspot, traffic through a third-party proxy app on the phone (ATether's proxy listens only on its Wi-Fi Direct group) | expected to fail (shared data rises); shows that the hotspot itself triggers metering (H2) |
| S-4 | ATether Wi-Fi Direct, PC with the host client, 1 GB | as S-2 |
| S-6 | Throughput and latency over USB and Wi-Fi Direct (speed test site, `ping` through SOCKS is not possible; use browser speed tests) | record numbers |
| S-7 | Samsung Auto Blocker on, then off: does the PC switch the phone into accessory mode and does the app open? | record behaviour |

During every test also note whether the phone shows a tethering or hotspot icon or notification. It should not, except in S-1 and S-3.

## 3. NFR-1 acceptance test (per release)

Transfer at least 2 GB through ATether (mix: browsing, a large download, a video), wait until the counters settle (at least 24 h), and check that shared data rose by less than 1 % of the transferred volume. Repeat for USB and Wi-Fi, and after every One UI update.

## 4. Functional checks on the phone

- [ ] First connection: accessory prompt, "always open" works, pairing codes match on phone and PC.
- [ ] Unplug and replug: back online within 10 s without touching the phone.
- [ ] Screen off for 30 minutes during a download: no stall.
- [ ] Switch 5G/LTE (or airplane mode on and off): new connections work within 5 s.
- [ ] Phone connected to a Wi-Fi network at the same time: traffic still leaves over cellular (check the carrier counter or the phone's per-app mobile data usage).
- [ ] 8-hour session with mixed use: no disconnect, no growing memory use (Android Settings → Apps → ATether → Memory).
- [ ] Daily limit set low (e.g. 50 MB): warning at 90 %, sharing stops at 100 %.
- [ ] Wi-Fi Direct: 5 GHz band, four clients at once, proxy-only phone client with manual proxy and with the PAC URL, proxy username/password.
- [ ] USB and Wi-Fi at the same time.
- [ ] Banking app opens while ATether is running (Developer options off).

## 5. Reporting results

Please report results as a GitHub issue with this table, so results from other carriers and phones can be collected:

| Date | Carrier | Plan | Phone | One UI | Test | Transferred | Shared before → after | Regular before → after | Notes |
|---|---|---|---|---|---|---|---|---|---|
