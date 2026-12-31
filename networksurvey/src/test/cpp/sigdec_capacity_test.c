/* Host test: UE capability containers larger than the old 8 KB buffer and length-fragmented
   (X.691 11.9.3.8) OCTET STRINGs / open types decode without reading past the PDU.
   Builds NR UL-DCCH UECapabilityInformation messages in memory; no phone, no fixtures.
   cc -std=c11 -Wall -Wextra -Werror -O2 -o sigdec_capacity_test sigdec_capacity_test.c */
#include <ctype.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../../main/cpp/sigdec.c"

static int failures;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

/* Minimal valid UE-NR-Capability (rel15, bands n78 + n41) and UE-MRDC-Capability
   (appliedFreqBandListFilter n78), UPER, as produced by pycrate for the same values. */
static const uint8_t k_nr_cap[] = { 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x9a, 0x00, 0x00, 0x28 };
static const uint8_t k_mrdc_cap[] = { 0x00, 0x04, 0x00, 0x40, 0x4d };

struct bw { uint8_t *b; long cap, pos; };
static void bw_put(struct bw *w, uint64_t v, int n) {
    for (int i = n - 1; i >= 0; i--, w->pos++) {
        if (w->pos >= w->cap * 8) { fprintf(stderr, "bit writer overflow\n"); exit(2); }
        if ((v >> i) & 1) w->b[w->pos >> 3] |= (uint8_t)(0x80 >> (w->pos & 7));
    }
}
/* Unconstrained length + octets, fragmenting in 64K/48K/32K/16K chunks like X.691 11.9.3.8. */
static void bw_octets(struct bw *w, const uint8_t *data, long n) {
    long off = 0;
    for (;;) {
        long left = n - off;
        if (left >= 16384) {
            long m = left / 16384; if (m > 4) m = 4;
            bw_put(w, 0xc0 | (uint64_t)m, 8);
            for (long i = 0; i < m * 16384; i++) bw_put(w, data[off + i], 8);
            off += m * 16384;
            continue;   /* a determinant always follows a fragment, possibly 0 */
        }
        if (left < 128) bw_put(w, (uint64_t)left, 8);
        else bw_put(w, 0x8000 | (uint64_t)left, 16);
        for (long i = 0; i < left; i++) bw_put(w, data[off + i], 8);
        return;
    }
}
/* Container payload: a valid capability followed by zero padding up to size bytes. */
static uint8_t *container(const uint8_t *cap, long cap_len, long size) {
    uint8_t *p = calloc((size_t)size, 1);
    memcpy(p, cap, (size_t)cap_len);
    return p;
}

struct rat { int type; const uint8_t *cap; long cap_len; long size; };
/* NR UL-DCCH-Message: c1 / ueCapabilityInformation(9) / txid 1 / ueCapabilityInformation IEs
   with only ue-CapabilityRAT-ContainerList present. rat-Type: 0 nr, 1 eutra-nr, 2 eutra. */
static long build_msg(uint8_t *out, long cap, const struct rat *rats, int nrats) {
    struct bw w = { out, cap, 0 };
    memset(out, 0, (size_t)cap);
    bw_put(&w, 0, 1);          /* message: c1 */
    bw_put(&w, 9, 4);          /* ueCapabilityInformation */
    bw_put(&w, 1, 2);          /* rrc-TransactionIdentifier */
    bw_put(&w, 0, 1);          /* criticalExtensions: ueCapabilityInformation */
    bw_put(&w, 4, 3);          /* presence: containerList, no lateNCE, no NCE */
    bw_put(&w, (uint64_t)nrats, 4);   /* SIZE (0..8) */
    for (int i = 0; i < nrats; i++) {
        bw_put(&w, 0, 1);      /* rat-Type: root value */
        bw_put(&w, (uint64_t)rats[i].type, 2);
        uint8_t *payload = container(rats[i].cap, rats[i].cap_len, rats[i].size);
        bw_octets(&w, payload, rats[i].size);
        free(payload);
    }
    return (w.pos + 7) / 8;
}

static char g_out[1 << 20];
static int decode(const uint8_t *pdu, long len) {
    struct sd_out o = { g_out, 0, sizeof(g_out), 0 };
    g_out[0] = 0;
    return sd_decode("NR", "UL-DCCH-Message", pdu, (int)len, 0, 0, &o, 0, NULL);
}

static uint8_t g_pdu[3 * 65536];

static void test_single_nr(long size) {
    struct rat r = { 0, k_nr_cap, sizeof(k_nr_cap), size };
    long len = build_msg(g_pdu, sizeof(g_pdu), &r, 1);
    int rc = decode(g_pdu, len);
    char want[96];
    snprintf(want, sizeof(want), "ue-CapabilityRAT-Container (%ld 字节, nr)", size);
    CHECK(rc == 0, "size %ld: rc=%d\n%s", size, rc, g_out);
    CHECK(strstr(g_out, want) != NULL, "size %ld: container not decoded\n%s", size, g_out);
    CHECK(strstr(g_out, "bandNR: 78") && strstr(g_out, "bandNR: 41"), "size %ld: bands missing", size);
    CHECK(strstr(g_out, "解码出错") == NULL, "size %ld: decode error", size);
}

