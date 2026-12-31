#!/usr/bin/env python3
"""
Self-test for TCP pseudo-header checksum calculation matching MiniSlirpTcp.kt.
"""
import socket, struct


def tcp_checksum(src_ip: bytes, dst_ip: bytes, tcp_seg: bytes) -> int:
    s = 0
    for i in (0, 2):
        s += struct.unpack_from("!H", src_ip, i)[0]
        s += struct.unpack_from("!H", dst_ip, i)[0]
    s += 6 + len(tcp_seg)
    for i in range(0, len(tcp_seg) - 1, 2):
        s += struct.unpack_from("!H", tcp_seg, i)[0]
    if len(tcp_seg) & 1:
        s += tcp_seg[-1] << 8
    while s >> 16:
        s = (s & 0xFFFF) + (s >> 16)
    return (~s) & 0xFFFF


def main() -> None:
    src = socket.inet_aton("67.222.156.250")
    dst = socket.inet_aton("10.0.2.15")
    # Minimal 20-byte SYN-ACK segment with zeroed checksum field
    seg = bytearray(struct.pack("!HHLLBBHHH", 443, 50000, 0x1000, 1, 0x50, 0x12, 16384, 0, 0))
    csum = tcp_checksum(src, dst, bytes(seg))
    struct.pack_into("!H", seg, 16, csum)
    # Recomputing over segment with checksum populated MUST equal 0
    assert tcp_checksum(src, dst, bytes(seg)) == 0
    print(f"OK: TCP pseudo-header checksum valid (0x{csum:04X})")


if __name__ == "__main__":
    main()
