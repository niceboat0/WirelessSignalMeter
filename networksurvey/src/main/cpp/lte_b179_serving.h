#ifndef LTE_B179_SERVING_H
#define LTE_B179_SERVING_H
/*
 * 0xB179 LTE ML1 connected mode intra-frequency measurement results:
 * serving-cell fields of the v4 header (issue #119).
 *
 * Why this exists: in RRC connected mode the only serving-cell measurement the
 * collector decoded was 0xB193. On modems that emit B193 subpacket v48/v50
 * (e.g. RMX2202 / SM8350 in the #119 export) the v48/v50 offsets are still
 * unsettled, every cell fails the physical RSRP window, and the serving cell
 * gets no measurement at all while connected. 0xB17F only arrives while idle,
 * so after an airplane-mode toggle the page showed values during the short idle
 * phase before RRC setup and fell back to Android ~15 s later.
 *
 * B179 arrives several times a second in connected mode on the same devices.
 * Its wide header (v4, 28 bytes) as already used by parse_lte_b179:
 *   u32 E-ARFCN @8, u16 serving PCI @12, u16 subframe @14,
 *   u16 serving filtered RSRP @16, u16 serving filtered RSRQ @20,
 *   u8 neighbor count @24, u8 detected count @25.
 * The v4 layout and signed 16-bit scaling match MobileInsight's
 * LtePhyCmlifmrFmt_v4_Header in dm_collector_c/log_packet.h and the RSRP/RSRQ
 * readers in log_packet_helper.h. Device-frame validation is still required.
 * v3 and v56 are not published here until their serving layout is verified.
 */
#include <stdint.h>
#include <string.h>

/* A fresher B193/B17F serving measurement wins over B179 for this long. */
#define LTE_B179_SERVING_HOLDOFF_MS 2000

struct lte_b179_serving {
    int valid;      /* RSRP inside the physical window */
    int has_rsrq;   /* RSRQ inside its window */
    int pci;
    long earfcn;
    double rsrp, rsrq;
};

static inline uint16_t lte_b179_rd16(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static inline uint32_t lte_b179_rd32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

/* b/n: the whole B179 log body starting at the version byte. Returns valid. */
static inline int lte_b179_serving_read(const uint8_t *b, int n, struct lte_b179_serving *out) {
    memset(out, 0, sizeof(*out));
    out->pci = -1;
    out->earfcn = -1;
    if (!b || n < 28 || b[0] != 4 || (b[4] & 7) != 0) return 0;
    if (b[24] > 128 || b[25] > 128 ||
        n != 28 + 12 * (int)b[24] + 16 * (int)b[25]) return 0;
    uint32_t earfcn = lte_b179_rd32(b + 8);
    int pci = lte_b179_rd16(b + 12);
    if (earfcn > 262143 || pci > 503) return 0;
    out->earfcn = (long)earfcn;
    out->pci = pci;
    out->rsrp = (int16_t)lte_b179_rd16(b + 16) * 0.0625 - 180.0;
    out->rsrq = (int16_t)lte_b179_rd16(b + 20) * 0.0625 - 30.0;
    /* Same windows as the B193 v48/v50 guard and the B179 neighbor entries. */
    out->valid = out->rsrp >= -144.0 && out->rsrp <= -40.0;
    out->has_rsrq = out->valid && out->rsrq > -30.0 && out->rsrq <= 5.0;
    return out->valid;
}

/*
 * Whether a valid B179 serving reading may become the serving measurement.
 * known_pci: current serving PCI, or < 0 when none is known yet.
 * t_meas/src: age stamp and source of the current serving measurement.
 * A different PCI is refused: B179 must not invent a cell change on its own;
 * RRC / B0C2 / B193 / B17F move the serving cell and B179 follows.
 */
static inline int lte_b179_serving_should_publish(int64_t now, int64_t t_meas, const char *src,
                                                  int known_pci, int pci,
                                                  long known_earfcn, long earfcn) {
    if (known_pci >= 0 && known_pci != pci) return 0;
    if (known_earfcn >= 0 && known_earfcn != earfcn) return 0;
    if (!t_meas) return 1;
    if (src && strcmp(src, "B179") == 0) return 1;
    return now - t_meas > LTE_B179_SERVING_HOLDOFF_MS;
}

#endif
