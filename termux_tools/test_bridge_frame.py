#!/usr/bin/env python3
"""
Self-test for BridgeProtocol v2.0 frames (exact binary match with BridgeProtocol.kt
and ps2_aoa_irx/usb_aoa.c).
"""
import struct

MAGIC = 0x4F43  # "OC" little-endian
HEADER_FMT = "<HBBHH"  # magic, cmd, socketId, length, flags

CMD_CONNECT_TCP = 0x01
CMD_PING = 0x05
CMD_RAW_ETH = 0x10
CMD_DNS_QUERY = 0x11
CMD_SET_DNS = 0x12


def encode_frame(cmd: int, socket_id: int, payload: bytes = b"", flags: int = 0) -> bytes:
    header = struct.pack(HEADER_FMT, MAGIC, cmd, socket_id, len(payload), flags)
    return header + payload


def decode_frame(buf: bytes) -> tuple[int, int, int, bytes]:
    magic, cmd, socket_id, length, flags = struct.unpack_from(HEADER_FMT, buf, 0)
    assert magic == MAGIC, f"bad magic: {hex(magic)}"
    payload = buf[8 : 8 + length]
    assert len(payload) == length
    return cmd, socket_id, flags, payload


def main() -> None:
    # 1. Ping test
    f1 = encode_frame(CMD_PING, 0, b"hi")
    assert f1[:2] == b"CO"  # little-endian 0x4F43
    assert decode_frame(f1) == (CMD_PING, 0, 0, b"hi")

    # 2. Set DNS redirect test
    f2 = encode_frame(CMD_SET_DNS, 0xFF, b"67.222.156.250")
    assert decode_frame(f2) == (CMD_SET_DNS, 0xFF, 0, b"67.222.156.250")

    # 3. Raw Ethernet II frame stub (14B header + 4B payload)
    eth = b"\xff\xff\xff\xff\xff\xff\x00\x11\x22\x33\x44\x55\x08\x00TEST"
    f3 = encode_frame(CMD_RAW_ETH, 0xFF, eth)
    assert decode_frame(f3) == (CMD_RAW_ETH, 0xFF, 0, eth)

    print("OK: All BridgeProtocol v2.0 frame tests passed!")


if __name__ == "__main__":
    main()
