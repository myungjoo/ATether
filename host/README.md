# ATether host client (`atether`)

The PC side of ATether. It reaches the ATether phone app over USB (Android Open Accessory) or
Wi-Fi, and sends this computer's traffic through it. The phone opens every connection itself,
so the traffic is the phone app's own traffic. Design: [../docs/design.md](../docs/design.md);
wire protocol: [../docs/protocol.md](../docs/protocol.md).

Supported hosts: Windows 10/11 (x64) and macOS.

## Build

Rust stable (1.87 or newer). On Windows, the MSVC toolchain (Visual Studio Build Tools) is
needed because libusb is compiled from source.

```
cargo build --release        # target/release/atether(.exe)
cargo test
```

## One-time setup

### Windows

1. **Wintun** (TUN mode only). Download Wintun from <https://www.wintun.net/>, and copy
   `wintun/bin/amd64/wintun.dll` (or `arm64`) next to `atether.exe`, or pass
   `--wintun PATH`. The DLL is not part of this repository.
2. **UsbDk** (USB link). Windows binds the phone to its MTP driver, which libusb cannot use to
   switch the phone into accessory mode. Install UsbDk once from
   <https://github.com/daynix/UsbDk/releases> (signed MSI). It lets `atether` reach the phone
   without replacing the MTP driver. **Restart Windows after installing it, before you
   connect the phone.**

   > **Warning:** UsbDk is a kernel driver, last released in 2020. We have seen one Windows
   > blue screen (`PAGE_FAULT_IN_NONPAGED_AREA` in `Wdf01000.sys`) when a phone was unplugged
   > and plugged back in, on Windows 11 with UsbDk 1.0.22 installed minutes earlier and no
   > restart since. The crash dump does not show which driver was at fault, so UsbDk is
   > suspected, not confirmed, and a restart may not prevent it. Save your work before
   > reconnecting the phone. If it happens to you, uninstall UsbDk, restart, and use
   > `--link wifi` or the WinUSB setup below.

   Without UsbDk: bind WinUSB with [Zadig](https://zadig.akeo.ie/) to the phone's interface
   and, after the first switch, to the accessory device (`18D1:2D00` or `18D1:2D01`). MTP file
   transfer then stops working on this PC.

### macOS

No driver is needed. TUN mode changes routes and DNS, so run it with `sudo`.

## Usage

```
atether                          # USB, system-wide (TUN), tray icon
atether --link wifi              # Wi-Fi Direct group of the phone (192.168.49.1:28900)
atether --mode socks             # only a SOCKS5 proxy on 127.0.0.1:1080, no admin rights
atether --link tcp:127.0.0.1:28900 --mode socks --headless   # tests through adb forward
atether --blocklist              # NXDOMAIN for OS probe/update/telemetry domains
```

| Option | Meaning |
|---|---|
| `--link usb\|wifi\|tcp:HOST:PORT` | How to reach the phone (default `usb`). |
| `--wifi-addr ADDR:PORT` | Relay address for `--link wifi` (default `192.168.49.1:28900`). |
| `--mode tun\|socks` | System-wide capture, or only the SOCKS5 proxy (default `tun`). |
| `--socks-listen ADDR` | SOCKS5 proxy address, in both modes (default `127.0.0.1:1080`). |
| `--usb-vid HEX` | Extra USB vendor id to probe for accessory mode (repeatable). |
| `--blocklist [FILE]` | Enable the hygiene blocklist (default file: `blocklist.txt` in the configuration directory, created with defaults). |
| `--headless` | No tray icon; console log only. |
| `--identity FILE` | Identity file (default: `identity.json` in the configuration directory). |
| `--wintun FILE` | Path to `wintun.dll` (Windows). |
| `--no-elevate` | Windows: fail instead of asking for administrator rights. |
| `-v`, `-vv` | Debug or trace logging on the console (`RUST_LOG` overrides). |

On Windows, TUN mode restarts `atether` elevated through the UAC prompt.

**First connection.** The phone asks whether to allow this computer and shows a 6-digit code;
`atether` shows the same code (console and tray). Approve on the phone only if they match.

**Tray menu.** State, pairing code, throughput, session totals, the phone's last notice,
Connect/Disconnect and Quit. Ctrl+C in the console also quits cleanly; a second Ctrl+C exits at
once.

## What TUN mode changes

While connected:

- a TUN interface `198.18.99.1/24` (Windows adapter name `ATether`, macOS `utunN`);
- routes `0.0.0.0/1` and `128.0.0.0/1` through it (plus `::/1` and `8000::/1` when the phone has
  IPv6). They take precedence over the existing default route without deleting it;
- DNS server `198.18.99.53` on the interface (Windows), or a `scutil` service entry that
  overrides the primary service (macOS). Every DNS query that reaches the interface is
  resolved by the phone over cellular, whatever server it was sent to.

All of it is removed when the connection ends and when `atether` exits. ICMP (ping) is not
relayed.

## Files

The log holds state changes, errors and one line a minute while connected (bytes and flow counts). It
never contains destination addresses; `-v` affects only the console.

| File | Location |
|---|---|
| Identity (`client_id`, `secret`) | `%APPDATA%\ATether\identity.json` or `~/Library/Application Support/ATether/identity.json` (under `sudo`, the invoking user's) |
| Blocklist | `blocklist.txt` in the same directory |
| Log | `logs` in the same directory: `atether.log` and compressed `atether-*.log.gz`, at most 2 MB together, oldest deleted first |
