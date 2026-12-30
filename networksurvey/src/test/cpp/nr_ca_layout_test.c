/* #130: NR CA n41 + n41 + n28 on SM8650 (Xiaomi 23127PN0CC, MPSS.DE.5.0).
 * B9A7 v3.1 and B825 v3.6 are the two packets that carry every component carrier; before this fix
 * B9A7 v3.1 was dropped as an unknown version and B825 v3.6 was always marked tentative, so the
 * app never built the CA table and showed only the primary carrier's band. */
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "../../main/cpp/diag_queue.h"
#include "../../main/cpp/nr_band_guess.h"

#define CHECK(cond) do { if (!(cond)) { fprintf(stderr, "FAIL %s:%d %s\n  output: %s\n", __FILE__, __LINE__, #cond, output); return 1; } } while (0)

static char output[8192];
static int g_cur_sim, g_in_rec;
static int64_t clock_ms;
static const char *last_unknown;
static int64_t mono_ms(void) { return clock_ms; }
static int64_t pkt_now_ms(void) { return clock_ms; }
static void emit_locked(const char *line) { snprintf(output, sizeof(output), "%s", line); }
static void layout_seen(uint16_t code, uint32_t ver, const uint8_t *b, int n) { (void)code; (void)ver; (void)b; (void)n; }
static void unknown_layout(uint16_t code, uint32_t ver, const uint8_t *b, int n, const char *why) {
    (void)code; (void)ver; (void)b; (void)n; last_unknown = why;
}
static void layout_variant(uint16_t code, uint32_t ver, int blen, int records) { (void)code; (void)ver; (void)blen; (void)records; }
#include "nr_ca_under_test.inc"

static void put_le(uint8_t *p, uint32_t v, int bytes) { for (int i = 0; i < bytes; i++) p[i] = (uint8_t)(v >> (8 * i)); }
static int hex(const char *text, uint8_t *out) {
    int n = 0; unsigned v;
    while (sscanf(text, "%2x", &v) == 1) { out[n++] = (uint8_t)v; text += 2; while (*text == ' ') text++; }
    return n;
}
static int has(const char *needle) { return strstr(output, needle) != NULL; }

/* First 64 of 144 bytes exactly as logged (unknown_layout head, wireless-diag-20261215-194857.jsonl). */
static const char *B9A7_V31_HEAD =
    "01 00 03 00 00 00 e0 13 05 03 00 00 6d a5 01 00 06 a4 01 00 e2 2f 00 00 "
    "00 00 1c 00 02 00 00 00 4a 54 02 00 1b 00 05 00 02 00 05 00 f0 30 02 00 "
    "01 01 9c 01 02 00 00 00 6e 02 08 00 28 00 0a 00";

static int test_b9a7_v31(void) {
    uint8_t b[144] = { 0 };
    CHECK(hex(B9A7_V31_HEAD, b) == 64);
    /* Bytes 64..95 are not in the log: finish CC1 like CC0 and add CC2 as the third serving layer
       B97F reported in the same capture (PCI 411 / 504990 / n41). Slots 3 and 4 stay zero. */
    put_le(b + 48 + 16, 2, 2);
    uint8_t *cc2 = b + 72;
    cc2[0] = 2; put_le(cc2 + 2, 411, 2); put_le(cc2 + 4, 2, 2); put_le(cc2 + 8, 504990, 4);
    put_le(cc2 + 12, 40, 2); put_le(cc2 + 16, 1, 2);
    output[0] = 0; last_unknown = NULL;
    parse_nr_b9a7(b, (int)sizeof(b));
    CHECK(last_unknown == NULL);
    CHECK(has("\"src\":\"B9A7\",\"ver\":\"3.1\",\"tentative\":0"));
    CHECK(has("{\"cc\":0,\"pci\":28,\"ssb_arfcn\":152650,\"band\":28,\"dl\":2,\"ul\":2}"));
    CHECK(has("{\"cc\":1,\"pci\":412,\"ssb_arfcn\":524910,\"band\":41,\"dl\":2,\"ul\":2}"));
    CHECK(has("{\"cc\":2,\"pci\":411,\"ssb_arfcn\":504990,\"band\":41,\"dl\":2,\"ul\":1}"));
    CHECK(!has("\"cc\":3"));
    /* Without the trailing empty slots the 3-row table is still accepted. */
    output[0] = 0; last_unknown = NULL;
    parse_nr_b9a7(b, 24 + 3 * 24);
    CHECK(last_unknown == NULL && has("\"cc\":2,\"pci\":411"));
    return 0;
}

