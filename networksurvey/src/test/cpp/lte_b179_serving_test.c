/*
 * Host test for the B179 serving-cell fallback (issue #119).
 * The frames are synthetic: they follow the v4 header used by parse_lte_b179
 * (28-byte header + 12-byte neighbor entries; the #119 export shows B179
 * lengths of 28 and 40 on RMX2202). They check the decode windows and the
 * publish policy, not the field positions themselves, which still need a raw
 * frame from a device (see lte_b179_serving.h).
 */
#include "../../main/cpp/lte_b179_serving.h"
#include <stdio.h>

#define CHECK(cond) do { if (!(cond)) { printf("FAIL line %d: %s\n", __LINE__, #cond); return 1; } } while (0)

static int approx(double v, double expect) {
    double d = v - expect;
    if (d < 0) d = -d;
    return d < 0.01;
}

static void put16(unsigned char *p, unsigned v) { p[0] = (unsigned char)v; p[1] = (unsigned char)(v >> 8); }
static void put32(unsigned char *p, unsigned v) { put16(p, v & 0xffff); put16(p + 2, v >> 16); }

static int frame(unsigned char *b, int version, unsigned earfcn, unsigned pci, double rsrp, double rsrq) {
    for (int i = 0; i < 40; i++) b[i] = 0;
    b[0] = (unsigned char)version;
    put32(b + 8, earfcn);
    put16(b + 12, pci);
    put16(b + 16, (unsigned)((rsrp + 180.0) * 16.0 + 0.5));
    put16(b + 20, (unsigned)((rsrq + 30.0) * 16.0 + 0.5));
    b[24] = 1; /* one neighbor */
    put16(b + 28, 17);
    put16(b + 30, (unsigned)((-89.94 + 180.0) * 16.0 + 0.5));
    return 40;
}

int main(void) {
    unsigned char b[40];
    struct lte_b179_serving sv;

    /* RMX2202 #119 case: EARFCN 6200, serving PCI 32, Android saw about -77 / -9. */
    int n = frame(b, 4, 6200, 32, -77.0, -9.0);
    CHECK(lte_b179_serving_read(b, n, &sv));
    CHECK(sv.valid && sv.has_rsrq);
    CHECK(sv.pci == 32 && sv.earfcn == 6200);
    CHECK(approx(sv.rsrp, -77.0) && approx(sv.rsrq, -9.0));

    n = frame(b, 4, 1850, 101, -101.5, -12.25);
    CHECK(lte_b179_serving_read(b, n, &sv));
    CHECK(approx(sv.rsrp, -101.5) && approx(sv.rsrq, -12.25));

    /* These are signed 16-bit measurements, not packed bit fields. */
    n = frame(b, 4, 6200, 32, -77.0, -9.0);
    b[17] |= 0xf0; b[21] |= 0xfc;
    CHECK(!lte_b179_serving_read(b, n, &sv));

    /* Unverified versions, secondary carriers and truncated neighbor arrays stay out. */
    n = frame(b, 56, 1850, 101, -101.5, -12.25);
    CHECK(!lte_b179_serving_read(b, n, &sv));
    n = frame(b, 4, 6200, 32, -77.0, -9.0);
    b[4] = 1;
    CHECK(!lte_b179_serving_read(b, n, &sv));
    b[4] = 0;
    CHECK(!lte_b179_serving_read(b, n - 1, &sv));

    /* Zeroed serving fields (a header with no serving reading) publish nothing. */
    n = frame(b, 4, 6200, 32, -77.0, -9.0);
    b[16] = b[17] = b[20] = b[21] = 0;
    CHECK(!lte_b179_serving_read(b, n, &sv));

    /* RSRP valid but RSRQ at the floor: RSRP only. */
    n = frame(b, 4, 6200, 32, -95.0, -30.0);
    CHECK(lte_b179_serving_read(b, n, &sv));
    CHECK(sv.valid && !sv.has_rsrq);

    /* Out-of-window RSRP, bad PCI, bad EARFCN, narrow v3 and short frames are refused. */
    n = frame(b, 4, 6200, 32, -30.0, -9.0);
    CHECK(!lte_b179_serving_read(b, n, &sv));
    n = frame(b, 4, 6200, 600, -77.0, -9.0);
    CHECK(!lte_b179_serving_read(b, n, &sv));
    n = frame(b, 4, 300000, 32, -77.0, -9.0);
    CHECK(!lte_b179_serving_read(b, n, &sv));
    n = frame(b, 3, 6200, 32, -77.0, -9.0);
    CHECK(!lte_b179_serving_read(b, n, &sv));
    n = frame(b, 4, 6200, 32, -77.0, -9.0);
    CHECK(!lte_b179_serving_read(b, 27, &sv));
    CHECK(!lte_b179_serving_read(NULL, 40, &sv));

    /* Policy. */
    /* No measurement yet (the #119 connected-mode gap): publish. */
    CHECK(lte_b179_serving_should_publish(100000, 0, "", 32, 32, 6200, 6200));
    /* No known serving PCI yet: publish. */
    CHECK(lte_b179_serving_should_publish(100000, 0, "", -1, 32, -1, 6200));
    /* A fresh B193 / B17F reading wins. */
    CHECK(!lte_b179_serving_should_publish(100000, 99000, "B193", 32, 32, 6200, 6200));
    CHECK(!lte_b179_serving_should_publish(100000, 98000, "B17F", 32, 32, 6200, 6200));
    /* Once that reading is older than the hold-off, B179 keeps the cell measured. */
    CHECK(lte_b179_serving_should_publish(100000, 97999, "B17F", 32, 32, 6200, 6200));
    /* The idle reading from right after attach goes stale in connected mode (#119 export: ~20 s). */
    CHECK(lte_b179_serving_should_publish(100000, 80000, "B17F", 32, 32, 6200, 6200));
    /* B179 refreshes its own reading every packet. */
    CHECK(lte_b179_serving_should_publish(100000, 99900, "B179", 32, 32, 6200, 6200));
    /* B179 never moves the serving cell by itself. */
    CHECK(!lte_b179_serving_should_publish(100000, 0, "", 32, 17, 6200, 6200));
    CHECK(!lte_b179_serving_should_publish(100000, 80000, "B179", 32, 17, 6200, 6200));
    CHECK(!lte_b179_serving_should_publish(100000, 0, "", 32, 32, 1850, 6200));

    printf("lte_b179_serving_test passed\n");
    return 0;
}
