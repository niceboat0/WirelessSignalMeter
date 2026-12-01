/*
 * Host tests for the SIP sniffing helpers: IPv4/IPv6 header walk, UDP
 * extraction, TCP reassembly by Content-Length and the SIP first-line test.
 * The packet bytes are built here from the protocol layouts; the reassembly
 * cases replay the exact segmentation patterns seen on IMS bearers.
 */
#include "../../main/cpp/sip_sniff.h"

#include <stddef.h>

#ifdef B193_HOST_WINDOWS
int _fltused = 0;
#else
#include <stdio.h>
#endif

#define CHECK(cond) do { if (!(cond)) return __LINE__; } while (0)

/* String helpers for the host build (no libc on the Windows runner). */
static int has(const char *hay, const char *needle) {
    size_t nl = strlen(needle);
    for (const char *p = hay; *p; p++) if (!strncmp(p, needle, nl)) return 1;
    return 0;
}
static int same_str(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

/* --- captured SIP callbacks ------------------------------------------- */
struct seen {
    char text[2][512];
    int len[2];
    int ul[2];
    int count;
};

static void capture(const char *text, int len, int ul, void *ctx) {
    struct seen *s = (struct seen *)ctx;
    if (s->count < 2) {
        int take = len < 511 ? len : 511;
        memcpy(s->text[s->count], text, (size_t)take);
        s->text[s->count][take] = 0;
        s->len[s->count] = len;
        s->ul[s->count] = ul;
    }
    s->count++;
}

/* --- packet builders -------------------------------------------------- */
static int make_ipv4_udp(uint8_t *out, const uint8_t src[4], const uint8_t dst[4],
                         int sport, int dport, const char *payload, int plen) {
    int l4len = 8 + plen, total = 20 + l4len;
    memset(out, 0, (size_t)total);
    out[0] = 0x45;
    out[2] = (uint8_t)(total >> 8); out[3] = (uint8_t)total;
    out[8] = 64;
    out[9] = 17;
    memcpy(out + 12, src, 4);
    memcpy(out + 16, dst, 4);
    out[20] = (uint8_t)(sport >> 8); out[21] = (uint8_t)sport;
    out[22] = (uint8_t)(dport >> 8); out[23] = (uint8_t)dport;
    out[24] = (uint8_t)(l4len >> 8); out[25] = (uint8_t)l4len;
    memcpy(out + 28, payload, (size_t)plen);
    return total;
}

static int make_ipv4_tcp(uint8_t *out, const uint8_t src[4], const uint8_t dst[4],
                         int sport, int dport, const char *payload, int plen) {
    int l4len = 20 + plen, total = 20 + l4len;
    memset(out, 0, (size_t)total);
    out[0] = 0x45;
    out[2] = (uint8_t)(total >> 8); out[3] = (uint8_t)total;
    out[9] = 6;
    memcpy(out + 12, src, 4);
    memcpy(out + 16, dst, 4);
    out[20] = (uint8_t)(sport >> 8); out[21] = (uint8_t)sport;
    out[22] = (uint8_t)(dport >> 8); out[23] = (uint8_t)dport;
    out[32] = 0x50; /* data offset 5 words */
    memcpy(out + 40, payload, (size_t)plen);
    return total;
}

static int make_ipv6_udp(uint8_t *out, const uint8_t src[16], const uint8_t dst[16],
                         int sport, int dport, const char *payload, int plen) {
    int l4len = 8 + plen, pl = l4len, total = 40 + pl;
    memset(out, 0, (size_t)total);
    out[0] = 0x60;
    out[4] = (uint8_t)(pl >> 8); out[5] = (uint8_t)pl;
    out[6] = 17;
    out[7] = 64;
    memcpy(out + 8, src, 16);
    memcpy(out + 24, dst, 16);
    out[40] = (uint8_t)(sport >> 8); out[41] = (uint8_t)sport;
    out[42] = (uint8_t)(dport >> 8); out[43] = (uint8_t)dport;
    out[44] = (uint8_t)(l4len >> 8); out[45] = (uint8_t)l4len;
    memcpy(out + 48, payload, (size_t)plen);
    return total;
}

/* --- cases ------------------------------------------------------------ */
static int test_is_sip(void) {
    CHECK(sip_sniff_is_sip("INVITE sip:+8613800000000@ims.example.com SIP/2.0\r\n", 48));
    CHECK(sip_sniff_is_sip("SIP/2.0 200 OK\r\n", 17));
    CHECK(sip_sniff_is_sip("REGISTER sip:ims.mnc011.mcc460.3gppnetwork.org SIP/2.0\r\n", 60));
    CHECK(sip_sniff_is_sip("BYE tel:+8613800000000;phone-context=x SIP/2.0\r\n", 46));
    CHECK(!sip_sniff_is_sip("[-->] INVITE sip:x SIP/2.0\r\n", 28)); /* logcat wrapper */
    CHECK(!sip_sniff_is_sip("GET / HTTP/1.1\r\n", 17));
    CHECK(!sip_sniff_is_sip("SIP/2.0 XX", 10));
    CHECK(!sip_sniff_is_sip("INVITEX sip:a SIP/2.0", 20));
    CHECK(!sip_sniff_is_sip("", 0));
    return 0;
}

static int test_ipv4_udp(void) {
    static const uint8_t src[4] = { 10, 108, 3, 7 }, dst[4] = { 10, 1, 2, 3 };
    const char *msg = "INVITE sip:+8613800000000@ims.example.com SIP/2.0\r\n"
                      "CSeq: 1 INVITE\r\n"
                      "Content-Length: 0\r\n\r\n";
    int plen = (int)strlen(msg);
    uint8_t pkt[512];
    int n = make_ipv4_udp(pkt, src, dst, 5060, 5060, msg, plen);
    struct sip_sniff_pkt p;
    CHECK(sip_sniff_ipv4(pkt, n, &p));
    CHECK(p.proto == 17);
    CHECK(p.sport == 5060 && p.dport == 5060);
    CHECK(p.payload_len == plen);
    CHECK(!memcmp(p.payload, msg, (size_t)plen));
    CHECK(!p.src.v6 && p.src.b[0] == 10 && p.src.b[3] == 7);
    CHECK(sip_sniff_port_hit(&p));
    CHECK(sip_sniff_is_sip((const char *)p.payload, p.payload_len));
    /* non-5060 port is not interesting */
    n = make_ipv4_udp(pkt, src, dst, 40000, 443, msg, plen);
    CHECK(sip_sniff_ipv4(pkt, n, &p));
    CHECK(!sip_sniff_port_hit(&p));
    /* truncated capture is rejected */
    n = make_ipv4_udp(pkt, src, dst, 5060, 5060, msg, plen);
    CHECK(!sip_sniff_ipv4(pkt, n - 4, &p));
    /* non-first fragment is rejected */
    n = make_ipv4_udp(pkt, src, dst, 5060, 5060, msg, plen);
    pkt[7] = 0x10; /* fragment offset 16 */
    CHECK(!sip_sniff_ipv4(pkt, n, &p));
    return 0;
}

static int test_ipv4_tcp(void) {
    static const uint8_t src[4] = { 10, 108, 3, 7 }, dst[4] = { 10, 1, 2, 3 };
    const char *msg = "SIP/2.0 200 OK\r\nContent-Length: 0\r\n\r\n";
    int plen = (int)strlen(msg);
    uint8_t pkt[512];
    int n = make_ipv4_tcp(pkt, src, dst, 5060, 5060, msg, plen);
    struct sip_sniff_pkt p;
    CHECK(sip_sniff_ipv4(pkt, n, &p));
    CHECK(p.proto == 6);
    CHECK(p.sport == 5060 && p.dport == 5060);
    CHECK(p.payload_len == plen);
    CHECK(!memcmp(p.payload, msg, (size_t)plen));
    /* a data offset below 5 words is invalid */
    pkt[32] = 0x10;
    CHECK(!sip_sniff_ipv4(pkt, n, &p));
    return 0;
}

static int test_ipv6_udp(void) {
    uint8_t src[16] = { 0x24, 0x08, 1, 2, 3, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 7 };
    uint8_t dst[16] = { 0x24, 0x08, 9, 9, 9, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 };
    const char *msg = "SIP/2.0 200 OK\r\nContent-Length: 0\r\n\r\n";
    int plen = (int)strlen(msg);
    uint8_t pkt[512];
    int n = make_ipv6_udp(pkt, src, dst, 5060, 5060, msg, plen);
    struct sip_sniff_pkt p;
    CHECK(sip_sniff_ipv6(pkt, n, &p));
    CHECK(p.proto == 17);
    CHECK(p.sport == 5060 && p.dport == 5060);
    CHECK(p.payload_len == plen);
    CHECK(p.src.v6 && p.src.b[15] == 7);
    CHECK(sip_sniff_is_sip((const char *)p.payload, p.payload_len));
    /* fragment header is rejected */
    pkt[6] = 44;
    CHECK(!sip_sniff_ipv6(pkt, n, &p));
    return 0;
}

static int test_tcp_reassembly(void) {
    static const uint8_t src[4] = { 10, 108, 3, 7 }, dst[4] = { 10, 1, 2, 3 };
    const char *full = "INVITE sip:+8613800000000@ims.example.com SIP/2.0\r\n"
                       "CSeq: 1 INVITE\r\n"
                       "Content-Type: application/sdp\r\n"
                       "Content-Length: 32\r\n\r\n"
                       "v=0\r\nm=audio 49152 RTP/AVP 104\r\n";
    int total = (int)strlen(full);
    static struct sip_tcp_flow flows[SIP_TCP_FLOWS];
    struct sip_sniff_pkt p;
    struct seen s;
    memset(flows, 0, sizeof(flows));

    /* Two segments: headers arrive first, body second. */
    memset(&p, 0, sizeof(p));
    p.proto = 6; p.sport = 5060; p.dport = 5060;
    p.src.v6 = p.dst.v6 = 0;
    memcpy(p.src.b, src, 4); memcpy(p.dst.b, dst, 4);
    p.ul = 1;
    int head = (int)strlen(full) - 32;
    memset(&s, 0, sizeof(s));
    p.payload = (const uint8_t *)full; p.payload_len = head;
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, 1);
    CHECK(s.count == 0);                                   /* waiting for body */
    p.payload = (const uint8_t *)full + head; p.payload_len = 32;
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, 2);
    CHECK(s.count == 1);
    CHECK(s.len[0] == total);
    CHECK(s.ul[0] == 1);
    CHECK(!memcmp(s.text[0], full, (size_t)total));

    /* Two messages inside one segment. */
    const char *two = "SIP/2.0 100 Trying\r\nContent-Length: 0\r\n\r\n"
                      "SIP/2.0 180 Ringing\r\nContent-Length: 0\r\n\r\n";
    memset(&s, 0, sizeof(s));
    p.payload = (const uint8_t *)two; p.payload_len = (int)strlen(two);
    p.ul = 0;
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, 3);
    CHECK(s.count == 2);
    CHECK(s.ul[0] == 0);
    CHECK(!memcmp(s.text[0], "SIP/2.0 100 Trying", 18));
    CHECK(!memcmp(s.text[1], "SIP/2.0 180 Ringing", 19));

    /* Garbage on the stream resynchronises by dropping the buffer. */
    memset(&s, 0, sizeof(s));
    p.payload = (const uint8_t *)"XYZ garbage without a SIP head\r\n\r\n";
    p.payload_len = (int)strlen((const char *)p.payload);
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, 4);
    CHECK(s.count == 0);
    p.payload = (const uint8_t *)"SIP/2.0 200 OK\r\nContent-Length: 0\r\n\r\n";
    p.payload_len = (int)strlen((const char *)p.payload);
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, 5);
    CHECK(s.count == 1);

    /* Content-Length with compact form. */
    const char *compact = "BYE sip:a@b SIP/2.0\r\nl: 8\r\n\r\n12345678";
    memset(&s, 0, sizeof(s));
    p.payload = (const uint8_t *)compact; p.payload_len = (int)strlen(compact);
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, 6);
    CHECK(s.count == 1);
    CHECK(s.len[0] == (int)strlen(compact));
    return 0;
}

