#ifndef LTE_B193_CELL_H
#define LTE_B193_CELL_H
/*
 * 0xB193 LTE ML1 serving cell meas response, subpacket 0x19 v66 (SM8750).
 *
 * The v66 layout was originally pinned from a field replay and the
 * qcom-band-menu B193_LAYOUTS tables. It is now independently verified
 * against a real QMDL recorded on SM-S9370 (SM8750) during an EPS fallback
 * call (run10, 2026-11-29, 37.8 s / 611 B193v66 frames / 816 cells):
 *   - every frame decodes, every cell passes the PCI/RSRP physical window,
 *   - serving PCI54@EARFCN1750 and PCI472@EARFCN2452 match the LTE serving
 *     cell reported by B193 cell_change events,
 *   - per-cell RSRP/RSRQ agree with the B192 v56 neighbor readings for the
 *     same PCIs (54/56/71@1750, 471/472/473@2452) within 1 dB.
 *
 *   subpacket body: earfcn u32 @0, cell count = byte 4 low 3 bits,
 *                   cells of 144 bytes each from byte 8.
 *   cell: RX mask byte 0, PCI bit 64 (9b), CC bit 76 (3b), serving bit 79,
 *         u32 @44 RSRP bits 0-11 / filtered RSRP bits 12-23 (raw/16 - 180 dBm),
 *         u32 @56 RSRQ bits 0-9 / filtered RSRQ bits 20-31 (raw/16 - 30 dB),
 *         u32 @68 RSSI bits 0-10 (raw/16 - 110 dBm),
 *         per-RX SINR: 10-bit codes at bits 832/842/864/874 (lte_b193_sinr.h).
 *
 * The v36/v48/v50 paths in root_diag.c keep their replay-derived offsets.
 * v66 modems never emit those versions, so they cannot be calibrated with an
 * SM8750 capture; they need a QMDL recorded on an older modem (SD765G class)
 * while camped on LTE. tools/b193_calibrate.py prints the subpacket-version
 * histogram and decoded values of any B193 trace to support that work.
 */
#include <stdint.h>

#include "lte_b193_sinr.h"

struct lte_b193_v66_cell {
    int valid; /* PCI range and the physical RSRP window passed */
    int pci, cc, is_serving, rx_mask;
    double rsrp, rsrp_filt, rsrq, rsrq_filt, rssi;
    struct lte_b193_sinr sinr;
};

static inline uint16_t lte_b193_rd16(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

/* cb points at a 144-byte v66 cell block inside a subpacket body. */
static inline void lte_b193_v66_cell(const uint8_t *cb, struct lte_b193_v66_cell *out) {
    uint16_t v0 = lte_b193_rd16(cb + 8);
    uint32_t wr = lte_b193_rd32(cb + 44), wq = lte_b193_rd32(cb + 56), ws = lte_b193_rd32(cb + 68);
    out->pci = v0 & 0x1ff;
    out->cc = (v0 >> 12) & 7;
    out->is_serving = v0 >> 15;
    out->rx_mask = cb[0] & 15;
    out->rsrp = -180.0 + (wr & 0xfff) / 16.0;
    out->rsrp_filt = -180.0 + ((wr >> 12) & 0xfff) / 16.0;
    out->rsrq = -30.0 + (wq & 0x3ff) / 16.0;
    out->rsrq_filt = -30.0 + ((wq >> 20) & 0xfff) / 16.0;
    out->rssi = -110.0 + (ws & 0x7ff) / 16.0;
    lte_b193_v66_sinr(cb, &out->sinr);
    out->valid = out->pci <= 503 && out->rsrp >= -144.0 && out->rsrp <= -40.0;
}

#endif
