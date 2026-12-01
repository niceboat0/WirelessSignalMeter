#ifndef SIP_SNIFF_H
#define SIP_SNIFF_H
/*
 * SIP sniffing helpers for the root collector.
 *
 * On Samsung devices the IMS stack runs on the AP: the SIP messages never show
 * up as DIAG log code 0x156E (confirmed twice on an SM-S9370 QMDL: 611 B193
 * frames, zero 0x156E), they leave the phone as plain UDP/TCP datagrams on the
 * IMS PDN. Cellular-Pro reads them with a renamed tcpdump (dcidaemon, libpcap
 * 1.9.0, cdma_rmnet); we instead parse the packets in the collector process.
 *
 * This header holds the pure protocol logic so it can be unit tested on the
 * host: IPv4/IPv6 header walk, UDP SIP extraction, TCP stream reassembly by
 * Content-Length. The AF_PACKET socket and thread live in root_diag.c.
 */
#include <stdint.h>

#ifndef NULL
#define NULL ((void *)0)
#endif

#ifdef SIP_SNIFF_FREESTANDING
/* Host test builds are freestanding (no libc): the few string helpers this
 * header needs are provided here and redirected for the rest of the file. */
static void *sip_sniff_memcpy(void *d, const void *s, unsigned long n) {
    unsigned char *dd = (unsigned char *)d; const unsigned char *ss = (const unsigned char *)s;
    while (n--) *dd++ = *ss++;
    return d;
}
static void *sip_sniff_memset(void *d, int c, unsigned long n) {
    unsigned char *dd = (unsigned char *)d;
    while (n--) *dd++ = (unsigned char)c;
    return d;
}
static void *sip_sniff_memmove(void *d, const void *s, unsigned long n) {
    unsigned char *dd = (unsigned char *)d; const unsigned char *ss = (const unsigned char *)s;
    if (dd < ss) { while (n--) *dd++ = *ss++; }
    else { dd += n; ss += n; while (n--) *--dd = *--ss; }
    return d;
}
static int sip_sniff_memcmp(const void *a, const void *b, unsigned long n) {
    const unsigned char *x = (const unsigned char *)a, *y = (const unsigned char *)b;
    while (n--) { if (*x != *y) return (int)*x - (int)*y; x++; y++; }
    return 0;
}
static unsigned long sip_sniff_strlen(const char *s) { unsigned long n = 0; while (s[n]) n++; return n; }
static int sip_sniff_strncmp(const char *a, const char *b, unsigned long n) {
    while (n--) {
        int ca = (unsigned char)*a++, cb = (unsigned char)*b++;
        if (ca != cb) return ca - cb;
        if (!ca) return 0;
    }
    return 0;
}
static int sip_sniff_isalnum(int c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
}
static int sip_sniff_strncasecmp(const char *a, const char *b, unsigned long n) {
    while (n--) {
        int ca = (unsigned char)*a++, cb = (unsigned char)*b++;
        if (ca >= 'A' && ca <= 'Z') ca += 32;
        if (cb >= 'A' && cb <= 'Z') cb += 32;
        if (ca != cb) return ca - cb;
        if (!ca) return 0;
    }
    return 0;
}
#define memcpy sip_sniff_memcpy
#define memset sip_sniff_memset
#define memmove sip_sniff_memmove
#define memcmp sip_sniff_memcmp
#define strlen sip_sniff_strlen
#define strncmp sip_sniff_strncmp
#define strncasecmp sip_sniff_strncasecmp
#else
#include <string.h>
#include <strings.h>
#include <ctype.h>
/* One implementation for both builds, so the hosted CI and the freestanding
   host runner agree and no macro leaks into <ctype.h> users. */
static int sip_sniff_isalnum(int c) { return isalnum(c) != 0; }
#endif

#define SIP_SNIFF_PORT 5060
#define SIP_TCP_FLOWS 8
#define SIP_TCP_BUF 16384

struct sip_sniff_addr {
    int v6;
    uint8_t b[16];
};

struct sip_sniff_pkt {
    int proto;                     /* 6 = TCP, 17 = UDP */
    int sport, dport;
    struct sip_sniff_addr src, dst;
    const uint8_t *payload;        /* UDP: datagram payload; TCP: segment data */
    int payload_len;
    int ul;                        /* 1 = locally generated (PACKET_OUTGOING) */
};

/* A first line that is either "SIP/2.0 ddd ..." or a request method followed by
 * a space. Deliberately strict: the caller already filtered on port 5060. */
