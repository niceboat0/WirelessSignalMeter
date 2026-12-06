#ifndef DIAG_GRANTS_H
#define DIAG_GRANTS_H

/* DCI grants, independent of PDSCH/PUSCH transport blocks and codewords.
 * Protocol field positions were checked against Pioneer 4.8.0 and local
 * captures. No third-party decoder implementation is used here. */
#include <stdint.h>
#include <string.h>

#define DIAG_GRANT_CCS 16
enum { DIAG_GRANT_OK, DIAG_GRANT_VERSION, DIAG_GRANT_LENGTH, DIAG_GRANT_FIELD };
enum { DIAG_GRANT_UL, DIAG_GRANT_DL };

struct diag_grant_packet {
    uint32_t version;
    unsigned carriers;
    unsigned count[2][DIAG_GRANT_CCS];
};

struct diag_grant_reader {
    const uint8_t *data;
    int bit, size, bad;
};

static inline unsigned diag_grant_read(struct diag_grant_reader *r, int bits) {
    unsigned value = 0;
    if (bits < 0 || bits > 32 || r->bit > r->size - bits) {
        r->bad = 1;
        return 0;
    }
    for (int i = 0; i < bits; i++, r->bit++)
        value |= (unsigned)((r->data[r->bit >> 3] >> (r->bit & 7)) & 1) << i;
    return value;
}

static inline void diag_grant_skip(struct diag_grant_reader *r, int bits) {
    if (bits < 0 || r->bit > r->size - bits) r->bad = 1;
    else r->bit += bits;
}

static inline int diag_grant_end(const struct diag_grant_reader *r) {
    return !r->bad && (r->bit + 7) / 8 == r->size / 8;
}

static inline void diag_grant_add(struct diag_grant_packet *p, int direction, unsigned cc) {
    p->carriers |= 1u << cc;
    p->count[direction][cc]++;
}

static int diag_grant_lte(const uint8_t *data, int size, struct diag_grant_packet *out) {
    if (!data || size < 4 || size > 65535) return DIAG_GRANT_LENGTH;
    struct diag_grant_packet p = {0};
    struct diag_grant_reader r = {data, 0, size * 8, 0};
    p.version = diag_grant_read(&r, 8);
    if (p.version != 48 && p.version != 49 && p.version != 50) return DIAG_GRANT_VERSION;
    diag_grant_skip(&r, p.version == 48 ? 2 : 6);
    unsigned records = diag_grant_read(&r, 8);
    diag_grant_skip(&r, p.version == 48 ? 14 : 10);
    for (unsigned i = 0; i < records && !r.bad; i++) {
        diag_grant_skip(&r, 10);
        if (diag_grant_read(&r, 4) > 9) return DIAG_GRANT_FIELD;
        unsigned ul = diag_grant_read(&r, 3);
        unsigned dl = 0;
        if (p.version == 48) {
            diag_grant_skip(&r, 15);
            for (int j = 0; j < 4 && !r.bad; j++) {
                unsigned valid = diag_grant_read(&r, 1);
                unsigned cc = diag_grant_read(&r, 3);
                diag_grant_skip(&r, 124);
                if (valid) diag_grant_add(&p, DIAG_GRANT_UL, cc);
            }
            diag_grant_skip(&r, 10);
            dl = diag_grant_read(&r, 3);
            diag_grant_skip(&r, 19);
            for (int j = 0; j < 7 && !r.bad; j++) {
                unsigned valid = diag_grant_read(&r, 1);
                unsigned cc = diag_grant_read(&r, 3);
                diag_grant_skip(&r, 60);
                if (valid) diag_grant_add(&p, DIAG_GRANT_DL, cc);
            }
            if (ul > 4 || dl > 7) return DIAG_GRANT_FIELD;
        } else {
            dl = diag_grant_read(&r, 3);
            diag_grant_skip(&r, 12);
            for (unsigned j = 0; j < ul && !r.bad; j++) {
                unsigned cc = diag_grant_read(&r, 3);
                diag_grant_skip(&r, 125);
                diag_grant_add(&p, DIAG_GRANT_UL, cc);
            }
            for (unsigned j = 0; j < dl && !r.bad; j++) {
                unsigned cc = diag_grant_read(&r, 3);
                diag_grant_skip(&r, p.version == 50 ? 61 : 60);
                diag_grant_add(&p, DIAG_GRANT_DL, cc);
            }
        }
    }
    if (!diag_grant_end(&r)) return DIAG_GRANT_LENGTH;
    p.carriers |= 1; /* A valid report also observes an idle PCell. */
    *out = p;
    return DIAG_GRANT_OK;
}

