#include "../../main/cpp/diag_grants.h"
#ifndef DIAG_GRANTS_HOST_DLL
#include <stdio.h>
#endif

#define CHECK(c) do { if (!(c)) return __LINE__; } while (0)
#ifdef DIAG_GRANTS_HOST_DLL
#define EXPORT __declspec(dllexport)
#else
#define EXPORT
#endif

static void put(uint8_t *b, int bit, int width, unsigned value) {
    for (int i = 0; i < width; i++)
        if ((value >> i) & 1) b[(bit + i) >> 3] |= (uint8_t)(1u << ((bit + i) & 7));
}

static int lte_frame(uint8_t *b, int version) {
    memset(b, 0, 512);
    b[0] = (uint8_t)version;
    put(b, version == 48 ? 10 : 14, 8, 1);
    put(b, 42, 4, 5);
    put(b, 46, 3, 2);
    if (version == 48) {
        put(b, 64, 1, 1); put(b, 65, 3, 1);
        put(b, 192, 1, 1); put(b, 193, 3, 2);
        put(b, 586, 3, 2);
        put(b, 608, 1, 1); put(b, 609, 3, 0);
        put(b, 672, 1, 1); put(b, 673, 3, 1);
        return 132;
    }
    put(b, 49, 3, 2);
    put(b, 64, 3, 1);
    put(b, 192, 3, 2);
    put(b, 320, 3, 0);
    put(b, 320 + (version == 50 ? 64 : 63), 3, 1);
    return (320 + 2 * (version == 50 ? 64 : 63) + 7) / 8;
}

static int nr_frame(uint8_t *b, uint32_t version, int auxiliary) {
    memset(b, 0, 1024);
    put(b, 0, 32, version);
    b[8] = b[9] = b[10] = 1;
    int bit = version > 0x30001 ? 128 : 96;
    if (auxiliary) {
        b[11] = 1;
        if (version > 0x30001) b[12] = b[13] = 1;
    }
    int groups = auxiliary ? (version > 0x30001 ? 6 : 4) : 3;
    for (int group = 0; group < groups; group++) {
        unsigned count = group < 2 ? 2 : 1;
        put(b, bit, 8, 7); /* slot 7 at mu=0 */
        put(b, bit + 16, 10, 100);
        put(b, bit + 26, 6, count);
        bit += 32;
        for (unsigned i = 0; i < count; i++) {
            put(b, bit, 4, i);
            int format_bits = group == 0 || version < 0x30004 ? 3 : 4;
            put(b, bit + 8, format_bits, group == 0 ? i : group == 1 ? 2 + i : 2);
            int raw = group == 0 && i == 0;
            if (raw) put(b, bit + 14, 1, 1);
            bit += 32 + (raw ? 128 : 0);
            if (group == 0) bit += version == 0x30014 ? 192 : 128;
            else if (group == 1 || group == 2)
                bit += version == 0x30014 ? 224 : version >= 0x30003 ? 192 : 160;
            else if (group == 3) bit += 128;
            else if (group == 4) {
                put(b, bit, 4, 2);
                bit += 32 + (version < 0x30003 ? 64 : version == 0x30003 ? 32 : 64);
            } else bit += 64;
        }
    }
    return bit / 8;
}

EXPORT int test_grants_lte(void) {
    uint8_t b[512];
    struct diag_grant_packet p;
    for (int version = 48; version <= 50; version++) {
        int n = lte_frame(b, version);
        CHECK(diag_grant_lte(b, n, &p) == DIAG_GRANT_OK);
        CHECK(p.version == (unsigned)version && p.carriers == 7);
        CHECK(p.count[DIAG_GRANT_UL][0] == 0 && p.count[DIAG_GRANT_UL][1] == 1);
        CHECK(p.count[DIAG_GRANT_UL][2] == 1);
        CHECK(p.count[DIAG_GRANT_DL][0] == 1 && p.count[DIAG_GRANT_DL][1] == 1);
        for (int cut = 0; cut < n; cut++) CHECK(diag_grant_lte(b, cut, &p) != DIAG_GRANT_OK);
        CHECK(diag_grant_lte(b, n + 1, &p) == DIAG_GRANT_LENGTH);
        put(b, 42, 4, 15);
        CHECK(diag_grant_lte(b, n, &p) == DIAG_GRANT_FIELD);
    }
    memset(b, 0, sizeof(b)); b[0] = 50;
    CHECK(diag_grant_lte(b, 4, &p) == DIAG_GRANT_OK && p.carriers == 1);
    b[0] = 51;
    CHECK(diag_grant_lte(b, 4, &p) == DIAG_GRANT_VERSION);
    return 0;
}