static int sip_sniff_is_sip(const char *p, int n) {
    if (!p || n < 8) return 0;
    if (n >= 12 && !memcmp(p, "SIP/2.0 ", 8) &&
        p[8] >= '0' && p[8] <= '9' && p[9] >= '0' && p[9] <= '9' && p[10] >= '0' && p[10] <= '9')
        return 1;
    static const char *const methods[] = {
        "INVITE", "ACK", "BYE", "CANCEL", "REGISTER", "PRACK", "UPDATE", "OPTIONS",
        "SUBSCRIBE", "NOTIFY", "MESSAGE", "INFO", "REFER", "PUBLISH", NULL
    };
    for (int i = 0; methods[i]; i++) {
        size_t ml = strlen(methods[i]);
        if ((size_t)n > ml && !memcmp(p, methods[i], ml) && p[ml] == ' ') return 1;
    }
    return 0;
}

/* Transport-layer parsing shared by the IP paths and by the ESP NULL path. */
static int sip_sniff_udp(const uint8_t *l4, int l4n, struct sip_sniff_pkt *o) {
    if (!l4 || l4n < 8) return 0;
    o->proto = 17;
    o->sport = (l4[0] << 8) | l4[1];
    o->dport = (l4[2] << 8) | l4[3];
    int ulen = (l4[4] << 8) | l4[5];
    if (ulen < 8 || ulen > l4n) ulen = l4n;
    o->payload = l4 + 8;
    o->payload_len = ulen - 8;
    return 1;
}

static int sip_sniff_tcp(const uint8_t *l4, int l4n, struct sip_sniff_pkt *o) {
    if (!l4 || l4n < 20) return 0;
    int off = (l4[12] >> 4) * 4;
    if (off < 20 || off > l4n) return 0;
    o->proto = 6;
    o->sport = (l4[0] << 8) | l4[1];
    o->dport = (l4[2] << 8) | l4[3];
    o->payload = l4 + off;
    o->payload_len = l4n - off;
    return 1;
}

/* AF_PACKET SOCK_DGRAM delivers a bare IP packet (no link-layer header). */
static int sip_sniff_ipv4(const uint8_t *p, int n, struct sip_sniff_pkt *o) {
    if (!p || n < 20 || (p[0] >> 4) != 4) return 0;
    int ihl = (p[0] & 15) * 4;
    if (ihl < 20 || ihl > n) return 0;
    int total = (p[2] << 8) | p[3];
    if (total < ihl || total > n) return 0;            /* truncated capture */
    int frag = ((p[6] & 0x1f) << 8) | p[7];
    if (frag & 0x1fff) return 0;                       /* not the first fragment */
    int proto = p[9];
    if (proto != 6 && proto != 17) return 0;
    memset(o, 0, sizeof(*o));
    memcpy(o->src.b, p + 12, 4);
    memcpy(o->dst.b, p + 16, 4);
    return proto == 17 ? sip_sniff_udp(p + ihl, total - ihl, o) : sip_sniff_tcp(p + ihl, total - ihl, o);
}

static int sip_sniff_ipv6(const uint8_t *p, int n, struct sip_sniff_pkt *o) {
    if (!p || n < 40 || (p[0] >> 4) != 6) return 0;
    int total = 40 + ((p[4] << 8) | p[5]);
    if (total > n) total = n;
    int nh = p[6];
    const uint8_t *cur = p + 40;
    int rem = total - 40;
    /* Walk the common extension headers; fragmented packets are skipped. */
    for (int hops = 0; hops < 8; hops++) {
        if (nh == 6 || nh == 17) break;
        if (nh == 44) return 0;                        /* fragment header */
        int hlen;
        if (nh == 0 || nh == 43 || nh == 60) {
            if (rem < 8) return 0;
            hlen = (cur[1] + 1) * 8;
        } else if (nh == 51) {                          /* AH */
            if (rem < 8) return 0;
            hlen = (cur[1] + 2) * 4;
        } else {
            return 0;
        }
        if (hlen < 8 || hlen > rem) return 0;
        nh = cur[0];
        cur += hlen;
        rem -= hlen;
    }
    if (nh != 6 && nh != 17) return 0;
    memset(o, 0, sizeof(*o));
    o->src.v6 = o->dst.v6 = 1;
    memcpy(o->src.b, p + 8, 16);
    memcpy(o->dst.b, p + 24, 16);
    return nh == 17 ? sip_sniff_udp(cur, rem, o) : sip_sniff_tcp(cur, rem, o);
}

