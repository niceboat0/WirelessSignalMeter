#ifndef LTE_NAS_PARAMETERS_H
#define LTE_NAS_PARAMETERS_H

#include <stdint.h>

/* 0xB168 v24: PCell MSG2, TA-present flag, then the 16-bit RAR TA index. */
static int lte_rach_ta(const uint8_t *p, int n) {
    if (!p || n < 12 || p[0] != 24 || (p[4] & 7) || !(p[7] & 4)) return -1;
    unsigned ta = (unsigned)p[10] | ((unsigned)p[11] << 8);
    return ta <= 1282 ? (int)ta : -1;
}

/* TS 24.301 9.9.4.2 / TS 24.008 10.5.6.5; result in kbit/s. */
static double ambr_eps_kbps(uint8_t base, uint8_t ext, uint8_t ext2) {
    double rate = 0;
    if (ext > 250) ext = 250;
    if (base >= 1 && base <= 63) rate = base;
    else if (base >= 64 && base <= 127) rate = 64 + (base - 64) * 8;
    else if (base >= 128 && base <= 254) rate = 576 + (base - 128) * 64;
    if (ext >= 1 && ext <= 74) rate = 8600 + ext * 100;
    else if (ext >= 75 && ext <= 186) rate = 16000 + (ext - 74) * 1000;
    else if (ext >= 187 && ext <= 250) rate = 128000 + (ext - 186) * 2000;
    if (ext2 >= 1 && ext2 <= 254) rate = 256000.0 + ext2 * 256000.0;
    else if (ext2 == 255) rate = 65280000.0;
    return rate;
}

static double extended_apn_ambr_kbps(const uint8_t *p) {
    unsigned unit = p[0];
    if (unit < 3) unit = 3;
    if (unit > 21) unit = 21;
    unsigned group = (unit - 2) / 5;
    unsigned exponent = unit - 2 - group * 5;
    double multiplier = 1000.0 * (1u << (exponent * 2));
    for (unsigned i = 0; i < group; i++) multiplier *= 1000.0;
    return (((unsigned)p[1] << 8) | p[2]) * multiplier;
}

/* Optional IEs after the mandatory EPS QoS, APN and PDN-address LVs.
   TV and TLV-E fields must be skipped by their own lengths, never as TLV. */
static void lte_apn_ambr(const uint8_t *p, int n, double *dl, double *ul) {
    double legacy_dl = 0, legacy_ul = 0, extended_dl = 0, extended_ul = 0;
    while (p && n > 0) {
        int tag = p[0], header = 2, size;
        if (tag & 0x80) { p++; n--; continue; }
        if (n < 2) break;
        if (tag == 0x32 || tag == 0x58) { p += 2; n -= 2; continue; }
        size = p[1];
        if (tag == 0x7b) {
            if (n < 3) break;
            header = 3;
            size = ((int)p[1] << 8) | p[2];
        }
        if (size > n - header) break;
        const uint8_t *v = p + header;
        if (tag == 0x5e && (size == 2 || size == 4 || size == 6)) {
            legacy_dl = ambr_eps_kbps(v[0], size >= 4 ? v[2] : 0, size == 6 ? v[4] : 0);
            legacy_ul = ambr_eps_kbps(v[1], size >= 4 ? v[3] : 0, size == 6 ? v[5] : 0);
        } else if (tag == 0x5f && size == 6) {
            extended_dl = extended_apn_ambr_kbps(v);
            extended_ul = extended_apn_ambr_kbps(v + 3);
        }
        p += header + size;
        n -= header + size;
    }
    /* Extended APN-AMBR below or equal to 65,280 Mbit/s is ignored (9.9.4.2A). */
    *dl = extended_dl > 65280000.0 ? extended_dl : legacy_dl;
    *ul = extended_ul > 65280000.0 ? extended_ul : legacy_ul;
}

#endif
