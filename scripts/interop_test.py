#!/usr/bin/env python3
"""Interop test: the Rust host client (SOCKS mode) against the Kotlin relay (DevServer).

Starts a local HTTP server, the relay DevServer and the host client, then sends traffic
through host -> ALP over TCP -> relay -> HTTP server and checks every byte.

Usage: python scripts/interop_test.py [--skip-build] [--internet]
Needs: JDK 21 (JAVA_HOME), Rust; run from anywhere inside the repository.
"""

import argparse
import concurrent.futures
import hashlib
import http.server
import os
import random
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WINDOWS = os.name == "nt"


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def blob(size):
    return random.Random(size).randbytes(size)


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        size = int(self.path.split("=", 1)[1]) if self.path.startswith("/blob?size=") else 0
        body = blob(size)
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        digest = hashlib.sha256(body).hexdigest().encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(digest)))
        self.end_headers()
        self.wfile.write(digest)

    def log_message(self, *args):
        pass


class Server4(http.server.ThreadingHTTPServer):
    request_queue_size = 256  # the default (5) refuses bursts of parallel connections


class Server6(Server4):
    address_family = socket.AF_INET6


def start_http(port):
    servers = [Server4(("127.0.0.1", port), Handler)]
    try:
        servers.append(Server6(("::1", port), Handler))
    except OSError:
        pass  # no IPv6 loopback
    for s in servers:
        threading.Thread(target=s.serve_forever, daemon=True).start()
    return servers


def socks_connect(socks_port, host, port, timeout=30):
    """SOCKS5 CONNECT; returns the connected socket or raises with the reply code."""
    s = socket.create_connection(("127.0.0.1", socks_port), timeout=timeout)
    s.sendall(b"\x05\x01\x00")
    if s.recv(2) != b"\x05\x00":
        raise RuntimeError("SOCKS greeting refused")
    try:
        addr = b"\x01" + socket.inet_aton(host)
    except OSError:
        addr = b"\x03" + bytes([len(host)]) + host.encode()
    s.sendall(b"\x05\x01\x00" + addr + struct.pack(">H", port))
    head = recv_exact(s, 4)
    if head[1] != 0:
        s.close()
        raise ConnectionError(f"SOCKS reply {head[1]}")
    alen = {1: 4, 4: 16}.get(head[3]) or recv_exact(s, 1)[0]
    recv_exact(s, alen + 2)
    return s


def recv_exact(s, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = s.recv(n - len(buf))
        if not chunk:
            raise EOFError(f"connection closed after {len(buf)} of {n} bytes")
        buf += chunk
    return bytes(buf)


def http_request(socks_port, host, port, method, path, body=b""):
    with socks_connect(socks_port, host, port) as s:
        head = f"{method} {path} HTTP/1.1\r\nHost: {host}\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n"
        s.sendall(head.encode() + body)
        data = bytearray()
        while chunk := s.recv(65536):
            data += chunk
    header, _, payload = bytes(data).partition(b"\r\n\r\n")
    status = int(header.split(b" ", 2)[1])
    return status, payload


def start(cmd, log_path, **kw):
    log = open(log_path, "wb")
    flags = {"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP} if WINDOWS else {"start_new_session": True}
    for attempt in range(10):
        try:
            return subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT, **flags, **kw)
        except PermissionError:
            # Antivirus can lock a freshly built executable for a few seconds.
            if attempt == 9:
                raise
            time.sleep(2)


def stop(proc):
    if proc.poll() is not None:
        return
    if WINDOWS:
        subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], capture_output=True)
    else:
        os.killpg(proc.pid, signal.SIGTERM)
    proc.wait(timeout=30)


def wait_for(predicate, what, timeout):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            if predicate():
                return
        except Exception:
            pass
        time.sleep(0.5)
    raise TimeoutError(f"timed out waiting for {what}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--skip-build", action="store_true")
    ap.add_argument("--internet", action="store_true", help="also fetch http://example.com/ through the relay")
    args = ap.parse_args()

    gradlew = str(ROOT / "android" / ("gradlew.bat" if WINDOWS else "gradlew"))
    host_bin = ROOT / "host" / "target" / "release" / ("atether.exe" if WINDOWS else "atether")
    if not args.skip_build:
        subprocess.run(["cargo", "build", "--release", "-q"], cwd=ROOT / "host", check=True)
        subprocess.run([gradlew, "-q", ":relay-core:classes"], cwd=ROOT / "android", check=True)

    tmp = Path(tempfile.mkdtemp(prefix="atether-interop-"))
    http_port, relay_port, socks_port = free_port(), free_port(), free_port()
    start_http(http_port)
    relay = start(
        [gradlew, "-q", "--console=plain", ":relay-core:runDevServer", f"--args=--port {relay_port}"],
        tmp / "relay.log",
        cwd=ROOT / "android",
    )
    host = None
    results = []
    try:
        wait_for(lambda: socket.create_connection(("127.0.0.1", relay_port), timeout=1).close() is None, "relay", 180)
        host = start(
            [str(host_bin), "--link", f"tcp:127.0.0.1:{relay_port}", "--mode", "socks",
             "--socks-listen", f"127.0.0.1:{socks_port}", "--headless", "--no-elevate",
             "--identity", str(tmp / "identity.json"), "-v"],
            tmp / "host.log",
        )
        wait_for(lambda: http_request(socks_port, "127.0.0.1", http_port, "GET", "/blob?size=1")[0] == 200,
                 "session through the relay", 60)

        def check(name, fn):
            t0 = time.time()
            try:
                fn()
                results.append((name, "ok", time.time() - t0))
            except Exception as e:  # noqa: BLE001 - report every failure
                results.append((name, f"FAIL: {e!r}", time.time() - t0))

        def download(size=8 << 20, host_name="127.0.0.1"):
            status, payload = http_request(socks_port, host_name, http_port, "GET", f"/blob?size={size}")
            assert status == 200 and payload == blob(size), f"status {status}, {len(payload)} bytes"

        def upload():
            body = blob(4 << 20)
            status, payload = http_request(socks_port, "127.0.0.1", http_port, "POST", "/sha256", body)
            assert status == 200 and payload.decode() == hashlib.sha256(body).hexdigest()

        def parallel():
            with concurrent.futures.ThreadPoolExecutor(32) as ex:
                for f in [ex.submit(download, 256 << 10 | i) for i in range(64)]:
                    f.result()

        def refused():
            closed = free_port()
            try:
                socks_connect(socks_port, "127.0.0.1", closed).close()
            except ConnectionError as e:
                assert "SOCKS reply" in str(e)
                return
            raise AssertionError("connection to a closed port succeeded")

        def internet():
            status, _ = http_request(socks_port, "example.com", 80, "GET", "/")
            assert status in (200, 301, 302), status

        check("download 8 MiB", download)
        check("upload 4 MiB", upload)
        check("64 downloads, 32 in parallel", parallel)
        check("domain name (localhost) resolved by the relay", lambda: download(1 << 20, "localhost"))
        check("closed port is refused", refused)
        if args.internet:
            check("internet (example.com)", internet)
    finally:
        for p in (host, relay):
            if p:
                stop(p)

    width = max(len(n) for n, _, _ in results) if results else 0
    for name, outcome, secs in results:
        print(f"{name:<{width}}  {outcome}  ({secs:.1f} s)")
    failed = [r for r in results if r[1] != "ok"]
    print(f"logs: {tmp}")
    if failed or not results:
        sys.exit(1)


if __name__ == "__main__":
    main()