static int diag_grant_nr(const uint8_t *data, int size, struct diag_grant_packet *out) {
    if (!data || size < 12 || size > 65535) return DIAG_GRANT_LENGTH;
    struct diag_grant_packet p = {0};
    struct diag_grant_reader r = {data, 0, size * 8, 0};
    p.version = diag_grant_read(&r, 32);
    /* 3.20 adds 8 bytes to UL and 4 to DL entries, verified on X85 captures.
     * Do not extrapolate those widths to unobserved intervening revisions. */
    int modern = p.version == 0x30014;
    if ((p.version < 0x30000 || p.version > 0x3000f) && !modern) return DIAG_GRANT_VERSION;
    diag_grant_skip(&r, 32);
    unsigned groups[6] = {0};
    for (int i = 0; i < 4; i++) groups[i] = diag_grant_read(&r, 8);
    if (p.version > 0x30001) {
        for (int i = 4; i < 6; i++) {
            unsigned value = diag_grant_read(&r, 8);
            groups[i] = value == 255 ? 0 : value;
        }
        diag_grant_skip(&r, 16);
    }
    /* The newer auxiliary command formats have not been captured yet. */
    if (modern && (groups[3] || groups[4] || groups[5])) return DIAG_GRANT_VERSION;
    for (int group = 0; group < 6; group++) {
        for (unsigned record = 0; record < groups[group] && !r.bad; record++) {
            unsigned slot = diag_grant_read(&r, 8);
            unsigned mu = diag_grant_read(&r, 4);
            diag_grant_skip(&r, 14);
            unsigned grants = diag_grant_read(&r, 6);
            if (mu > 4 || slot >= (10u << mu)) return DIAG_GRANT_FIELD;
            for (unsigned i = 0; i < grants && !r.bad; i++) {
                unsigned cc = diag_grant_read(&r, 4);
                diag_grant_skip(&r, 4);
                int format_bits = group == 0 || p.version < 0x30004 ? 3 : 4;
                unsigned format = diag_grant_read(&r, format_bits);
                diag_grant_skip(&r, 3);
                unsigned raw = 0;
                if (group == 0 || (group == 4 && p.version >= 0x3000b)) {
                    raw = diag_grant_read(&r, 1);
                    diag_grant_skip(&r, 32 - 8 - format_bits - 3 - 1);
                } else {
                    diag_grant_skip(&r, 32 - 8 - format_bits - 3);
                }
                if (raw) diag_grant_skip(&r, 128);
                switch (group) {
                case 0:
                    diag_grant_skip(&r, modern ? 192 : 128);
                    if (format < 2) diag_grant_add(&p, DIAG_GRANT_UL, cc);
                    break;
                case 1:
                case 2:
                    diag_grant_skip(&r, modern ? 224 : p.version >= 0x30003 ? 192 : 160);
                    /* Paging, random access, SI and PDCCH orders are not UE data grants. */
                    if (group == 1 && (format == 2 || format == 3))
                        diag_grant_add(&p, DIAG_GRANT_DL, cc);
                    break;
                case 3: diag_grant_skip(&r, 128); break;
                case 4: {
                    unsigned commands = diag_grant_read(&r, 4);
                    diag_grant_skip(&r, 28);
                    diag_grant_skip(&r, p.version < 0x30003 ? 64 :
                                    (int)commands * (p.version == 0x30003 ? 16 : 32));
                    break;
                }
                case 5: diag_grant_skip(&r, 64); break;
                }
            }
        }
    }
    if (!diag_grant_end(&r)) return DIAG_GRANT_LENGTH;
    p.carriers |= 1;
    *out = p;
    return DIAG_GRANT_OK;
}

struct diag_grant_window {
    int valid, pci;
    long channel;
    uint32_t version;
    int64_t start, last;
    unsigned carriers;
    uint64_t count[2][DIAG_GRANT_CCS];
};

static inline void diag_grant_reset(struct diag_grant_window *w) {
    memset(w, 0, sizeof(*w));
}

/* Returns one completed window at most; a gap/change starts a fresh baseline. */
static int diag_grant_accumulate(struct diag_grant_window *w, const struct diag_grant_packet *p,
                                 int pci, long channel, int64_t now, struct diag_grant_window *ready) {
    int emit = 0;
    int reset = !w->valid || w->pci != pci || w->channel != channel || w->version != p->version ||
        now < w->last || now - w->last > 3000;
    if (reset) diag_grant_reset(w);
    else if (now - w->start >= 1000) {
        *ready = *w;
        ready->last = now;
        memset(w->count, 0, sizeof(w->count));
        w->start = now;
        emit = 1;
    }
    if (!w->valid) {
        w->valid = 1;
        w->pci = pci;
        w->channel = channel;
        w->version = p->version;
        w->start = now;
    }
    w->last = now;
    w->carriers |= p->carriers;
    for (int dir = 0; dir < 2; dir++)
        for (int cc = 0; cc < DIAG_GRANT_CCS; cc++) w->count[dir][cc] += p->count[dir][cc];
    return emit;
}
#endif