static int test_tcp_flow_slots(void) {
    static struct sip_tcp_flow flows[SIP_TCP_FLOWS];
    struct sip_sniff_pkt p;
    struct seen s;
    memset(flows, 0, sizeof(flows));
    memset(&s, 0, sizeof(s));
    memset(&p, 0, sizeof(p));
    p.proto = 6; p.sport = 5060; p.dport = 5060; p.ul = 1;
    /* Fill every slot with a distinct source address; the oldest must be evicted. */
    for (int i = 0; i < SIP_TCP_FLOWS + 1; i++) {
        p.src.b[0] = 10; p.src.b[1] = (uint8_t)(100 + i); p.src.b[2] = 0; p.src.b[3] = 1;
        p.dst.b[0] = 10; p.dst.b[1] = 1; p.dst.b[2] = 0; p.dst.b[3] = 1;
        p.payload = (const uint8_t *)"SIP/2.0 200 OK\r\nContent-Length: 0\r\n\r\n";
        p.payload_len = (int)strlen((const char *)p.payload);
        sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, (int64_t)i);
    }
    CHECK(s.count == SIP_TCP_FLOWS + 1);
    return 0;
}

static int test_esp_null(void) {
    /* ESP NULL around a TCP segment carrying one SIP request. The reference
       capture (SM-S9370, China Telecom) uses SHA1-96: 12-byte ICV after the
       pad-length/next-header tail. icv = 0 and 16 are supported as well. */
    const char *req = "INVITE sip:a@b SIP/2.0\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n";
    int req_len = (int)strlen(req);
    uint8_t tcp[256];
    memset(tcp, 0, sizeof(tcp));
    tcp[0] = 0x13; tcp[1] = 0xC6;      /* sport 5062 */
    tcp[2] = 0x1F; tcp[3] = 0xA5;      /* dport 8101 (random UE port) */
    tcp[12] = 0x50;
    memcpy(tcp + 20, req, (size_t)req_len);
    int tcp_len = 20 + req_len;

    static const int icvs[] = { 12, 16, 0 };
    for (int k = 0; k < 3; k++) {
        int icv = icvs[k];
        uint8_t esp[512];
        memset(esp, 0, sizeof(esp));
        esp[3] = 0xAA;                 /* SPI */
        esp[7] = 0x01;                 /* sequence */
        memcpy(esp + 8, tcp, (size_t)tcp_len);
        int pad = 2;
        int body = tcp_len + pad + 2 + icv;
        esp[8 + tcp_len + pad] = (uint8_t)pad;
        esp[8 + tcp_len + pad + 1] = 6;    /* next header = TCP */
        /* the ICV itself is opaque to the parser */
        for (int i = 0; i < icv; i++) esp[8 + tcp_len + pad + 2 + i] = (uint8_t)(0x40 + i);

        const uint8_t *inner = NULL;
        int inner_len = 0, nh = 0;
        CHECK(sip_sniff_esp_null(esp, 8 + body, &inner, &inner_len, &nh));
        CHECK(nh == 6);
        CHECK(inner_len == tcp_len);

        struct sip_sniff_pkt p;
        memset(&p, 0, sizeof(p));
        CHECK(sip_sniff_tcp(inner, inner_len, &p));
        CHECK(p.sport == 5062 && p.dport == 8101);
        CHECK(p.payload_len == req_len);
        CHECK(sip_sniff_is_sip((const char *)p.payload, p.payload_len));
        CHECK(sip_sniff_port_hit(&p));         /* 5062 is an IMS signalling port */

        static struct sip_tcp_flow flows[SIP_TCP_FLOWS];
        struct seen s;
        memset(flows, 0, sizeof(flows));
        memset(&s, 0, sizeof(s));
        p.ul = 1;
        sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 1, capture, &s, 1);
        CHECK(s.count == 1);
        CHECK(!memcmp(s.text[0], req, (size_t)req_len));
    }

    /* A real cipher (next header 50) or a broken pad-length is rejected. */
    uint8_t esp[512];
    memset(esp, 0, sizeof(esp));
    int pad = 2, icv = 12;
    memcpy(esp + 8, tcp, (size_t)tcp_len);
    esp[8 + tcp_len + pad] = (uint8_t)pad;
    esp[8 + tcp_len + pad + 1] = 50;
    const uint8_t *inner = NULL;
    int inner_len = 0, nh = 0;
    CHECK(!sip_sniff_esp_null(esp, 8 + tcp_len + pad + 2 + icv, &inner, &inner_len, &nh));
    esp[8 + tcp_len + pad + 1] = 6;
    esp[8 + tcp_len + pad] = 200;
    CHECK(!sip_sniff_esp_null(esp, 8 + tcp_len + pad + 2 + icv, &inner, &inner_len, &nh));
    return 0;
}