/* Two large containers back to back: the reader must land exactly on the second. */
static void test_two_containers(void) {
    struct rat r[2] = {
        { 1, k_mrdc_cap, sizeof(k_mrdc_cap), 20000 },
        { 0, k_nr_cap, sizeof(k_nr_cap), 33000 },
    };
    long len = build_msg(g_pdu, sizeof(g_pdu), r, 2);
    int rc = decode(g_pdu, len);
    CHECK(rc == 0, "two containers: rc=%d", rc);
    CHECK(strstr(g_out, "(20000 字节, eutra-nr)") != NULL, "MRDC container missing");
    CHECK(strstr(g_out, "(33000 字节, nr)") != NULL, "NR container missing");
    CHECK(strstr(g_out, "bandNR: 41") != NULL, "NR bands after MRDC missing");
}

/* Over the 64 KB limit: skipped with its size, decoding continues, no error. */
static void test_oversize(void) {
    struct rat r = { 0, k_nr_cap, sizeof(k_nr_cap), 70000 };
    long len = build_msg(g_pdu, sizeof(g_pdu), &r, 1);
    int rc = decode(g_pdu, len);
    CHECK(rc == 0, "oversize: rc=%d", rc);
    CHECK(strstr(g_out, "ue-CapabilityRAT-Container: <70000 字节>") != NULL, "oversize not reported\n%s", g_out);
}

/* Truncated anywhere inside a fragmented container: an error, never a read past len. */
static void test_truncated(void) {
    struct rat r = { 0, k_nr_cap, sizeof(k_nr_cap), 40000 };
    long len = build_msg(g_pdu, sizeof(g_pdu), &r, 1);
    static const long cuts[] = { 3, 4, 5, 100, 16384, 16388, 32771, 32772, 32773, 39999 };
    for (size_t i = 0; i < sizeof(cuts) / sizeof(cuts[0]); i++) {
        long cut = cuts[i] < len ? cuts[i] : len - 1;
        /* Copy to an exact-size heap block so a sanitizer catches any over-read. */
        uint8_t *p = malloc((size_t)cut);
        memcpy(p, g_pdu, (size_t)cut);
        int rc = decode(p, cut);
        CHECK(rc == 1, "cut %ld: rc=%d", cut, rc);
        free(p);
    }
}

/* Fragment multiplier outside 1..4 is malformed. */
static void test_bad_fragment(void) {
    struct rat r = { 0, k_nr_cap, sizeof(k_nr_cap), 20000 };
    long len = build_msg(g_pdu, sizeof(g_pdu), &r, 1);
    /* Header is 15 bits + rat-Type 3 bits: the determinant starts at bit 18. */
    struct sd_br br = { g_pdu, len * 8, 18, 0 };
    CHECK(sd_get(&br, 8) == 0xc1, "fixture: expected 16K fragment determinant");
    /* Rewrite 0xC1 to 0xC7 (m = 7) in place. */
    struct bw w = { g_pdu, len, 18 };
    for (int i = 0; i < 8; i++) g_pdu[(18 + i) >> 3] &= (uint8_t)~(0x80 >> ((18 + i) & 7));
    bw_put(&w, 0xc7, 8);
    int rc = decode(g_pdu, len);
    CHECK(rc == 1, "bad fragment: rc=%d", rc);
}

/* Unknown extension (open type) longer than 16K at an unaligned position. */
static void test_open_type(void) {
    static uint8_t buf[40000];
    memset(buf, 0, sizeof(buf));
    uint8_t *payload = calloc(20000, 1);
    payload[0] = 0xa5; payload[19999] = 0x5a;
    struct bw w = { buf, sizeof(buf), 3 };
    bw_octets(&w, payload, 20000);
    long end = w.pos;
    bw_put(&w, 0x3, 2);
    struct sd_out o = { g_out, 0, sizeof(g_out), 0 };
    struct sd d; memset(&d, 0, sizeof(d));
    d.o = &o; d.nr = 1; d.rat_type = -1;
    struct sd_br r = { buf, (long)sizeof(buf) * 8, 3, 0 };
    sd_open(&d, &r, 0, 0, "ext", 0);
    CHECK(!r.err, "open type: error");
    CHECK(r.pos == end, "open type: pos %ld want %ld", r.pos, end);
    CHECK(strstr(g_out, "<未知扩展 20000 字节>") != NULL, "open type: %s", g_out);
    CHECK(sd_get(&r, 2) == 3, "open type: trailing bits");
    /* Payload bytes survive the unaligned, fragmented copy. */
    uint8_t stack[SD_PAYLOAD_STACK], *out; long items;
    struct sd_br r2 = { buf, (long)sizeof(buf) * 8, 3, 0 };
    CHECK(sd_payload(&r2, 8, -1, stack, &out, &items) == 0 && items == 20000, "payload copy");
    CHECK(out[0] == 0xa5 && out[19999] == 0x5a && out != stack, "payload content");
    if (out != stack) free(out);
    free(payload);
}

/* Small payloads keep the stack buffer and decode as before. */
static void test_small(void) {
    test_single_nr(sizeof(k_nr_cap));
    test_single_nr(200);
}

int main(void) {
    test_small();
    test_single_nr(8191);
    test_single_nr(8193);
    test_single_nr(10000);
    test_single_nr(16383);
    test_single_nr(16384);   /* exactly one fragment followed by a 0 determinant */
    test_single_nr(40000);
    test_single_nr(65536);   /* four-fragment chunk, the 64 KB ceiling itself */
    test_two_containers();
    test_oversize();
    test_truncated();
    test_bad_fragment();
    test_open_type();
    if (failures) { printf("%d failure(s)\n", failures); return 1; }
    printf("sigdec_capacity_test passed\n");
    return 0;
}
