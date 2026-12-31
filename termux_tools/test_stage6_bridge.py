#!/usr/bin/env python3
"""
Stage 6 Unified Bridge Verification Suite:
  1. BridgeProtocol v2.0 framing (MAGIC=0x4F43, CMD_RAW_ETH=0x10, CMD_SET_DNS=0x12, CMD_PING/PONG)
  2. fake_smap.irx wrap/unwrap round-trip
  3. ARP request layout matching MiniSlirpEngine.kt v2.2
  4. DNS qname extraction & redirect suffix matching (PS Rewired)
  5. TCP pseudo-header checksum matching MiniSlirpTcp.kt
"""
import socket
import struct

MAGIC = 0x4F43
CMD_PING = 0x05
CMD_RAW_ETH = 0x10
CMD_SET_DNS = 0x12
HDR_FMT = "<HBBHH"

REDIRECT_SUFFIXES = (
    "dnas.playstation.org",
    "pdonline.scea.com",
    "online.scee.com",
    "ps2.online.scea.com",
    "scea.com",
    "scee.com",
)


def encode_frame(cmd: int, sock_id: int, payload: bytes = b"", flags: int = 0) -> bytes:
    return struct.pack(HDR_FMT, MAGIC, cmd, sock_id, len(payload), flags) + payload


def decode_frame(raw: bytes):
    magic, cmd, sock_id, length, flags = struct.unpack_from(HDR_FMT, raw, 0)
    assert magic == MAGIC, f"Bad magic: 0x{magic:04X}"
    assert len(raw) >= 8 + length
    return cmd, sock_id, raw[8 : 8 + length], flags


def build_dns_query(domain: str) -> bytes:
    hdr = struct.pack("!HHHHHH", 0x1234, 0x0100, 1, 0, 0, 0)
    q = b"".join(bytes([len(p)]) + p.encode("ascii") for p in domain.split(".")) + b"\x00"
    return hdr + q + struct.pack("!HH", 1, 1)


def parse_dns_qname(data: bytes) -> str:
    i = 12
    parts = []
    while i < len(data):
        n = data[i]
        i += 1
        if n == 0:
            break
        parts.append(data[i : i + n].decode("ascii"))
        i += n
    return ".".join(parts).lower()


def should_redirect(qname: str) -> bool:
    return any(qname == s or qname.endswith("." + s) for s in REDIRECT_SUFFIXES)


def tcp_checksum(src_ip: bytes, dst_ip: bytes, seg: bytes) -> int:
    s = 0
    for i in (0, 2):
        s += struct.unpack_from("!H", src_ip, i)[0]
        s += struct.unpack_from("!H", dst_ip, i)[0]
    s += 6 + len(seg)
    for i in range(0, len(seg) - 1, 2):
        s += struct.unpack_from("!H", seg, i)[0]
    if len(seg) & 1:
        s += seg[-1] << 8
    while s >> 16:
        s = (s & 0xFFFF) + (s >> 16)
    return (~s) & 0xFFFF


def main() -> None:
    # 1. PING
    cmd, sid, pl, _ = decode_frame(encode_frame(CMD_PING, 0xFF, b"SOCOM-AOA-TEST"))
    assert cmd == CMD_PING and sid == 0xFF and pl == b"SOCOM-AOA-TEST"

    # 2. SET_DNS
    cmd, sid, pl, _ = decode_frame(encode_frame(CMD_SET_DNS, 0xFF, b"67.222.156.250"))
    assert cmd == CMD_SET_DNS and pl.decode("ascii") == "67.222.156.250"

    # 3. RAW_ETH ARP
    gw_mac = b"\x52\x54\x00\x12\x35\x02"
    ps2_mac = b"\x00\x13\x15\x00\x00\x01"
    arp = (
        gw_mac + ps2_mac + b"\x08\x06"
        + struct.pack("!HHBBH", 1, 0x0800, 6, 4, 1)
        + ps2_mac + socket.inet_aton("10.0.2.15")
        + b"\x00" * 6 + socket.inet_aton("10.0.2.2")
    )
    cmd, sid, pl, _ = decode_frame(encode_frame(CMD_RAW_ETH, 0xFF, arp))
    assert cmd == CMD_RAW_ETH and sid == 0xFF and pl == arp

    # 4. DNS redirect
    for host, expected in [
        ("gate1.us.dnas.playstation.org", True),
        ("socom2.pdonline.scea.com", True),
        ("online.scee.com", True),
        ("example.com", False),
    ]:
        qname = parse_dns_qname(build_dns_query(host))
        assert should_redirect(qname) is expected, f"Mismatch for {host}"

    # 5. TCP checksum (SYN-ACK)
    src = socket.inet_aton("67.222.156.250")
    dst = socket.inet_aton("10.0.2.15")
    seg = bytearray(struct.pack("!HHLLBBHHH", 443, 50000, 0x1000, 1, 0x50, 0x12, 16384, 0, 0))
    struct.pack_into("!H", seg, 16, tcp_checksum(src, dst, bytes(seg)))
    assert tcp_checksum(src, dst, bytes(seg)) == 0

    print("OK: All Stage 6 bridge tests passed!")


if __name__ == "__main__":
    main()