static int test_tcp_offport_adoption(void) {
    static struct sip_tcp_flow flows[SIP_TCP_FLOWS];
    struct sip_sniff_pkt p;
    struct seen s;
    memset(flows, 0, sizeof(flows));
    memset(&s, 0, sizeof(s));
    memset(&p, 0, sizeof(p));
    p.proto = 6; p.ul = 1; p.sport = 5062; p.dport = 5063;
    p.src.b[0] = 1; p.dst.b[0] = 2;

    /* First segment of a TCP connection whose port is not 5060: adoption is
       decided by the first line, then the rest of the stream is trusted. */
    const char *head = "INVITE sip:a@b SIP/2.0\r\nCSeq: 1 INVITE\r\n";
    const char *tail = "Content-Length: 0\r\n\r\n";
    p.payload = (const uint8_t *)head; p.payload_len = (int)strlen(head);
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 0, capture, &s, 1);
    CHECK(s.count == 0);
    p.payload = (const uint8_t *)tail; p.payload_len = (int)strlen(tail);
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &p, 0, capture, &s, 2);
    CHECK(s.count == 1);

    /* A non-SIP connection on another port is never adopted. */
    struct sip_sniff_pkt q;
    memset(&q, 0, sizeof(q));
    q.proto = 6; q.ul = 1; q.sport = 40000; q.dport = 80;
    q.src.b[0] = 3; q.dst.b[0] = 4;
    q.payload = (const uint8_t *)"GET / HTTP/1.1\r\nHost: x\r\n\r\n";
    q.payload_len = (int)strlen((const char *)q.payload);
    sip_tcp_feed(flows, SIP_TCP_FLOWS, &q, 0, capture, &s, 3);
    CHECK(s.count == 1);
    return 0;
}

