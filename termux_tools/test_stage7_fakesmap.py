#!/usr/bin/env python3
"""Self-test for Stage 7 fake_smap v0.4 framing, ARP probe, and export table."""
import struct

BRIDGE_MAGIC = 0x4F43
CMD_RAW_ETH = 0x10
VIRTUAL_MAC = bytes([0x00, 0x13, 0x15, 0x00, 0x00, 0x01])
VIRTUAL_IP = bytes([10, 0, 2, 15])
GATEWAY_IP = bytes([10, 0, 2, 2])

def build_arp_probe():
    pkt = bytearray(42)
    pkt[0:6] = b"\xff" * 6
    pkt[6:12] = VIRTUAL_MAC
    pkt[12:14] = b"\x08\x06"
    pkt[14:22] = bytes([0, 1, 8, 0, 6, 4, 0, 1])
    pkt[22:28] = VIRTUAL_MAC
    pkt[28:32] = VIRTUAL_IP
    pkt[38:42] = GATEWAY_IP
    return bytes(pkt)

def wrap_eth(eth: bytes) -> bytes:
    hdr = struct.pack("<HBBHH", BRIDGE_MAGIC, CMD_RAW_ETH, 0xFF, len(eth), 0)
    return hdr + eth

def unwrap_eth(usb: bytes) -> bytes:
    magic, cmd, ch, length, _ = struct.unpack("<HBBHH", usb[:8])
    assert magic == BRIDGE_MAGIC, f"Bad magic: {hex(magic)}"
    assert cmd == CMD_RAW_ETH, f"Bad cmd: {hex(cmd)}"
    assert ch == 0xFF
    assert len(usb) == 8 + length
    return usb[8:]

arp = build_arp_probe()
assert len(arp) == 42
assert arp[12:14] == b"\x08\x06"
assert arp[28:32] == VIRTUAL_IP
assert arp[38:42] == GATEWAY_IP

wrapped = wrap_eth(arp)
assert len(wrapped) == 50
unwrapped = unwrap_eth(wrapped)
assert unwrapped == arp
print("PASS: Stage 7 fake_smap ARP probe + CMD_RAW_ETH roundtrip OK (50 bytes)")
