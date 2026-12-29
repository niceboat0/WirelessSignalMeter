/* Host tests for the QMI NAS lock builders (pure frame construction).
   Frames are compared byte for byte against the protocol tables in
   reports/qmi-instant-lock-and-nv-spc-2026-11-26.md. */
#include <stddef.h>
#include <stdint.h>

/* Freestanding host target: zero initialisers need memset. It must be a
   global symbol so the compiler-generated calls resolve. */
void *memset(void *p, int c, size_t n) {
    unsigned char *q = (unsigned char *)p;
    for (size_t i = 0; i < n; i++) q[i] = (unsigned char)c;
    return p;
}

void *memcpy(void *dest, const void *source, size_t n) {
    unsigned char *out = (unsigned char *)dest;
    const unsigned char *in = (const unsigned char *)source;
    for (size_t i = 0; i < n; i++) out[i] = in[i];
    return dest;
}

#include "qmi_probe_msg.h"

int _fltused = 0;

#define CHECK(x) do { if (!(x)) return __LINE__; } while (0)

static int str_eq(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

static uint8_t out[4096];

__declspec(dllexport) int test_qmi_lock(void) {
    /* LTE cell lock set: count 1, pci 322 (0x0142), earfcn 300, apply 1. */
    uint16_t pci = 322;
    uint32_t earfcn = 300;
    size_t n = qp_nas_lte_lock_set(out, 7, &pci, &earfcn, 1);
    CHECK(n == 7 + (3 + 7) + (3 + 1));
    CHECK(out[0] == QMI_TYPE_REQ);
    CHECK(qp_read16(out + 1) == 7);
    CHECK(qp_read16(out + 3) == QMI_NAS_LTE_LOCK_SET);
    CHECK(qp_read16(out + 5) == n - QMI_HEADER);
    CHECK(out[7] == QP_TLV_LTE_LIST && qp_read16(out + 8) == 7);   /* tag|len|count|pci|earfcn */
    CHECK(out[10] == 1);                                           /* count */
    CHECK(out[11] == 0x42 && out[12] == 0x01);                     /* pci LE */
    CHECK(out[13] == 0x2C && out[14] == 0x01 && out[15] == 0 && out[16] == 0); /* earfcn LE */
    CHECK(out[17] == QP_TLV_LTE_APPLY && qp_read16(out + 18) == 1 && out[20] == 1);

    /* LTE clear: count 0 still carries the list TLV and apply. */
    n = qp_nas_lte_lock_set(out, 8, NULL, NULL, 0);
    CHECK(n == 7 + (3 + 1) + (3 + 1));
    CHECK(out[7] == QP_TLV_LTE_LIST && qp_read16(out + 8) == 1 && out[10] == 0);

    /* NR PCI lock: type 0, then the 74-byte PCI value. */
    uint8_t bands[64] = {0};
    bands[0] = 0x20;                                               /* n78 bit 7 -> byte 0 */
    n = qp_nas_nr_lock_set_pci(out, 9, 100, 1, 627264, bands);
    CHECK(n == 7 + (3 + 4) + (3 + 74));
    CHECK(qp_read16(out + 3) == QMI_NAS_NR_LOCK_SET);
    CHECK(out[7] == QP_TLV_NR_TYPE && qp_read16(out + 8) == 4 && qp_read32(out + 10) == 0);
    CHECK(out[14] == QP_TLV_NR_PCI && qp_read16(out + 15) == 74);
    CHECK(qp_read16(out + 17) == 100);                             /* pci */
    CHECK(qp_read32(out + 19) == 1);                               /* scs index */
    CHECK(qp_read32(out + 23) == 627264);                          /* arfcn */
    CHECK(out[27] == 0x20);                                        /* band mask */

    /* NR ARFCN-only lock: type 1, 9-byte value. */
    n = qp_nas_nr_lock_set_arfcn(out, 10, 627264, 1);
    CHECK(n == 7 + (3 + 4) + (3 + 9));
    CHECK(qp_read32(out + 10) == 1);
    CHECK(out[14] == QP_TLV_NR_ARFCN && qp_read16(out + 15) == 9);
    CHECK(out[17] == 1);                                           /* count */
    CHECK(qp_read32(out + 18) == 627264);
    CHECK(qp_read32(out + 22) == 1);

    /* NR clear: type 2 only. */
    n = qp_nas_nr_lock_clear(out, 11);
    CHECK(n == 7 + (3 + 4));
    CHECK(qp_read32(out + 10) == 2);

    /* System selection preference: duration, mode, LTE mask, NR mask. */
    uint8_t lte[8] = {0};
    lte[0] = 0x04;                                                 /* B3 */
    n = qp_nas_ssp_set(out, 12, lte, bands, 16);
    CHECK(qp_read16(out + 3) == QMI_NAS_SET_SSP);
    size_t at = 7;
    CHECK(out[at] == QP_TLV_SSP_DURATION && qp_read16(out + at + 1) == 1 && out[at + 3] == 1);
    at += 4;
    CHECK(out[at] == QP_TLV_SSP_MODE && qp_read16(out + at + 1) == 2 && qp_read16(out + at + 3) == 16);
    at += 5;
    CHECK(out[at] == QP_TLV_SSP_LTE_BANDS && qp_read16(out + at + 1) == 8 && out[at + 3] == 0x04);
    at += 11;
    CHECK(out[at] == QP_TLV_SSP_NR_BANDS && qp_read16(out + at + 1) == 64 && out[at + 3] == 0x20);
    at += 67;
    CHECK(at == n);
    CHECK(qp_read16(out + 5) == n - QMI_HEADER);

    /* GET requests are header-only. */
    n = qp_nas_ssp_get(out, 13);
    CHECK(n == QMI_HEADER && qp_read16(out + 3) == QMI_NAS_GET_SSP);
    n = qp_nas_lte_lock_get(out, 14);
    CHECK(n == QMI_HEADER && qp_read16(out + 3) == QMI_NAS_LTE_LOCK_GET);
    n = qp_nas_nr_lock_get(out, 15);
    CHECK(n == QMI_HEADER && qp_read16(out + 3) == QMI_NAS_NR_LOCK_GET);

    /* DMS hardware capability GET is header-only. */
    n = qp_dms_get_bands(out, 17);
    CHECK(n == QMI_HEADER && qp_read16(out + 3) == QMI_DMS_GET_BANDS);

    /* Band list -> bit band-1 masks (LTE 8 bytes, NR 64 bytes). */
    uint8_t list[6];                     /* count 2, bands 3 and 78 (LE u16) */
    list[0] = 2; list[1] = 0;
    list[2] = 3; list[3] = 0;
    list[4] = 78; list[5] = 0;
    uint8_t lte_m[8] = {0}, nr_m[64] = {0};
    qp_mask_from_band_list(list, 6, lte_m, 8);
    CHECK(lte_m[0] == 0x04);                                           /* band 3 -> bit 2 */
    qp_mask_from_band_list(list, 6, nr_m, 64);
    CHECK(nr_m[9] == 0x20);                                            /* band 78 -> bit 77 = byte 9, bit 5 */
    uint8_t edge[4];                     /* band 512 lands on the last bit */
    edge[0] = 1; edge[1] = 0; edge[2] = 0x00; edge[3] = 0x02;
    uint8_t nr_edge[64] = {0};
    qp_mask_from_band_list(edge, 4, nr_edge, 64);
    CHECK(nr_edge[63] == 0x80);

    /* Restore path (bands-restore): hardware-derived mask, duration only and
       no mode TLV, so the modem's network mode preference is left untouched. */
    n = qp_nas_ssp_set(out, 2, lte_m, NULL, -1);
    CHECK(qp_read16(out + 3) == QMI_NAS_SET_SSP);
    CHECK(n == QMI_HEADER + (3 + 1) + (3 + 8));
    CHECK(qp_read16(out + 5) == n - QMI_HEADER);
    at = 7;
    CHECK(out[at] == QP_TLV_SSP_DURATION && qp_read16(out + at + 1) == 1 && out[at + 3] == 1);
    at += 4;
    CHECK(out[at] == QP_TLV_SSP_LTE_BANDS && qp_read16(out + at + 1) == 8 && out[at + 3] == 0x04);
    at += 11;
    CHECK(at == n);

    /* qp_find_tlv on a synthetic response: result TLV then an LTE mask. */
    uint8_t resp[64];
    size_t r = qp_req_hdr(resp, 16, QMI_NAS_GET_SSP);
    resp[0] = QMI_TYPE_RESP;
    uint8_t res[4] = {0, 0, 0, 0};
    r = qp_tlv(resp, r, 0x02, res, 4);
    uint8_t mask[8] = {0};
    mask[0] = 0x88;
    r = qp_tlv(resp, r, QP_TLV_SSP_LTE_BANDS, mask, 8);
    qp_put16(resp + 5, (uint32_t)(r - QMI_HEADER));
    const uint8_t *v = NULL;
    uint16_t len = 0;
    CHECK(qp_find_tlv(resp, r, QP_TLV_SSP_LTE_BANDS, &v, &len) == 1);
    CHECK(len == 8 && v[0] == 0x88);
    uint16_t error = 0;
    CHECK(qp_read_result(resp, r, &error) == QP_SUCCESS);
    CHECK(qp_find_tlv(resp, r, 0x33, &v, &len) == 0);
    for (unsigned mode = 0; mode <= 2; mode++) {
        int rat = mode == 2 ? 64 : 80;
        n = qp_nas_nr_mode(out, 17, mode, rat);
        CHECK(n == 23 && qp_read16(out + 3) == QMI_NAS_SET_SSP && qp_read16(out + 5) == 16);
        CHECK(out[11] == 0x11 && qp_read16(out + 14) == rat);
        CHECK(out[16] == 0x2e && qp_read16(out + 17) == 4 && qp_read32(out + 19) == mode);
    }
    CHECK(!qp_nas_nr_mode(out, 17, 1, 64));
    CHECK(!qp_nas_nr_mode(out, 17, 3, 80));
    CHECK(qp_nas_nr_mode(out, 17, 0, 255) == 23);

    /* NR-only SSP write under 0x2F (SA) / 0x30 (NSA) with no LTE/mode TLVs. */
    n = qp_nas_ssp_set_nr_tag(out, 18, NULL, nr_m, QP_TLV_SSP_NR_SA_SET, -1);
    CHECK(n == QMI_HEADER + (3 + 1) + (3 + 64));
    CHECK(out[7] == QP_TLV_SSP_DURATION && out[10] == 1);
    CHECK(out[11] == QP_TLV_SSP_NR_SA_SET && qp_read16(out + 12) == 64 && out[14 + 9] == 0x20);
    n = qp_nas_ssp_set_nr_tag(out, 19, NULL, nr_m, QP_TLV_SSP_NR_NSA_SET, -1);
    CHECK(n == QMI_HEADER + (3 + 1) + (3 + 64));
    CHECK(out[11] == QP_TLV_SSP_NR_NSA_SET && qp_read16(out + 12) == 64 && out[14 + 9] == 0x20);

    /* Band list formatter: empty, multi-band LTE/NR, and tight-buffer truncation. */
    char text[64];
    uint8_t zero_m[8] = {0};
    qp_format_band_list(zero_m, 8, text, sizeof text);
    CHECK(str_eq(text, "none"));
    uint8_t lte_1341[8] = {0};
    lte_1341[0] = 0x05;                                                /* B1 + B3 */
    lte_1341[5] = 0x01;                                                /* B41 (bit 40 = byte 5, bit 0) */
    qp_format_band_list(lte_1341, 8, text, sizeof text);
    CHECK(str_eq(text, "1,3,41"));
    qp_format_band_list(nr_m, 64, text, sizeof text);
    CHECK(str_eq(text, "3,78"));
    char small[8];
    qp_format_band_list(lte_1341, 8, small, sizeof small);             /* "1,3,41" fits in 7 bytes; try 6 */
    CHECK(str_eq(small, "1,3,41"));
    char tighter[6];
    qp_format_band_list(lte_1341, 8, tighter, sizeof tighter);
    CHECK(str_eq(tighter, "1,..."));

    /* Extended LTE restore (0x24, 32 bytes for >B64, never alongside 0x15). */
    uint8_t lte_ext[32] = {0};
    lte_ext[0] = 0x05;
    lte_ext[8] = 0x02;                                              /* B66 = bit 65 = byte 8, bit 1 */
    n = qp_nas_ssp_set_ext_lte(out, 21, lte_ext, NULL, -1);
    CHECK(qp_read16(out + 3) == QMI_NAS_SET_SSP);
    CHECK(n == QMI_HEADER + (3 + 1) + (3 + 32));
    CHECK(out[7] == QP_TLV_SSP_DURATION && qp_read16(out + 8) == 1 && out[10] == 1);
    CHECK(out[11] == QP_TLV_SSP_EXT_LTE_SET && qp_read16(out + 12) == 32);
    CHECK(out[14] == 0x05 && out[14 + 8] == 0x02);
    CHECK(qp_find_tlv(out, n, QP_TLV_SSP_LTE_BANDS, &v, &len) == 0);
    CHECK(qp_find_tlv(out, n, QP_TLV_SSP_EXT_LTE_SET, &v, &len) == 1 && len == 32);

    /* LTE preference verification: the extended 0x23 mask wins over 0x15, and
       an unapplied legacy lock must be detectable (SM-S9370 keeps every band). */
    uint8_t legacy_seen[8] = {0};
    legacy_seen[0] = 0x05;
    uint8_t ext_seen[32] = {0};
    uint8_t effective[32];
    qp_lte_effective_mask(legacy_seen, ext_seen, 0, effective);
    CHECK(effective[0] == 0x05 && effective[1] == 0 && effective[31] == 0);
    ext_seen[0] = 0x04;
    qp_lte_effective_mask(legacy_seen, ext_seen, 1, effective);
    CHECK(effective[0] == 0x04);
    uint8_t wanted[32] = {0};
    wanted[0] = 0x05;
    CHECK(qp_mask_equals(wanted, ext_seen, 32) == 0);              /* B1 missing */
    CHECK(qp_mask_equals(wanted, legacy_seen, 32) == 0);           /* extra bands kept */
    uint8_t full[32];
    memset(full, 0xff, sizeof full);
    CHECK(qp_mask_equals(full, full, 32) == 1);

    /* GET 0x0034 synthetic reply: 4-byte 0x2B mode + 64-byte 0x2C SA + 0x2D NSA. */
    uint8_t ssp_resp[256];
    size_t sr = qp_req_hdr(ssp_resp, 20, QMI_NAS_GET_SSP);
    ssp_resp[0] = QMI_TYPE_RESP;
    sr = qp_tlv(ssp_resp, sr, 0x02, res, 4);
    uint8_t nrmode[4] = {2, 0, 0, 0};                                  /* SA */
    sr = qp_tlv(ssp_resp, sr, QP_TLV_SSP_NR_BANDS, nrmode, 4);
    sr = qp_tlv(ssp_resp, sr, QP_TLV_SSP_NR_SA_GET, nr_m, 64);
    sr = qp_tlv(ssp_resp, sr, QP_TLV_SSP_NR_NSA_GET, nr_m, 64);
    qp_put16(ssp_resp + 5, (uint32_t)(sr - QMI_HEADER));
    CHECK(qp_find_tlv(ssp_resp, sr, QP_TLV_SSP_NR_BANDS, &v, &len) == 1 && len == 4 && v[0] == 2);
    CHECK(qp_find_tlv(ssp_resp, sr, QP_TLV_SSP_NR_SA_GET, &v, &len) == 1 && len == 64 && v[9] == 0x20);
    CHECK(qp_find_tlv(ssp_resp, sr, QP_TLV_SSP_NR_NSA_GET, &v, &len) == 1 && len == 64 && v[9] == 0x20);

    /* NAS 0x0045 uses primary/secondary, independently of card slot numbering. */
    n = qp_nas_bind_subscription(out, 900, 1);
    CHECK(n == 7 + 4);
    CHECK(out[0] == QMI_TYPE_REQ && qp_read16(out + 1) == 900);
    CHECK(qp_read16(out + 3) == 0x0045 && qp_read16(out + 5) == 4);
    CHECK(out[7] == 0x01 && out[8] == 0x01 && out[9] == 0x00 && out[10] == 0x00);
    n = qp_nas_bind_subscription(out, 901, 2);
    CHECK(n == 11 && out[10] == 0x01);
    CHECK(qp_nas_bind_subscription(out, 902, 0) == 0);
    CHECK(qp_nas_bind_subscription(out, 903, 3) == 0);

    /* 0x010F reply: type sits in TLV 0x10 (SET uses 0x01), PCI cell in 0x11. */
    uint8_t nr_get[128];
    size_t ng = qp_req_hdr(nr_get, 40, QMI_NAS_NR_LOCK_GET);
    nr_get[0] = QMI_TYPE_RESP;
    ng = qp_tlv(nr_get, ng, 0x02, res, 4);
    uint8_t nr_type[4] = {QP_NR_LOCK_NONE, 0, 0, 0};
    ng = qp_tlv(nr_get, ng, QP_TLV_NR_GET_TYPE, nr_type, 4);
    qp_put16(nr_get + 5, (uint32_t)(ng - QMI_HEADER));
    CHECK(qp_nr_lock_type(nr_get, ng) == QP_NR_LOCK_NONE);
    nr_type[0] = QP_NR_LOCK_PCI;
    ng = qp_req_hdr(nr_get, 41, QMI_NAS_NR_LOCK_GET);
    nr_get[0] = QMI_TYPE_RESP;
    ng = qp_tlv(nr_get, ng, 0x02, res, 4);
    ng = qp_tlv(nr_get, ng, QP_TLV_NR_GET_TYPE, nr_type, 4);
    uint8_t nr_cell[74] = {0};
    qp_put16(nr_cell, 100);
    qp_put32(nr_cell + 6, 627264);
    ng = qp_tlv(nr_get, ng, QP_TLV_NR_GET_PCI, nr_cell, 74);
    qp_put16(nr_get + 5, (uint32_t)(ng - QMI_HEADER));
    CHECK(qp_nr_lock_type(nr_get, ng) == QP_NR_LOCK_PCI);
    CHECK(qp_find_tlv(nr_get, ng, QP_TLV_NR_GET_PCI, &v, &len) == 1 && len == 74 && qp_read16(v) == 100);
    /* A reply carrying the type only under the SET id (0x01) is not a lock type. */
    ng = qp_req_hdr(nr_get, 42, QMI_NAS_NR_LOCK_GET);
    nr_get[0] = QMI_TYPE_RESP;
    ng = qp_tlv(nr_get, ng, 0x02, res, 4);
    ng = qp_tlv(nr_get, ng, QP_TLV_NR_TYPE, nr_type, 4);
    qp_put16(nr_get + 5, (uint32_t)(ng - QMI_HEADER));
    CHECK(qp_nr_lock_type(nr_get, ng) == -1);

    n = qp_uim_get_card_status(out, 899);
    CHECK(n == QMI_HEADER && qp_read16(out + 3) == QMI_UIM_GET_CARD_STATUS);
    /* UIM: primary GW on slot 2 app 0, secondary GW on slot 1 app 1. */
    uint8_t uim[128];
    uint8_t sessions[9 + 6 + 28 + 6 + 14] = {0x00, 0x01, 0xff, 0xff, 0x01, 0x00, 0xff, 0xff, 2};
    sessions[9] = 1; sessions[14] = 2;  /* Present card 1, two applications. */
    sessions[43] = 1; sessions[48] = 1; /* Present card 2, one application. */
    r = qp_req_hdr(uim, 899, QMI_UIM_GET_CARD_STATUS);
    uim[0] = QMI_TYPE_RESP;
    r = qp_tlv(uim, r, 0x02, res, 4);
    size_t session_at = r + 3;
    r = qp_tlv(uim, r, 0x10, sessions, sizeof sessions);
    qp_finish(uim, r);
    struct qp_sim_mapping mapping;
    CHECK(qp_uim_sim_mapping(uim, r, &mapping));
    CHECK(qp_subscription_for_slot(&mapping, 1) == 2);
    CHECK(qp_subscription_for_slot(&mapping, 2) == 1);
    CHECK(qp_subscription_for_slot(&mapping, 0) == 0);
    /* A slot-2-only installation can still be the primary NAS subscription. */
    uim[session_at + 4] = 0xff; uim[session_at + 5] = 0xff;
    CHECK(qp_uim_sim_mapping(uim, r, &mapping));
    CHECK(qp_subscription_for_slot(&mapping, 1) == 0);
    CHECK(qp_subscription_for_slot(&mapping, 2) == 1);
    /* Missing, duplicate, out-of-range and truncated session mappings fail closed. */
    uim[session_at] = 0xff; uim[session_at + 1] = 0xff;
    CHECK(!qp_uim_sim_mapping(uim, r, &mapping));
    uim[session_at] = 0; uim[session_at + 1] = 1;
    uim[session_at + 4] = 0; uim[session_at + 5] = 1;
    CHECK(!qp_uim_sim_mapping(uim, r, &mapping));
    uim[session_at + 5] = 2;
    CHECK(!qp_uim_sim_mapping(uim, r, &mapping));
    uim[session_at + 4] = 0xff; uim[session_at + 5] = 0xff;
    CHECK(!qp_uim_sim_mapping(uim, r - 1, &mapping));
    /* A nonexistent app, absent card or truncated AID must not authorize writes. */
    uim[session_at] = 1;
    CHECK(!qp_uim_sim_mapping(uim, r, &mapping));
    uim[session_at] = 0;
    uim[session_at + 43] = 0;
    CHECK(!qp_uim_sim_mapping(uim, r, &mapping));
    uim[session_at + 43] = 1;
    uim[session_at + 55] = 255;
    CHECK(!qp_uim_sim_mapping(uim, r, &mapping));
    return 0;
}