static int test_export_text(void) {
    char out[256];

    /* Compact Call-ID header: the value is replaced by #hash, the rest is kept. */
    const char *line1 = "[-->] INVITE sip:a@b SIP/2.0 [i: abc123def456] [CSeq: 1 INVITE]";
    sip_export_text(line1, out, sizeof(out));
    CHECK(has(out, "[i: #"));
    CHECK(!has(out, "abc123def456"));
    CHECK(has(out, "[CSeq: 1 INVITE]"));
    CHECK(has(out, "INVITE sip:a@b SIP/2.0"));

    /* Long form header. */
    const char *line2 = "SIP/2.0 200 OK\r\nCall-ID: zz-xx-99\r\nCSeq: 4 BYE\r\n";
    sip_export_text(line2, out, sizeof(out));
    CHECK(has(out, "Call-ID: #"));
    CHECK(!has(out, "zz-xx-99"));
    CHECK(has(out, "CSeq: 4 BYE"));

    /* Identical Call-IDs hash identically, different ones do not. */
    char a[128], b[128];
    sip_export_text("[i: same-id]", a, sizeof(a));
    sip_export_text("[i: same-id]", b, sizeof(b));
    CHECK(same_str(a, b));
    sip_export_text("[i: other-id]", b, sizeof(b));
    CHECK(!same_str(a, b));

    /* No Call-ID: the line passes through unchanged. */
    sip_export_text("[-->] ACK sip:a@b SIP/2.0", out, sizeof(out));
    CHECK(same_str(out, "[-->] ACK sip:a@b SIP/2.0"));

    /* A hash never overflows a buffer that is smaller than the input. */
    const char *line3 = "[i: 0123456789abcdef0123456789abcdef] trailing text that must be cut";
    for (size_t cap = 8; cap <= 40; cap++) {
        char small[64];
        memset(small, 0x7f, sizeof(small));
        sip_export_text(line3, small, cap);
        CHECK(small[cap - 1] == 0 || strlen(small) < cap);   /* NUL inside cap */
        size_t n = 0;
        while (n < cap && small[n]) n++;
        CHECK(n < cap);                                       /* terminated */
        CHECK(small[n] == 0);
        for (size_t i = n + 1; i < sizeof(small); i++) CHECK((unsigned char)small[i] == 0x7f);
    }

    /* A header name that cannot fit is dropped, not written past the end. */
    char tiny[16];
    memset(tiny, 0x55, sizeof(tiny));
    sip_export_text("[Call-ID: abcdef]", tiny, 12);
    size_t t = 0;
    while (t < 12 && tiny[t]) t++;
    CHECK(t < 12);
    CHECK(tiny[t] == 0);

    /* NULL and zero-capacity inputs are tolerated. */
    sip_export_text(NULL, out, sizeof(out));
    CHECK(out[0] == 0);
    sip_export_text("[i: x]", out, 0);
    return 0;
}

