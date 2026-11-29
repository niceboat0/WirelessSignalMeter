#ifndef DIAG_EVENT_H
#define DIAG_EVENT_H

#include <stddef.h>
#include <stdint.h>

struct diag_event_view {
    unsigned id;
    unsigned length_code;
    unsigned time_bytes;
    uint64_t time_raw;
    const uint8_t *payload;
    unsigned payload_len;
};

static inline uint16_t diag_event_rd16(const uint8_t *p) {
    return (uint16_t)(p[0] | ((uint16_t)p[1] << 8));
}

static inline uint64_t diag_event_rd64(const uint8_t *p) {
    uint64_t value = 0;
    for (int i = 7; i >= 0; i--) value = (value << 8) | p[i];
    return value;
}

/* Event report item:
   bits 0-11 = event id, bits 13-14 = payload length (3 means one length byte),
   bit 15 selects a 2-byte shortened time instead of the 8-byte time. */
static inline int diag_event_parse_item(
    const uint8_t *buffer, int len, struct diag_event_view *out
) {
    if (!buffer || !out || len < 4) return -1;
    int pos = 0;
    if (len - pos < 2) return -1;
    uint16_t word = diag_event_rd16(buffer + pos);
    out->id = word & 0x0fff;
    out->length_code = (word >> 13) & 3;
    out->time_bytes = (word & 0x8000) ? 2 : 8;
    pos += 2;
    if (len - pos < (int)out->time_bytes) return -1;
    out->time_raw = out->time_bytes == 2 ? diag_event_rd16(buffer + pos) : diag_event_rd64(buffer + pos);
    pos += (int)out->time_bytes;
    out->payload_len = out->length_code == 3
        ? (pos < len ? buffer[pos++] : UINT32_MAX)
        : out->length_code;
    if (out->payload_len == UINT32_MAX || out->payload_len > (unsigned)(len - pos)) return -1;
    out->payload = buffer + pos;
    if (pos + (int)out->payload_len != len) return -1;
    return 1;
}

/* DCI event callbacks use a u16 byte-count prefix followed by one standard item. */
static inline int diag_event_next(
    const uint8_t *buffer, int len, int *position, struct diag_event_view *out
) {
    if (!buffer || !position || !out || len < 0 || *position < 0 || *position >= len) return 0;
    int pos = *position;
    if (len - pos < 4) return -1;
    int item_len = diag_event_rd16(buffer + pos);
    if (item_len < 4 || item_len > len - pos - 2) return -1;
    if (diag_event_parse_item(buffer + pos + 2, item_len, out) != 1) return -1;
    *position = pos + 2 + item_len;
    return 1;
}

static inline const char *diag_event_name(unsigned id) {
    switch (id) {
    case 417: return "CM_OPERATIONAL_MODE";
    case 418: return "CM_SYSTEM_MODE";
    case 557: return "CM_PLMN_FOUND";
    case 558: return "CM_SERVICE_CONFIRMED";
    case 1607: return "LTE_RRC_OUT_OF_SERVICE";
    case 1608: return "LTE_RRC_RADIO_LINK_FAILURE";
    case 1612: return "LTE_RRC_CELL_RESEL_FAILURE";
    case 1613: return "LTE_RRC_HO_FAILURE";
    case 1807: return "LTE_RRC_IRAT_REDIR_FROM_EUTRAN_START";
    case 1808: return "LTE_RRC_IRAT_REDIR_FROM_EUTRAN_END";
    case 1721: return "CM_DS_OPERATIONAL_MODE";
    case 1741: return "CM_DS_PLMN_FOUND";
    case 1742: return "CM_DS_SERVICE_CONFIRMED";
    case 1820: return "CM_DS_SYSTEM_MODE";
    case 2201: return "LTE_RRC_CELL_RESEL_STARTED";
    case 3189: return "NR5G_RRC_HO_FAILURE_V2";
    case 3243: return "NR5G_RRC_SCG_FAILURE";
    case 3270: return "NR5G_RRC_IRAT_HO_FROM_NR_START";
    case 3271: return "NR5G_RRC_IRAT_REDIR_FROM_NR_START";
    case 3272: return "NR5G_RRC_IRAT_REDIR_FROM_NR_END";
    case 3274: return "NR5G_RRC_IRAT_HO_FROM_NR_FAILURE";
    case 3275: return "NR5G_RRC_IRAT_HO_FROM_NR_END";
    case 3279: return "NR5G_RRC_MCG_FAILURE";
    case 3281: return "NR5G_RRC_HO_FAILURE_V3";
    default: return "UNKNOWN_EVENT";
    }
}

static inline const char *diag_event_rat(unsigned id) {
    if (id == 417 || id == 418 || id == 557 || id == 558 ||
        id == 1721 || id == 1741 || id == 1742 || id == 1820) return "RADIO";
    if ((id >= 1607 && id <= 1613) || id == 1807 || id == 1808 || id == 2201) return "LTE";
    if (id >= 3189 && id <= 3281) return "NR";
    return "";
}

#endif
