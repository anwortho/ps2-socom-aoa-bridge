#!/usr/bin/env python3
"""
Zero-dependency Split-DNS proxy for Termux (by anwortho).
- Legacy PS2 domains (SOCOM, DNAS, Killzone, GameSpy, OpenSpy, EA) -> revival DNS
  (default: 67.222.156.250 for PS Rewired; pass --redirect-ip 45.7.228.197 for OpenSpy/PS2 Online).
- Modern / homebrew / custom game domains (e.g. OCH / restcraft.net) -> 8.8.8.8.

Usage in Termux:
  python3 socom_dns_proxy.py --port 5353 --redirect-ip 67.222.156.250
"""
import argparse
import socket

LEGACY_KEYWORDS = (
    "scea.com", "playstation.com", "gamespy.com", "openspy.net",
    "socom", "killzone", "sony.com", "easports.com", "dnas",
)


def parse_qname(data: bytes) -> str:
    if len(data) < 13:
        return ""
    i = 12
    labels = []
    while i < len(data):
        length = data[i]
        i += 1
        if length == 0:
            break
        if (length & 0xC0) != 0 or i + length > len(data):
            return ""
        labels.append(data[i:i + length].decode("ascii", "ignore"))
        i += length
    return ".".join(labels).lower()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bind", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=5353)
    ap.add_argument("--redirect-ip", default="67.222.156.250", help="PS Rewired / revival DNS")
    ap.add_argument("--general-ip", default="8.8.8.8", help="General DNS for modern/homebrew games")
    args = ap.parse_args()

    srv = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    srv.bind((args.bind, args.port))
    print(f"Split-DNS listening on {args.bind}:{args.port}")
    print(f"  PS2 legacy -> {args.redirect_ip} | General/OCH -> {args.general_ip}")

    while True:
        data, addr = srv.recvfrom(4096)
        qname = parse_qname(data)
        is_legacy = any(k in qname for k in LEGACY_KEYWORDS)
        upstream = args.redirect_ip if is_legacy else args.general_ip
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as cli:
                cli.settimeout(3.0)
                cli.sendto(data, (upstream, 53))
                reply, _ = cli.recvfrom(4096)
            srv.sendto(reply, addr)
            tag = "REVIVAL" if is_legacy else "GENERAL"
            print(f"[{tag}] {qname or '?'} -> {upstream}")
        except Exception as e:
            print(f"[ERR] {qname or '?'} via {upstream}: {e}")


if __name__ == "__main__":
    main()