static int test_dup_table(void) {
    struct sip_dup_table t;
    memset(&t, 0, sizeof(t));
    const uint32_t kIn = sip_msg_key(1, 0, "INVITE", 1, "INVITE");
    const uint32_t kBye = sip_msg_key(1, 0, "BYE", 4, "BYE");
    const uint32_t k200 = sip_msg_key(0, 200, "", 1, "INVITE");

    /* Nothing recorded yet. */
    CHECK(!sip_dup_has(&t, kIn, 0, 1000, 3000));

    /* Same message from the sniffer, then the logcat summary one second later:
       the summary must be suppressed (this is the pcap -> logcat order). */
    sip_dup_note(&t, kIn, 0xAABBCCDDu, 1000);
    CHECK(sip_dup_has(&t, kIn, 0, 2000, 3000));            /* Call-ID wildcard */
    CHECK(sip_dup_has(&t, kIn, 0xAABBCCDDu, 2000, 3000));  /* same Call-ID */
    CHECK(!sip_dup_has(&t, kIn, 0x11223344u, 2000, 3000)); /* other Call-ID */

    /* A different message under the same call is not a duplicate. */
    CHECK(!sip_dup_has(&t, kBye, 0, 2000, 3000));
    CHECK(!sip_dup_has(&t, k200, 0, 2000, 3000));

    /* Outside the window it is a new message again. */
    CHECK(!sip_dup_has(&t, kIn, 0, 1000 + 3000, 3000));
    CHECK(!sip_dup_has(&t, kIn, 0, 500, 3000));            /* older than the slot */

    /* Two concurrent calls sharing a CSeq: two Call-IDs under the same key make
       the wildcard lookup refuse to merge, so an ambiguous summary is kept. */
    struct sip_dup_table two;
    memset(&two, 0, sizeof(two));
    sip_dup_note(&two, kIn, 0x11111111u, 5000);
    sip_dup_note(&two, kIn, 0x22222222u, 5001);
    CHECK(!sip_dup_has(&two, kIn, 0, 5500, 3000));         /* ambiguous, keep */
    CHECK(sip_dup_has(&two, kIn, 0x11111111u, 5500, 3000));
    CHECK(sip_dup_has(&two, kIn, 0x22222222u, 5500, 3000));

    /* The monotonic clock the collector uses is int64 milliseconds; a large
       base must behave like any other and not overflow the window math. */
    struct sip_dup_table big;
    memset(&big, 0, sizeof(big));
    int64_t base = 900000000000LL;   /* ~28 years of uptime */
    sip_dup_note(&big, kIn, 0x55u, base);
    CHECK(sip_dup_has(&big, kIn, 0, base + 2999, 3000));
    CHECK(!sip_dup_has(&big, kIn, 0, base + 3000, 3000));

    /* Ring wrap: 16 slots, the 17th entry evicts the first. All entries belong
       to the same call, so the wildcard still merges; injecting a second
       Call-ID into the ring makes the window ambiguous again. */
    struct sip_dup_table ring;
    memset(&ring, 0, sizeof(ring));
    for (int i = 0; i < SIP_DUP_SLOTS; i++) sip_dup_note(&ring, kIn, 0x55u, 100);
    CHECK(sip_dup_has(&ring, kIn, 0, 200, 3000));          /* still one Call-ID */
    sip_dup_note(&ring, kIn, 0x99999999u, 300);
    CHECK(!sip_dup_has(&ring, kIn, 0, 400, 3000));         /* two Call-IDs now */
    CHECK(sip_dup_has(&ring, kIn, 0x99999999u, 400, 3000));/* explicit ID still matches */
    return 0;
}

static int run_all(void) {
    int rc;
    if ((rc = test_is_sip())) return rc;
    if ((rc = test_ipv4_udp())) return rc;
    if ((rc = test_ipv4_tcp())) return rc;
    if ((rc = test_ipv6_udp())) return rc;
    if ((rc = test_tcp_reassembly())) return rc;
    if ((rc = test_tcp_flow_slots())) return rc;
    if ((rc = test_esp_null())) return rc;
    if ((rc = test_tcp_offport_adoption())) return rc;
    if ((rc = test_export_text())) return rc;
    if ((rc = test_dup_table())) return rc;
    return 0;
}

#ifdef B193_HOST_WINDOWS
__declspec(dllexport) int test_sip_sniff(void) { return run_all(); }
#else
int main(void) {
    int rc = run_all();
    if (rc) {
        fprintf(stderr, "FAIL sip_sniff_test at line %d\n", rc);
        return 1;
    }
    puts("sip_sniff_test ok");
    return 0;
}
#endif
