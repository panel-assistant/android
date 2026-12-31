#!/usr/bin/env python3
"""Corpus grammars for relay arguments, recovery owner frames, ASHv2/EZSP, and sensor targets."""
from pathlib import Path
import struct
import sys

ASH_RESERVED = {0x7E, 0x7D, 0x11, 0x13, 0x18, 0x1A}


def ash_crc16(data: bytes) -> int:
    crc = 0xFFFF
    for b in data:
        crc ^= b << 8
        for _ in range(8):
            crc = ((crc << 1) ^ 0x1021) & 0xFFFF if (crc & 0x8000) else ((crc << 1) & 0xFFFF)
    return crc


def ash_randomize(data: bytes) -> bytes:
    r = 0x42
    out = bytearray()
    for b in data:
        out.append(b ^ r)
        r = ((r >> 1) ^ 0xB8) if (r & 1) else (r >> 1)
    return bytes(out)


def ash_stuff(raw: bytes) -> bytes:
    crc = ash_crc16(raw)
    body = raw + bytes([crc >> 8, crc & 0xFF])
    out = bytearray()
    for b in body:
        if b in ASH_RESERVED:
            out.append(0x7D)
            out.append(b ^ 0x20)
        else:
            out.append(b)
    out.append(0x7E)
    return bytes(out)


def ash_data_frame(frm: int, ack: int, ezsp_pkt: bytes) -> bytes:
    ctrl = ((frm & 7) << 4) | (ack & 7)
    return ash_stuff(bytes([ctrl]) + ash_randomize(ezsp_pkt))


def ezsp_resp(seq: int, cmd_id: int, params: bytes, legacy: bool = False, cb_type: int = 0x00) -> bytes:
    fc = 0x80 | cb_type
    if legacy:
        return bytes([seq & 0xFF, fc, cmd_id & 0xFF]) + params
    return bytes([seq & 0xFF, fc, 0x01, cmd_id & 0xFF, (cmd_id >> 8) & 0xFF]) + params


def build_ezsp_probe_transcript(proto: int) -> bytes:
    rstack = ash_stuff(bytes([0xC1, 0x02, 0x0B]))
    frames = [rstack]
    # 1) Legacy version(4) -> announces proto (8 or 14)
    frames.append(ash_data_frame(0, 1, ezsp_resp(0, 0x0000, bytes([proto, 0x02, 0x40, 0x74]), legacy=True)))
    # 2) Extended version(proto) -> confirms proto
    frames.append(ash_data_frame(1, 2, ezsp_resp(1, 0x0000, bytes([proto, 0x02, 0x40, 0x74]), legacy=False)))
    # 3) GET_EUI64
    frames.append(ash_data_frame(2, 3, ezsp_resp(2, 0x0026, bytes([1, 2, 3, 4, 5, 6, 7, 8]))))
    # 4) NETWORK_STATE = JOINED_NETWORK (2)
    frames.append(ash_data_frame(3, 4, ezsp_resp(3, 0x0018, bytes([2]))))
    # 5) GET_NETWORK_PARAMETERS (status 1B for v8, 4B for v14; nodeType=2 router, epid(8), pan=0x1234, txpwr=8, ch=15)
    st = b"\x00\x00\x00\x00" if proto >= 14 else b"\x00"
    nwk = bytes([2]) + bytes([0xAA] * 8) + bytes([0x34, 0x12, 8, 15]) + bytes([0] * 8)
    frames.append(ash_data_frame(4, 5, ezsp_resp(4, 0x0028, st + nwk)))
    # 6) GET_NODE_ID = 0x1234
    frames.append(ash_data_frame(5, 6, ezsp_resp(5, 0x0027, bytes([0x34, 0x12]))))
    return b"".join(frames)