struct cell { int cc, pci; long dl, ssb; int band, bwc; };
static int b825_v36(const struct cell *cells, int count, int state) {
    uint8_t b[72 + 16 * 25] = { 0 };
    put_le(b, 6, 2); put_le(b + 2, 3, 2);
    b[12] = (uint8_t)state;
    b[69] = (uint8_t)count;
    for (int i = 0; i < count; i++) {
        uint8_t *c = b + 72 + i * 25;
        c[0] = (uint8_t)cells[i].cc; put_le(c + 1, (uint32_t)cells[i].pci, 2);
        put_le(c + 3, (uint32_t)cells[i].dl, 4); put_le(c + 11, (uint32_t)cells[i].ssb, 4);
        put_le(c + 15, (uint32_t)cells[i].band, 2); c[18] = (uint8_t)cells[i].bwc; c[20] = 1; c[21] = 4;
    }
    memset(g_b825_last_by_sim, 0, sizeof(g_b825_last_by_sim));
    output[0] = 0; last_unknown = NULL;
    clock_ms += 20000;
    parse_nr_b825(b, 72 + count * 25);
    return output[0] != 0;
}

static int test_b825_v36(void) {
    /* The logged v3.6 sample: {"cc":0,"pci":18,"band":41,"dl_arfcn":513000,"ssb_arfcn":504990,"bw_mhz":100,...} */
    const struct cell logged[] = { { 0, 18, 513000, 504990, 41, 14 } };
    CHECK(b825_v36(logged, 1, 4));
    CHECK(has("\"ver\":\"3.6\",\"tentative\":0,\"state\":\"idle\",\"ncells\":1,\"pci\":18,\"ssb_arfcn\":504990"));
    CHECK(has("{\"cc\":0,\"pci\":18,\"band\":41,\"dl_arfcn\":513000,\"ssb_arfcn\":504990,\"bw_mhz\":100,\"scs_khz\":30,\"max_layers\":4}"));

    /* n41 + n41 + n28: two CCs in one band stay two rows. 60 + 100 + 30 MHz (bw codes 10 / 14 / 5). */
    const struct cell ca[] = {
        { 0, 412, 521000, 524910, 41, 10 }, { 1, 411, 513000, 504990, 41, 14 }, { 2, 28, 152690, 152650, 28, 5 },
    };
    CHECK(b825_v36(ca, 3, 2));
    CHECK(has("\"tentative\":0,\"state\":\"connected\",\"ncells\":3,\"pci\":412,\"ssb_arfcn\":524910"));
    CHECK(has("{\"cc\":0,\"pci\":412,\"band\":41,\"dl_arfcn\":521000,\"ssb_arfcn\":524910,\"bw_mhz\":60,"));
    CHECK(has("{\"cc\":1,\"pci\":411,\"band\":41,\"dl_arfcn\":513000,\"ssb_arfcn\":504990,\"bw_mhz\":100,"));
    CHECK(has("{\"cc\":2,\"pci\":28,\"band\":28,\"dl_arfcn\":152690,\"ssb_arfcn\":152650,\"bw_mhz\":30,"));

    /* An implausible row (n78 at an n28-only SSB, duplicate CC, PCI out of range) keeps v3.6 tentative. */
    struct cell bad[3];
    memcpy(bad, ca, sizeof(bad)); bad[2].band = 78;
    CHECK(b825_v36(bad, 3, 2) && has("\"tentative\":1"));
    memcpy(bad, ca, sizeof(bad)); bad[2].cc = 1;
    CHECK(b825_v36(bad, 3, 2) && has("\"tentative\":1"));
    memcpy(bad, ca, sizeof(bad)); bad[1].pci = 1008;
    CHECK(b825_v36(bad, 3, 2) && has("\"tentative\":1"));
    memcpy(bad, ca, sizeof(bad)); bad[1].bwc = 17;
    CHECK(b825_v36(bad, 3, 2) && has("\"tentative\":1"));
    return 0;
}

int main(void) {
    if (test_b9a7_v31() || test_b825_v36()) return 1;
    puts("nr_ca_layout_test ok");
    return 0;
}