EXPORT int test_grants_nr(void) {
    uint8_t b[1024];
    struct diag_grant_packet p;
    for (uint32_t version = 0x30000; version <= 0x30014; version++) {
        if (version > 0x3000f && version != 0x30014) continue;
        int n = nr_frame(b, version, 0);
        CHECK(diag_grant_nr(b, n, &p) == DIAG_GRANT_OK);
        CHECK(p.version == version && p.carriers == 3);
        CHECK(p.count[DIAG_GRANT_UL][0] == 1 && p.count[DIAG_GRANT_UL][1] == 1);
        CHECK(p.count[DIAG_GRANT_DL][0] == 1 && p.count[DIAG_GRANT_DL][1] == 1);
        for (int cut = 0; cut < n; cut++) CHECK(diag_grant_nr(b, cut, &p) != DIAG_GRANT_OK);
        CHECK(diag_grant_nr(b, n + 1, &p) == DIAG_GRANT_LENGTH);
        n = nr_frame(b, version, 1);
        CHECK(diag_grant_nr(b, n, &p) == (version == 0x30014 ? DIAG_GRANT_VERSION : DIAG_GRANT_OK));
    }
    memset(b, 0, sizeof(b)); put(b, 0, 32, 0x3000b);
    CHECK(diag_grant_nr(b, 16, &p) == DIAG_GRANT_OK && p.carriers == 1);
    b[12] = b[13] = 255; /* modem's absent-category sentinel */
    CHECK(diag_grant_nr(b, 16, &p) == DIAG_GRANT_OK);
    put(b, 0, 32, 0x40000);
    CHECK(diag_grant_nr(b, 16, &p) == DIAG_GRANT_VERSION);
    return 0;
}

EXPORT int test_grants_windows(void) {
    struct diag_grant_window sim[3][2] = {0}, ready;
    struct diag_grant_packet p = {0};
    p.version = 50; p.carriers = 3;
    p.count[DIAG_GRANT_DL][0] = 3;
    p.count[DIAG_GRANT_UL][1] = 2;
    CHECK(!diag_grant_accumulate(&sim[0][0], &p, 10, 100, 1000, &ready));
    CHECK(!diag_grant_accumulate(&sim[1][0], &p, 20, 200, 1200, &ready));
    CHECK(!diag_grant_accumulate(&sim[0][1], &p, 30, 300, 1400, &ready));
    CHECK(!diag_grant_accumulate(&sim[2][0], &p, 40, 400, 1500, &ready));
    CHECK(!diag_grant_accumulate(&sim[0][0], &p, 10, 100, 1500, &ready));
    CHECK(diag_grant_accumulate(&sim[0][0], &p, 10, 100, 2000, &ready));
    CHECK(ready.count[DIAG_GRANT_DL][0] == 6 && ready.count[DIAG_GRANT_UL][1] == 4);
    CHECK(ready.last - ready.start == 1000);
    CHECK(sim[1][0].count[DIAG_GRANT_DL][0] == 3 && sim[0][1].count[DIAG_GRANT_DL][0] == 3);
    CHECK(sim[2][0].count[DIAG_GRANT_DL][0] == 3);
    memset(p.count, 0, sizeof(p.count));
    CHECK(diag_grant_accumulate(&sim[0][0], &p, 10, 100, 3000, &ready));
    CHECK(diag_grant_accumulate(&sim[0][0], &p, 10, 100, 4000, &ready));
    CHECK(ready.carriers == 3 && ready.count[DIAG_GRANT_DL][0] == 0);
    CHECK(!diag_grant_accumulate(&sim[0][0], &p, 11, 100, 4200, &ready));
    CHECK(sim[0][0].start == 4200);
    CHECK(!diag_grant_accumulate(&sim[0][0], &p, 11, 101, 4300, &ready));
    CHECK(!diag_grant_accumulate(&sim[0][0], &p, 11, 101, 4000, &ready));
    CHECK(!diag_grant_accumulate(&sim[0][0], &p, 11, 101, 8000, &ready));
    p.version++;
    CHECK(!diag_grant_accumulate(&sim[0][0], &p, 11, 101, 9000, &ready));
    CHECK(sim[0][0].start == 9000);
    diag_grant_reset(&sim[0][0]);
    CHECK(!sim[0][0].valid && sim[0][0].carriers == 0);
    return 0;
}

/* Used by the host replay runner to exercise actual QMDL packet bodies. */
EXPORT int decode_grants_test(int nr, const uint8_t *data, int size, unsigned *counts) {
    struct diag_grant_packet p;
    int result = nr ? diag_grant_nr(data, size, &p) : diag_grant_lte(data, size, &p);
    if (!result) {
        counts[0] = p.version;
        counts[1] = p.carriers;
        for (int dir = 0; dir < 2; dir++)
            for (int cc = 0; cc < DIAG_GRANT_CCS; cc++)
                counts[2 + dir * DIAG_GRANT_CCS + cc] = p.count[dir][cc];
    }
    return result;
}

#ifndef DIAG_GRANTS_HOST_DLL
int main(void) {
    int result = test_grants_lte();
    if (!result) result = test_grants_nr();
    if (!result) result = test_grants_windows();
    if (result) fprintf(stderr, "DCI grants test failed at line %d\n", result);
    else puts("DCI grant parser and window tests passed");
    return result != 0;
}
#endif
