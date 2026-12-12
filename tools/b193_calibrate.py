#!/usr/bin/env python3
"""B193 (LTE ML1 serving cell meas response) QMDL calibration tool.

Parses a raw DIAG/QMDL capture, extracts every 0xB193 record and prints:

  1. the subpacket (id, version, size) histogram - this is the first thing to
     look at when calibrating a new modem, because the cell offsets differ per
     subpacket version (v36/v48/v50/v66 each have a different cell layout),
  2. for v36/v48/v50/v66 subpackets, the per-cell PCI/CC/serving/RSRP/RSRQ/SINR
     values decoded with the calibrated production formulas - cross-check them
     against the B179/B192 readings or the RRC measurementReport of the same cells,
  3. per-EARFCN serving/neighbor occupancy.

Usage:
    python tools/b193_calibrate.py <capture.qmdl>

The QMDL framing implemented here was verified against captures from
SM-S9370 (SM8750): HDLC 0x7E framing with 0x7D escaping and CRC-16/X.25,
records of the form [0x10][0x00][len u16][rlen u16][code u16][ts u64][body].

Legacy layouts are pinned from qcom-band-menu: v36 (1024-bit cells), v48
(1120-bit cells, combined RSRP +640 raw), and v50 (1312-bit cells with an RX
valid mask). v66 uses the production helper shared with the native decoder.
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

def bits(b, start, width):
    value = 0
    for i in range(width):
        value |= ((b[(start + i) // 8] >> ((start + i) % 8)) & 1) << i
    return value


LEGACY_LAYOUTS = {
    36: dict(cell0=8, cell_bytes=128, count_bits=16, pci=0, slot=9, serving=12,
             rsrp=236, rsrp_add=0, rsrp_rx=(138, 172, 0, 0), rsrq=352,
             rsrq_rx=(288, 308, 330, 340), sinr=(640, 649, 672, 681), valid_rx=None),
    48: dict(cell0=12, cell_bytes=140, count_bits=16, pci=0, slot=9, serving=12,
             rsrp=268, rsrp_add=640, rsrp_rx=(138, 172, 204, 256), rsrq=384,
             rsrq_rx=(320, 340, 362, 372), sinr=(736, 745, 768, 777), valid_rx=None),
    50: dict(cell0=8, cell_bytes=164, count_bits=3, pci=64, slot=73, serving=76,
             rsrp=332, rsrp_add=0, rsrp_rx=(202, 236, 268, 320), rsrq=448,
             rsrq_rx=(384, 404, 426, 436), sinr=(864, 873, 896, 905), valid_rx=0),
}


def decode_rsrp(raw, add=0):
    if raw in (0xFFF, 0x961):
        return None
    value = -180.0 + (raw + add) / 16.0
    return round(value, 4) if -144.0 <= value <= -40.0 else None


def decode_rsrq(raw):
    if raw in (0x3FF, 0x281):
        return None
    value = -30.0 + raw / 16.0
    return round(value, 4) if -30.0 < value <= 5.0 else None


def decode_sinr(raw):
    if raw in (0x1FF, 501):
        return None
    value = -20.0 + raw / 10.0
    return round(value, 4) if -20.0 <= value <= 30.0 else None


def legacy_cells(sb, version):
    layout = LEGACY_LAYOUTS[version]
    count = bits(sb, 32, layout["count_bits"])
    out = []
    for index in range(min(count, 8)):
        start = layout["cell0"] + index * layout["cell_bytes"]
        cell = sb[start:start + layout["cell_bytes"]]
        if len(cell) < layout["cell_bytes"]:
            break
        mask = bits(cell, layout["valid_rx"], 16) & 0xF if layout["valid_rx"] is not None else 0xF
        pci = bits(cell, layout["pci"], 9)
        combined = decode_rsrp(bits(cell, layout["rsrp"], 12), layout["rsrp_add"])
        chains = [decode_rsrp(bits(cell, bit, 12)) if bit else None for bit in layout["rsrp_rx"]]
        rsrp = combined if combined is not None else max((v for i, v in enumerate(chains) if mask & (1 << i) and v is not None), default=None)
        combined_rsrq = decode_rsrq(bits(cell, layout["rsrq"], 10))
        rsrq_chains = [decode_rsrq(bits(cell, bit, 10)) if bit else None for bit in layout["rsrq_rx"]]
        rsrq = combined_rsrq if combined_rsrq is not None else max((v for i, v in enumerate(rsrq_chains) if mask & (1 << i) and v is not None), default=None)
        sinr_chains = [decode_sinr(bits(cell, bit, 9)) for bit in layout["sinr"]]
        sinr = max((v for i, v in enumerate(sinr_chains) if mask & (1 << i) and v is not None), default=None)
        if rsrp is None and rsrq is None and sinr is None:
            continue
        out.append({"idx": index, "pci": pci, "cc": bits(cell, layout["slot"], 3),
                    "serving": bits(cell, layout["serving"], 1), "rsrp": rsrp,
                    "rsrp_rx": chains, "rsrq": rsrq, "rsrq_rx": rsrq_chains,
                    "sinr": sinr, "sinr_rx": sinr_chains})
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
            if sid != 0x19:
                continue
            earfcn = rd32(sb, 0)
            if sv == 66:
                cells = v66_cells(sb, len(sb))
            elif sv in LEGACY_LAYOUTS:
                cells = legacy_cells(sb, sv)
            else:
                continue
            for cell in cells:
                per_earfcn[earfcn]["serving" if cell["serving"] else "neighbor"] += 1
                if cells_printed < 24:
                    print("  v%d earfcn=%d cell=%s" % (sv, earfcn, cell))
                    cells_printed += 1

    print("\nB193 frames: %d (hdlc frames=%d, crc errors=%d, walk errors=%d)"
          % (b193_frames, len(frames), bad, walk_errors))
    print("\nsubpacket histogram:")
    for (sid, sv, size), count in sorted(sub_hist.items()):
        print("  id=0x%02X sv=%-3d size=%-5d count=%d" % (sid, sv, size, count))
    print("\nper-EARFCN occupancy (B193):")
    for earfcn in sorted(per_earfcn):
        o = per_earfcn[earfcn]
        print("  earfcn=%-6d serving=%d neighbor=%d" % (earfcn, o["serving"], o["neighbor"]))
    unsettled = sorted({sv for (sid, sv, _) in sub_hist if sid == 0x19 and sv not in (*LEGACY_LAYOUTS, 66)})
    if unsettled:
        print("\nNOTE: unsupported subpacket versions present: %s - extend "
              "parse_lte_b193() in root_diag.c after pinning their offsets." % unsettled)
    return 0


if __name__ == "__main__":
    sys.exit(main())
