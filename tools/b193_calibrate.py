#!/usr/bin/env python3
"""B193 (LTE ML1 serving cell meas response) QMDL calibration tool.

Parses a raw DIAG/QMDL capture, extracts every 0xB193 record and prints:

  1. the subpacket (id, version, size) histogram - this is the first thing to
     look at when calibrating a new modem, because the cell offsets differ per
     subpacket version (v36/v48/v50 are the replay-derived, unsettled ones;
     v66 is the SM8750 layout pinned in lte_b193_cell.h),
  2. for v66 subpackets, the per-cell PCI/CC/serving/RSRP/RSRQ/RSSI/SINR values
     decoded with the production formulas - cross-check them against the B192
     neighbor readings or the RRC measurementReport of the same cells,
  3. per-EARFCN serving/neighbor occupancy.

Usage:
    python tools/b193_calibrate.py <capture.qmdl>

The QMDL framing implemented here was verified against captures from
SM-S9370 (SM8750): HDLC 0x7E framing with 0x7D escaping and CRC-16/X.25,
records of the form [0x10][0x00][len u16][rlen u16][code u16][ts u64][body].

Known limitation: v48/v50 offsets cannot be calibrated from an SM8750 capture
because that modem only emits v66. Use a capture from an older modem
(SD765G class) recorded while camped on LTE, then extend
parse_lte_b193() in root_diag.c with the pinned offsets.
"""
import collections
import struct
import sys


def crc16_x25(buf):
    crc = 0xFFFF
    for b in buf:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8408 if crc & 1 else crc >> 1
    return crc ^ 0xFFFF


def hdlc_frames(data):
    frames, cur, i, n = [], [], 0, len(data)
    bad = 0
    while i < n:
        c = data[i]
        i += 1
        if c == 0x7E:
            if len(cur) >= 4:
                p = bytes(cur)
                if crc16_x25(p[:-2]) == (p[-2] | (p[-1] << 8)):
                    frames.append(p[:-2])
                else:
                    bad += 1
            cur = []
        elif c == 0x7D:
            if i < n:
                cur.append(data[i] ^ 0x20)
                i += 1
        else:
            cur.append(c)
    return frames, bad


def rd16(b, o):
    return b[o] | (b[o + 1] << 8)


def rd32(b, o):
    return b[o] | (b[o + 1] << 8) | (b[o + 2] << 16) | (b[o + 3] << 24)


def v66_cells(sb, sbl):
    """Decode a v66 subpacket body into per-cell dicts (see lte_b193_cell.h)."""
    ncells = sb[4] & 7
    out = []
    for c in range(ncells):
        cb = sb[8 + c * 144:8 + (c + 1) * 144]
        if len(cb) < 144:
            break
        v0 = rd16(cb, 8)
        wr, wq, ws = rd32(cb, 44), rd32(cb, 56), rd32(cb, 68)
        sinr = []
        for rx in range(4):
            raw = (rd32(cb, 104 + 4 * (rx // 2)) >> (10 * (rx % 2))) & 1023
            sinr.append(None if raw in (511, 601) or raw > 650 else raw * 0.1 - 20.0)
        out.append({
            "idx": c,
            "pci": v0 & 0x1FF,
            "cc": (v0 >> 12) & 7,
            "serving": v0 >> 15,
            "rx_mask": cb[0] & 15,
            "rsrp": -180.0 + (wr & 0xFFF) / 16.0,
            "rsrp_filt": -180.0 + ((wr >> 12) & 0xFFF) / 16.0,
            "rsrq": -30.0 + (wq & 0x3FF) / 16.0,
            "rsrq_filt": -30.0 + ((wq >> 20) & 0xFFF) / 16.0,
            "rssi": -110.0 + (ws & 0x7FF) / 16.0,
            "sinr_rx": [round(x, 1) if x is not None else None for x in sinr],
        })
    return out


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    data = open(sys.argv[1], "rb").read()
    frames, bad = hdlc_frames(data)

    sub_hist = collections.Counter()
    b193_frames = 0
    walk_errors = 0
    per_earfcn = collections.defaultdict(lambda: {"serving": 0, "neighbor": 0})
    cells_printed = 0

    for f in frames:
        if len(f) < 16 or rd16(f, 6) != 0xB193:
            continue
        b193_frames += 1
        body = f[16:]
        if len(body) < 8 or body[0] != 1:
            walk_errors += 1
            continue
        nsub, pos = body[1], 4
        for _ in range(nsub):
            if pos + 4 > len(body):
                walk_errors += 1
                break
            sid, sv = body[pos], body[pos + 1]
            size = rd16(body, pos + 2)
            if size < 4 or size > len(body) - pos:
                walk_errors += 1
                break
            sb = body[pos + 4:pos + size]
            pos += size
            sub_hist[(sid, sv, size)] += 1
            if sid != 0x19 or sv != 66:
                continue
            earfcn = rd32(sb, 0)
            for cell in v66_cells(sb, len(sb)):
                per_earfcn[earfcn]["serving" if cell["serving"] else "neighbor"] += 1
                if cells_printed < 24:
                    print("  v66 earfcn=%d cell=%s" % (earfcn, cell))
                    cells_printed += 1

    print("\nB193 frames: %d (hdlc frames=%d, crc errors=%d, walk errors=%d)"
          % (b193_frames, len(frames), bad, walk_errors))
    print("\nsubpacket histogram:")
    for (sid, sv, size), count in sorted(sub_hist.items()):
        print("  id=0x%02X sv=%-3d size=%-5d count=%d" % (sid, sv, size, count))
    print("\nper-EARFCN occupancy (v66):")
    for earfcn in sorted(per_earfcn):
        o = per_earfcn[earfcn]
        print("  earfcn=%-6d serving=%d neighbor=%d" % (earfcn, o["serving"], o["neighbor"]))
    unsettled = sorted({sv for (sid, sv, _) in sub_hist if sid == 0x19 and sv not in (36, 48, 50, 66)})
    if unsettled:
        print("\nNOTE: unsettled subpacket versions present: %s - extend "
              "parse_lte_b193() in root_diag.c after pinning their offsets." % unsettled)
    return 0


if __name__ == "__main__":
    sys.exit(main())