/* ESP (RFC 4303) with NULL encryption (RFC 2410), the IMS signalling bearer
   configuration on this network. NULL drops the IV, but the authentication
   algorithm still appends its ICV: the SM-S9370 capture (27/27 packets) shows
   SHA1-96, i.e. 12 bytes. Layout:
       SPI(4) + sequence(4) + plaintext inner packet + padding(0..255)
       + pad-length + next-header + ICV(12 or 16)
   The block is parsed by trying the common ICV sizes and accepting the first
   consistent tail: pad-length in range, next-header TCP/UDP, and a valid TCP
   data offset. A real cipher leaves random bytes where the TCP header would
   be, so every candidate fails and nothing is emitted. esp points at the SPI
   and esp_len runs to the end of the IP payload. */
static int sip_sniff_esp_null(const uint8_t *esp, int esp_len,
                              const uint8_t **inner, int *inner_len, int *nh) {
    static const int icvs[] = { 12, 16, 0 };
    if (!esp || esp_len < 8 + 8 + 2) return 0;   /* SPI+seq + min inner + tail */
    int body = esp_len - 8;
    for (int k = 0; k < 3; k++) {
        int icv = icvs[k];
        if (body - icv - 2 < 8) continue;
        int next = esp[8 + body - 1 - icv];
        int pad = esp[8 + body - 2 - icv];
        int inner_n = body - 2 - pad - icv;
        if (inner_n < 8 || (next != 6 && next != 17)) continue;
        if (next == 6) {
            if (inner_n < 20) continue;
            int doff = (esp[8 + 12] >> 4) * 4;
            if (doff < 20 || doff > inner_n) continue;
        }
        *inner = esp + 8;
        *inner_len = inner_n;
        *nh = next;
        return 1;
    }
    return 0;
}

/* Both endpoints on port 5060 is the norm (UE and P-CSCF); a single side is
 * enough. The ESP inner header on this network uses port-s=5062 / port-c=5063,
 * so the IMS signalling range is accepted too. */
static int sip_sniff_port_hit(const struct sip_sniff_pkt *p) {
    if (p->sport == SIP_SNIFF_PORT || p->dport == SIP_SNIFF_PORT) return 1;
    if (p->sport >= 5062 && p->sport <= 5063) return 1;
    if (p->dport >= 5062 && p->dport <= 5063) return 1;
    return 0;
}

typedef void (*sip_sniff_cb)(const char *text, int len, int ul, void *ctx);

/* Per-direction reassembly buffer of one TCP connection. sip_ok marks a
   connection adopted by the first-line check (used when the IMS port is not
   5060, e.g. operators that assign 5062/5063). */
struct sip_tcp_flow {
    int used;
    int sip_ok;
    struct sip_sniff_addr a[2];
    int port[2];
    int len[2];
    int64_t last[2];
    uint8_t buf[2][SIP_TCP_BUF];
};

static int sip_sniff_addr_eq(const struct sip_sniff_addr *x, const struct sip_sniff_addr *y) {
    if (x->v6 != y->v6) return 0;
    return !memcmp(x->b, y->b, x->v6 ? 16 : 4);
}

/* Split complete SIP messages off one direction buffer. A message ends after
 * the header block plus Content-Length body bytes. Anything that is not a SIP
 * message at the buffer head drops the whole buffer (the stream is desynced). */
static void sip_tcp_drain(struct sip_tcp_flow *f, int slot, sip_sniff_cb cb, void *ctx) {
    for (;;) {
        int len = f->len[slot];
        if (len <= 0) return;
        const uint8_t *b = f->buf[slot];
        int head_end = -1;
        for (int i = 0; i + 3 < len; i++) {
            if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') { head_end = i; break; }
        }
        if (head_end < 0) {
            if (len >= SIP_TCP_BUF - 1) f->len[slot] = 0;   /* header block too long */
            return;
        }
        int cl = 0;
        for (int i = 0; i + 3 < head_end; i++) {
            int eol = i;
            while (eol < head_end && b[eol] != '\n') eol++;
            int line_len = eol - i;
            const char *line = (const char *)b + i;
            int name_len = 0;
            const char *colon = NULL;
            for (int k = 0; k < line_len; k++) if (line[k] == ':') { colon = line + k; name_len = k; break; }
            if (colon) {
                int is_cl = (name_len == 14 && !strncasecmp(line, "Content-Length", 14)) ||
                            (name_len == 1 && (line[0] == 'l' || line[0] == 'L'));
                if (is_cl) {
                    int v = 0, any = 0;
                    for (const char *c = colon + 1; c < line + line_len; c++) {
                        if (*c >= '0' && *c <= '9') { v = v * 10 + (*c - '0'); any = 1; }
                        else if (any) break;
                    }
                    if (any && v >= 0) cl = v;
                }
            }
            i = eol;
        }
        int total = head_end + 4 + cl;
        if (total > SIP_TCP_BUF) { f->len[slot] = 0; return; }
        if (len < total) return;                            /* wait for the body */
        if (sip_sniff_is_sip((const char *)b, total > 128 ? 128 : total))
            cb((const char *)b, total, slot, ctx);
        else { f->len[slot] = 0; return; }                  /* desynced */
        int rest = len - total;
        if (rest > 0) memmove(f->buf[slot], b + total, (size_t)rest);
        f->len[slot] = rest;
    }
}

