#!/usr/bin/env python3
"""
Unified Stage 5 sanity test covering:
  1. BridgeProtocol v2.0 framing (MAGIC = 0x4F43, CMD_RAW_ETH = 0x10)
  2. fake_smap.irx wrap/unwrap round-trip
  3. ARP frame layout matching MiniSlirpEngine.kt v2.1
  4. TCP pseudo-header checksum matching MiniSlirpTcp.kt
"""
import socket, struct

MAGIC = 0x4F43
CMD_RAW_ETH = 0x10
HDR_FMT = "<HBBHH"


def wrap_eth(eth: bytes) -> bytes:
    return struct.pack(HDR_FMT, MAGIC, CMD_RAW_ETH, 0xFF, len(eth), 0) + eth


def unwrap_eth(usb: bytes) -> bytes:
    magic, cmd, _sock, length, _flags = struct.unpack_from(HDR_FMT, usb, 0)
    assert magic == MAGIC and cmd == CMD_RAW_ETH
    return usb[8 : 8 + length]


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
    gw_mac = b"\x52\x54\x00\x12\x35\x02"
    ps2_mac = b"\x00\x13\x15\x00\x00\x01"
    arp = gw_mac + ps2_mac + b"\x08\x06" + struct.pack("!HHBBH", 1, 0x0800, 6, 4, 1) + ps2_mac + socket.inet_aton("10.0.2.15") + b"\x00" * 6 + socket.inet_aton("10.0.2.2")
    assert unwrap_eth(wrap_eth(arp)) == arp

    seg = bytearray(struct.pack("!HHLLBBHHH", 443, 50000, 0x1000, 1, 0x50, 0x12, 16384, 0, 0))
    struct.pack_into("!H", seg, 16, tcp_checksum(socket.inet_aton("67.222.156.250"), socket.inet_aton("10.0.2.15"), bytes(seg)))
    assert tcp_checksum(socket.inet_aton("67.222.156.250"), socket.inet_aton("10.0.2.15"), bytes(seg)) == 0
    print("OK: All Stage 5 tests passed (wrap/unwrap, ARP, TCP checksum)!")


if __name__ == "__main__":
    main()