def build_ezsp_join_transcript(proto: int) -> bytes:
    st_ok = b"\x00\x00\x00\x00" if proto >= 14 else b"\x00"
    st_up = b"\x15\x00\x00\x00" if proto >= 14 else b"\x90"
    frames = [
        # NETWORK_STATE = NO_NETWORK (0)
        ash_data_frame(0, 1, ezsp_resp(0, 0x0018, bytes([0]))),
        # SET_INITIAL_SECURITY = OK
        ash_data_frame(1, 2, ezsp_resp(1, 0x0068, st_ok)),
        # START_SCAN = OK
        ash_data_frame(2, 3, ezsp_resp(2, 0x001A, st_ok)),
        # Async NETWORK_FOUND (ch=15, pan=0x1234, epid(8), allowing_join=1, stack=2, nwk_upd=1, lqi=240)
        ash_data_frame(3, 3, ezsp_resp(9, 0x001B, bytes([15, 0x34, 0x12]) + bytes([0xBB] * 8) + bytes([1, 2, 1, 240]), cb_type=0x10)),
        # Async SCAN_COMPLETE (ch=15, status=OK)
        ash_data_frame(4, 3, ezsp_resp(10, 0x001C, bytes([15]) + st_ok, cb_type=0x10)),
        # JOIN_NETWORK = OK
        ash_data_frame(5, 4, ezsp_resp(3, 0x001F, st_ok)),
        # Async STACK_STATUS = NETWORK_UP
        ash_data_frame(6, 4, ezsp_resp(11, 0x0019, st_up, cb_type=0x10)),
    ]
    return b"".join(frames)


target, root = sys.argv[1], Path(sys.argv[2])
out = root / "seeds"
out.mkdir(parents=True, exist_ok=True)
for previous in out.iterdir():
    if previous.is_file():
        previous.unlink()

if target == "cdprelay":
    seeds = [p + b"\0" + name for p in (b"1023", b"1024", b"65535", b"65536", b"-1", b"99999999999999999999")
             for name in (b"webview_devtools_remote_1", b"webview_devtools_remote_0", b"other", b"webview_devtools_remote_1;id")]
    tokens = ["1024", "65535", "webview_devtools_remote_", "webview_devtools_remote_1"]
elif target == "recovery":
    nonce = b"a" * 64
    seeds = [b"STATUS\n", b"SHELL 100 3\nabc", b"SHELL 100 3\na\0b", b"SHELL 100 4\nabc",
             b"SHELL 180001 3\nabc", b"SHELL 100 65537\n", b"SHELL 100 3 extra\nabc",
             b"SHELL 100 65536\n" + b"x" * 65536, b"STATUS\r\n", b"STATUS\0\n", b"X" * 160 + b"\n"]
    seeds += [verb + b" " + nonce + b"\n" for verb in (b"ARM", b"BEAT", b"RECOVER")]
    tokens = ["SHELL", "ARM", "BEAT", "RECOVER", "STATUS", "65536", "180000", "a" * 64]
elif target == "ezsp":
    seeds = [
        # Mode 0: ASH framing & stuffing round-trip with reserved bytes
        b"\x00\x01\xC0\x7E\x7D\x11\x13\x18\x1A\xFF",
        b"\x00\x00" + ash_stuff(bytes([0xC1, 0x02, 0x0B])),
        b"\x00\x01" + bytes(range(64)),
        # Mode 1: ash_handle_rx_frame + callbacks (v8 and v14)
        b"\x01\x04\x02\x01\x00" + bytes([20]) + bytes([0x01]) + ash_randomize(ezsp_resp(0, 0x001B, bytes([15, 0x34, 0x12]) + b"\x01" * 8 + bytes([1, 2, 1, 200]), cb_type=0x10)),
        b"\x01\x0A\x06\x01\x00" + bytes([12]) + bytes([0x01]) + ash_randomize(ezsp_resp(0, 0x0019, b"\x15\x00\x00\x00", cb_type=0x10)),
        b"\x01\x04\x00\x01\x00\x01\xC2\x01\x81\x01\xA1",
        # Mode 2: Full EZSPPROBE + EZSPSTART transcripts (v8 and v14, single and AUTO)
        b"\x02\x00" + build_ezsp_probe_transcript(8),
        b"\x02\x03" + build_ezsp_probe_transcript(14),
        b"\x02\x04" + build_ezsp_probe_transcript(8),
        b"\x02\x07" + build_ezsp_probe_transcript(14),
        b"\x02\x01" + ash_stuff(bytes([0xC2, 0x02, 0x51])),
        # Mode 3: Full EZSPJOIN router scan/join transcripts (v8 and v14)
        b"\x03\x00" + build_ezsp_join_transcript(8),
        b"\x03\x01" + build_ezsp_join_transcript(14),
        # Mode 4: Wire command & mode gate
        b"\x04115200_XON",
        b"\x04AUTO",
        b"\x04/dev/ttyS5",
        b"\x04115200_XON extra",
        b"\x04",
        # Mode 5: /proc external-holder scan (free, busy, inaccessible)
        b"\x05\x03\x02\x03999\x041000\x02\x03\x03\x04\x01\x01\x05",
        b"\x05\x07\x01\x0242\x01\x01\x00\x00",
        b"\x05\x03\x01\x03777\x01\x05\x07\x01\x02",
    ]
    tokens = ["115200_XON", "115200_RTS", "57600_XON", "AUTO", "/dev/ttyS5", b"\x7e", b"\x7d", b"\x1a", b"\xc1\x02"]
