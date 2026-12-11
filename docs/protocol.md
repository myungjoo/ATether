# ATether Link Protocol (ALP), version 1

ALP runs between the **host client** (PC) and the **relay** (phone app) over one reliable, ordered byte stream:

- USB: the pair of bulk endpoints of an Android Open Accessory (AOA) interface;
- Wi-Fi: a TCP connection from the host client to the relay (default port 28900 on the phone's Wi-Fi Direct address).

The host opens streams; the relay connects them upstream over cellular. All integers are big-endian.

## 1. Synchronisation marker

```
SYNC = A7 E7 54 48 52 53 59 4E      ("\xA7\xE7THRSYN", 8 bytes)
```

Each side writes `SYNC` immediately before its first handshake frame (`CLIENT_HELLO` from the host, `SERVER_HELLO` from the relay).

A receiver starts in the **unsynced** state: it discards bytes until it has seen `SYNC`, then parses frames from the next byte. A receiver goes back to the unsynced state after a framing error. This lets a restarted host, or a relay that reopened the accessory, recover from stale bytes left in the USB pipes.

## 2. Frame

```
offset  size  field
0       1     type
1       1     flags    (0 unless the type defines flags)
2       2     length   (payload length, 0..65535)
4       4     id       (stream id, DNS tag, or 0)
8       n     payload
```

Unknown frame types are ignored. A frame whose payload does not match its type's layout is a framing error.

| Type | Name | Direction | id |
|---|---|---|---|
| 0x01 | CLIENT_HELLO | host → relay | 0 |
| 0x02 | SERVER_HELLO | relay → host | 0 |
| 0x03 | AUTH | host → relay | 0 |
| 0x04 | PAIR | host → relay | 0 |
| 0x05 | AUTH_RESULT | relay → host | 0 |
| 0x10 | OPEN | host → relay | new stream id |
| 0x11 | OPEN_RESULT | relay → host | stream id |
| 0x12 | DATA | both | stream id |
| 0x13 | WINDOW | both | stream id |
| 0x14 | FIN | both | stream id |
| 0x15 | RESET | both | stream id |
| 0x20 | DNS_QUERY | host → relay | tag |
| 0x21 | DNS_RESPONSE | relay → host | tag |
| 0x30 | PING | both | 0 |
| 0x31 | PONG | both | 0 |
| 0x40 | NOTICE | relay → host | 0 |
| 0x41 | GOAWAY | both | 0 |
| 0x7F | PAD | both | 0 |

## 3. Handshake and authentication

```
host                                      relay
SYNC, CLIENT_HELLO(client_id, client_nonce, name)  ->
                        <-  SYNC, SERVER_HELLO(server_nonce, known, caps, name)
AUTH(proof)          (if known = 1)       ->
PAIR(secret)         (if known = 0)       ->
                        <-  AUTH_RESULT(status)       (1 = pending: another AUTH_RESULT follows)
... streams ...
```

### CLIENT_HELLO (0x01)

```
"ATHR" (4) | version u8 = 1 | client_id (16) | client_nonce (32) | name_len u8 | name (UTF-8, at most 64 bytes)
```

`client_id` and a 32-byte `secret` are generated randomly once per host installation and stored on the host. `client_nonce` is fresh random bytes for every handshake.

A relay that receives `CLIENT_HELLO` on a link that already has a session (for example after the host client restarted) drops that session first: it resets all its streams, discards queued output and starts a new handshake.

### SERVER_HELLO (0x02)

```
"ATHR" (4) | version u8 = 1 | status u8 | server_nonce (32) | known u8 | caps u8 | name_len u8 | name (UTF-8, at most 64 bytes)
```

- `status`: 0 = continue, 1 = unsupported version (the relay then waits for a new `CLIENT_HELLO`).
- `known`: 1 if `client_id` is paired with this relay, else 0.
- `caps` bit mask: bit 0 IPv4 upstream available, bit 1 IPv6 upstream available, bit 2 UDP relay supported, bit 3 DNS supported.

### AUTH (0x03)

```
proof (32) = HMAC-SHA256(key = secret, msg = "ATether-auth-v1" || client_id || client_nonce || server_nonce)
```

The ASCII label is included without a terminator.

### PAIR (0x04)

```
secret (32)
```

The relay asks the user to approve the host. Both sides display a 6-digit pairing code so the user can check that they talk to the same host:

```
mac  = HMAC-SHA256(key = secret, msg = "ATether-pair-v1" || client_nonce || server_nonce)
code = (u32 from mac[0..4]) mod 1000000, printed with 6 digits (leading zeros kept)
```

The relay answers `AUTH_RESULT(1)` at once, then `AUTH_RESULT(0)` or `AUTH_RESULT(2)` after the user decides, or `AUTH_RESULT(4)` after 120 s without a decision. On approval, the relay stores `client_id`, `name` and `secret`.

### AUTH_RESULT (0x05)

```
status u8
```

| status | meaning |
|---|---|
| 0 | accepted; the session is established |
| 1 | pending user approval; another AUTH_RESULT follows |
| 2 | denied by the user |
| 3 | unknown client or wrong proof; the host may retry with PAIR |
| 4 | approval timed out |

Before the session is established the relay ignores every frame except `CLIENT_HELLO`, `AUTH`, `PAIR`, `PING` and `PAD`. After status 2, 3 or 4 the relay keeps the link open and waits for a new `CLIENT_HELLO`.

## 4. Streams

Stream ids are chosen by the host: nonzero, increasing, never reused within a session.

### OPEN (0x10)

```
proto u8 | atyp u8 | addr | port u16 | window u32
```

- `proto`: 1 = TCP, 2 = UDP.
- `atyp`: 1 = IPv4 (`addr` is 4 bytes), 4 = IPv6 (16 bytes), 3 = domain name (`addr` is `len u8` followed by `len` ASCII bytes). The relay resolves domain names over cellular.
- `window`: initial credit, in bytes, that the relay may send to the host on this stream (TCP only; 0 for UDP).

### OPEN_RESULT (0x11)

```
status u8 | window u32
```

- `window`: initial credit that the host may send to the relay on this stream (TCP only; 0 for UDP).
- On a nonzero status the stream is closed; no `RESET` follows.

| status | meaning |
|---|---|
| 0 | connected (TCP) or ready (UDP) |
| 1 | general failure |
| 2 | network unreachable (no cellular network) |
| 3 | host unreachable |
| 4 | connection refused |
| 5 | timed out (relay connect timeout: 15 s) |
| 6 | name resolution failed |
| 7 | not allowed (for example too many streams; limit 4096 per session) |

The host may send `DATA` on a TCP stream only after a successful `OPEN_RESULT`.

### DATA (0x12)

- TCP: 1 to 65535 bytes of stream data. Senders split at 16384 bytes. Every byte uses one byte of the credit the peer granted; a sender never exceeds its credit. A receiver that gets more than it granted resets the stream with reason 2.
- UDP: exactly one datagram (0 to 65535 bytes). UDP data uses no credit; a receiver that cannot keep up drops datagrams.

### WINDOW (0x13)

```
increment u32
```

Adds `increment` bytes of credit for the peer on a TCP stream. A receiver sends `WINDOW` after it has delivered data onward (to the upstream socket or to the host application), in increments of at least 16 KiB or when all granted credit is consumed. Default initial window: 262144 bytes in each direction.

### FIN (0x14)

No payload. The sender will send no more `DATA` on this stream (TCP half-close). A TCP stream is closed when both sides have sent `FIN` and all data has been delivered.

### RESET (0x15)

```
reason u8      (0 = normal or idle close, 1 = error, 2 = protocol violation, 3 = upstream lost)
```

Closes the stream in both directions at once. A `DATA`, `WINDOW` or `FIN` frame for an unknown stream id is answered with `RESET(2)`. A `RESET` is never answered.

UDP streams have no `FIN`; either side closes them with `RESET(0)`. The relay closes a UDP stream after 60 s without traffic.

## 5. DNS

### DNS_QUERY (0x20)

Payload: a DNS query message in wire format (RFC 1035). `id` is a tag chosen by the host and echoed in the response; tags are independent of stream ids.

### DNS_RESPONSE (0x21)

Payload: the DNS response message in wire format, resolved by the phone over cellular. An empty payload means the query failed; the host then answers its client with SERVFAIL.

## 6. Control

- **PING (0x30)** and **PONG (0x31)**: payload of at most 64 opaque bytes, echoed. The host sends `PING` every 5 s. Either side treats 20 s without receiving any frame as a dead link and drops the session.
- **NOTICE (0x40)**: `code u8 | message (UTF-8)`. Codes: 1 upstream network lost, 2 upstream network available, 3 usage warning, 4 usage limit reached (sharing stops), 5 sharing stopped on the phone. The relay should always send a message; a host shows the code's own description when the message is empty.
- **GOAWAY (0x41)**: `reason u8` (0 = normal, 1 = error). The sender ends the session; the receiver resets all streams.
- **PAD (0x7F)**: any payload; ignored.

## 7. USB transfer rule

On AOA links, a bulk transfer whose length is a multiple of the endpoint's maximum packet size (512 at High Speed, 1024 at SuperSpeed) does not end with a short packet, and the receiving side may wait for more data. Both sides therefore follow this rule:

- every bulk write is at most 16384 bytes on the relay, and any size on the host;
- if a write's length is a multiple of 512, the writer appends an empty `PAD` frame (8 bytes) to it before writing;
- the relay reads with a buffer of exactly 16384 bytes; the host reads with a buffer that is a multiple of 1024 bytes.

## 8. Test vectors

Frames (hex):

| Frame | Bytes |
|---|---|
| PING, payload `01020304` | `30 00 0004 00000000 01020304` |
| OPEN id 7, TCP to 93.184.216.34:443, window 262144 | `10 00 000C 00000007 01 01 5DB8D822 01BB 00040000` |
| OPEN id 8, UDP to example.com:53, window 0 | `10 00 0014 00000008 02 03 0B 6578616D706C652E636F6D 0035 00000000` |
| WINDOW id 7, increment 65536 | `13 00 0004 00000007 00010000` |
| PAD, empty | `7F 00 0000 00000000` |

Authentication, with `secret` = bytes `01 02 … 20` (32 bytes), `client_id` = bytes `A0 A1 … AF` (16 bytes), `client_nonce` = 32 × `11`, `server_nonce` = 32 × `22`:

```
proof        = e2a4ba036e5e2cccdb88dead3933e23484e39b5412c7af36061c997808a89b28
pairing mac  = a6d08aeabf793df14bcb440e0c373a3f8d602fc4aebde5ed7456f1e17ee98e3c
pairing code = 684906
```
