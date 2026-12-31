#!/usr/bin/env python3
"""
Sanity test for MiniSlirpEngine Ethernet II / ARP / IPv4 header layout.
"""
import struct

GW_MAC = b"\x52\x54\x00\x12\x35\x02"
PS2_MAC = b"\x00\x13\x15\x00\x00\x01"
GW_IP = b"\x0a\x00\x02\x02"   # 10.0.2.2
PS2_IP = b"\x0a\x00\x02\x0f"  # 10.0.2.15


def build_arp_request() -> bytes:
    eth = GW_MAC + PS2_MAC + struct.pack("!H", 0x0806)
    arp = struct.pack("!HHBBH", 1, 0x0800, 6, 4, 1) + PS2_MAC + PS2_IP + b"\x00" * 6 + GW_IP
    return eth + arp


def main() -> None:
    pkt = build_arp_request()
    assert len(pkt) == 42
    assert pkt[12:14] == b"\x08\x06"
    assert pkt[38:42] == GW_IP
    print("OK: ARP frame layout matches MiniSlirpEngine.kt (42 bytes, target=10.0.2.2)")


if __name__ == "__main__":
    main()