static void sip_tcp_feed(struct sip_tcp_flow *flows, int nflows, const struct sip_sniff_pkt *p,
                         int trusted, sip_sniff_cb cb, void *ctx, int64_t now) {
    struct sip_tcp_flow *f = NULL;
    for (int i = 0; i < nflows; i++) {
        struct sip_tcp_flow *c = &flows[i];
        if (!c->used) continue;
        if (sip_sniff_addr_eq(&c->a[0], &p->src) && c->port[0] == p->sport &&
            sip_sniff_addr_eq(&c->a[1], &p->dst) && c->port[1] == p->dport) { f = c; break; }
        if (sip_sniff_addr_eq(&c->a[0], &p->dst) && c->port[0] == p->dport &&
            sip_sniff_addr_eq(&c->a[1], &p->src) && c->port[1] == p->sport) { f = c; break; }
    }
    /* A connection off the known IMS ports is adopted only when its first data
       begins with a SIP request/status line; once adopted it is trusted. */
    int looks_sip = p->payload_len >= 8 && sip_sniff_is_sip((const char *)p->payload,
                                                            p->payload_len > 128 ? 128 : p->payload_len);
    if (!f) {
        if (!trusted && !looks_sip) return;
        for (int i = 0; i < nflows; i++) if (!flows[i].used) { f = &flows[i]; break; }
        if (!f) {
            f = &flows[0];
            for (int i = 1; i < nflows; i++) {
                int64_t age = flows[i].last[0] > flows[i].last[1] ? flows[i].last[0] : flows[i].last[1];
                int64_t worst = f->last[0] > f->last[1] ? f->last[0] : f->last[1];
                if (age < worst) f = &flows[i];
            }
        }
        memset(f, 0, sizeof(*f));
        f->used = 1;
        f->sip_ok = trusted || looks_sip;
        f->a[0] = p->src; f->port[0] = p->sport;
        f->a[1] = p->dst; f->port[1] = p->dport;
    } else if (!f->sip_ok) {
        if (!looks_sip) return;
        f->sip_ok = 1;
    }
    int slot = p->ul ? 1 : 0;
    f->last[slot] = now;
    int space = SIP_TCP_BUF - f->len[slot];
    int take = p->payload_len < space ? p->payload_len : space;
    if (take > 0) {
        memcpy(f->buf[slot] + f->len[slot], p->payload, (size_t)take);
        f->len[slot] += take;
    }
    sip_tcp_drain(f, slot, cb, ctx);
}

/* Exportable copy of a redacted SIP line. lc_redact_line already replaced URIs,
 * numbers and IP addresses; the Call-ID (i: / Call-ID:) is the remaining
 * identifier, so its value is reduced to an FNV1a hash. Every write is bounded:
 * the name only starts when name + 9 hash characters + NUL still fit, the hash
 * is written with a fixed loop (no snprintf length accounting), and the result
 * is always NUL terminated inside cap. */
static uint32_t sip_text_hash(const char *p, int n) {
    uint32_t h = 2166136261u;
    for (int i = 0; i < n; i++) { h ^= (uint8_t)p[i]; h *= 16777619u; }
    return h;
}