elif target == "sensors":
    meas_ok = struct.pack("<3i10I", 120, 0, 95, *([0] * 10))[:32]
    meas_neg = struct.pack("<3i10I", -2147483648, 2147483647, -1, *([0xFFFFFFFF] * 10))[:32]
    seeds = [
        # Mode 0: STKI2C (valid PDT_ID 0x5F -> ready/not-ready/reprobe, non-STK PDT_ID 0x42, extra arg)
        b"\x00\x01\x02\x00\x5f\x00\x00\x00\x80\x01\x23\x00\x00\x45\x67\x06\x80\xFF\xFF",
        b"\x00\x02\x01\x00\x51\x00\x00\x00\x80\x00\x01extra",
        b"\x00\x01\x01\x00\x42\x00\x00\x00\x00\x00\x00",
        b"\x00\x07\x02\x07\x00\x00\x00",
        # Mode 1: VI530X (cold start + cached read, retry after error, extreme signed measurements)
        b"\x01\x00\x02" + meas_ok + meas_neg,
        b"\x01\x44\x02" + meas_ok,
        b"\x01\x00\x12" + meas_ok + meas_ok,
        # Mode 2: GPIOREAD & RELAYREAD
        b"\x02\x00\x0218\x021\n\x03in\n",
        b"\x02\x00\x0565536\x020\n\x04out\n",
        b"\x02\x00\x0201\x041\x00\n\n\x03in\n",
        b"\x02\x01\x0bRELAY COUNT\x021\n\x00\x04\x00\x01\x02\x80",
        b"\x02\x01\x0aST_RELAY 1\x021\n\x00",
        b"\x02\x03\x0bRELAY COUNT\x00\x00",
        # Mode 3: GPIOWATCH + GPIOSUBSCRIBE + GPIORESET
        b"\x03\x1c\x0218\x021\n\x05none\n",
        b"\x03\x04\x0218\x020\n\x05both\n",
        b"\x03\x00\x0565536\x021\n\x05none\n",
        b"\x03\x03\x0218\x04bad!\x07rising\n",
        # Mode 4: CHT8305 evdev scan (valid pair, sun-ths/sun-hum pair, duplicate ambiguous, mixed)
        b"\x04\x02\x01\x00\x20\x09\x00\x00\x21\x01\x88\x13\x00\x00",
        b"\x04\x02\x41\x02\x20\x09\x00\x00\x61\x03\x88\x13\x00\x00",
        b"\x04\x03\x01\x00\x20\x09\x00\x00\x01\x01\x20\x09\x00\x00\x21\x02\x88\x13\x00\x00",
        b"\x04\x00\x03\x64\x00\x03\x32\x00",
        # Mode 5: EMMCSTAT (/proc/mounts + dm-slave walk + mmc device/stat + ext4)
        b"\x05\x01" + b"/dev/block/dm-0 /data ext4 rw,dirsync 0 0\n\x00" + b"Q823MB\x000x000015\x000x02 0x03\x000x01\x001 2 3 4 5 6 987654 8 9 10 11\x0012345\x00678\x00",
        b"\x05\x03" + b"/dev/block/by-name/userdata /data ext4 rw 0 0\n\x00" + b"AJTD4R\x000x15\x000x0a 0x0b\x000x02\x000 0 0 0 0 0 42 0 0 0 0\x00999\x0011\x00",
        b"\x05\x05" + b"/dev/block/dm-0 /data f2fs rw 0 0\n\x00" + b"BAD\x000x99\x000x0c 0x01\x000x01\x001 2\x00",
        b"\x05\x00" + b"tmpfs /data tmpfs rw 0 0\n\x00" + b"MMC0\x000x45\x000x01 0x01\x000x01\x000 0 0 0 0 0 77 0 0 0 0\x00",
        b"\x05\x09" + b"/dev/block/sda1 /data ext4 rw 0 0\n\x00",
        # Mode 6: LED & LEDCHECK (valid /sys/devices target, forbidden attrs, symlink escape)
        b"\x06\x00/sys/class/leds/red/brightness 255",
        b"\x06\x01/sys/class/leds/red/brightness",
        b"\x06\x00/sys/class/leds/avs-pwm-led/avsux_select 1",
        b"\x06\x01/sys/class/leds/avs-pwm-led/custom_animation",
        b"\x06\x00/sys/class/leds/escape/brightness 1",
        b"\x06\x00/sys/class/leds/dev_escape/brightness 1",
        b"\x06\x00/sys/class/leds/red/UEVENT change",
        b"\x06\x00/sys/class/leds/../backlight/brightness 0",
        # Mode 7: zigbee_mqtt (zb_mqtt_tick full handshake + KeepAlive timeout + 2-byte varint + retry)
        b"\x07\x00\x04user\x04pass"
        + b"\x04\x02\x20\x02\x00\x00"
        + b"\x05\x03\x90\x03\x00\x01\x00"
        + bytes([len(b"\x30" + bytes([2 + 26 + 48]) + b"\x00\x1azigbee/system/availability{\"online\": false, \"reason\": \"KeepAlive timeout\"}"), 1])
        + b"\x30" + bytes([2 + 26 + 48]) + b"\x00\x1azigbee/system/availability{\"online\": false, \"reason\": \"KeepAlive timeout\"}"
        + b"\x02\x30\xd0\x00",
        b"\x07\x01\x01u\x00"
        + b"\x04\x01\x20\x02\x00\x00"
        + b"\x05\x01\x90\x03\x00\x01\x00"
        + b"\x85\x01\x30\x82\x01" + b"\x00\x04test" + b"A" * 124,
        b"\x07\x02\x02ab\x02cd\x03\x10\x20\x02\x00\x05\x02\x50\x30\x80",
    ]
    tokens = ["RELAY COUNT", "ST_RELAY 1", "STRELAY 16", "65535", "65536", "both", "none", "rising", "falling", "temperature", "humidity",
              "mmcblk0", "dm-0", "dirsync", "/sys/class/leds/red/brightness", "avsux_select", "custom_animation", "zigbee/system/availability"]
else:
    raise SystemExit("Unknown target: " + target)

def encode_dict_token(token: str | bytes) -> str:
    raw = token if isinstance(token, bytes) else token.encode("utf-8")
    parts = []
    for b in raw:
        if b == 0x5C:
            parts.append("\\\\")
        elif b == 0x22:
            parts.append('\\"')
        elif 0x20 <= b <= 0x7E:
            parts.append(chr(b))
        else:
            parts.append(f"\\x{b:02x}")
    return '"' + "".join(parts) + '"\n'


for index, data in enumerate(seeds):
    (out / str(index)).write_bytes(data)
(root / "commands.dict").write_text("".join(encode_dict_token(token) for token in tokens), encoding="ascii")
