#!/usr/bin/env python3
"""
Lightweight zero-dependency DNS redirect proxy for Termux.
Redirects PlayStation 2 DNAS & SOCOM domains to PS Rewired (default: 67.222.156.250)
or your self-hosted FatalityDevelopment/Socom2Multiplayer IP.

Usage in Termux:
  python3 socom_dns_proxy.py --port 5353 --redirect-ip 67.222.156.250
  (Use --port 53 only if Termux has root / CAP_NET_BIND_SERVICE.)
"""
import argparse
import socket
import struct

REDIRECT_SUFFIXES = (
    "dnas.playstation.org",
    "pdonline.scea.com",
    "online.scee.com",
    "ps2.online.scea.com",
)


def parse_qname(data: bytes, offset: int = 12) -> tuple[str, int]:
    labels = []
    while offset < len(data):
        length = data[offset]
        if length == 0:
            offset += 1
            break
        if length & 0xC0:
            # Compression pointer not expected in standard single-question query
            offset += 2
            break
        offset += 1
        labels.append(data[offset : offset + length].decode("ascii", errors="replace"))
        offset += length
    return ".".join(labels).lower(), offset


def build_a_response(query: bytes, qend: int, ip_str: str) -> bytes:
    txid = query[:2]
    flags = b"\x81\x80"  # Standard query response, No error
    counts = struct.pack("!HHHH", 1, 1, 0, 0)
    header = txid + flags + counts
    question = query[12 : qend + 4]
    answer = (
        b"\xc0\x0c"  # Pointer to QNAME at offset 12
        + struct.pack("!HHIH", 1, 1, 60, 4)  # Type A, Class IN, TTL 60, len 4
        + socket.inet_aton(ip_str)
    )
    return header + question + answer


def should_redirect(qname: str) -> bool:
    return any(qname == s or qname.endswith("." + s) for s in REDIRECT_SUFFIXES)


def main() -> None:
    ap = argparse.ArgumentParser(description="SOCOM / PS2 DNAS DNS Proxy for Termux")
    ap.add_argument("--bind", default="0.0.0.0", help="Bind IP (default: 0.0.0.0)")
    ap.add_argument("--port", type=int, default=5353, help="Listen UDP port (default: 5353)")
    ap.add_argument("--redirect-ip", default="67.222.156.250", help="Target DNS IP for SOCOM/DNAS")
    ap.add_argument("--upstream", default="1.1.1.1", help="Upstream DNS for other domains")
    args = ap.parse_args()

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind((args.bind, args.port))
    print(f"[+] SOCOM DNS Proxy listening on {args.bind}:{args.port}")
    print(f"[+] Redirecting DNAS/SOCOM domains -> {args.redirect_ip}")
    print(f"[+] Forwarding other domains -> {args.upstream}:53")

    while True:
        data, addr = sock.recvfrom(1500)
        if len(data) < 17:
            continue
        qname, qend = parse_qname(data, 12)
        if should_redirect(qname):
            resp = build_a_response(data, qend, args.redirect_ip)
            sock.sendto(resp, addr)
            print(f"[REDIRECT] {addr[0]} asked {qname} -> {args.redirect_ip}")
        else:
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as up:
                    up.settimeout(3.0)
                    up.sendto(data, (args.upstream, 53))
                    resp, _ = up.recvfrom(1500)
                    sock.sendto(resp, addr)
                    print(f"[FORWARD]  {addr[0]} asked {qname} -> upstream")
            except OSError as exc:
                print(f"[WARN] upstream timeout for {qname}: {exc}")


if __name__ == "__main__":
    main()