static void sip_export_text(const char *raw, char *out, size_t cap) {
    size_t o = 0;
    const char *p = raw;
    if (!out || cap == 0) return;
    if (!raw) { out[0] = 0; return; }
    while (*p && o + 1 < cap) {
        const char *name = NULL;
        size_t name_len = 0;
        if (p[0] == '[' && !strncmp(p + 1, "i:", 2)) { name = p; name_len = 3; }
        else if (p[0] == '[' && !strncasecmp(p + 1, "call-id:", 8)) { name = p; name_len = 9; }
        else if (!strncasecmp(p, "i:", 2) && (p == raw || !sip_sniff_isalnum((unsigned char)p[-1]))) { name = p; name_len = 2; }
        else if (!strncasecmp(p, "call-id:", 8) && (p == raw || !sip_sniff_isalnum((unsigned char)p[-1]))) { name = p; name_len = 8; }
        if (name) {
            if (o + name_len + 1 >= cap) break;   /* keep room for the NUL */
            memcpy(out + o, name, name_len);
            p += name_len;
            o += name_len;
            while (*p == ' ' && o + 1 < cap) out[o++] = *p++;
            if (o + 10 > cap) { out[o] = 0; return; }   /* '#h8h8h8h8' + NUL */
            const char *v = p;
            while (*v && *v != ']' && *v != '\r' && *v != '\n') v++;
            uint32_t h = sip_text_hash(p, (int)(v - p));
            static const char hexd[] = "0123456789abcdef";
            out[o++] = '#';
            for (int i = 0; i < 8; i++) out[o++] = hexd[(h >> (28 - 4 * i)) & 15];
            p = v;
            continue;
        }
        out[o++] = *p++;
    }
    out[o] = 0;
}

/* --- per-message dedup between the packet sniffer and Samsung logcat ---- */
/* One raw key: direction, method or status code, CSeq number and method. The
 * Call-ID is stored separately because the Samsung SIPMSG line does not carry
 * one: a lookup without a Call-ID matches a single-call window, but as soon as
 * two different Call-IDs were emitted under the same key the lookup refuses to
 * merge, so concurrent calls that share a CSeq can never be collapsed. All
 * timestamps must come from the same clock (CLOCK_MONOTONIC in root_diag.c);
 * mixing clocks makes the window dead. */
#define SIP_DUP_SLOTS 16
struct sip_dup_slot { uint32_t key; uint32_t call_hash; int64_t t_ms; int used; };
struct sip_dup_table { struct sip_dup_slot slot[SIP_DUP_SLOTS]; int pos; };

static uint32_t sip_dup_update(uint32_t h, const char *s) {
    while (*s) { h ^= (uint8_t)*s++; h *= 16777619u; }
    return h;
}

static uint32_t sip_msg_key(int dir, int code, const char *method, long cseq, const char *cseq_m) {
    uint32_t h = 2166136261u;
    h ^= (uint32_t)(dir & 0xff); h *= 16777619u;
    h ^= (uint32_t)(code & 0xffff); h *= 16777619u;
    h = sip_dup_update(h, method ? method : "");
    h ^= (uint32_t)cseq; h *= 16777619u;
    h = sip_dup_update(h, cseq_m ? cseq_m : "");
    return h;
}

static void sip_dup_note(struct sip_dup_table *tab, uint32_t key, uint32_t call_hash, int64_t t) {
    tab->slot[tab->pos].key = key;
    tab->slot[tab->pos].call_hash = call_hash;
    tab->slot[tab->pos].t_ms = t;
    tab->slot[tab->pos].used = 1;
    tab->pos = (tab->pos + 1) % SIP_DUP_SLOTS;
}

/* Returns 1 when the message was already emitted within the window. A lookup
 * that carries a Call-ID matches only records with that ID (or records without
 * one); a wildcard lookup (call_hash == 0, e.g. the Samsung summary) matches
 * only when the window holds at most one Call-ID for this key, so concurrent
 * calls sharing a CSeq are never collapsed. */
static int sip_dup_has(const struct sip_dup_table *tab, uint32_t key, uint32_t call_hash,
                       int64_t t, int64_t window_ms) {
    uint32_t seen = 0;
    int count = 0, ambiguous = 0, matched = 0;
    for (int i = 0; i < SIP_DUP_SLOTS; i++) {
        const struct sip_dup_slot *s = &tab->slot[i];
        if (!s->used || s->key != key) continue;
        if (t < s->t_ms || t - s->t_ms >= window_ms) continue;
        count++;
        if (s->call_hash) {
            if (!seen) seen = s->call_hash;
            else if (seen != s->call_hash) ambiguous = 1;
        }
        if (call_hash && (!s->call_hash || s->call_hash == call_hash)) matched = 1;
    }
    if (call_hash) return matched;
    return count > 0 && !ambiguous;
}

#endif
