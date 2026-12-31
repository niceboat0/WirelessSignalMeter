/*
 * Qualcomm DCI collector for WirelessSignalMeter.
 * Adapted from niceboat0/diag-research diagcap/native/diagcap.c at dd7d898b.
 * The Android app owns the process and reads decoded records from stdout.
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <math.h>
#include <stdlib.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdarg.h>
#include <string.h>
#include <strings.h>
#include <ctype.h>
#include <errno.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/xattr.h>
#include <signal.h>
#include <time.h>
#include <dlfcn.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/types.h>
#include <linux/if_ether.h>
#include <linux/if_packet.h>
#include <arpa/inet.h>
#include "sip_sniff.h"
#include "diag_recording.h"
#include "diag_grants.h"
#include "diag_clock.h"
#ifdef __ANDROID__
#include <android/log.h>
#include <sys/system_properties.h>
#endif

/* ------------------------------------------------------------------ */
/* small utils                                                         */
/* ------------------------------------------------------------------ */
static void elog(const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    struct timespec ts; clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tm; localtime_r(&ts.tv_sec, &tm);
    fprintf(stderr, "wireless-root-diag: %02d:%02d:%02d.%03ld %s\n", tm.tm_hour, tm.tm_min, tm.tm_sec,
            ts.tv_nsec / 1000000, buf);
    fflush(stderr);
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO, "diagcap", "%s", buf);
#endif
}

static int64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_REALTIME, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
/* 2.3: live DCI delivers log packets in bursts (run9: 0-480 ms, median ~180 ms behind the modem timestamp), so events
   parsed from a packet used the late arrival time while logcat SIP lines are near-instant. Live packet events now use
   modem_ts - clock_offset, where clock_offset = running max(modem_ts - arrival) (= the true offset seen at the lowest latency;
   run9: modem clock 521 ms ahead of the AP). Never later than arrival; reset on a clock jump. */
static int g_in_rec;
static struct diag_clock g_packet_clock;
static int64_t g_rec_modem_ms, g_rec_time_ms;
static int64_t pkt_now_ms(void) {
    return g_in_rec && g_rec_time_ms ? g_rec_time_ms : now_ms();
}
static void clk_feed(int64_t modem_epoch_ms) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    int64_t boot = (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
    g_rec_time_ms = diag_packet_time(&g_packet_clock, modem_epoch_ms, now_ms(), boot);
    g_rec_modem_ms = g_rec_time_ms ? modem_epoch_ms : 0;
}
static int64_t mono_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static inline uint16_t rd16(const uint8_t *p) { return (uint16_t)(p[0] | (p[1] << 8)); }
static inline uint32_t rd32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
static inline uint64_t rd64(const uint8_t *p) { return (uint64_t)rd32(p) | ((uint64_t)rd32(p + 4) << 32); }
/* little-endian bit field: bits [start, start+n) of the LE integer formed by buf */
static uint32_t lebits(const uint8_t *buf, int start, int n) {
    uint32_t v = 0;
    for (int i = 0; i < n; i++) {
        int b = start + i;
        if ((buf[b >> 3] >> (b & 7)) & 1) v |= (1u << i);
    }
    return v;
}
/* MSB-first bit reader for UPER message type */
static int msbbits(const uint8_t *buf, int len, int start, int n) {
    int v = 0;
    for (int i = 0; i < n; i++) {
        int b = start + i;
        if ((b >> 3) >= len) return -1;
        v = (v << 1) | ((buf[b >> 3] >> (7 - (b & 7))) & 1);
    }
    return v;
}

/* ------------------------------------------------------------------ */
/* configuration                                                       */
/* ------------------------------------------------------------------ */
struct code_info { uint16_t code; const char *name; };
/* Start with the six DiagProbe codes plus the periodic NR SINR health code.
 * Some vendor routers accept a larger mask with 1001 but silently fail to
 * route it, so the rest stays deferred until the first packet arrives. */
#define N_LIVE_BASE 7
static const struct code_info k_default_codes[] = {
    { 0xB0C0, "LTE RRC OTA" },
    { 0xB0EC, "LTE NAS EMM Plain OTA Incoming" },
    { 0xB0ED, "LTE NAS EMM Plain OTA Outgoing" },
    { 0xB193, "LTE ML1 Serving Cell Meas Response" },
    { 0xB821, "NR RRC OTA" },
    { 0xB822, "NR RRC MIB Info" },
    { 0xB8D8, "NR LL1 LOG Serving SNR" },
    /* Extended live logs. */
    { 0xB0C1, "LTE RRC MIB" },
    { 0xB0C2, "LTE RRC Serving Cell Info" },
    { 0xB17F, "LTE ML1 Serving Cell Meas and Eval" },
    { 0xB195, "LTE ML1 Connected Neighbor Meas" },
    { 0xB80A, "NR NAS 5GMM Plain OTA Incoming" },
    { 0xB80B, "NR NAS 5GMM Plain OTA Outgoing" },
    { 0xB823, "NR RRC Serving Cell Info" },
    { 0xB825, "NR RRC Configuration Info" },
    { 0xB97F, "NR ML1 Meas Database Update" },
    { 0xB0E2, "LTE NAS ESM Plain OTA Incoming" },
    { 0xB0E3, "LTE NAS ESM Plain OTA Outgoing" },
    { 0xB168, "LTE RACH MSG2 (RAR timing advance)" },
    { 0xB179, "LTE ML1 Intra-frequency Neighbor Meas" },
    { 0xB180, "LTE ML1 Neighbor Measurements" },
    { 0xB192, "LTE ML1 Neighbor Cell Meas" },
    { 0xB139, "LTE ML1 PUSCH Tx Report" },
    { 0xB13C, "LTE ML1 PUCCH Tx Report" },
    { 0xB14D, "LTE PHY PUCCH CSI Feedback" },
    { 0xB14E, "LTE PHY PUSCH CSI Feedback" },
    { 0xB16D, "LTE ML1 GM Tx Report" },
    { 0xB16E, "LTE ML1 PUSCH Power Control" },
    { 0xB16F, "LTE ML1 PUCCH Power Control" },
    { 0xB173, "LTE ML1 PDSCH Stat Indication" },
    { 0xB16C, "LTE ML1 DCI Information Report" },
    /* 1.10: independent LTE rank / TX-RX antennas and per-slot carrier aggregation */
    { 0xB126, "LTE ML1 PDSCH Demapper Config" },
    { 0xB184, "LTE ML1 CA Metrics" },
    { 0xB087, "LTE RLC DL Statistics" },
    { 0xB097, "LTE RLC UL Statistics" },
    { 0xB0A4, "LTE PDCP DL Statistics" },
    { 0xB0B4, "LTE PDCP UL Statistics" },
    { 0xB063, "LTE MAC DL Transport Block" },
    { 0xB064, "LTE MAC UL Transport Block" },
    { 0xB800, "NR NAS 5GSM Plain OTA Incoming" },
    { 0xB801, "NR NAS 5GSM Plain OTA Outgoing" },
    /* 1.3: NR SINR / PDSCH log codes */
    { 0xB975, "NR ML1 Serving Cell Beam Mgmt" },
    { 0xB8DD, "NR LL1 FW Serving FTL" },
    { 0xB96A, "NR ML1 Searcher FW Cell Meas Confirm" },
    { 0xB888, "NR MAC PDSCH Stats" },
    { 0xB881, "NR MAC UL TB Stats" },
    { 0xB842, "NR PDCP DL RB Stats" },
    { 0xB860, "NR PDCP UL Stats" },
    { 0xB84D, "NR RLC DL Stats" },
    { 0xB868, "NR RLC UL Stats" },
    { 0xB8A7, "NR LL1 FW CSF Report" },
    /* 1.6: MCS / layers / RB (PDSCH status) and UL power control; raw-saved + layout_seen until pinned on real packets */
    { 0xB887, "NR MAC PDSCH Status" },
    { 0xB884, "NR MAC UL Physical Channel Power Control" },
    /* 1.9: UL schedule (throughput / BLER / MCS / RB / layers), RACH (raw), IMS / VoLTE / VoNR */
    { 0xB883, "NR MAC UL Physical Channel Schedule Report" },
    { 0xB885, "NR MAC DCI Info" },
    { 0xB889, "NR MAC RACH Trigger" },
    { 0xB88A, "NR MAC RACH Attempt" },
    { 0x156E, "IMS SIP Message" },
    { 0x1830, "IMS VoLTE Session Setup" },
    { 0x1831, "IMS VoLTE Session End" },
    { 0x1832, "IMS Registration" },
    { 0x1568, "IMS RTP SN and Payload" },
    { 0x1569, "IMS RTP Packet Loss" },
    { 0x156A, "IMS RTCP" },
    { 0x17F2, "IMS Voice Call Statistics" },
};
#define N_DEFAULT ((int)(sizeof(k_default_codes) / sizeof(k_default_codes[0])))
#define MAX_CODES 128

/* Idle NR devices may emit none of the seven base codes. Probe only these
 * serving/configuration sources before enabling the complete live mask. */
static uint16_t k_nr_bootstrap_codes[] = { 0xB823, 0xB825, 0xB97F };
#define N_NR_BOOTSTRAP ((int)(sizeof(k_nr_bootstrap_codes) / sizeof(k_nr_bootstrap_codes[0])))
#define NR_BOOTSTRAP_DELAY_MS 3000LL

/* Extra baseband measurements, enabled only during QMDL / DLF recording
   (test tasks that record QMDL or DLF; never for live-only, "不录制" or CSV tasks). */
static uint16_t k_qmdl_codes[] = {
    0xB116,
    0xB880, 0xB886,  /* NR MAC TB reports; DCI grants are always live. */
    0xB950, 0xB951,          /* NR ML1 DL common/dedicated configuration */
    /* GNSS Position Report from the modem's own GNSS engine (#108). Real baseband
       output, not a synthetic packet: QCAT processes it into a track / KML. It only
       carries a fix while the location engine runs (the task location feed asks for
       GPS). Not decoded here; recorded raw like every other code. The GNSS
       measurement / clock reports (0x1477 / 0x1478 ...) are left out: QCAT does
       not need them for the track and they add per-satellite volume. */
    0x1476,
};
#define N_QMDL_CODES ((int)(sizeof(k_qmdl_codes) / sizeof(k_qmdl_codes[0])))

/* Optional live subscription; independent of the QMDL recording mask. */
#define NR_CA_STATE_CODE 0xB9A7
static uint16_t g_nr_ca_state_code = NR_CA_STATE_CODE;
static int g_nr_ca_subscribe_attempted, g_nr_ca_subscribe_rc;

/* LL1 neighbor tracking/CER and NR measurement candidates. Kept out of the required mask. */
/* B970 is the idle S-criteria source; retain samples until its versioned layout is verified. */
static uint16_t k_neighbor_probe_codes[] = { 0xB119, 0xB123, 0xB96D, 0xB96E, 0xB96F, 0xB970, 0xB992 };
#define N_NEIGHBOR_PROBES ((int)(sizeof(k_neighbor_probe_codes) / sizeof(k_neighbor_probe_codes[0])))

static uint16_t g_codes[N_DEFAULT];
/* Selected after libdiag initializes its transport. */
static atomic_int g_proc = ATOMIC_VAR_INIT(1); /* DIAG_PROC_MDM */

static const char *diag_proc_name(int proc) {
    return proc == 1 ? "mdm" : proc == 0 ? "msm" : "other";
}

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static volatile sig_atomic_t g_stop;

static void on_sig(int signo) {
    (void)signo;
    g_stop = 1;
}

#include "diag_queue.c"
#include "diag_log.h"
#include "diag_recovery.h"
#include "diag_event.h"
#include "diag_dci_health.h"
#include "ims_logcat.c"
#include "nr_csf_window.h"
#include "lte_nas_parameters.h"

/* High-priority signalling is drained before anything else. Per-TB, power and
   CQI samples use the low queue and are not replayed. Cumulative PDSCH and
   layer counters keep only the newest unread frame, so their rate survives a
   burst without taking sample-queue slots or delaying RRC/NAS. */
static struct diag_queue g_dq;
static struct diag_queue g_dq_lo;
static struct diag_short_pool g_dq_short, g_sample_short;
static unsigned long g_nr_v26_unknown[4];
static struct diag_latest_set g_latest;
static pthread_mutex_t g_dq_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_dq_cv = PTHREAD_COND_INITIALIZER;
static pthread_t g_dq_th;
static int g_dq_started;

static pid_t g_lc_pid = -1;
static pthread_t g_lc_th;
static int g_lc_started, g_lc_fmt, g_lc_alive;
static unsigned long g_lc_read, g_lc_lines, g_lc_sip, g_lc_rcs;
static int64_t g_lc_start;
static int g_diag_ims_pkts;
static struct diag_record_ref g_decoding_record;
static void handle_record(const uint8_t *rec, int len, int sim, struct diag_record_ref recording);
static unsigned long g_output_slow_writes;
static int64_t g_output_write_ms, g_output_write_max_ms;
static unsigned long g_output_write_failures;
static int64_t g_output_write_last_slow_ms, g_output_write_last_fail_ms;

static void emit_locked(const char *json) {
    if (g_stop) return;
    int64_t started = mono_ms();
    int write_rc = fprintf(stdout, "%s\n", json);
    if (write_rc < 0) {
        g_stop = 1;
        g_output_write_failures++;
        g_output_write_last_fail_ms = started;
    }
    int64_t duration = mono_ms() - started;
    g_output_write_ms += duration;
    if (duration > g_output_write_max_ms) g_output_write_max_ms = duration;
    if (duration > 16) {
        g_output_slow_writes++;
        g_output_write_last_slow_ms = started;
        if (duration >= 1000) {
            elog("stdout_write_slow duration_ms=%lld slow_count=%lu failed=%lu rc=%d",
                 (long long)duration, g_output_slow_writes, g_output_write_failures, write_rc);
        }
    }
}

struct code_stat { uint16_t code; unsigned long count; unsigned long bytes; uint32_t warned_vers[8]; int nwarned; };
static struct code_stat g_stats[MAX_CODES];
static int g_nstats;
static unsigned long g_total_pkts;
static atomic_ulong g_dci_callbacks, g_dci_bad_frames;
static atomic_llong g_log_start_ms, g_log_last_gap_ms, g_log_max_work_ms;
static atomic_llong g_log_resume_ms;
static atomic_ulong g_log_gaps, g_log_inflight;
/* Some Qualcomm builds expose a legacy callback path in addition to DCI.  A
 * few Xiaomi vendor images accept the DCI client and masks but never deliver
 * DCI callbacks; keep this path as a compatibility fallback. */
static atomic_ulong g_legacy_callbacks, g_legacy_bytes, g_legacy_records;
static atomic_ulong g_legacy_bad_frames, g_legacy_events;
static atomic_int g_legacy_dispatch = ATOMIC_VAR_INIT(0);
/* The DCI extended header names the primary/secondary modem subscription,
   not an Android card slot. Android resolves the slots through UIM. */
static int g_sim_tags;             /* the extended header was granted */
static atomic_ulong g_sim_tagged_logs;
static atomic_ulong g_sim_untagged_logs, g_sim_unsupported_logs;
static int g_cur_sim = DIAG_SIM_UNKNOWN;
static unsigned long g_sim_pkts[DIAG_SIM_STATES];
static atomic_int g_events_enabled = ATOMIC_VAR_INIT(0);
static int g_events_partial, g_events_accepted, g_event_subscribe_rc = -1;
static atomic_ulong g_event_callbacks, g_event_packets, g_event_bad_frames;
static atomic_ulong g_event_extended, g_event_unknown_subscription;
static int64_t g_last_pkt_mono;
static int64_t g_first_pkt_mono, g_first_measurement_mono;

struct neighbor_sim_stat {
    int last_len;
    int64_t last_seen, last_sample;
    unsigned long received, layout_errors, decoded_blocks, cells, rsrp, rsrq, sinr, samples;
};
struct neighbor_stat {
    uint16_t code;
    int probe, serving_reference, subscription_attempted, subscription_rc, last_len;
    int64_t first_seen, last_seen, last_sample;
    unsigned long received, layout_errors, decoded_blocks, cells, rsrp, rsrq, sinr, invalid_sinr;
    unsigned long samples;
    struct neighbor_sim_stat by_sim[DIAG_SIM_STATES];
};
static struct neighbor_stat g_neighbor_stats[] = {
    { .code = 0xB179 }, { .code = 0xB180 }, { .code = 0xB192 }, { .code = 0xB195 },
    { .code = 0xB96A }, { .code = 0xB97F },
    { .code = 0xB193, .serving_reference = 2 }, { .code = 0xB8D8, .serving_reference = 1 },
    { .code = 0xB975, .serving_reference = 1 }, { .code = 0xB8DD, .serving_reference = 1 },
    { .code = 0xB119, .probe = 1 }, { .code = 0xB123, .probe = 1 },
    { .code = 0xB96D, .probe = 1 }, { .code = 0xB96E, .probe = 1 }, { .code = 0xB96F, .probe = 1 },
    { .code = 0xB970, .probe = 1 },
    { .code = 0xB992, .probe = 1 },
};
static struct neighbor_stat *neighbor_stat_for(uint16_t code) {
    for (unsigned i = 0; i < sizeof(g_neighbor_stats) / sizeof(g_neighbor_stats[0]); i++) {
        if (g_neighbor_stats[i].code == code) return &g_neighbor_stats[i];
    }
    return NULL;
}

static void neighbor_decoded(uint16_t code, int cells, int rsrp, int rsrq, int sinr, int invalid_sinr) {
    struct neighbor_stat *s = neighbor_stat_for(code);
    if (!s) return;
    s->decoded_blocks++;
    s->cells += cells;
    s->rsrp += rsrp;
    s->rsrq += rsrq;
    s->sinr += sinr;
    s->invalid_sinr += invalid_sinr;
    struct neighbor_sim_stat *sub = &s->by_sim[g_cur_sim];
    sub->decoded_blocks++;
    sub->cells += cells;
    sub->rsrp += rsrp;
    sub->rsrq += rsrq;
    sub->sinr += sinr;
}

static void neighbor_received(struct neighbor_stat *s, int len, int64_t now) {
    if (!s->received) s->first_seen = now;
    s->received++;
    s->last_seen = now;
    s->last_len = len;
    struct neighbor_sim_stat *sub = &s->by_sim[g_cur_sim];
    sub->received++;
    sub->last_seen = now;
    sub->last_len = len;
}

static struct code_stat *stat_for(uint16_t code) {
    for (int i = 0; i < g_nstats; i++) if (g_stats[i].code == code) return &g_stats[i];
    if (g_nstats < MAX_CODES) { g_stats[g_nstats].code = code; return &g_stats[g_nstats++]; }
    return NULL;
}

#define NA_I (-99999)
#define NA_F (-9999.0)
struct serving {
    char rat[4];      /* "LTE" / "NR" */
    int pci; long arfcn; int band; double freq;
    double rsrp, rsrq, rssi, sinr;
    long tac; unsigned long long cid; int mcc, mnc, mnc_digits;
    double bw_mhz;
    int64_t t_meas, t_cell, t_valid_meas;
    int64_t t_seen;
    char src[16];
    int64_t t_sinr; char sinr_src[16]; int sinr_prio;
    /* Same B193 v66 sample as sinr when sinr_agg is max_rx. */
    int sinr_rx_mask;
    double sinr_rx[4];
    char sinr_agg[12];
};
/* Decode state is selected under g_mu; switching subscriptions never reuses
   another SIM's serving identity or cumulative-counter baseline. */
static struct serving g_lte_by_sim[DIAG_SIM_STATES] = {{
    .rat = "LTE", .pci = NA_I, .arfcn = -1, .rsrp = NA_F, .rsrq = NA_F, .rssi = NA_F, .sinr = NA_F,
    .tac = -1, .mcc = -1, .mnc = -1, .bw_mhz = -1,
}, {
    .rat = "LTE", .pci = NA_I, .arfcn = -1, .rsrp = NA_F, .rsrq = NA_F, .rssi = NA_F, .sinr = NA_F,
    .tac = -1, .mcc = -1, .mnc = -1, .bw_mhz = -1,
}, {
    .rat = "LTE", .pci = NA_I, .arfcn = -1, .rsrp = NA_F, .rsrq = NA_F, .rssi = NA_F, .sinr = NA_F,
    .tac = -1, .mcc = -1, .mnc = -1, .bw_mhz = -1,
}};
static struct serving g_nr_by_sim[DIAG_SIM_STATES] = {{
    .rat = "NR", .pci = NA_I, .arfcn = -1, .rsrp = NA_F, .rsrq = NA_F, .rssi = NA_F, .sinr = NA_F,
    .tac = -1, .mcc = -1, .mnc = -1, .bw_mhz = -1,
}, {
    .rat = "NR", .pci = NA_I, .arfcn = -1, .rsrp = NA_F, .rsrq = NA_F, .rssi = NA_F, .sinr = NA_F,
    .tac = -1, .mcc = -1, .mnc = -1, .bw_mhz = -1,
}, {
    .rat = "NR", .pci = NA_I, .arfcn = -1, .rsrp = NA_F, .rsrq = NA_F, .rssi = NA_F, .sinr = NA_F,
    .tac = -1, .mcc = -1, .mnc = -1, .bw_mhz = -1,
}};
#define g_lte (g_lte_by_sim[g_cur_sim])
#define g_nr (g_nr_by_sim[g_cur_sim])

/* JSON helpers */
/* Keep the maximum collector JSON line within the Android reader's 8 KiB limit. */
struct jb { char b[8192]; int n; };
static void jb_subscription(struct jb *j, int sim) {
    int verified = sim >= 0 && sim < DIAG_SIM_COUNT;
    j->n += snprintf(j->b + j->n, sizeof(j->b) - (size_t)j->n,
                     ",\"sim\":%d,\"dci_source\":\"%s\"", verified ? sim + 1 : 0,
                     verified ? "tagged" : "untagged");
    if (verified)
        j->n += snprintf(j->b + j->n, sizeof(j->b) - (size_t)j->n,
                         ",\"dci_extended\":true,\"subscription_id\":%d", sim + 1);
}
static void jb_init(struct jb *j, const char *type) {
    long long t = (long long)pkt_now_ms();
    j->n = snprintf(j->b, sizeof(j->b), "{\"t\":%lld,\"type\":\"%s\"", t, type);
    if (g_in_rec) jb_subscription(j, g_cur_sim);
}
static void jb_add(struct jb *j, const char *fmt, ...) {
    if (j->n >= (int)sizeof(j->b) - 2) return;
    va_list ap; va_start(ap, fmt);
    int w = vsnprintf(j->b + j->n, sizeof(j->b) - (size_t)j->n, fmt, ap);
    va_end(ap);
    if (w > 0) j->n += w;
    if (j->n > (int)sizeof(j->b) - 2) j->n = (int)sizeof(j->b) - 2;
}
static void jb_f(struct jb *j, const char *k, double v) {
    if (v <= NA_F + 1) return;
    jb_add(j, ",\"%s\":%.2f", k, v);
}
static void jb_i(struct jb *j, const char *k, long long v) {
    if (v == NA_I) return;
    jb_add(j, ",\"%s\":%lld", k, v);
}
static void jb_hex(struct jb *j, const char *key, const uint8_t *data, int len, int max) {
    jb_add(j, ",\"%s\":\"", key);
    int count = len < max ? len : max;
    for (int i = 0; i < count; i++) jb_add(j, "%02x%s", data[i], i + 1 < count ? " " : "");
    jb_add(j, "\"");
}
static void jb_emit(struct jb *j) { jb_add(j, "}"); emit_locked(j->b); }

static atomic_int g_qmdl_active, g_qmdl_mask_stop;
static atomic_uint g_qmdl_mask_generation;
static atomic_int g_qmdl_mask_accepted, g_qmdl_mask_rejected, g_qmdl_mask_done;
static pthread_mutex_t g_record_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_record_cond = PTHREAD_COND_INITIALIZER;
static pthread_t g_record_thread;
static int g_record_started, g_record_busy, g_record_start, g_record_stop, g_record_exit;
static int g_record_rotate;
static int g_record_queue_error;
static unsigned g_record_generation, g_record_terminal_emitted;
static struct diag_rec_queue g_record_queue;
static struct diag_rec_sink g_record_sink;
static struct {
    char path[1024], session_id[33];
    int raw, segmented;
    /* -1 keeps all subscriptions for legacy/single-SIM sessions.
       1/2 selects the verified modem subscription, matching JSON/index IDs. */
    int recording_sim;
    uid_t uid;
    gid_t gid;
    char label[256];
    ssize_t label_size;
    uint64_t limit, duration_ms;
    int index_fd;
    uint8_t index_buffer[48 * 1024];
    size_t index_pending;
    int index_error;
} g_record_files;
static struct {
    int state, error, file_open;
    uint64_t bytes, packets;
    uint64_t gnss_position;   /* 0x1476 records queued for the file this session */
    unsigned segment;
} g_record_status;

static void qmdl_status_locked(void) {
    pthread_mutex_lock(&g_record_mu);
    if (!g_record_status.state || (g_record_status.state == 3 &&
        g_record_terminal_emitted == g_record_generation)) {
        pthread_mutex_unlock(&g_record_mu);
        return;
    }
    if (g_record_status.state == 3) g_record_terminal_emitted = g_record_generation;
    struct jb j; jb_init(&j, "qmdl");
    const char *state = g_record_status.state == 1 ? "starting" :
        g_record_status.state == 2 ? (g_record_stop ? "stopping" : "recording") :
        g_record_status.error ? "error" : "stopped";
    jb_add(&j, ",\"state\":\"%s\",\"bytes\":%llu,\"persisted_bytes\":%llu"
               ",\"packets\":%llu,\"rc\":%d,\"file_open\":%s"
               ",\"segment\":%u,\"generation\":%u,\"session_id\":\"%s\""
               ",\"recording_sim\":%d"
               ",\"queued_records\":%u,\"queue_high_water\":%u,\"dropped_records\":%llu"
               ",\"mask_done\":%s,\"mask_accepted\":%d,\"mask_rejected\":%d"
               ",\"gnss_position_records\":%llu",
           state, (unsigned long long)g_record_status.bytes,
           (unsigned long long)g_record_status.bytes, (unsigned long long)g_record_status.packets,
           g_record_status.error ? g_record_status.error : g_record_queue_error,
           g_record_status.file_open ? "true" : "false",
           g_record_status.segment, g_record_generation, g_record_files.session_id,
           g_record_files.recording_sim,
           g_record_queue.count, g_record_queue.high_water, (unsigned long long)g_record_queue.dropped,
           atomic_load(&g_qmdl_mask_done) ? "true" : "false",
           atomic_load(&g_qmdl_mask_accepted), atomic_load(&g_qmdl_mask_rejected),
           (unsigned long long)g_record_status.gnss_position);
    pthread_mutex_unlock(&g_record_mu);
    jb_emit(&j);
}

/* Only copies complete raw records. Disk I/O never runs under the decode mutex. */
static struct diag_record_ref qmdl_submit_sim(const uint8_t *rec, uint16_t len, int sim) {
    struct diag_record_ref ref = {0};
    if (!atomic_load(&g_qmdl_active)) return ref;
    pthread_mutex_lock(&g_record_mu);
    if (g_record_busy && !g_record_stop) {
        int pushed = diag_rec_push_sim(&g_record_queue, rec, len, now_ms(), mono_ms(),
                                      sim, g_record_files.recording_sim);
        if (pushed > 0) {
            ref.sequence = g_record_queue.accepted;
            memcpy(ref.session, g_record_files.session_id, sizeof ref.session);
        }
        /* Device check for #108: does this modem emit GNSS Position Reports at all? */
        if (pushed > 0 && len >= 4 && (rec[2] | (rec[3] << 8)) == 0x1476) g_record_status.gnss_position++;
        /* A transient full queue increments dropped; it must not discard the
           usable recording or stop the task with ENOBUFS. */
    }
    pthread_cond_signal(&g_record_cond);
    pthread_mutex_unlock(&g_record_mu);
    return ref;
}

/* Callers without a subscription header submit untagged records, never SIM1. */
static void qmdl_submit(const uint8_t *rec, uint16_t len) { qmdl_submit_sim(rec, len, DIAG_SIM_UNKNOWN); }

/* Log a representative failure per layout and retain the count of all failures. */
static void unknown_layout(uint16_t code, uint32_t ver, const uint8_t *body, int blen, const char *why) {
    struct neighbor_stat *neighbor = neighbor_stat_for(code);
    if (neighbor) {
        neighbor->layout_errors++;
        neighbor->by_sim[g_cur_sim].layout_errors++;
    }
    struct code_stat *s = stat_for(code);
    if (s) {
        for (int i = 0; i < s->nwarned; i++) if (s->warned_vers[i] == ver) return;
        if (s->nwarned < 8) s->warned_vers[s->nwarned++] = ver;
    }
    /* The first 64 body bytes settle layout questions offline: header, the
       version field, and at least the first record of a 24-byte-stride carrier
       table (0xB9A7 header 24 + carrier 24). A 16-byte head was not enough to
       tell which carrier field a v0x30002 table failed on. Full frames are
       already preserved by QMDL capture. Layout failures are deduplicated per
       (code, ver), so this stays a handful of one-line records per session. */
    char head[64 * 3 + 1] = {0};
    int hn = (blen > 64) ? 64 : blen;
    if (hn < 0 || !body) hn = 0;
    static const char hex[] = "0123456789abcdef";
    for (int i = 0; i < hn; i++) {
        head[i * 3] = hex[body[i] >> 4];
        head[i * 3 + 1] = hex[body[i] & 0xf];
        head[i * 3 + 2] = (i + 1 < hn) ? ' ' : '\0';
    }
    struct jb j; jb_init(&j, "unknown_layout");
    jb_add(&j, ",\"code\":\"0x%04X\",\"ver\":\"0x%x\",\"len\":%d,\"why\":\"%s\",\"head\":\"%s\"",
           code, ver, blen, why, head);
    jb_emit(&j);
}

/* Record the version and size without exporting payload bytes. */
static void layout_seen(uint16_t code, uint32_t ver, const uint8_t *body, int blen) {
    static struct { uint16_t code; uint32_t ver; int sim; } seen[64];
    static int nseen;
    for (int i = 0; i < nseen; i++)
        if (seen[i].code == code && seen[i].ver == ver && seen[i].sim == g_cur_sim) return;
    if (nseen < 64) {
        seen[nseen].code = code; seen[nseen].ver = ver; seen[nseen].sim = g_cur_sim; nseen++;
    } else return;
    struct jb j; jb_init(&j, "layout_seen");
    jb_add(&j, ",\"code\":\"0x%04X\",\"ver\":\"0x%x\",\"len\":%d", code, ver, blen);
    (void)body;
    jb_emit(&j);
}

/* Report accepted fixed-capacity table variants once per code/version/length. */
static void layout_variant(uint16_t code, uint32_t ver, int blen, int records) {
    static struct { uint16_t code; uint32_t ver; int blen; } seen[16];
    static int nseen;
    for (int i = 0; i < nseen; i++)
        if (seen[i].code == code && seen[i].ver == ver && seen[i].blen == blen) return;
    if (nseen == 16) return;
    seen[nseen].code = code;
    seen[nseen].ver = ver;
    seen[nseen++].blen = blen;
    struct jb j; jb_init(&j, "layout_variant");
    jb_add(&j, ",\"code\":\"0x%04X\",\"ver\":\"0x%x\",\"len\":%d,\"records\":%d",
           code, ver, blen, records);
    jb_emit(&j);
}

/* The app retains a bounded sample window and exports it only when requested. */
static void emit_neighbor_sample(struct neighbor_stat *stat, const uint8_t *body, int len, int64_t now) {
    struct neighbor_sim_stat *sub = &stat->by_sim[g_cur_sim];
    if (len <= 0 || (sub->samples && now - sub->last_sample < 2000)) return;
    enum { MAX_NEIGHBOR_SAMPLE = 3072 };
    static const char digits[] = "0123456789abcdef";
    char hex[2 * MAX_NEIGHBOR_SAMPLE + 1];
    int saved = len < MAX_NEIGHBOR_SAMPLE ? len : MAX_NEIGHBOR_SAMPLE;
    for (int i = 0; i < saved; i++) {
        hex[2 * i] = digits[body[i] >> 4];
        hex[2 * i + 1] = digits[body[i] & 15];
    }
    hex[2 * saved] = 0;
    stat->last_sample = now;
    stat->samples++;
    sub->last_sample = now;
    sub->samples++;
    struct jb j; jb_init(&j, "neighbor_probe_sample");
    jb_add(&j, ",\"code\":\"0x%04X\",\"body_length\":%d,\"saved_length\":%d,\"body_hex\":\"%s\"",
           (unsigned)stat->code, len, saved, hex);
    jb_emit(&j);
}

/* --- band helpers --- */
static int lte_band(long e) {
    static const struct { long lo, hi; int b; } t[] = {
        {0,599,1},{600,1199,2},{1200,1949,3},{1950,2399,4},{2400,2649,5},{2750,3449,7},{3450,3799,8},
        {6150,6449,20},{9210,9659,28},{36000,36199,33},{36200,36349,34},{37750,38249,38},{38250,38649,39},
        {38650,39649,40},{39650,41589,41},{41590,43589,42},{43590,45589,43},{46790,54539,46}};
    for (unsigned i = 0; i < sizeof(t) / sizeof(t[0]); i++) if (e >= t[i].lo && e <= t[i].hi) return t[i].b;
    return 0;
}
static double nr_freq(long n) {
    if (n < 0) return 0;
    if (n < 600000) return n * 0.005;
    if (n < 2016667) return 3000.0 + (n - 600000) * 0.015;
    return 24250.08 + (n - 2016667) * 0.06;
}
#include "nr_band_guess.h"
static double q7(uint32_t v) {
    if (v == 0) return NA_F;
    int integer = (int)((v >> 7) & 0xff);
    double r = (double)(integer - 256) + (v & 0x7f) * 0.0078125;
    return r;
}

/* Recent measurement-report triggers, kept so a following handover can be
   attributed to the report whose best neighbor it switched to. */
struct mr_recent { int rat; int meas; int best_pc; long long t; };
static struct mr_recent g_mr_recent_by_sim[DIAG_SIM_STATES][8];
static int g_mr_head_by_sim[DIAG_SIM_STATES];
#define g_mr_recent (g_mr_recent_by_sim[g_cur_sim])
#define g_mr_head (g_mr_head_by_sim[g_cur_sim])

/* serving cell change tracking */
static void serving_update(struct serving *s, int pci, long arfcn, const char *src) {
    if (pci < 0 || pci > 1007) return;
    if (pci == 0 && arfcn == 0) return; /* 1.5: transitional RRC packets with no cell (pci 0 / arfcn 0) */
    if (s->pci != NA_I && (s->pci != pci || (arfcn >= 0 && s->arfcn >= 0 && s->arfcn != arfcn))) {
        long long t = mono_ms();
        int tmeas = 0, ttarget = 0;
        for (int i = 0; i < 8; i++) {
            const struct mr_recent *m = &g_mr_recent[i];
            if (!m->t) continue;
            if (m->rat != (s->rat[0] == 'N')) continue;
            if (m->best_pc != pci) continue;
            if (t - m->t > 2500) continue;
            tmeas = m->meas;
            ttarget = m->best_pc;
            break;
        }
        struct jb j; jb_init(&j, "cell_change");
        jb_add(&j, ",\"rat\":\"%s\",\"from_pci\":%d,\"from_arfcn\":%ld,\"to_pci\":%d,\"to_arfcn\":%ld,\"src\":\"%s\"",
               s->rat, s->pci, s->arfcn, pci, arfcn >= 0 ? arfcn : s->arfcn, src);
        if (tmeas) jb_add(&j, ",\"triggered_by\":{\"meas_id\":%d,\"target_pci\":%d}", tmeas, ttarget);
        jb_emit(&j);
        s->rsrp = s->rsrq = s->rssi = s->sinr = NA_F;
        s->t_meas = s->t_sinr = s->t_cell = 0;
        s->sinr_prio = 0;
        s->sinr_rx_mask = 0;
        s->src[0] = s->sinr_src[0] = s->sinr_agg[0] = 0;
        s->band = 0;
        s->bw_mhz = s->mcc = s->mnc = -1;
        s->mnc_digits = 0;
        s->tac = -1;
        s->cid = 0;
    }
    s->pci = pci;
    s->t_seen = mono_ms();
    if (arfcn >= 0) {
        s->arfcn = arfcn;
        if (s->rat[0] == 'N') { s->freq = nr_freq(arfcn); if (!s->band) s->band = nr_band_guess(arfcn); }
        else if (!s->band) s->band = lte_band(arfcn);
    }
}

/* --- UPER message type names --- */
enum ch { CH_UNK = 0, CH_BCCH_BCH, CH_BCCH_DL_SCH, CH_MCCH, CH_PCCH, CH_DL_CCCH, CH_DL_DCCH,
          CH_UL_CCCH, CH_UL_CCCH1, CH_UL_DCCH, CH_RECONF, CH_RECONF_COMPLETE };
static const char *ch_name(int c) {
    static const char *n[] = { "?", "BCCH-BCH", "BCCH-DL-SCH", "MCCH", "PCCH", "DL-CCCH", "DL-DCCH",
                               "UL-CCCH", "UL-CCCH1", "UL-DCCH", "RRCReconfiguration(container)",
                               "RRCReconfigurationComplete(container)" };
    return (c >= 0 && c <= CH_RECONF_COMPLETE) ? n[c] : "?";
}
static const char *lte_dl_dcch[16] = { "csfbParametersResponseCDMA2000", "dlInformationTransfer",
    "handoverFromEUTRAPreparationRequest", "mobilityFromEUTRACommand", "rrcConnectionReconfiguration",
    "rrcConnectionRelease", "securityModeCommand", "ueCapabilityEnquiry", "counterCheck",
    "ueInformationRequest-r9", "loggedMeasurementConfiguration-r10", "rnReconfiguration-r10",
    "rrcConnectionResume-r13", "dlDedicatedMessageSegment-r16", "spare2", "spare1" };
static const char *lte_ul_dcch[16] = { "csfbParametersRequestCDMA2000", "measurementReport",
    "rrcConnectionReconfigurationComplete", "rrcConnectionReestablishmentComplete",
    "rrcConnectionSetupComplete", "securityModeComplete", "securityModeFailure", "ueCapabilityInformation",
    "ulHandoverPreparationTransfer", "ulInformationTransfer", "counterCheckResponse",
    "ueInformationResponse-r9", "proximityIndication-r9", "rnReconfigurationComplete-r10",
    "mbmsCountingResponse-r10", "interFreqRSTDMeasurementIndication-r10" };
static const char *lte_dl_ccch[4] = { "rrcConnectionReestablishment", "rrcConnectionReestablishmentReject",
    "rrcConnectionReject", "rrcConnectionSetup" };
static const char *nr_dl_dcch[16] = { "rrcReconfiguration", "rrcResume", "rrcRelease", "rrcReestablishment",
    "securityModeCommand", "dlInformationTransfer", "ueCapabilityEnquiry", "counterCheck",
    "mobilityFromNRCommand", "dlDedicatedMessageSegment-r16", "ueInformationRequest-r16",
    "dlInformationTransferMRDC-r16", "loggedMeasurementConfiguration-r16", "spare3", "spare2", "spare1" };
static const char *nr_ul_dcch[16] = { "measurementReport", "rrcReconfigurationComplete", "rrcSetupComplete",
    "rrcReestablishmentComplete", "rrcResumeComplete", "securityModeComplete", "securityModeFailure",
    "ulInformationTransfer", "locationMeasurementIndication", "ueCapabilityInformation",
    "counterCheckResponse", "ueAssistanceInformation", "failureInformation", "ulInformationTransferMRDC",
    "scgFailureInformation", "scgFailureInformationEUTRA" };
static const char *nr_dl_ccch[4] = { "rrcReject", "rrcSetup", "spare2", "spare1" };
static const char *nr_ul_ccch[4] = { "rrcSetupRequest", "rrcResumeRequest", "rrcReestablishmentRequest",
    "rrcSystemInfoRequest" };

static const char *msg_type(int nr, int ch, const uint8_t *m, int len) {
    if (len <= 0) return "";
    if (ch == CH_BCCH_BCH) return nr ? "MIB" : "MasterInformationBlock";
    if (ch == CH_MCCH) return "MCCH";
    if (ch == CH_RECONF) return "RRCReconfiguration";
    if (ch == CH_RECONF_COMPLETE) return "RRCReconfigurationComplete";
    int ext = msbbits(m, len, 0, 1);
    if (ext != 0) {
        /* UL-DCCH messageClassExtension -> c2 (16 alternatives, NR Rel-16/17 and LTE Rel-11+) */
        if (ch == CH_UL_DCCH && msbbits(m, len, 1, 1) == 0) {
            static const char *nr_c2[10] = {
                "ulDedicatedMessageSegment-r16", "dedicatedSIBRequest-r16", "mcgFailureInformation-r16",
                "ueInformationResponse-r16", "sidelinkUEInformationNR-r16", "ulInformationTransferIRAT-r16",
                "iabOtherInformation-r16", "mbsInterestIndication-r17", "uePositioningAssistanceInfo-r17",
                "measurementReportAppLayer-r17"
            };
            static const char *lte_c2[12] = { "ueAssistanceInformation-r11", "inDeviceCoexIndication-r11",
                "mbmsInterestIndication-r11", "scgFailureInformation-r12", "sidelinkUEInformation-r12",
                "wlanConnectionStatusReport-r13", "rrcConnectionResumeComplete-r13", "ulInformationTransferMRDC-r15",
                "scgFailureInformationNR-r15", "measReportAppLayer-r15", "failureInformation-r15",
                "ulInformationTransferIRAT-r16" };
            int v2 = msbbits(m, len, 2, 4);
            if (nr && v2 >= 0 && v2 < 10) return nr_c2[v2];
            if (!nr && v2 >= 0 && v2 < 12) return lte_c2[v2];
        }
        return "messageClassExtension";
    }
    int v;
    switch (ch) {
    case CH_BCCH_DL_SCH: v = msbbits(m, len, 1, 1);
        return v == 0 ? "SystemInformation" : (nr ? "SIB1" : "SystemInformationBlockType1");
    case CH_PCCH: return nr && msbbits(m, len, 1, 1) != 0 ? "" : "Paging";
    case CH_DL_CCCH: v = msbbits(m, len, 1, 2); if (v < 0) return "";
        return nr ? nr_dl_ccch[v] : lte_dl_ccch[v];
    case CH_DL_DCCH: v = msbbits(m, len, 1, 4); if (v < 0) return "";
        return nr ? nr_dl_dcch[v] : lte_dl_dcch[v];
    case CH_UL_CCCH:
        if (nr) { v = msbbits(m, len, 1, 2); return v < 0 ? "" : nr_ul_ccch[v]; }
        v = msbbits(m, len, 1, 1); return v == 0 ? "rrcConnectionReestablishmentRequest" : "rrcConnectionRequest";
    case CH_UL_CCCH1: v = msbbits(m, len, 1, 2); return v == 0 ? "rrcResumeRequest1" : "spare";
    case CH_UL_DCCH: v = msbbits(m, len, 1, 4); if (v < 0) return "";
        return nr ? nr_ul_dcch[v] : lte_ul_dcch[v];
    default: return "";
    }
}

/* The masked field tree is for the signaling page. Compact fields remain the signal page's input. */
#include "sigdec.c"
#include "signal_hex.h"

static char g_signal_tree[262144];
static char g_signal_tree_private[262144];
static char g_signal_json[4 * sizeof(g_signal_tree) + 65536];

static void signal_json_string(int *offset, const char *value) {
    int p = *offset;
    g_signal_json[p++] = '"';
    for (; *value && p < (int)sizeof(g_signal_json) - 12; value++) {
        unsigned char c = (unsigned char)*value;
        if (c == '"' || c == '\\') {
            g_signal_json[p++] = '\\';
            g_signal_json[p++] = (char)c;
        } else if (c == '\n') {
            g_signal_json[p++] = '\\';
            g_signal_json[p++] = 'n';
        } else if (c >= 0x20) {
            g_signal_json[p++] = (char)c;
        }
    }
    g_signal_json[p++] = '"';
    *offset = p;
}

static void emit_signaling(struct jb *j, const struct sd_out *out, const struct sd_out *private_out, int incomplete,
                           const char *name, const char *nested_nas, const uint8_t *pdu, int pdu_len) {
    if (g_in_rec && g_rec_modem_ms) jb_i(j, "modem_time_ms", g_rec_modem_ms);
    if (g_in_rec) {
        jb_i(j, "record_sequence", (long long)g_decoding_record.sequence);
        if (g_decoding_record.callback_ms) {
            jb_i(j, "callback_time_ms", g_decoding_record.callback_ms);
            if (g_decoding_record.callback_mono_ms)
                jb_i(j, "callback_mono_ms", g_decoding_record.callback_mono_ms);
            if (g_decoding_record.callback_id) {
                jb_i(j, "callback_id", g_decoding_record.callback_id);
                jb_i(j, "callback_index", g_decoding_record.callback_index);
                jb_i(j, "callback_bytes", g_decoding_record.callback_bytes);
            }
            jb_i(j, "signal_emit_ms", now_ms());
        }
        if (g_decoding_record.session[0])
            jb_add(j, ",\"record_session\":\"%s\"", g_decoding_record.session);
    }
    int n = snprintf(g_signal_json, sizeof(g_signal_json), "%s,\"decode_incomplete\":%s",
                     j->b, incomplete ? "true" : "false");
    /* Raw PDU for the copy action (#56). It carries unmasked identities, so the
       app keeps it out of the journal and diagnostic export. */
    if (pdu && pdu_len > 0) {
        int truncated = 0;
        n += snprintf(g_signal_json + n, sizeof(g_signal_json) - (size_t)n, ",\"pdu_hex\":\"");
        n += signal_hex_encode(g_signal_json + n, (int)sizeof(g_signal_json) - n - 64, pdu, pdu_len, &truncated);
        g_signal_json[n++] = '"';
        if (truncated) n += snprintf(g_signal_json + n, sizeof(g_signal_json) - (size_t)n, ",\"pdu_truncated\":true");
    }
    if (name && name[0]) {
        n += snprintf(g_signal_json + n, sizeof(g_signal_json) - (size_t)n, ",\"display_msg\":");
        signal_json_string(&n, name);
    }
    if (nested_nas && nested_nas[0]) {
        n += snprintf(g_signal_json + n, sizeof(g_signal_json) - (size_t)n, ",\"nested_nas\":");
        signal_json_string(&n, nested_nas);
    }
    if (out->n) {
        n += snprintf(g_signal_json + n, sizeof(g_signal_json) - (size_t)n, ",\"decoded_tree\":");
        signal_json_string(&n, out->b);
    }
    if (private_out && private_out->n) {
        n += snprintf(g_signal_json + n, sizeof(g_signal_json) - (size_t)n, ",\"decoded_tree_private\":");
        signal_json_string(&n, private_out->b);
    }
    g_signal_json[n++] = '}';
    g_signal_json[n] = 0;
    emit_locked(g_signal_json);
}

static const char *signaling_root(int nr, int ch) {
    switch (ch) {
    case CH_BCCH_BCH: return "BCCH-BCH-Message";
    case CH_BCCH_DL_SCH: return "BCCH-DL-SCH-Message";
    case CH_MCCH: return nr ? NULL : "MCCH-Message";
    case CH_PCCH: return "PCCH-Message";
    case CH_DL_CCCH: return "DL-CCCH-Message";
    case CH_DL_DCCH: return "DL-DCCH-Message";
    case CH_UL_CCCH: return "UL-CCCH-Message";
    case CH_UL_CCCH1: return nr ? "UL-CCCH1-Message" : NULL;
    case CH_UL_DCCH: return "UL-DCCH-Message";
    case CH_RECONF: return nr ? "RRCReconfiguration" : NULL;
    case CH_RECONF_COMPLETE: return nr ? "RRCReconfigurationComplete" : NULL;
    default: return NULL;
    }
}

/* Measurement trigger thresholds as reported ranges (TS 36.133 / 38.133):
   LTE RSRP 0..97 -> -140..-43 dBm, NR RSRP 0..126 -> -156..-31 dBm; RSRQ and
   NR SINR in 0.5 dB steps (LTE RSRQ 0..34 from -19.5 dB, NR RSRQ 0..126 from
   -43 dB, NR SINR 0..126 from -23 dB). 127 in NR means infinity. */
static double meas_threshold_db(int nr, int quantity, int raw) {
    switch (quantity) {
    case SD_Q_RSRP:
        if (nr) return raw >= 127 ? NA_F : -156.0 + raw;
        return raw > 97 ? NA_F : -140.0 + raw;
    case SD_Q_RSRQ:
        if (nr) return raw >= 127 ? NA_F : -43.0 + 0.5 * raw;
        return raw > 34 ? NA_F : -19.5 + 0.5 * raw;
    case SD_Q_SINR:
        return raw >= 127 ? NA_F : -23.0 + 0.5 * raw;
    default:
        return NA_F;
    }
}

static const char *meas_quantity_name(int quantity) {
    switch (quantity) {
    case SD_Q_RSRP: return "RSRP";
    case SD_Q_RSRQ: return "RSRQ";
    case SD_Q_SINR: return "SINR";
    default: return "";
    }
}

/* The measId linking to a report config; the network normally writes the
   measIdToAddModList after the report list, so this is resolved at emit time. */
static int meas_link_for_report(const struct sd_meas_config *m, int report_id, int *object_id) {
    for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
        if (!(m->ids_present & (UINT64_C(1) << (id - 1)))) continue;
        if (m->links[id].report_id != report_id) continue;
        *object_id = m->links[id].object_id;
        return id;
    }
    return 0;
}

static void add_meas_config(struct jb *j, int nr, const struct sd_meas_config *m) {
    if (!(m->removed_objects | m->removed_ids | m->removed_reports | m->objects_present | m->ids_present |
          m->reports_present)) return;
    jb_add(j, ",\"meas_config\":{");
    int first = 1;
    const uint64_t removed[] = { m->removed_objects, m->removed_ids, m->removed_reports };
    const char *const keys[] = { "remove_objects", "remove_ids", "remove_reports" };
    for (int k = 0; k < 3; k++) {
        if (!removed[k]) continue;
        jb_add(j, "%s\"%s\":[", first ? "" : ",", keys[k]);
        int head = 1;
        for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
            if (!(removed[k] & (UINT64_C(1) << (id - 1)))) continue;
            jb_add(j, "%s%d", head ? "" : ",", id);
            head = 0;
        }
        jb_add(j, "]");
        first = 0;
    }
    if (m->objects_present) {
        jb_add(j, "%s\"objects\":[", first ? "" : ",");
        int head = 1;
        for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
            if (!(m->objects_present & (UINT64_C(1) << (id - 1)))) continue;
            const struct sd_meas_object *o = &m->objects[id];
            jb_add(j, "%s{\"id\":%d", head ? "" : ",", id);
            if (o->rat) jb_add(j, ",\"rat\":\"%s\"", o->rat == 1 ? "NR" : "LTE");
            if (o->ssb >= 0) jb_add(j, ",\"ssb_arfcn\":%d", o->ssb);
            if (o->csi >= 0) jb_add(j, ",\"csi_arfcn\":%d", o->csi);
            if (o->earfcn >= 0) jb_add(j, ",\"earfcn\":%d", o->earfcn);
            jb_add(j, "}");
            head = 0;
        }
        jb_add(j, "]");
        first = 0;
    }
    if (m->ids_present) {
        jb_add(j, "%s\"links\":[", first ? "" : ",");
        int head = 1;
        for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
            if (!(m->ids_present & (UINT64_C(1) << (id - 1)))) continue;
            const struct sd_meas_link *link = &m->links[id];
            jb_add(j, "%s{\"id\":%d,\"object_id\":%d,\"report_id\":%d}",
                   head ? "" : ",", id, link->object_id, link->report_id);
            head = 0;
        }
        jb_add(j, "]");
        first = 0;
    }
    if (m->reports_present) {
        jb_add(j, "%s\"reports\":[", first ? "" : ",");
        int head = 1;
        for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
            if (!(m->reports_present & (UINT64_C(1) << (id - 1)))) continue;
            const struct sd_meas_report *r = &m->reports[id];
            jb_add(j, "%s{\"id\":%d", head ? "" : ",", id);
            head = 0;
            if (r->event[0]) jb_add(j, ",\"event\":\"%s\"", r->event);
            if (r->quantity != SD_Q_NONE)
                jb_add(j, ",\"quantity\":\"%s\"", meas_quantity_name(r->quantity));
            if (r->has_threshold) {
                jb_add(j, ",\"threshold_raw\":%d", r->threshold);
                double db = meas_threshold_db(nr, r->quantity, r->threshold);
                if (db != NA_F) {
                    if (r->quantity == SD_Q_RSRP) jb_f(j, "threshold_dbm", db);
                    else jb_f(j, "threshold_db", db);
                }
            }
            if (r->has_hysteresis) jb_i(j, "hysteresis_db", r->hysteresis);
            if (r->has_ttt) jb_i(j, "ttt_ms", r->ttt_ms);
            if (r->has_offset) jb_i(j, "offset_db", r->offset_db);
            jb_add(j, "}");
        }
        jb_add(j, "]");
    }
    jb_add(j, "}");
}

/* Fingerprint of one MeasConfig: an unchanged configuration re-sent by a later
   reconfiguration (handover, periodic RRC) is not repeated as a new event. */
static uint64_t meas_config_fingerprint(int nr, const struct sd_meas_config *m) {
    uint64_t h = 1469598103934665603ULL ^ (uint64_t)(nr + 1);
    for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
        if (!(m->reports_present & (UINT64_C(1) << (id - 1)))) continue;
        const struct sd_meas_report *r = &m->reports[id];
        uint64_t v = (uint64_t)id * 131 + (uint64_t)(r->quantity + 1);
        for (const char *p = r->event; *p; p++) v = v * 31 + (unsigned char)*p;
        v = v * 31 + (uint64_t)r->threshold + (r->has_threshold ? 199 : 0);
        v = v * 31 + (uint64_t)r->hysteresis + (r->has_hysteresis ? 199 : 0);
        v = v * 31 + (uint64_t)r->ttt_ms + (r->has_ttt ? 199 : 0);
        v = v * 31 + (uint64_t)(r->offset_db + 40) + (r->has_offset ? 199 : 0);
        h ^= v;
        h *= 1099511628211ULL;
    }
    return h;
}

/* Emit one event per report config so the signaling event feed shows what the
   network asked the UE to measure (A1-A6 / B1-B2 thresholds, hysteresis, TTT
   and the A3/A6 offset). */
static void emit_meas_config_events(int nr, const struct sd_meas_config *m) {
    static uint64_t last_fingerprint[DIAG_SIM_STATES][2];
    static int have_fingerprint[DIAG_SIM_STATES][2];
    if (!m->reports_present) return;
    uint64_t fp = meas_config_fingerprint(nr, m);
    if (have_fingerprint[g_cur_sim][nr] && fp == last_fingerprint[g_cur_sim][nr]) return;
    last_fingerprint[g_cur_sim][nr] = fp;
    have_fingerprint[g_cur_sim][nr] = 1;
    const struct serving *s = nr ? &g_nr : &g_lte;
    for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
        if (!(m->reports_present & (UINT64_C(1) << (id - 1)))) continue;
        const struct sd_meas_report *r = &m->reports[id];
        int object_id = 0;
        int meas_id = meas_link_for_report(m, id, &object_id);
        const char *event = r->event;
        const char *short_event = !strncmp(event, "event", 5) ? event + 5 : event;
        struct jb j;
        jb_init(&j, "event");
        jb_add(&j, ",\"rat\":\"%s\",\"event\":\"meas_config\",\"msg\":\"MeasConfig\""
                    ",\"display_msg\":\"MeasConfig %s\"", nr ? "NR" : "LTE",
               short_event[0] ? short_event : "?");
        if (meas_id) jb_i(&j, "meas_id", meas_id);
        jb_i(&j, "report_id", id);
        if (object_id) jb_i(&j, "object_id", object_id);
        if (r->event[0]) jb_add(&j, ",\"meas_event\":\"%s\"", short_event);
        if (r->quantity != SD_Q_NONE)
            jb_add(&j, ",\"quantity\":\"%s\"", meas_quantity_name(r->quantity));
        if (r->has_threshold) {
            jb_i(&j, "threshold_raw", r->threshold);
            double db = meas_threshold_db(nr, r->quantity, r->threshold);
            if (db != NA_F) {
                if (r->quantity == SD_Q_RSRP) jb_f(&j, "threshold_dbm", db);
                else jb_f(&j, "threshold_db", db);
            }
        }
        if (r->has_hysteresis) jb_i(&j, "hysteresis_db", r->hysteresis);
        if (r->has_ttt) jb_i(&j, "ttt_ms", r->ttt_ms);
        if (r->has_offset) jb_i(&j, "offset_db", r->offset_db);
        if (s->pci >= 0) jb_i(&j, "pci", s->pci);
        if (s->arfcn >= 0) jb_i(&j, "arfcn", s->arfcn);
        if (object_id > 0 && object_id <= SD_MEAS_LIMIT &&
            (m->objects_present & (UINT64_C(1) << (object_id - 1)))) {
            const struct sd_meas_object *o = &m->objects[object_id];
            if (o->rat == 2 && o->earfcn >= 0) jb_i(&j, "object_earfcn", o->earfcn);
            else if (o->rat == 1 && o->ssb >= 0) jb_i(&j, "object_arfcn", o->ssb);
        }
        jb_emit(&j);
    }
}

/* The measurement report's own read-out, used to tie a report to the
   MeasConfig that produced it and to the cell a handover went to. */
struct mr_out {
    int meas_id;
    int serving_rsrp;   /* RSRP range index of the PCell; -1 unknown */
    int best_rsrp;      /* highest neighbor RSRP index; -1 none */
    int best_pci;       /* neighbor with the highest RSRP; -1 none */
    int neighbor_count;
};

/* Current MeasConfig applied by the network, kept across messages so a
   measurementReport can be matched to the trigger that defined it. */
static struct sd_meas_config g_meas_cfg_by_sim[DIAG_SIM_STATES][2];
#define g_meas_cfg (g_meas_cfg_by_sim[g_cur_sim])

static void meas_state_apply(int nr, const struct sd_meas_config *src) {
    struct sd_meas_config *dst = &g_meas_cfg[nr];
    for (int id = 1; id <= SD_MEAS_LIMIT; id++) {
        uint64_t bit = UINT64_C(1) << (id - 1);
        if (src->removed_objects & bit) {
            dst->objects_present &= ~bit;
            dst->objects[id] = (struct sd_meas_object){ 0, -1, -1, -1 };
        }
        if (src->removed_reports & bit) {
            dst->reports_present &= ~bit;
            dst->reports[id] = (struct sd_meas_report){ 0 };
        }
        if (src->removed_ids & bit) {
            dst->ids_present &= ~bit;
            dst->links[id] = (struct sd_meas_link){ 0 };
        }
        if (src->objects_present & bit) { dst->objects[id] = src->objects[id]; dst->objects_present |= bit; }
        if (src->ids_present & bit) { dst->links[id] = src->links[id]; dst->ids_present |= bit; }
        if (src->reports_present & bit) { dst->reports[id] = src->reports[id]; dst->reports_present |= bit; }
    }
}

/* The report config a measId is linked to, with its object id; NULL if unset. */
static const struct sd_meas_report *meas_report_for(int nr, int meas_id, int *object_id) {
    const struct sd_meas_config *m = &g_meas_cfg[nr];
    if (meas_id < 1 || meas_id > SD_MEAS_LIMIT ||
        !(m->ids_present & (UINT64_C(1) << (meas_id - 1)))) return NULL;
    int rid = m->links[meas_id].report_id;
    int oid = m->links[meas_id].object_id;
    if (rid < 1 || rid > SD_MEAS_LIMIT || !(m->reports_present & (UINT64_C(1) << (rid - 1)))) return NULL;
    if (object_id) *object_id = oid;
    return &m->reports[rid];
}

/* Emit one event per measurement report that names a best neighbor, linking it
   to the configured trigger (A1-A6 / B1-B2) and the RSRP lead over the serving
   cell. Kept in a small ring so the next cell_change can be attributed. */
static void emit_mr_trigger(int nr, const struct mr_out *mr) {
    long long now = mono_ms();
    for (int i = 0; i < 8; i++) {
        const struct mr_recent *r = &g_mr_recent[i];
        if (!r->t) continue;
        if (r->rat != nr || r->meas != mr->meas_id) continue;
        if (now - r->t > 5000) continue;
        return;   /* identical report already emitted in the last 5 s */
    }
    int object_id = 0;
    const struct sd_meas_report *rp = meas_report_for(nr, mr->meas_id, &object_id);
    const char *event = rp ? rp->event : "";
    const char *short_event = !strncmp(event, "event", 5) ? event + 5 : event;
    const struct serving *s = nr ? &g_nr : &g_lte;
    struct jb j;
    jb_init(&j, "event");
    jb_add(&j, ",\"rat\":\"%s\",\"event\":\"mr_trigger\",\"msg\":\"MeasurementReport\",\"display_msg\":\"MR %d\"",
           nr ? "NR" : "LTE", mr->meas_id);
    jb_i(&j, "meas_id", mr->meas_id);
    if (rp && rp->event[0]) jb_add(&j, ",\"report\":\"%s\"", short_event);
    else {
        /* The trigger could not be named. Say why instead of staying silent:
           the link for this measId was never observed in this collector
           session (the config predates capture start or a restart), or the
           linked report's own type has no name captured. Neither is a failure
           of the report itself. */
        jb_add(&j, ",\"link_basis\":\"%s\"", rp ? "report_type_unnamed" : "config_not_seen");
    }
    if (rp && rp->has_offset) jb_i(&j, "offset_db", rp->offset_db);
    if (rp && rp->has_threshold) {
        jb_i(&j, "threshold_raw", rp->threshold);
        double db = meas_threshold_db(nr, rp->quantity, rp->threshold);
        if (db != NA_F) {
            if (rp->quantity == SD_Q_RSRP) jb_f(&j, "threshold_dbm", db);
            else jb_f(&j, "threshold_db", db);
        }
    }
    if (object_id) jb_i(&j, "object_id", object_id);
    if (mr->best_pci >= 0) jb_i(&j, "best_pci", mr->best_pci);
    if (mr->serving_rsrp >= 0 && mr->best_rsrp >= 0) {
        double sv = meas_threshold_db(nr, SD_Q_RSRP, mr->serving_rsrp);
        double bv = meas_threshold_db(nr, SD_Q_RSRP, mr->best_rsrp);
        if (sv != NA_F && bv != NA_F) jb_f(&j, "best_delta_db", bv - sv);
    }
    if (s->pci >= 0) jb_i(&j, "pci", s->pci);
    if (s->arfcn >= 0) jb_i(&j, "arfcn", s->arfcn);
    jb_emit(&j);
    g_mr_recent[g_mr_head] = (struct mr_recent){ nr, mr->meas_id, mr->best_pci, now };
    g_mr_head = (g_mr_head + 1) & 7;
}

/* Broadcast reselection parameters: emit one event per changed set of
   SIB3/5 (LTE) or SIB2/4/5 (NR) parameters, with the serving cell context. */
static void emit_reselection_event(int nr, const struct sd_sib_info *sib, int pci) {
    static uint64_t last_fingerprint[DIAG_SIM_STATES][2];
    static int have_fingerprint[DIAG_SIM_STATES][2];
    const struct sd_reselection *rs = &sib->resel;
    uint64_t fp = 1469598103934665603ULL ^ (uint64_t)(nr + 1) ^ ((uint64_t)sib->mask << 5);
    fp = fp * 31 + (uint64_t)rs->q_hyst + (rs->has_q_hyst ? 199 : 0);
    fp = fp * 31 + (uint64_t)rs->priority + (rs->has_priority ? 199 : 0);
    fp = fp * 31 + (uint64_t)rs->t_reselect + (rs->has_t_reselect ? 199 : 0);
    fp = fp * 31 + (uint64_t)rs->s_intra_search + (rs->has_s_intra ? 199 : 0);
    fp = fp * 31 + (uint64_t)rs->thresh_serving_low + (rs->has_thresh_serving_low ? 199 : 0);
    fp = fp * 31 + (uint64_t)rs->thresh_x_high + (rs->has_thresh_x_high ? 199 : 0);
    fp = fp * 31 + (uint64_t)rs->thresh_x_low + (rs->has_thresh_x_low ? 199 : 0);
    if (have_fingerprint[g_cur_sim][nr] && fp == last_fingerprint[g_cur_sim][nr]) return;
    last_fingerprint[g_cur_sim][nr] = fp;
    have_fingerprint[g_cur_sim][nr] = 1;
    const struct serving *s = nr ? &g_nr : &g_lte;
    struct jb j;
    jb_init(&j, "event");
    jb_add(&j, ",\"rat\":\"%s\",\"event\":\"reselection\",\"msg\":\"SystemInformation\""
                ",\"display_msg\":\"SIB reselection\"", nr ? "NR" : "LTE");
    jb_i(&j, "sib_mask", (int)sib->mask);
    if (rs->has_q_hyst) jb_i(&j, "q_hyst_db", rs->q_hyst);
    if (rs->has_priority) jb_i(&j, "priority", rs->priority);
    if (rs->has_t_reselect) jb_i(&j, "t_reselect_s", rs->t_reselect);
    if (rs->has_s_intra) jb_i(&j, "s_intra_search_db", rs->s_intra_search);
    if (rs->has_thresh_serving_low) jb_i(&j, "thresh_serving_low_db", rs->thresh_serving_low);
    if (rs->has_thresh_x_high) jb_i(&j, "thresh_x_high_db", rs->thresh_x_high);
    if (rs->has_thresh_x_low) jb_i(&j, "thresh_x_low_db", rs->thresh_x_low);
    if (s->pci >= 0) jb_i(&j, "pci", s->pci);
    if (s->arfcn >= 0) jb_i(&j, "arfcn", s->arfcn);
    jb_emit(&j);
}

static void add_measurement_report(struct jb *j, int nr, int serving_pci, const uint8_t *b, int n,
                                   int lte_pcell_sinr, struct mr_out *mr);

static void emit_rrc_signaling(struct jb *j, int nr, int ch, int pci, const uint8_t *pdu, int len, int can_decode) {
    const char *root = can_decode ? signaling_root(nr, ch) : NULL;
    struct sd_summary summary = {0};
    struct sd_out out = { g_signal_tree, 0, sizeof(g_signal_tree), 0 };
    struct sd_out private_out = { g_signal_tree_private, 0, sizeof(g_signal_tree_private), 0 };
    int incomplete = !root || sd_decode(nr ? "NR" : "LTE", root, pdu, len, 0, 0, &out, 0, &summary);
    if (root && strstr(out.b, "已隐藏")) {
        sd_decode(nr ? "NR" : "LTE", root, pdu, len, 0, 1, &private_out, 0, NULL);
    }
    if (root && ch == CH_UL_DCCH && summary.message && !strcmp(summary.message, "measurementReport")) {
        struct mr_out mr = { .meas_id = 0, .serving_rsrp = -1, .best_rsrp = -1, .best_pci = -1 };
        add_measurement_report(j, nr, pci, pdu, len,
            incomplete ? -1 : summary.lte_pcell_sinr_plus_one - 1, &mr);
        if (!incomplete && mr.meas_id > 0) emit_mr_trigger(nr, &mr);
    }
    if (out.trunc) {
        out.trunc = 0;
        sd_put(&out, "\n<内容过长，已截断>\n");
    }
    if (!incomplete && !nr && summary.lte_tdd_assignment_plus_one && summary.lte_tdd_special_plus_one) {
        jb_add(j, ",\"lte_tdd_config\":{\"assignment\":%d,\"special\":%d}",
               summary.lte_tdd_assignment_plus_one - 1, summary.lte_tdd_special_plus_one - 1);
    }
    if (!incomplete && summary.sib1_present) {
        static const char *const fields[SD_SIB1_FIELDS] = {
            "q_rx_lev_min_dbm", "offset_to_pointa", "ul_pointa", "prach_cfg_index",
            "dl_bwp_riv", "prach_root", "grid_offset", "grid_rbs", "grid_scs_khz",
            "ssb_period_ms", "ssb_power_dbm", "tdd_scs_khz", "ul_bwp_riv", "dl_cp_type", "ul_cp_type"
        };
        jb_add(j, ",\"sib1_config\":{");
        int first = 1;
        for (int i = 0; i < SD_SIB1_FIELDS; i++) {
            if (!(summary.sib1_present & (1u << i))) continue;
            if (i >= SD_GRID_OFFSET && i <= SD_GRID_SCS && summary.sib1_dl_grids != 1) continue;
            int value = summary.sib1[i];
            if (i == SD_Q_RX_LEV_MIN) value *= 2; /* TS 38.331 Q-RxLevMin */
            jb_add(j, "%s\"%s\":%d", first ? "" : ",", fields[i], value);
            first = 0;
        }
        for (int i = 0; i < 2; i++) {
            const struct sd_tdd_pattern *pattern = &summary.tdd[i];
            if (!pattern->period_us) continue;
            jb_add(j, "%s\"tdd_pattern%d\":{\"period_us\":%d,\"dl_slots\":%d,\"dl_symbols\":%d,"
                   "\"ul_slots\":%d,\"ul_symbols\":%d}", first ? "" : ",", i + 1, pattern->period_us,
                   pattern->dl_slots, pattern->dl_symbols, pattern->ul_slots, pattern->ul_symbols);
            first = 0;
        }
        jb_add(j, "}");
    }
    /* Broadcast reselection parameters from SIB3/SIB5 (LTE) or SIB2/4/5 (NR). */
    if (!incomplete && summary.sib.mask) {
        const struct sd_reselection *rs = &summary.sib.resel;
        if (rs->has_q_hyst || rs->has_priority || rs->has_t_reselect || rs->has_s_intra ||
            rs->has_thresh_serving_low || rs->has_thresh_x_high || rs->has_thresh_x_low) {
            jb_add(j, ",\"reselection_config\":{\"sib_mask\":%d", (int)summary.sib.mask);
            if (rs->has_q_hyst) jb_i(j, "q_hyst_db", rs->q_hyst);
            if (rs->has_priority) jb_i(j, "priority", rs->priority);
            if (rs->has_t_reselect) jb_i(j, "t_reselect_s", rs->t_reselect);
            if (rs->has_s_intra) jb_i(j, "s_intra_search_db", rs->s_intra_search);
            if (rs->has_thresh_serving_low) jb_i(j, "thresh_serving_low_db", rs->thresh_serving_low);
            if (rs->has_thresh_x_high) jb_i(j, "thresh_x_high_db", rs->thresh_x_high);
            if (rs->has_thresh_x_low) jb_i(j, "thresh_x_low_db", rs->thresh_x_low);
            jb_add(j, "}");
            emit_reselection_event(nr, &summary.sib, pci);
        }
    }
    if (!incomplete && summary.access_present) {
        static const char *const fields[SD_ACCESS_FIELDS] = {
            "p_max_dbm", "q_rx_lev_min_dbm", "prach_cfg_index", "prach_root",
            "preamble_target_dbm", "preamble_ramp_db", "preamble_max_tx", "rar_window_sf", "preamble_count", "ul_cp_type"
        };
        jb_add(j, ",\"access_config\":{");
        const char *sep = "";
        for (int i = 0; i < SD_ACCESS_FIELDS; i++) {
            if (!(summary.access_present & (1u << i))) continue;
            jb_add(j, "%s\"%s\":%d", sep, fields[i], summary.access[i]);
            sep = ",";
        }
        jb_add(j, "}");
    }
    if (!incomplete && nr && (summary.nr_frequency_present & ((1u << SD_NR_PCI) | (1u << SD_NR_SSB))) ==
        ((1u << SD_NR_PCI) | (1u << SD_NR_SSB)) &&
        (summary.nr_frequency_present & ((1u << SD_NR_DL_A) | (1u << SD_NR_UL_A)))) {
        jb_add(j, ",\"frequency_config\":{\"pci\":%d,\"arfcn\":%d",
               summary.nr_frequency[SD_NR_PCI], summary.nr_frequency[SD_NR_SSB]);
        if (summary.nr_frequency_present & (1u << SD_NR_DL_A))
            jb_add(j, ",\"dl_pointa\":%d", summary.nr_frequency[SD_NR_DL_A]);
        if (summary.nr_frequency_present & (1u << SD_NR_UL_A))
            jb_add(j, ",\"ul_pointa\":%d", summary.nr_frequency[SD_NR_UL_A]);
        jb_add(j, "}");
    }
    /* A length-delimited unknown extension after a complete MeasConfig does not erase it. */
    if (summary.meas_complete) {
        add_meas_config(j, nr, &summary.meas);
        meas_state_apply(nr, &summary.meas);
        emit_meas_config_events(nr, &summary.meas);
    }
    if (summary.plmn_count && !summary.plmn_invalid) {
        jb_add(j, ",\"broadcast_plmns\":[");
        for (int i = 0; i < summary.plmn_count; i++) {
            jb_add(j, "%s\"%03d%0*d\"", i ? "," : "", summary.plmns[i].mcc,
                   summary.plmns[i].mnc_digits, summary.plmns[i].mnc);
        }
        jb_add(j, "]");
    }
    if (summary.selected_plmn) jb_i(j, "selected_plmn_index", summary.selected_plmn);
    if (!incomplete) {
        if (summary.lte_pcell_sinr_plus_one)
            jb_i(j, "pcell_sinr_index", summary.lte_pcell_sinr_plus_one - 1);
        if (summary.suspended) jb_add(j, ",\"rrc_suspended\":true");
    }
    /* Presence of a sync/mobility IE is a handover command. A Complete does not set this. */
    if (summary.mobility_flags & 1) jb_add(j, ",\"reconfiguration_with_sync\":true");
    if (summary.mobility_flags & 2) jb_add(j, ",\"mobility_control_info\":true");
    if (summary.mobility_flags) jb_add(j, ",\"mobility_command\":true");
    if (summary.target_pci_plus_one) jb_i(j, "target_pci", summary.target_pci_plus_one - 1);
    if (summary.reest_handover_failure) jb_add(j, ",\"reestablishment_cause\":\"handoverFailure\"");
    emit_signaling(j, &out, &private_out, incomplete, summary.message, summary.nas, pdu, len);
}

enum { RRC_SEGMENT_LAST = 7 };
struct signal_segments {
    uint8_t bytes[65536];
    int len, next, ch, pci, rbid;
    long arfcn;
    int64_t updated;
};
static struct signal_segments g_signal_segments_by_sim[DIAG_SIM_STATES][2][2];
#define g_signal_segments (g_signal_segments_by_sim[g_cur_sim])

static int join_signal_segments(int nr, int seg, int ch, int pci, long arfcn, int rbid,
                                const uint8_t **packet, int *len) {
    if (!seg) return 1;
    if (seg < 1 || seg > RRC_SEGMENT_LAST || ch == CH_UNK) return -1;
    int ul = ch == CH_UL_CCCH || ch == CH_UL_CCCH1 || ch == CH_UL_DCCH || ch == CH_RECONF_COMPLETE;
    struct signal_segments *s = &g_signal_segments[nr][ul];
    int64_t now = mono_ms();
    if (seg == 1) {
        s->len = 0;
        s->next = 1;
        s->ch = ch; s->pci = pci; s->arfcn = arfcn; s->rbid = rbid;
    } else if (!s->next || s->ch != ch || s->pci != pci || s->arfcn != arfcn || s->rbid != rbid ||
               now - s->updated > 3000 || (seg != RRC_SEGMENT_LAST && seg != s->next)) {
        s->next = 0;
        return -1;
    }
    if (*len <= 0 || *len > (int)sizeof(s->bytes) - s->len) {
        s->next = 0;
        return -1;
    }
    memcpy(s->bytes + s->len, *packet, (size_t)*len);
    s->len += *len;
    s->updated = now;
    if (seg < RRC_SEGMENT_LAST) {
        s->next = seg + 1;
        return 0;
    }
    s->next = 0;
    *packet = s->bytes;
    *len = s->len;
    return 1;
}

static void ims_rrc_hook(int nr, const char *msg);  /* 1.9: EPS fallback detection (IMS section) */
/* 2.1: establishmentCause of the last RRC setup request (MO/MT hint for calls without SIP) */
static const char *k_nr_cause[16] = { "emergency", "highPriorityAccess", "mt-Access", "mo-Signalling", "mo-Data", "mo-VoiceCall",
    "mo-VideoCall", "mo-SMS", "mps-PriorityAccess", "mcs-PriorityAccess", "spare6", "spare5", "spare4", "spare3", "spare2", "spare1" };
static const char *k_lte_cause[8] = { "emergency", "highPriorityAccess", "mt-Access", "mo-Signalling", "mo-Data",
    "delayTolerantAccess", "mo-VoiceCall", "spare1" };
static char g_setup_cause[24]; static int64_t g_setup_cause_t;
static void rrc_events(const char *rat, const char *msg) {
    const char *ev = NULL;
    if (!strcmp(msg, "rrcReconfiguration") || !strcmp(msg, "rrcConnectionReconfiguration")) ev = "rrc_reconfig";
    else if (!strcmp(msg, "RRCReconfiguration")) ev = "scg_config";  /* NR container inside LTE (EN-DC) */
    else if (!strcmp(msg, "rrcSetup") || !strcmp(msg, "rrcConnectionSetup")) {
        ev = "rrc_setup";
        /* A setup message starts a fresh connection whose MeasConfig is empty
           (38.331/36.331): drop whatever the previous connection left, so a
           later report can never be named with a stale trigger. rrcResume and
           reestablishment restore the previous configuration, so only the
           setup branch resets the state. The short MR dedup ring refers to the
           old connection as well and goes with it. */
        memset(&g_meas_cfg_by_sim[g_cur_sim][!strcmp(rat, "NR")], 0, sizeof(struct sd_meas_config));
        memset(g_mr_recent, 0, sizeof(g_mr_recent));
        g_mr_head = 0;
    }
    else if (!strcmp(msg, "rrcRelease") || !strcmp(msg, "rrcConnectionRelease")) ev = "rrc_release";
    else if (!strcmp(msg, "rrcReestablishmentRequest") || !strcmp(msg, "rrcConnectionReestablishmentRequest")) ev = "rrc_reestablish";
    else if (!strcmp(msg, "mobilityFromEUTRACommand") || !strcmp(msg, "mobilityFromNRCommand")) ev = "inter_rat_mobility";
    else if (!strcmp(msg, "scgFailureInformation") || !strcmp(msg, "scgFailureInformationEUTRA")) ev = "scg_failure";
    else if (!strcmp(msg, "rrcReject") || !strcmp(msg, "rrcConnectionReject")) ev = "rrc_reject";
    if (!ev) return;
    struct jb j; jb_init(&j, "event");
    jb_add(&j, ",\"rat\":\"%s\",\"event\":\"%s\",\"msg\":\"%s\"", rat, ev, msg);
    jb_emit(&j);
}

/* Encode an MSB-first bit range without changing its bit order. */
static int bits_hex(char *out, int cap, const uint8_t *buf, int len, int start, int width) {
    static const char hex[] = "0123456789abcdef";
    int digits = (width + 3) / 4;
    if (!out || cap <= digits || width <= 0) return 0;
    for (int i = 0; i < digits; i++) {
        int remaining = width - i * 4;
        int take = remaining >= 4 ? 4 : remaining;
        int value = msbbits(buf, len, start + i * 4, take);
        if (value < 0) return 0;
        if (take < 4) value <<= 4 - take;
        out[i] = hex[value & 0xF];
    }
    out[digits] = 0;
    return 1;
}

static int bits_imsi_digits(char *out, int cap, const uint8_t *buf, int len, int start, int width) {
    int digits = width / 4;
    if (!out || cap <= digits || width % 4 != 0 || width <= 0) return 0;
    for (int i = 0; i < digits; i++) {
        int digit = msbbits(buf, len, start + i * 4, 4);
        if (digit < 0 || digit > 9) return 0;
        out[i] = (char)('0' + digit);
    }
    out[digits] = 0;
    return 1;
}

/* Decode the base PCCH Paging list (TS 36.331 / 38.331, unaligned PER).
   Identity values stay in the in-memory record for the opt-in detail view;
   Kotlin diagnostic exports remove ue_identity_value before writing. */
static void add_paging_details(struct jb *j, int nr, const uint8_t *b, int n) {
    int bit = nr ? 2 : 1; /* c1; NR also encodes the paging/spare1 choice */
    int option_bits = nr ? 3 : 4;
    int options = msbbits(b, n, bit, option_bits);
    if (options < 0) return;
    bit += option_bits;

    int count = 0;
    if (options & (1 << (option_bits - 1))) {
        int count_bits = nr ? 5 : 4;
        int encoded_count = msbbits(b, n, bit, count_bits);
        if (encoded_count < 0) return;
        count = encoded_count + 1;
        bit += count_bits;
    }

    int identities[32], access[32], identity_start[32], identity_width[32];
    for (int i = 0; i < count; i++) {
        if (msbbits(b, n, bit++, 1) != 0) return; /* PagingRecord extension */
        int non3gpp = nr ? msbbits(b, n, bit++, 1) : 0;
        if (msbbits(b, n, bit++, 1) != 0) return; /* PagingUE-Identity extension */
        int identity = msbbits(b, n, bit++, 1);
        if (identity < 0) return;
        int identity_bits = nr ? (identity ? 40 : 48) : 40;
        if (!nr && identity) {
            int digits = msbbits(b, n, bit, 4);
            if (digits < 0) return;
            bit += 4;
            identity_bits = (digits + 6) * 4;
        }
        if (identity_bits > n * 8 - bit) return;
        identity_start[i] = bit;
        identity_width[i] = identity_bits;
        bit += identity_bits;
        access[i] = nr ? non3gpp : msbbits(b, n, bit++, 1);
        if (access[i] < 0) return;
        identities[i] = identity;
    }

    jb_add(j, ",\"paging_records\":[");
    for (int i = 0; i < count; i++) {
        const char *identity = nr ? (identities[i] ? "fullI-RNTI" : "ng-5G-S-TMSI")
                                  : (identities[i] ? "imsi" : "s-TMSI");
        jb_add(j, "%s{\"ue_identity_type\":\"%s\"", i ? "," : "", identity);
        char identity_value[32];
        int decoded = !nr && identities[i]
            ? bits_imsi_digits(identity_value, sizeof(identity_value), b, n, identity_start[i], identity_width[i])
            : bits_hex(identity_value, sizeof(identity_value), b, n, identity_start[i], identity_width[i]);
        if (decoded) jb_add(j, ",\"ue_identity_value\":\"%s\"", identity_value);
        if (nr && access[i]) jb_add(j, ",\"accessType\":\"non3GPP\"");
        if (!nr) jb_add(j, ",\"cn-Domain\":\"%s\"", access[i] ? "cs" : "ps");
        jb_add(j, "}");
    }
    jb_add(j, "]");
    if (!nr && (options & 4)) jb_add(j, ",\"systemInfoModification\":true");
    if (!nr && (options & 2)) jb_add(j, ",\"etws-Indication\":true");
    if (options & 1) jb_add(j, ",\"paging_extensions\":true");
}

/* Bounded UPER reader for RRC measurement reports (TS 38.331 / 36.331). */
struct per_reader { const uint8_t *buf; int len, bit, error, limit; };
static int per_get(struct per_reader *r, int width) {
    if (r->error || width > r->limit - r->bit) { r->error = 1; return 0; }
    int value = msbbits(r->buf, r->len, r->bit, width);
    if (value < 0) { r->error = 1; return 0; }
    r->bit += width;
    return value;
}
static int per_skip(struct per_reader *r, int width) {
    if (r->error || width < 0 || width > r->limit - r->bit) { r->error = 1; return 0; }
    r->bit += width;
    return 1;
}
/* Small extension indexes and unfragmented length determinants. */
static int per_small(struct per_reader *r) {
    if (per_get(r, 1)) { r->error = 1; return 0; }
    return per_get(r, 6);
}
static int per_octets(struct per_reader *r) {
    int first = per_get(r, 8);
    if (first < 128) return first;
    if (first < 192) return ((first & 63) << 8) | per_get(r, 8);
    r->error = 1;
    return 0;
}
static void per_extensions(struct per_reader *r) {
    int count = 1 + per_small(r), present[64];
    for (int i = 0; i < count; i++) present[i] = per_get(r, 1);
    for (int i = 0; i < count && !r->error; i++) {
        if (present[i]) per_skip(r, 8 * per_octets(r));
    }
}
struct report_quantity { int rp, rq, snr; };
enum { REPORT_BEAM_OUTPUT_LIMIT = 12 };
struct report_beam { int index, has_values; struct report_quantity values; };
struct report_cell {
    int pci, serving_index, best;
    struct report_quantity ssb, csi;
    int beam_count[2];
    int best_beam_sinr[2];
    struct report_beam beams[2][REPORT_BEAM_OUTPUT_LIMIT];
};
static const struct report_quantity report_empty = { -1, -1, -1 };
static struct report_quantity per_quantities(struct per_reader *r, int eutra) {
    int flags = per_get(r, 3);
    struct report_quantity q = report_empty;
    if (flags & 4) q.rp = per_get(r, 7);
    if (flags & 2) q.rq = per_get(r, eutra ? 6 : 7);
    if (flags & 1) q.snr = per_get(r, 7);
    if (eutra && (q.rp > 97 || q.rq > 34)) r->error = 1;
    return q;
}
static struct report_cell per_nr_cell(struct per_reader *r) {
    struct report_cell c = {
        .pci = -1, .serving_index = -1, .ssb = report_empty, .csi = report_empty,
        .best_beam_sinr = { -1, -1 },
    };
    int extension = per_get(r, 1), has_pci = per_get(r, 1);
    if (has_pci) c.pci = per_get(r, 10);
    if (c.pci > 1007) r->error = 1;
    int has_indexes = per_get(r, 1), cell_flags = per_get(r, 2);
    if (cell_flags & 2) c.ssb = per_quantities(r, 0);
    if (cell_flags & 1) c.csi = per_quantities(r, 0);
    if (has_indexes) {
        int flags = per_get(r, 2);
        for (int list = 0; list < 2; list++) {
            if (!(flags & (2 >> list))) continue;
            int count = 1 + per_get(r, 6);
            for (int i = 0; i < count && !r->error; i++) {
                struct report_beam beam = { .has_values = per_get(r, 1) };
                beam.index = per_get(r, list == 0 ? 6 : 7);
                if (list == 1 && beam.index >= 96) r->error = 1;
                if (beam.has_values) beam.values = per_quantities(r, 0);
                if (!r->error) {
                    if (beam.has_values && beam.values.snr > c.best_beam_sinr[list])
                        c.best_beam_sinr[list] = beam.values.snr;
                    if (i < REPORT_BEAM_OUTPUT_LIMIT) c.beams[list][i] = beam;
                    c.beam_count[list]++;
                }
            }
        }
    }
    if (extension) per_extensions(r);
    return c;
}

enum lte_meas_extension { LTE_NEIGHBOR_SINR, LTE_MEAS_ID };
static void per_lte_meas_extensions(struct per_reader *r, enum lte_meas_extension field, int *value) {
    int count = 1 + per_small(r), present[64];
    for (int i = 0; i < count; i++) present[i] = per_get(r, 1);
    for (int i = 0; i < count && !r->error; i++) {
        if (!present[i]) continue;
        int length = per_octets(r);
        if (r->error || length * 8 > r->limit - r->bit) { r->error = 1; return; }
        if (i == 2) {
            /* Both fields are first in extension group 2 of their respective sequences. */
            struct per_reader group = *r;
            group.limit = group.bit + 8 * length;
            int present = per_get(&group, 1);
            per_skip(&group, field == LTE_NEIGHBOR_SINR ? 1 : 2);
            if (present) *value = field == LTE_NEIGHBOR_SINR ? per_get(&group, 7) : 33 + per_get(&group, 5);
            if (group.error) { r->error = 1; return; }
        }
        per_skip(r, 8 * length);
    }
}

/* TS 36.331 PLMN-Identity and MeasResultEUTRA.cgi-Info. Only consume the bits here. */
static void per_skip_lte_plmn(struct per_reader *r) {
    if (per_get(r, 1)) per_skip(r, 12); /* MCC: three constrained decimal digits */
    int mnc_digits = 2 + per_get(r, 1);
    per_skip(r, 4 * mnc_digits);
}

static struct report_cell per_eutra_cell(struct per_reader *r, int in_nr) {
    struct report_cell c = { .serving_index = -1, .ssb = report_empty, .csi = report_empty };
    int extension = in_nr ? per_get(r, 1) : 0;
    int has_cgi = per_get(r, 1);
    /* TS 38.331 uses the 10-bit PhysCellId here, reserving 504..1007 for E-UTRA.
       TS 36.331 uses the 9-bit LTE PhysCellId. */
    c.pci = per_get(r, in_nr ? 10 : 9);
    if (c.pci > 503) r->error = 1;
    if (in_nr) {
        c.ssb = per_quantities(r, 1);
        if (has_cgi) r->error = 1; /* TS 38.331 has a different CGI extension structure. */
    } else {
        if (has_cgi) {
            int has_plmn_list = per_get(r, 1);
            per_skip_lte_plmn(r);
            per_skip(r, 28 + 16); /* CellIdentity and TAC */
            if (has_plmn_list) {
                int count = 1 + per_get(r, 3);
                if (count > 5) r->error = 1;
                for (int i = 0; i < count && !r->error; i++) per_skip_lte_plmn(r);
            }
        }
        int quantity_extension = per_get(r, 1), flags = per_get(r, 2);
        if (flags & 2) c.ssb.rp = per_get(r, 7);
        if (flags & 1) c.ssb.rq = per_get(r, 6);
        if (c.ssb.rp > 97 || c.ssb.rq > 34) r->error = 1;
        if (quantity_extension) per_lte_meas_extensions(r, LTE_NEIGHBOR_SINR, &c.ssb.snr);
    }
    if (extension) per_extensions(r);
    return c;
}

static void add_report_quantities(struct jb *j, struct report_quantity q) {
    int leading = 0;
    if (q.rp >= 0) { jb_add(j, "\"rsrp_index\":%d", q.rp); leading = 1; }
    if (q.rq >= 0) { jb_add(j, "%s\"rsrq_index\":%d", leading ? "," : "", q.rq); leading = 1; }
    if (q.snr >= 0) jb_add(j, "%s\"sinr_index\":%d", leading ? "," : "", q.snr);
}
static void add_report_beams(struct jb *j, const struct report_cell *cell, int *budget, int *limited) {
    if (!cell->beam_count[0] && !cell->beam_count[1]) return;
    static const char *lists[] = {"resultsSSB-Indexes", "resultsCSI-RS-Indexes"};
    static const char *indexes[] = {"ssb-Index", "csi-RS-Index"};
    static const char *results[] = {"ssb-Results", "csi-RS-Results"};
    int started = 0;
    for (int kind = 0; kind < 2; kind++) {
        int count = cell->beam_count[kind];
        int shown = count < *budget ? count : *budget;
        if (shown < count) *limited = 1;
        if (!shown) continue;
        jb_add(j, "%s\"%s\":[", started ? "," : ",\"rsIndexResults\":{", lists[kind]);
        started = 1;
        for (int i = 0; i < shown; i++) {
            const struct report_beam *beam = &cell->beams[kind][i];
            jb_add(j, "%s{\"%s\":%d", i ? "," : "", indexes[kind], beam->index);
            if (beam->has_values) {
                jb_add(j, ",\"%s\":{", results[kind]);
                add_report_quantities(j, beam->values);
                jb_add(j, "}");
            }
            jb_add(j, "}");
        }
        jb_add(j, "]");
        *budget -= shown;
    }
    if (started) jb_add(j, "}");
}
static void add_report_cell(struct jb *j, const struct report_cell *cell, int nr, int serving,
                            int *beam_budget, int *limited) {
    jb_add(j, "{\"rat\":\"%s\"", nr ? "NR" : "LTE");
    if (cell->serving_index >= 0) jb_add(j, ",\"servCellId\":%d", cell->serving_index);
    if (cell->pci >= 0) jb_add(j, ",\"physCellId\":%d", cell->pci);
    if (cell->best) jb_add(j, ",\"bestNeighbour\":true");
    if (nr) {
        int has_ssb = cell->ssb.rp >= 0 || cell->ssb.rq >= 0 || cell->ssb.snr >= 0;
        int has_csi = cell->csi.rp >= 0 || cell->csi.rq >= 0 || cell->csi.snr >= 0;
        jb_add(j, ",\"cellResults\":{");
        if (has_ssb) {
            jb_add(j, "\"resultsSSB-Cell\":{");
            add_report_quantities(j, cell->ssb);
            jb_add(j, "}");
        }
        if (has_csi) {
            jb_add(j, "%s\"resultsCSI-RS-Cell\":{", has_ssb ? "," : "");
            add_report_quantities(j, cell->csi);
            jb_add(j, "}");
        }
    } else {
        jb_add(j, ",\"measResult\":{");
        add_report_quantities(j, cell->ssb);
    }
    jb_add(j, "}");
    if (nr) {
        if (!serving) {
            // Keep a neighbor's beam SINR available even when the detail view caps the beam list.
            if (cell->ssb.snr < 0 && cell->best_beam_sinr[0] >= 0)
                jb_add(j, ",\"ssb_beam_sinr_index\":%d", cell->best_beam_sinr[0]);
            if (cell->csi.snr < 0 && cell->best_beam_sinr[1] >= 0)
                jb_add(j, ",\"csi_beam_sinr_index\":%d", cell->best_beam_sinr[1]);
        }
        add_report_beams(j, cell, beam_budget, limited);
    }
    jb_add(j, "}");
}

static void add_measurement_report(struct jb *j, int nr, int serving_pci, const uint8_t *b, int n,
                                   int lte_pcell_sinr, struct mr_out *mr) {
    struct per_reader r = { b, n, 5, 0, 8 * n }; /* UL-DCCH c1 and message choice */
    int critical = per_get(&r, nr ? 1 : 4); /* LTE criticalExtensions (1) and c1 choice (3). */
    if (r.error || critical) {
        jb_add(j, ",\"mr_status\":\"%s\",\"mr_bit\":%d", r.error ? "truncated" : "critical_extension", r.bit);
        return;
    }
    per_skip(&r, nr ? 2 : 1); /* optional IEs following measResults */
    int extension = per_get(&r, 1), has_neighbors = per_get(&r, 1);
    int meas_id = 1 + per_get(&r, nr ? 6 : 5);

    struct report_cell serving[32], best[32], neighbors[8];
    int nr_neighbors = nr, serving_count = 1, neighbor_count = 0, best_count = 0, partial = extension;
    if (nr) {
        serving_count = 1 + per_get(&r, 5);
        for (int i = 0; i < serving_count && !r.error; i++) {
            int ext = per_get(&r, 1), has_best = per_get(&r, 1), index = per_get(&r, 5);
            serving[i] = per_nr_cell(&r);
            serving[i].serving_index = index;
            if (has_best) {
                best[best_count] = per_nr_cell(&r);
                best[best_count].serving_index = index;
                best[best_count++].best = 1;
            }
            if (ext) per_extensions(&r);
        }
    } else {
        serving[0] = (struct report_cell){ .pci = serving_pci, .serving_index = -1, .ssb = report_empty, .csi = report_empty };
        serving[0].ssb.rp = per_get(&r, 7);
        serving[0].ssb.rq = per_get(&r, 6);
        serving[0].ssb.snr = lte_pcell_sinr;
        if (serving[0].ssb.rp > 97 || serving[0].ssb.rq > 34) r.error = 1;
    }
    if (r.error) {
        jb_add(j, ",\"mr_status\":\"serving_decode_failed\",\"mr_bit\":%d", r.bit);
        return;
    }

    int can_read_extensions = 1;
    if (has_neighbors) {
        int supported = 0;
        if (!per_get(&r, 1)) {
            /* NR has one root alternative; LTE E-UTRA is the first of four. */
            supported = nr || per_get(&r, 2) == 0;
        } else if (nr && per_small(&r) == 0 && !r.error) {
            int length = per_octets(&r);
            int end = r.bit + 8 * length;
            if (end > r.limit || !length) r.error = 1;
            else r.limit = end;
            nr_neighbors = 0;
            supported = 1;
        }
        if (supported && !r.error) {
            int count = 1 + per_get(&r, 3);
            for (int i = 0; i < count && !r.error; i++) {
                neighbors[i] = nr_neighbors ? per_nr_cell(&r) : per_eutra_cell(&r, nr);
                if (!r.error) neighbor_count++;
            }
        } else { partial = 1; can_read_extensions = 0; }
    }
    if (!nr && extension && !r.error && can_read_extensions) {
        per_lte_meas_extensions(&r, LTE_MEAS_ID, &meas_id);
    }
    if (mr) {
        mr->meas_id = meas_id;
        mr->serving_rsrp = serving_count > 0 ? serving[0].ssb.rp : -1;
        int br = -1, bp = -1;
        for (int i = 0; i < neighbor_count; i++) {
            if (neighbors[i].ssb.rp > br) { br = neighbors[i].ssb.rp; bp = neighbors[i].pci; }
        }
        mr->best_rsrp = br;
        mr->best_pci = bp;
        mr->neighbor_count = neighbor_count;
    }
    jb_add(j, ",\"measResults\":{\"measId\":%d,\"%s\":[", meas_id,
           nr ? "measResultServingMOList" : "measResultPCell");
    /* Bound the diagnostic JSON independently of the protocol's cell limits. */
    int displayed_serving = serving_count > 8 ? 8 : serving_count;
    int beam_budget = REPORT_BEAM_OUTPUT_LIMIT, limited = 0;
    for (int i = 0; i < displayed_serving; i++) {
        if (i) jb_add(j, ",");
        add_report_cell(j, &serving[i], nr, 1, &beam_budget, &limited);
    }
    jb_add(j, "]");
    if (neighbor_count) {
        jb_add(j, ",\"%s\":[", nr_neighbors ? "measResultListNR" : "measResultListEUTRA");
        for (int i = 0; i < neighbor_count; i++) {
            if (i) jb_add(j, ",");
            add_report_cell(j, &neighbors[i], nr_neighbors, 0, &beam_budget, &limited);
        }
        jb_add(j, "]");
    }
    if (best_count) {
        int selected = 0;
        for (int i = 0; i < best_count; i++) {
            if (best[i].serving_index == 0) { selected = i; break; }
        }
        jb_add(j, ",\"measResultBestNeighCell\":");
        add_report_cell(j, &best[selected], 1, 0, &beam_budget, &limited);
    }
    if (displayed_serving != serving_count || best_count > 1) limited = 1;
    if (r.error || partial || limited) jb_add(j, ",\"partial\":true");
    jb_add(j, "}");
    jb_add(j, ",\"mr_status\":\"%s\",\"mr_bit\":%d",
           r.error ? "neighbor_decode_failed" : partial ? "unsupported_extension" :
           limited ? "display_limit" : "decoded", r.bit);
}

/* Bounded sample of the measurement payload only, used by the local diagnostic export. */
static void emit_mr_sample(const char *rat, uint32_t version, uint32_t release, int seg,
                           const uint8_t *b, int n) {
    char hex[513];
    static const char digits[] = "0123456789abcdef";
    int count = n < 256 ? n : 256;
    for (int i = 0; i < count; i++) {
        hex[i * 2] = digits[b[i] >> 4];
        hex[i * 2 + 1] = digits[b[i] & 15];
    }
    hex[count * 2] = 0;
    struct jb sample; jb_init(&sample, "mr_sample");
    jb_add(&sample, ",\"rat\":\"%s\",\"ver\":%u,\"release\":%u,\"seg\":%d,\"len\":%d,\"uper_hex\":\"%s\"",
           rat, version, release, seg, n, hex);
    jb_emit(&sample);
}

static void add_nr_mib(struct jb *j, const uint8_t *b, int n) {
    struct per_reader r = { b, n, 0, 0, 8 * n };
    if (per_get(&r, 1)) return; /* BCCH-BCH messageClassExtension */
    int sfn = per_get(&r, 6), scs = per_get(&r, 1), offset = per_get(&r, 4);
    int dmrs = per_get(&r, 1), coreset = per_get(&r, 4), search = per_get(&r, 4);
    int barred = per_get(&r, 1), reselection = per_get(&r, 1);
    per_skip(&r, 1); /* spare */
    if (r.error) return;
    jb_add(j, ",\"mib\":{\"sfn_msb6\":%d,\"scs_common\":\"%s\",\"ssb_subcarrier_offset\":%d,\"dmrs_type_a\":%d,"
              "\"control_resource_set_zero\":%d,\"search_space_zero\":%d,\"cell_barred\":\"%s\",\"intra_freq_reselection\":\"%s\"}",
           sfn, scs ? "30 / 120 kHz" : "15 / 60 kHz", offset, dmrs + 2, coreset, search,
           barred ? "notBarred" : "barred", reselection ? "notAllowed" : "allowed");
}

static void add_nas_detail(struct jb *j, int nr, int pd, const uint8_t *p, int n);

static void add_nas_container(struct jb *j, int nr, struct per_reader *r) {
    int n = per_octets(r);
    if (r->error || n <= 0 || n > (r->limit - r->bit) / 8) return;
    jb_add(j, ",\"dedicatedNAS\":{\"len\":%d", n);
    uint8_t nas[512];
    int available = n < (int)sizeof(nas) ? n : (int)sizeof(nas);
    for (int i = 0; i < available; i++) nas[i] = per_get(r, 8);
    int pd = nr ? nas[0] : nas[0] & 15;
    int mm = pd == (nr ? 0x7e : 7);
    int sm = pd == (nr ? 0x2e : 2);
    int security = mm ? (nr && available >= 2 ? nas[1] & 15 : !nr ? nas[0] >> 4 : -1) : 0;
    if (mm || sm) jb_add(j, ",\"protocol\":\"%s\"", nr ? (mm ? "5GMM" : "5GSM") : (mm ? "EMM" : "ESM"));
    if (mm && security > 0) jb_add(j, ",\"nas_security_header\":%d", security);
    int offset = mm ? (nr ? 2 : 1) : (nr ? 3 : 2);
    if ((mm || sm) && security == 0 && offset < available) {
        jb_add(j, ",\"nas_message_type\":\"%s 0x%02X\"",
               nr ? (mm ? "5GMM" : "5GSM") : (mm ? "EMM" : "ESM"), nas[offset]);
        add_nas_detail(j, nr, pd, nas, available);
    }
    jb_add(j, "}");
}

static void add_rrc_nas_transfer(struct jb *j, int nr, int ch, const char *message, const uint8_t *b, int n) {
    int downlink = ch == CH_DL_DCCH;
    if (!downlink && ch != CH_UL_DCCH) return;
    if (strcmp(message, downlink ? "dlInformationTransfer" : "ulInformationTransfer")) return;
    struct per_reader r = { b, n, 5, 0, 8 * n };
    int tx = downlink ? per_get(&r, 2) : -1;
    int future = per_get(&r, 1);
    if (r.error) return;
    if (tx >= 0) jb_add(j, ",\"rrc_transaction_id\":%d", tx);
    if (future) {
        jb_add(j, ",\"criticalExtensions\":\"future\"");
        return;
    }
    if (nr) {
        int flags = per_get(&r, 3);
        if (r.error) return;
        jb_add(j, ",\"criticalExtensions\":\"%s\"", message);
        if (flags & 4) add_nas_container(j, 1, &r);
    } else {
        int version = per_get(&r, 2);
        if (r.error || version != 0) return;
        per_skip(&r, 1); /* nonCriticalExtension */
        int kind = per_get(&r, 2);
        if (r.error) return;
        jb_add(j, ",\"criticalExtensions\":\"%s-r8\"", message);
        if (kind == 0) add_nas_container(j, 0, &r);
    }
}

static void add_nr_system_information(struct jb *j, const uint8_t *b, int n) {
    struct per_reader r = { b, n, 2, 0, 8 * n };
    /* Root SystemInformation has two optional IEs, then the SIB list. */
    if (per_get(&r, 1)) return;
    per_skip(&r, 2);
    int count = 1 + per_get(&r, 5), extension = per_get(&r, 1);
    int index = extension ? per_small(&r) + 10 : per_get(&r, 3) + 2;
    if (!r.error) jb_add(j, ",\"sib_count\":%d,\"first_sib\":%d", count, index);
}

static void add_nr_capability_information(struct jb *j, struct per_reader *r) {
    if (!(per_get(r, 3) & 4)) return;
    int count = per_get(r, 4);
    const char *rat[8];
    int bytes[8];
    static const char *root_rat[] = {"NR", "E-UTRA-NR", "E-UTRA", "UTRA-FDD"};
    if (count > 8) return;
    for (int i = 0; i < count && !r->error; i++) {
        int ext = per_get(r, 1);
        if (ext) { (void)per_small(r); rat[i] = "extension"; }
        else rat[i] = root_rat[per_get(r, 2)];
        bytes[i] = per_octets(r);
        per_skip(r, 8 * bytes[i]);
    }
    if (r->error) return;
    jb_add(j, ",\"ue_capability_containers\":[");
    for (int i = 0; i < count; i++) {
        jb_add(j, "%s{\"rat\":\"%s\",\"len\":%d}", i ? "," : "", rat[i], bytes[i]);
    }
    jb_add(j, "]");
}

/* Decode compact message-specific fields without retaining payloads or keys. */
static void add_nr_rrc_controls(struct jb *j, const char *message, int ch, const uint8_t *b, int n) {
    int choice_bits = ch == CH_DL_CCCH ? 3 : ch == CH_UL_DCCH && n > 0 && (b[0] & 0x80) ? 6 : 5;
    struct per_reader r = { b, n, choice_bits, 0, 8 * n };
    if (!strcmp(message, "rrcReject")) {
        int future = per_get(&r, 1);
        int flags = future ? 0 : per_get(&r, 3);
        int wait = flags & 4 ? 1 + per_get(&r, 4) : 0;
        if (r.error) return;
        jb_add(j, ",\"criticalExtensions\":\"%s\"", future ? "future" : "rrcReject");
        if (wait) jb_add(j, ",\"wait_time_s\":%d", wait);
        return;
    }
    const int information_request = !strcmp(message, "ueInformationRequest-r16");
    const int information_response = !strcmp(message, "ueInformationResponse-r16");
    const int capability = !strcmp(message, "ueCapabilityInformation");
    if (!information_request && !information_response && !capability && strcmp(message, "ueCapabilityEnquiry") &&
        strcmp(message, "rrcRelease") && strcmp(message, "rrcSetup") &&
        strcmp(message, "rrcResume") && strcmp(message, "rrcReconfiguration") &&
        strcmp(message, "rrcSetupComplete") && strcmp(message, "rrcReconfigurationComplete") &&
        strcmp(message, "securityModeCommand") && strcmp(message, "securityModeComplete") &&
        strcmp(message, "securityModeFailure")) return;
    int transaction = per_get(&r, 2), future = per_get(&r, 1);
    if (r.error) return;
    jb_add(j, ",\"rrc_transaction_id\":%d,\"criticalExtensions\":\"%s\"",
           transaction, future ? "future" : message);
    if (future) return;
    if (information_request || information_response) {
        static const char *request_fields[] = {"idleModeMeasurementReq-r16", "logMeasReportReq-r16",
            "connEstFailReportReq-r16", "ra-ReportReq-r16", "rlf-ReportReq-r16", "mobilityHistoryReportReq-r16"};
        static const char *response_fields[] = {"measResultIdleEUTRA-r16", "measResultIdleNR-r16", "logMeasReport-r16",
            "connEstFailReport-r16", "ra-ReportList-r16", "rlf-Report-r16", "mobilityHistoryReport-r16"};
        int count = information_request ? 6 : 7;
        int flags = per_get(&r, count + 2);
        if (r.error) return;
        jb_add(j, ",\"%s\":[", information_request ? "requested_reports" : "included_reports");
        const char *separator = "";
        for (int i = 0; i < count; i++) {
            if (flags & (1 << (count + 1 - i))) {
                jb_add(j, "%s\"%s\"", separator, information_request ? request_fields[i] : response_fields[i]);
                separator = ",";
            }
        }
        jb_add(j, "]");
    } else if (capability) {
        add_nr_capability_information(j, &r);
    } else if (!strcmp(message, "rrcSetupComplete")) {
        int flags = per_get(&r, 6), plmn = 1 + per_get(&r, 4);
        if (!r.error && plmn <= 12) {
            jb_add(j, ",\"selectedPLMN-Identity\":%d", plmn);
            if (!(flags & 0x28)) {
                if (flags & 0x10) per_skip(&r, 1); /* guami-Type, before dedicated NAS */
                add_nas_container(j, 1, &r);
            }
        }
    } else if (!strcmp(message, "rrcRelease")) {
        int flags = per_get(&r, 6);
        if (r.error) return;
        jb_add(j, ",\"redirected_carrier_present\":%s,\"suspend_config_present\":%s",
               flags & 32 ? "true" : "false", flags & 8 ? "true" : "false");
    } else if (!strcmp(message, "securityModeCommand")) {
        per_skip(&r, 4); /* two optional IEs, two SEQUENCE extension bits (separated by no root fields) */
        int integrity = per_get(&r, 1);
        if (per_get(&r, 1)) return; /* unsupported algorithm extension */
        int cipher = per_get(&r, 3);
        if (r.error || cipher > 3) return;
        jb_add(j, ",\"cipher_algorithm\":\"nea%d\"", cipher);
        if (integrity && !per_get(&r, 1)) {
            int algorithm = per_get(&r, 3);
            if (!r.error && algorithm <= 3) jb_add(j, ",\"integrity_algorithm\":\"nia%d\"", algorithm);
        }
    }
}

/* --- 0xB0C0 LTE RRC OTA --- */
static int lte_ch(int ver, int pdu) {
    static const int A[] = { 0, CH_BCCH_BCH, CH_BCCH_DL_SCH, CH_MCCH, CH_PCCH, CH_DL_CCCH, CH_DL_DCCH, CH_UL_CCCH, CH_UL_DCCH };
    static const int C[] = { 0, CH_BCCH_BCH, CH_BCCH_DL_SCH, 0, CH_MCCH, CH_PCCH, CH_DL_CCCH, CH_DL_DCCH, CH_UL_CCCH, CH_UL_DCCH };
    static const int D[] = { 0, CH_BCCH_BCH, 0, CH_BCCH_DL_SCH, 0, 0, CH_MCCH, CH_PCCH, CH_DL_CCCH, CH_DL_DCCH, CH_UL_CCCH, CH_UL_DCCH };
    switch (ver) {
    case 2: case 3: case 4: case 6: case 7: case 8: case 0x0d: case 0x16:
        return (pdu >= 1 && pdu <= 8) ? A[pdu] : CH_UNK;
    case 9: case 0x0c:
        return (pdu >= 8 && pdu <= 15) ? A[pdu - 7] : CH_UNK;
    case 0x0e: case 0x0f: case 0x10: case 0x14: case 0x18: case 0x19:
        return (pdu >= 1 && pdu <= 9) ? C[pdu] : CH_UNK;
    default: /* 0x13,0x1a,0x1b,0x1d,0x1e,0x1f and newer (guess) */
        return (pdu >= 1 && pdu <= 11) ? D[pdu] : CH_UNK;
    }
}
static void parse_lte_rrc(const uint8_t *b, int n) {
    if (n < 13) return;
    int ver = b[0];
    int pci, pdu, mlen, off, seg = 0; long earfcn;
    if (ver >= 30) { if (n < 24) return; pci = rd16(b + 6); earfcn = rd32(b + 8); pdu = b[14]; mlen = rd16(b + 19); seg = b[23]; off = 24; }
    else if (ver >= 25) { if (n < 21) return; pci = rd16(b + 6); earfcn = rd32(b + 8); pdu = b[14]; mlen = rd16(b + 19); off = 21; }
    else if (ver >= 8) { if (n < 19) return; pci = rd16(b + 4); earfcn = rd32(b + 6); pdu = b[12]; mlen = rd16(b + 17); off = 19; }
    else if (ver >= 5) { if (n < 17) return; pci = rd16(b + 4); earfcn = rd16(b + 6); pdu = b[10]; mlen = rd16(b + 15); off = 17; }
    else { pci = rd16(b + 4); earfcn = rd16(b + 6); pdu = b[10]; mlen = rd16(b + 11); off = 13; }
    int avail = n - off;
    int ch = lte_ch(ver, pdu);
    int guess = (ver > 0x1f);
    if (mlen != avail || pci > 503 || earfcn > 262143) {
        unknown_layout(0xB0C0, (uint32_t)ver, b, n, "len/pci mismatch");
        return;
    }
    const char *mt = (seg <= 1) ? msg_type(0, ch, b + off, avail) : "(segment)";
    struct jb j; jb_init(&j, "rrc");
    jb_add(&j, ",\"src\":\"0xB0C0\",\"rat\":\"LTE\",\"ch\":\"%s\",\"msg\":\"%s\",\"pci\":%d,\"arfcn\":%ld,\"len\":%d,\"ver\":%d",
           ch_name(ch), mt, pci, earfcn, mlen, ver);
    int rbid_offset = ver >= 25 ? 5 : 3;
    jb_add(&j, ",\"rbid\":%u,\"pdu\":%d", b[rbid_offset], pdu);
    if (b[1] && (b[2] >> 4) <= 9 && (b[2] & 15) <= 9)
        jb_add(&j, ",\"rrc_release\":\"%u.%u.%u\"", b[1], b[2] >> 4, b[2] & 15);
    unsigned frame = rd16(b + (ver >= 25 ? 12 : ver >= 8 ? 10 : 8));
    jb_add(&j, ",\"sfn\":%u,\"subframe\":%u", frame >> 4, frame & 15);
    if (seg) jb_add(&j, ",\"seg\":%d", seg);
    if (guess) jb_add(&j, ",\"guess\":1");
    if (!guess && !seg && ch == CH_PCCH && !strcmp(mt, "Paging")) add_paging_details(&j, 0, b + off, avail);
    if (!guess && !seg) add_rrc_nas_transfer(&j, 0, ch, mt, b + off, avail);
    if (ch == CH_UL_CCCH && !strcmp(mt, "rrcConnectionRequest")) {   /* 1+1+1 choice bits, ue-Identity 1+40, cause 3 bits */
        int c = msbbits(b + off, avail, 44, 3);
        if (c >= 0) { jb_add(&j, ",\"cause\":\"%s\"", k_lte_cause[c]); snprintf(g_setup_cause, sizeof(g_setup_cause), "%s", k_lte_cause[c]); g_setup_cause_t = mono_ms(); }
    }
    const uint8_t *packet = b + off;
    int packet_len = avail;
    int joined = guess ? -1 : join_signal_segments(0, seg, ch, pci, earfcn, b[rbid_offset], &packet, &packet_len);
    if (joined) {
        if (seg && joined > 0) jb_add(&j, ",\"reassembled_len\":%d", packet_len);
        emit_rrc_signaling(&j, 0, ch, pci, packet, packet_len, joined > 0);
    }
    if (!guess && !seg && ch == CH_UL_DCCH && !strcmp(mt, "measurementReport"))
        emit_mr_sample("LTE", ver, 0, seg, b + off, avail);
    if (!guess && ch != CH_UNK) {
        serving_update(&g_lte, pci, earfcn, "B0C0");
        if (!seg && mt[0]) rrc_events("LTE", mt);
        if (!seg) ims_rrc_hook(0, mt);
    }
}

/* --- 0xB821 NR RRC OTA --- */
static int nr_ch(uint32_t ver, int pdu) {
    static const int OLD[] = { 0, CH_BCCH_BCH, CH_BCCH_DL_SCH, CH_DL_CCCH, CH_DL_DCCH, CH_PCCH, CH_UL_CCCH, CH_UL_CCCH1, CH_UL_DCCH, CH_RECONF, CH_RECONF_COMPLETE };
    static const int NEW[] = { 0, CH_BCCH_BCH, CH_BCCH_DL_SCH, CH_DL_CCCH, CH_DL_DCCH, CH_MCCH, CH_PCCH, CH_UL_CCCH, CH_UL_CCCH1, CH_UL_DCCH };
    if (ver == 0x09 || ver == 0x0c || ver == 0x0e || ver == 0x11 || ver == 0x13 || ver == 0x19)
        return (pdu >= 1 && pdu <= 10) ? OLD[pdu] : CH_UNK;
    if (pdu >= 1 && pdu <= 9) return NEW[pdu];
    if (ver == 0x14 || ver == 0x17 || ver == 0x18) {
        if (pdu == 10) return CH_RECONF;
        if (pdu == 11) return CH_RECONF_COMPLETE;
        return CH_UNK;
    }
    if (ver == 0x1a) { if (pdu == 11) return CH_RECONF; if (pdu == 12) return CH_RECONF_COMPLETE; return CH_UNK; }
    /* 0x1c and newer */
    if (pdu == 10) return CH_UL_DCCH;
    if (pdu == 11) return CH_RECONF;
    if (pdu == 12) return CH_RECONF_COMPLETE;
    return CH_UNK;
}
/* NR CGI (60 bits): bits 36..59 = PLMN (3GPP BCD, 3 bytes), bits 0..35 = NCI */
static int ncgi_decode(uint64_t ncgi, int *mcc, int *mnc, int *mnc_digits, uint64_t *nci) {
    if (!ncgi || (ncgi >> 60)) return 0;
    uint32_t p = (uint32_t)((ncgi >> 36) & 0xffffff);
    int b1 = (p >> 16) & 0xff, b2 = (p >> 8) & 0xff, b3 = p & 0xff;
    int m1 = b1 & 0xf, m2 = b1 >> 4, m3 = b2 & 0xf, n3 = b2 >> 4, n1 = b3 & 0xf, n2 = b3 >> 4;
    if (m1 > 9 || m2 > 9 || m3 > 9 || n1 > 9 || n2 > 9 || (n3 > 9 && n3 != 0xf)) return 0;
    *mcc = m1 * 100 + m2 * 10 + m3;
    if (n3 == 0xf) { *mnc = n1 * 10 + n2; *mnc_digits = 2; }
    else { *mnc = n1 * 100 + n2 * 10 + n3; *mnc_digits = 3; }
    *nci = ncgi & ((1ULL << 36) - 1);
    return 1;
}
static void parse_nr_rrc(const uint8_t *b, int n) {
    if (n < 23) return;
    uint32_t ver = rd32(b);
    int pci = rd16(b + 7), pdu, mlen, off, seg = 0; long arfcn;
    uint64_t ncgi = 0;
    int guess = 0;
    if (ver >= 0x11) ncgi = rd64(b + 9);
    if (ver == 0x09) { if (n < 24) return; arfcn = rd32(b + 9); pdu = b[17]; mlen = rd16(b + 22); off = 24; }
    else if (ver == 0x0c || ver == 0x0e) { arfcn = rd32(b + 9); pdu = b[16]; mlen = rd16(b + 21); off = 23; }
    else if (ver == 0x11) { if (n < 31) return; arfcn = rd32(b + 17); pdu = b[24]; mlen = rd16(b + 29); off = 31; }
    else if (ver == 0x13 || ver == 0x14 || ver == 0x19) { if (n < 32) return; arfcn = rd32(b + 17); pdu = b[24]; mlen = rd16(b + 29); off = 32; }
    else { /* 0x17 0x18 0x1a 0x1c, newer = guess with same layout */
        if (n < 35) return;
        if (!(ver == 0x17 || ver == 0x18 || ver == 0x1a || ver == 0x1c)) guess = 1;
        arfcn = rd32(b + 17); pdu = b[24]; mlen = rd16(b + 29); seg = b[34]; off = 35;
    }
    int avail = n - off;
    if (mlen != avail || pci > 1007 || arfcn > 3279165) {
        unknown_layout(0xB821, ver, b, n, "len/pci mismatch");
        return;
    }
    int ch = nr_ch(ver, pdu);
    if (ch == CH_UNK && ver == 0x1a && pdu >= 19 && pdu <= 22) g_nr_v26_unknown[pdu - 19]++;
    /* unknown PDU ids (seen on SM8750 v26: 19-22 right after rrcRelease, likely stored SIB/config dumps): no msg decode */
    const char *mt = ch == CH_UNK ? "" : (seg <= 1) ? msg_type(1, ch, b + off, avail) : "(segment)";
    char chbuf[16];
    const char *chs = ch_name(ch);
    if (ch == CH_UNK) { snprintf(chbuf, sizeof(chbuf), "pdu%d", pdu); chs = chbuf; }
    struct jb j; jb_init(&j, "rrc");
    jb_add(&j, ",\"src\":\"0xB821\",\"rat\":\"NR\",\"ch\":\"%s\",\"msg\":\"%s\",\"pci\":%d,\"arfcn\":%ld,\"len\":%d,\"ver\":%u",
           chs, mt, pci, arfcn, mlen, ver);
    if (!guess) {
        const uint8_t *frame = b + (ver < 0x11 ? 13 : 21);
        uint32_t packed_frame = ver == 0x09 ? rd32(frame)
            : (uint32_t)frame[0] | ((uint32_t)frame[1] << 8) | ((uint32_t)frame[2] << 16);
        jb_add(&j, ",\"sfn_subframe\":%u", packed_frame);
    }
    if (!guess && b[4] && (b[5] >> 4) <= 9 && (b[5] & 15) <= 9)
        jb_add(&j, ",\"rrc_release\":\"%u.%u.%u\"", b[4], b[5] >> 4, b[5] & 15);
    if (!guess && !seg && ch == CH_PCCH && !strcmp(mt, "Paging")) add_paging_details(&j, 1, b + off, avail);
    int mcc, mnc, mncd; uint64_t nci; int have_cgi = ncgi_decode(ncgi, &mcc, &mnc, &mncd, &nci);
    if (have_cgi) jb_add(&j, ",\"mcc\":%d,\"mnc\":%d,\"mnc_digits\":%d,\"nci\":%llu,\"ncgi\":%llu", mcc, mnc, mncd,
                         (unsigned long long)nci, (unsigned long long)ncgi);
    if (seg) jb_add(&j, ",\"seg\":%d", seg);
    if (guess) jb_add(&j, ",\"guess\":1");
    jb_add(&j, ",\"rbid\":%u,\"pdu\":%d", b[6], pdu);
    if (!guess && !seg && (ch == CH_DL_CCCH || ch == CH_DL_DCCH || ch == CH_UL_DCCH))
        add_nr_rrc_controls(&j, mt, ch, b + off, avail);
    if (!guess && !seg && ch == CH_BCCH_BCH) add_nr_mib(&j, b + off, avail);
    if (!guess && !seg && ch == CH_BCCH_DL_SCH && !strcmp(mt, "SystemInformation"))
        add_nr_system_information(&j, b + off, avail);
    if (!guess && !seg) add_rrc_nas_transfer(&j, 1, ch, mt, b + off, avail);
    if (ch == CH_UL_CCCH && !strcmp(mt, "rrcSetupRequest")) {   /* 1+2 choice bits, ue-Identity 1+39, cause 4 bits */
        int c = msbbits(b + off, avail, 43, 4);
        if (c >= 0) { jb_add(&j, ",\"cause\":\"%s\"", k_nr_cause[c]); snprintf(g_setup_cause, sizeof(g_setup_cause), "%s", k_nr_cause[c]); g_setup_cause_t = mono_ms(); }
    }
    const uint8_t *packet = b + off;
    int packet_len = avail;
    int joined = guess ? -1 : join_signal_segments(1, seg, ch, pci, arfcn, b[6], &packet, &packet_len);
    if (joined) {
        if (seg && joined > 0) jb_add(&j, ",\"reassembled_len\":%d", packet_len);
        emit_rrc_signaling(&j, 1, ch, pci, packet, packet_len, joined > 0);
    }
    if (!guess && !seg && ch == CH_UL_DCCH && !strcmp(mt, "measurementReport"))
        emit_mr_sample("NR", ver, (b[4] << 8) | b[5], seg, b + off, avail);
    if (!guess && ch != CH_UNK) {
        serving_update(&g_nr, pci, arfcn, "B821");
        if (have_cgi && ch != CH_RECONF && ch != CH_RECONF_COMPLETE) {
            g_nr.mcc = mcc; g_nr.mnc = mnc; g_nr.mnc_digits = mncd; g_nr.cid = nci; g_nr.t_cell = mono_ms();
        }
        if (!seg && mt[0]) rrc_events("NR", mt);
        if (!seg) ims_rrc_hook(1, mt);
    }
}

/* --- 0xB0C2 LTE RRC serving cell info --- */
/* Bandwidth RB count (6/15/25/50/75/100) or 0xB184 0-5 code: MHz, else NA. */
static double lte_bw_mhz(int raw) {
    switch (raw) {
    case 6: case 0: return 1.4;
    case 15: case 1: return 3;
    case 25: case 2: return 5;
    case 50: case 3: return 10;
    case 75: case 4: return 15;
    case 100: case 5: return 20;
    default: return NA_F;
    }
}

/* B0C1 is modem-decoded broadcast data, independent of the RRC OTA MIB. */
static void parse_lte_mib(const uint8_t *b, int n) {
    int ver = n ? b[0] : 0;
    int channel_bytes = ver == 1 ? 2 : 4;
    int size = ver == 1 ? 9 : ver == 2 ? 11 : ver == 3 ? 12 : 0;
    if (!size || (n != size && n != size + 1)) {
        unknown_layout(0xB0C1, ver, b, n, "version/length"); return;
    }
    int pci = rd16(b + 1);
    long earfcn = channel_bytes == 2 ? rd16(b + 3) : rd32(b + 3);
    int antennas = b[5 + channel_bytes], prbs = b[6 + channel_bytes];
    /* Preserve the older layout with a byte between SFN and the antenna count. */
    if (n == size + 1 && lte_bw_mhz(prbs) == NA_F) {
        antennas = b[6 + channel_bytes];
        prbs = b[7 + channel_bytes];
    }
    if (pci > 503 || earfcn > 262143 || lte_bw_mhz(prbs) == NA_F) {
        unknown_layout(0xB0C1, ver, b, n, "sanity"); return;
    }
    struct jb j; jb_init(&j, "lte_mib");
    jb_add(&j, ",\"rat\":\"LTE\",\"src\":\"0xB0C1\",\"pci\":%d,\"earfcn\":%ld,\"sfn\":%u,\"tx_antennas\":%u,\"dl_bw_prb\":%d,\"ver\":%d",
           pci, earfcn, rd16(b + 3 + channel_bytes), antennas, prbs, ver);
    jb_f(&j, "bw_mhz", lte_bw_mhz(prbs));
    jb_emit(&j);
}

static void parse_lte_cellinfo(const uint8_t *b, int n) {
    int ver = n ? b[0] : 0, o;
    long dl, ul; int dlbw, ulbw; unsigned long cid; int tac, band, mcc, mncd, mnc, pci;
    if (ver == 2 && n >= 25) { pci = rd16(b + 1); dl = rd16(b + 3); ul = rd16(b + 5); o = 7; }
    else if (ver == 3 && n >= 29) { pci = rd16(b + 1); dl = rd32(b + 3); ul = rd32(b + 7); o = 11; }
    else { unknown_layout(0xB0C2, (uint32_t)ver, b, n, "version"); return; }
    dlbw = b[o]; ulbw = b[o + 1]; cid = rd32(b + o + 2); tac = rd16(b + o + 6); band = (int)rd32(b + o + 8);
    mcc = rd16(b + o + 12); mncd = b[o + 14]; mnc = rd16(b + o + 15);
    if (pci > 503 || dl > 262143) { unknown_layout(0xB0C2, ver, b, n, "sanity"); return; }
    struct jb j; jb_init(&j, "lte_cell");
    jb_add(&j, ",\"pci\":%d,\"earfcn\":%ld,\"band\":%d,"
               "\"tac\":%d,\"cid\":%lu,\"mcc\":%d,\"mnc\":%d,\"mnc_digits\":%d",
           pci, dl, band, tac, cid, mcc, mnc, mncd);
    if (ul >= 0 && ul <= 262143) jb_i(&j, "ul_earfcn", ul);
    double dl_mhz = lte_bw_mhz(dlbw);
    if (dl_mhz != NA_F) jb_i(&j, "dl_bw_prb", dlbw);
    if (lte_bw_mhz(ulbw) != NA_F) jb_i(&j, "ul_bw_prb", ulbw);
    jb_f(&j, "bw_mhz", dl_mhz);
    jb_emit(&j);
    serving_update(&g_lte, pci, dl, "B0C2");
    g_lte.band = band; g_lte.tac = tac; g_lte.cid = cid; g_lte.mcc = mcc; g_lte.mnc = mnc;
    g_lte.mnc_digits = mncd;
    if (dl_mhz != NA_F) g_lte.bw_mhz = dl_mhz;
    g_lte.t_cell = mono_ms();
}

/* --- 0xB823 NR RRC serving cell info --- */
static void parse_nr_cellinfo(const uint8_t *b, int n) {
    if (n < 4) return;
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    int pci, dlbw, ulbw, mcc, mncd, mnc, band; long dl, ul, tac; unsigned long long cid;
    if (rel_maj == 0 && rel_min == 4 && n >= 38) {
        pci = rd16(b + 4); dl = rd32(b + 6); ul = rd32(b + 10); dlbw = rd16(b + 14); ulbw = rd16(b + 16);
        cid = rd64(b + 18); mcc = rd16(b + 26); mncd = b[28]; mnc = rd16(b + 29); tac = rd32(b + 32); band = rd16(b + 36);
    } else if (rel_maj == 3 && (rel_min == 0 || rel_min == 2 || rel_min == 3 || rel_min == 4)) {
        int o = rel_min == 0 ? 4 : rel_min == 4 ? 8 : 7;
        if (n < o + 42) { unknown_layout(0xB823, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n, "short"); return; }
        pci = rd16(b + o); dl = rd32(b + o + 10); ul = rd32(b + o + 14); dlbw = rd16(b + o + 18); ulbw = rd16(b + o + 20);
        cid = rd64(b + o + 22); mcc = rd16(b + o + 30); mncd = b[o + 32]; mnc = rd16(b + o + 33);
        tac = rd32(b + o + 36); band = rd16(b + o + 40);
    } else { unknown_layout(0xB823, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n, "version"); return; }
    if (pci > 1007 || dl > 3279165) { unknown_layout(0xB823, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n, "sanity"); return; }
    struct jb j; jb_init(&j, "nr_cell");
    jb_add(&j, ",\"pci\":%d,\"arfcn\":%ld,\"ul_arfcn\":%ld,\"freq_mhz\":%.2f,\"band\":%d,\"dl_bw_mhz\":%d,\"ul_bw_mhz\":%d,"
               "\"tac\":%ld,\"cid\":%llu,\"mcc\":%d,\"mnc\":%d,\"mnc_digits\":%d,\"ver\":\"%d.%d\"",
           pci, dl, ul, nr_freq(dl), band, dlbw, ulbw, tac, cid, mcc, mnc, mncd, rel_maj, rel_min);
    jb_emit(&j);
    serving_update(&g_nr, pci, dl, "B823");
    g_nr.band = band; g_nr.tac = tac; g_nr.cid = cid; g_nr.mcc = mcc; g_nr.mnc = mnc; g_nr.bw_mhz = dlbw;
    g_nr.mnc_digits = mncd;
    g_nr.t_cell = mono_ms();
}

/* --- 0xB17F LTE ML1 serving cell meas & eval --- */
static void parse_lte_b17f(const uint8_t *b, int n) {
    int ver = n ? b[0] : 0; long earfcn; int pcip; uint32_t mr, rq, rs;
    if (ver == 4 && n >= 32) { earfcn = rd16(b + 4); pcip = rd16(b + 6); mr = rd32(b + 8); rq = rd32(b + 16); rs = rd32(b + 20); }
    else if (ver == 5 && n >= 36) { earfcn = rd32(b + 4); pcip = rd16(b + 8); mr = rd32(b + 12); rq = rd32(b + 20); rs = rd32(b + 24); }
    else { unknown_layout(0xB17F, (uint32_t)ver, b, n, "version"); return; }
    int pci = pcip & 0x1ff;
    if (pci > 503 || earfcn > 262143) { unknown_layout(0xB17F, ver, b, n, "sanity"); return; }
    double rsrp = -180.0 + (mr & 0xfff) * 0.0625;
    double rsrq = -30.0 + (rq & 0x3ff) * 0.0625;
    double rssi = -110.0 + ((rs >> 10) & 0x7ff) * 0.0625;
    struct jb j; jb_init(&j, "lte_meas");
    jb_add(&j, ",\"src\":\"B17F\",\"pci\":%d,\"earfcn\":%ld", pci, earfcn);
    jb_f(&j, "rsrp", rsrp); jb_f(&j, "rsrq", rsrq); jb_f(&j, "rssi", rssi);
    jb_emit(&j);
    serving_update(&g_lte, pci, earfcn, "B17F");
    g_lte.rsrp = rsrp; g_lte.rsrq = rsrq; g_lte.rssi = rssi; g_lte.t_meas = mono_ms();
    snprintf(g_lte.src, sizeof(g_lte.src), "B17F");
}

#include "lte_b193_cell.h"
#include "lte_b179_serving.h"
/* --- 0xB193 LTE ML1 serving cell meas response (subpacket 0x19) --- */
/* Field offsets and the run10 QMDL cross-check live in lte_b193_cell.h.
 * v36/v48/v50/v66 subpacket headers differ; parse_lte_b193 uses the
 * calibrated legacy layouts and the v66 helper below. */
/* 2.3: in RRC connected B193 arrives ~75x/s (run9: 12,825 packets in 170 s, 5.5 MB/h of JSON). The serving cell
   state still updates on every packet; the lte_meas JSON line is limited to one per cell every 500 ms with the mean
   RSRP/RSRQ/RSSI/SINR over the window. The raw QMDL keeps every packet. */
struct lm_acc { int used, pci, cc, n, sinr_count; long earfcn; int64_t t_emit; double rsrp, rsrq, rssi, sinr; };
static struct lm_acc g_lm_by_sim[DIAG_SIM_STATES][16];
#define g_lm (g_lm_by_sim[g_cur_sim])
static struct lm_acc *lm_get(int pci, long earfcn, int cc) {
    struct lm_acc *o = NULL;
    for (int i = 0; i < 16; i++) if (g_lm[i].used && g_lm[i].pci == pci && g_lm[i].earfcn == earfcn && g_lm[i].cc == cc) return &g_lm[i];
    for (int i = 0; i < 16; i++) if (!g_lm[i].used) { o = &g_lm[i]; break; }
    if (!o) { o = &g_lm[0]; for (int i = 1; i < 16; i++) if (g_lm[i].t_emit < o->t_emit) o = &g_lm[i]; }
    memset(o, 0, sizeof(*o)); o->used = 1; o->pci = pci; o->earfcn = earfcn; o->cc = cc; o->t_emit = -1000000;
    return o;
}
static unsigned g_b193_report;
static void parse_lte_b193_v66(const uint8_t *sb, int sbl, long earfcn, unsigned report) {
    int ncells = sb[4] & 7;
    if (ncells == 0) return;
    if (sbl < 8 + ncells * 144) { unknown_layout(0xB193, 66, sb, sbl, "cell length"); return; }
    layout_seen(0xB193, 66, sb, sbl);
    int neighbors = 0, neighbor_sinr = 0, invalid_sinr = 0;
    for (int c = 0; c < ncells; c++) {
        const uint8_t *cb = sb + 8 + c * 144;
        struct lte_b193_v66_cell cell;
        lte_b193_v66_cell(cb, &cell);
        if (!cell.valid) continue;
        int pci = cell.pci, cc = cell.cc, is_serving = cell.is_serving, rx_mask = cell.rx_mask;
        double rsrp = cell.rsrp, rsrp_f = cell.rsrp_filt, rsrq = cell.rsrq, rsrq_f = cell.rsrq_filt;
        double rssi = cell.rssi;
        double sinr = cell.sinr.combined;
        if (!is_serving) {
            neighbors++;
            if (sinr != NA_F) neighbor_sinr++;
            else invalid_sinr++;
        }
        struct lm_acc *a = lm_get(pci, earfcn, cc);
        a->n++; a->rsrp += rsrp; a->rsrq += rsrq; a->rssi += rssi;
        if (sinr != NA_F) { a->sinr += sinr; a->sinr_count++; }
        int64_t tm = mono_ms();
        if (tm - a->t_emit >= 500) {
            struct jb j; jb_init(&j, "lte_meas");
            jb_add(&j, ",\"src\":\"B193\",\"pci\":%d,\"earfcn\":%ld,\"cc\":%d,\"idx\":%d,\"is_serving\":%d", pci, earfcn, cc, c, is_serving);
            jb_add(&j, ",\"ca_report\":%u", report);
            jb_f(&j, "rsrp", a->rsrp / a->n); jb_f(&j, "rsrp_filt", rsrp_f); jb_f(&j, "rsrq", a->rsrq / a->n); jb_f(&j, "rsrq_filt", rsrq_f); jb_f(&j, "rssi", a->rssi / a->n);
            if (a->sinr_count) jb_f(&j, "sinr", a->sinr / a->sinr_count);
            if (is_serving) {
                /* RSRP/RSRQ chain layout is known for Rx0/Rx1 only.
                    SINR is every chain in this packet's RX mask, same sample as sinr. */
                static const int rp_bit[] = { 202, 236 }, rq_bit[] = { 384, 404 };
                static const char *const rp_name[] = { "rsrp_rx0", "rsrp_rx1" };
                static const char *const rq_name[] = { "rsrq_rx0", "rsrq_rx1" };
                for (int rx = 0; rx < 2; rx++) {
                    if (!(rx_mask & (1 << rx))) continue;
                    double rp = lebits(cb, rp_bit[rx], 12) / 16.0 - 180.0;
                    unsigned raw_rq = lebits(cb, rq_bit[rx], 10);
                    double rq = raw_rq / 16.0 - 30.0;
                    if (rp >= -160 && rp <= -20) jb_f(&j, rp_name[rx], rp);
                    if (raw_rq && rq <= 5) jb_f(&j, rq_name[rx], rq);
                }
                if (cell.sinr.combined > NA_F + 1) jb_f(&j, "sinr_max", cell.sinr.combined);
                for (int rx = 0; rx < 4; rx++) {
                    if (!(cell.sinr.valid_mask & (1 << rx))) continue;
                    char key[16];
                    snprintf(key, sizeof(key), "sinr_rx%d", rx);
                    jb_f(&j, key, cell.sinr.rx[rx]);
                }
            }
            jb_add(&j, ",\"n\":%d,\"subver\":66", a->n);
            jb_emit(&j);
            a->n = a->sinr_count = 0; a->rsrp = a->rsrq = a->rssi = a->sinr = 0; a->t_emit = tm;
        }
        if (is_serving && cc == 0) {
            serving_update(&g_lte, pci, earfcn, "B193");
            g_lte.rsrp = rsrp; g_lte.rsrq = rsrq; g_lte.rssi = rssi;
            g_lte.t_meas = tm; snprintf(g_lte.src, sizeof(g_lte.src), "B193");
            if (sinr != NA_F) {
                g_lte.sinr = sinr; g_lte.t_sinr = tm;
                g_lte.sinr_rx_mask = cell.sinr.valid_mask;
                for (int rx = 0; rx < 4; rx++) g_lte.sinr_rx[rx] = cell.sinr.rx[rx];
                snprintf(g_lte.sinr_src, sizeof(g_lte.sinr_src), "B193");
                snprintf(g_lte.sinr_agg, sizeof(g_lte.sinr_agg), "max_rx");
            }
        }
    }
    neighbor_decoded(0xB193, neighbors, neighbors, neighbors, neighbor_sinr, invalid_sinr);
}
/* One full-frame sample per unsettled B193 subpacket version (#119). Emitted as
   unknown_layout so the existing export path keeps it; counters are untouched. */
static void b193_unsettled_sample(int sv, const uint8_t *b, int n) {
    static int sampled[4];
    int slot = sv == 36 ? 0 : sv == 48 ? 1 : sv == 50 ? 2 : 3;
    if (sampled[slot]) return;
    sampled[slot] = 1;
    char head[256 * 3 + 1] = {0};
    int hn = n > 256 ? 256 : n;
    if (hn < 0 || !b) hn = 0;
    static const char hex[] = "0123456789abcdef";
    for (int i = 0; i < hn; i++) {
        head[i * 3] = hex[b[i] >> 4];
        head[i * 3 + 1] = hex[b[i] & 0xf];
        head[i * 3 + 2] = (i + 1 < hn) ? ' ' : '\0';
    }
    struct jb j; jb_init(&j, "unknown_layout");
    jb_add(&j, ",\"code\":\"0xB193\",\"ver\":\"0x%x\",\"len\":%d,\"why\":\"no valid decoded fields (v%d)\",\"head\":\"%s\"",
           (unsigned)sv, n, sv, head);
    jb_emit(&j);
}
/* B193 ML1 fields use the same fixed-point scales across the legacy layouts.
 * The combined RSRP field is the only one whose base differs on v48: the
 * modem stores it with a +40 dB offset (raw + 640), while each RX-chain
 * field remains on the -180 dBm base. */
static int b193_decode_rsrp(unsigned raw, int bits, int add, double *out) {
    unsigned invalid = bits >= 31 ? UINT_MAX : ((1U << bits) - 1U);
    if (raw == invalid || raw == 0x961) return 0;
    double value = -180.0 + ((double)raw + add) * 0.0625;
    if (value < -144.0 || value > -40.0) return 0;
    *out = value;
    return 1;
}

static int b193_decode_rsrq(unsigned raw, int bits, double *out) {
    unsigned invalid = bits >= 31 ? UINT_MAX : ((1U << bits) - 1U);
    if (raw == invalid || raw == 0x281) return 0;
    double value = -30.0 + raw * 0.0625;
    if (value <= -30.0 || value > 5.0) return 0;
    *out = value;
    return 1;
}

static int b193_decode_sinr(unsigned raw, int bits, double *out) {
    unsigned invalid = bits >= 31 ? UINT_MAX : ((1U << bits) - 1U);
    int max_code = (30 + 20) * 10;
    if (raw == invalid || raw > (unsigned)max_code) return 0;
    double value = -20.0 + raw * 0.1;
    if (value < -20.0 || value > 30.0) return 0;
    *out = value;
    return 1;
}

/* Older LTE modems wrap the flat v57 measurement block in subpacket 0x19.
 * This layout is common in CU/RCU exports (the block is 172 bytes and the
 * two CRS SINR values live at the same content+164/+168 offsets used by the
 * offline decoder).  The block has no calibrated RSRP field; keep the MR /
 * B179 chain as the RSRP source and only publish the Q8.8 SINR values here. */
static void parse_lte_b193_v57(const uint8_t *sb, int sbl, long earfcn, unsigned report) {
    if (!sb || sbl < 164) {
        unknown_layout(0xB193, 57, sb, sbl, "v57 block too short");
        return;
    }
    double values[2] = { NA_F, NA_F };
    int valid = 0;
    for (int rx = 0; rx < 2; rx++) {
        unsigned raw = rd16(sb + 156 + rx * 4);
        if (raw == 0x8000) continue;
        int16_t signed_raw = (int16_t)raw;
        double value = (double)signed_raw / 256.0;
        if (value < -40.0 || value > 60.0) continue;
        values[rx] = value;
        valid++;
    }
    layout_seen(0xB193, 57, sb, sbl);
    if (!valid) return;

    double sinr = values[0];
    if (values[1] != NA_F && (sinr == NA_F || values[1] > sinr)) sinr = values[1];
    int pci = (g_lte.arfcn == earfcn) ? g_lte.pci : -1;
    struct jb j; jb_init(&j, "lte_meas");
    jb_add(&j, ",\"src\":\"B193\",\"pci\":%d,\"earfcn\":%ld,\"cc\":0,\"is_serving\":1,\"ca_report\":%u",
           pci, earfcn, report);
    jb_f(&j, "sinr", sinr);
    if (values[0] != NA_F) jb_f(&j, "sinr_rx0", values[0]);
    if (values[1] != NA_F) jb_f(&j, "sinr_rx1", values[1]);
    jb_add(&j, ",\"subver\":57,\"sinr_agg\":\"max_rx\"}");
    jb_emit(&j);

    /* Preserve the serving RSRP/RSRQ values already anchored by MR/B179. */
    if (g_lte.arfcn < 0 || g_lte.arfcn == earfcn) {
        g_lte.arfcn = earfcn;
        g_lte.sinr = sinr;
        g_lte.t_meas = mono_ms();
        g_lte.t_sinr = g_lte.t_meas;
        g_lte.sinr_rx_mask = (values[0] != NA_F ? 1 : 0) | (values[1] != NA_F ? 2 : 0);
        g_lte.sinr_rx[0] = values[0];
        g_lte.sinr_rx[1] = values[1];
        snprintf(g_lte.sinr_agg, sizeof(g_lte.sinr_agg), "max_rx");
        snprintf(g_lte.sinr_src, sizeof(g_lte.sinr_src), "B193");
    }
}

static void parse_lte_b193(const uint8_t *b, int n) {
    if (n < 8 || b[0] != 1) { unknown_layout(0xB193, n ? b[0] : 0, b, n, "version"); return; }
    unsigned report = ++g_b193_report;
    int nsub = b[1], pos = 4;
    for (int s = 0; s < nsub && pos + 4 <= n; s++) {
        int id = b[pos], sv = b[pos + 1], size = rd16(b + pos + 2);
        if (size < 4 || size > n - pos) break;
        const uint8_t *sb = b + pos + 4;
        int sbl = size - 4;
        pos += size;
        if (id != 0x19 || sbl < 8) continue;
        long earfcn = rd32(sb); int ncells = 0;
        if (earfcn < 0 || earfcn > 262143) continue;
        int cell0 = 0, csz = 0, valid_rx = 0, valid_rx_bits = 0;
        int pci_bit = 0, slot_bit = 9, serving_bit = 12;
        int rsrp_bit = 0, rsrp_add = 0, rsrq_bit = 0;
        int rsrp_rx_bit[4] = { 0, 0, 0, 0 }, rsrq_rx_bit[4] = { 0, 0, 0, 0 };
        int sinr_bit[4] = { 0, 0, 0, 0 };
        if (sv == 36) {
            /* qbm layout: cells @64, 1024-bit records, 16-bit count. */
            cell0 = 8; csz = 128; ncells = lebits(sb, 32, 16);
            rsrp_bit = 236; rsrq_bit = 352;
            rsrp_rx_bit[0] = 138; rsrp_rx_bit[1] = 172;
            rsrq_rx_bit[0] = 288; rsrq_rx_bit[1] = 308;
            rsrq_rx_bit[2] = 330; rsrq_rx_bit[3] = 340;
            sinr_bit[0] = 640; sinr_bit[1] = 649; sinr_bit[2] = 672; sinr_bit[3] = 681;
        } else if (sv == 48) {
            /* qbm layout: cells @96, 1120-bit records, 16-bit count. */
            cell0 = 12; csz = 140; ncells = lebits(sb, 32, 16);
            rsrp_bit = 268; rsrp_add = 640; rsrq_bit = 384;
            rsrp_rx_bit[0] = 138; rsrp_rx_bit[1] = 172;
            rsrp_rx_bit[2] = 204; rsrp_rx_bit[3] = 256;
            rsrq_rx_bit[0] = 320; rsrq_rx_bit[1] = 340;
            rsrq_rx_bit[2] = 362; rsrq_rx_bit[3] = 372;
            sinr_bit[0] = 736; sinr_bit[1] = 745; sinr_bit[2] = 768; sinr_bit[3] = 777;
        } else if (sv == 50) {
            /* qbm layout: cells @64, 1312-bit records, 3-bit count and a
             * 16-bit RX-valid mask at the beginning of each cell. */
            cell0 = 8; csz = 164; ncells = lebits(sb, 32, 3);
            pci_bit = 64; slot_bit = 73; serving_bit = 76;
            valid_rx = 0; valid_rx_bits = 16;
            rsrp_bit = 332; rsrq_bit = 448;
            rsrp_rx_bit[0] = 202; rsrp_rx_bit[1] = 236;
            rsrp_rx_bit[2] = 268; rsrp_rx_bit[3] = 320;
            rsrq_rx_bit[0] = 384; rsrq_rx_bit[1] = 404;
            rsrq_rx_bit[2] = 426; rsrq_rx_bit[3] = 436;
            sinr_bit[0] = 864; sinr_bit[1] = 873; sinr_bit[2] = 896; sinr_bit[3] = 905;
        } else if (sv == 66) {
            parse_lte_b193_v66(sb, sbl, earfcn, report);
            continue;
        } else if (sv == 57) {
            parse_lte_b193_v57(sb, sbl, earfcn, report);
            continue;
        }
        if (!csz) {
            unknown_layout(0xB193, (uint32_t)sv, b, n, "subpkt version");
            continue;
        }
        int emitted = 0, power_count = 0, quality_count = 0;
        for (int c = 0; c < ncells && c < 8; c++) {
            if (cell0 + (c + 1) * csz > sbl) break;
            const uint8_t *cb = sb + cell0 + c * csz;
            int pci = lebits(cb, pci_bit, 9);
            int scell_idx = lebits(cb, slot_bit, 3);
            int is_serving = lebits(cb, serving_bit, 1);
            if (pci > 503) continue;
            int rx_mask = valid_rx_bits ? (int)lebits(cb, valid_rx, valid_rx_bits) & 0xf : 0xf;
            double rsrp = NA_F, rsrq = NA_F, sinr = NA_F;
            int have_rsrp = b193_decode_rsrp(lebits(cb, rsrp_bit, 12), 12, rsrp_add, &rsrp);
            if (!have_rsrp) {
                for (int rx = 0; rx < 4; rx++) {
                    if (!(rx_mask & (1 << rx)) || !rsrp_rx_bit[rx]) continue;
                    double value;
                    if (b193_decode_rsrp(lebits(cb, rsrp_rx_bit[rx], 12), 12, 0, &value) &&
                        (!have_rsrp || value > rsrp)) { rsrp = value; have_rsrp = 1; }
                }
            }
            int have_rsrq = b193_decode_rsrq(lebits(cb, rsrq_bit, 10), 10, &rsrq);
            if (!have_rsrq) {
                for (int rx = 0; rx < 4; rx++) {
                    if (!(rx_mask & (1 << rx)) || !rsrq_rx_bit[rx]) continue;
                    double value;
                    if (b193_decode_rsrq(lebits(cb, rsrq_rx_bit[rx], 10), 10, &value) &&
                        (!have_rsrq || value > rsrq)) { rsrq = value; have_rsrq = 1; }
                }
            }
            int have_sinr = 0, sinr_mask = 0;
            double sinr_rx[4] = { NA_F, NA_F, NA_F, NA_F };
            for (int rx = 0; rx < 4; rx++) {
                if (!(rx_mask & (1 << rx)) || !sinr_bit[rx]) continue;
                double value;
                if (b193_decode_sinr(lebits(cb, sinr_bit[rx], 9), 9, &value)) {
                    sinr_rx[rx] = value; sinr_mask |= 1 << rx;
                    if (!have_sinr || value > sinr) { sinr = value; have_sinr = 1; }
                }
            }
            /* A chain with no valid RSRP is not a usable SINR antenna. This
             * also filters the zero-filled unused chains in v36/v48 records. */
            int rsrp_chain_mask = 0;
            for (int rx = 0; rx < 4; rx++) {
                if (!(rx_mask & (1 << rx)) || !rsrp_rx_bit[rx]) continue;
                double value;
                if (b193_decode_rsrp(lebits(cb, rsrp_rx_bit[rx], 12), 12, 0, &value))
                    rsrp_chain_mask |= 1 << rx;
            }
            sinr_mask &= rsrp_chain_mask;
            sinr = NA_F; have_sinr = 0;
            for (int rx = 0; rx < 4; rx++) {
                if (!(sinr_mask & (1 << rx))) continue;
                if (!have_sinr || sinr_rx[rx] > sinr) { sinr = sinr_rx[rx]; have_sinr = 1; }
            }
            if (!have_rsrp && !have_rsrq && !have_sinr) continue;
            emitted++;
            if (have_rsrp) power_count++;
            if (have_rsrq) quality_count++;
            struct jb j; jb_init(&j, "lte_meas");
            jb_add(&j, ",\"src\":\"B193\",\"pci\":%d,\"earfcn\":%ld,\"cc\":%d,\"is_serving\":%d,\"ca_report\":%u", pci, earfcn, scell_idx, is_serving, report);
            if (have_rsrp) jb_f(&j, "rsrp", rsrp);
            if (have_rsrq) jb_f(&j, "rsrq", rsrq);
            if (have_sinr) jb_f(&j, "sinr", sinr);
            for (int rx = 0; rx < 4; rx++) {
                if (rsrp_rx_bit[rx] && (rx_mask & (1 << rx))) {
                    double value;
                    if (b193_decode_rsrp(lebits(cb, rsrp_rx_bit[rx], 12), 12, 0, &value)) {
                        char key[16]; snprintf(key, sizeof(key), "rsrp_rx%d", rx); jb_f(&j, key, value);
                    }
                }
                if (rsrq_rx_bit[rx] && (rx_mask & (1 << rx))) {
                    double value;
                    if (b193_decode_rsrq(lebits(cb, rsrq_rx_bit[rx], 10), 10, &value)) {
                        char key[16]; snprintf(key, sizeof(key), "rsrq_rx%d", rx); jb_f(&j, key, value);
                    }
                }
                if (sinr_mask & (1 << rx)) {
                    char key[16]; snprintf(key, sizeof(key), "sinr_rx%d", rx); jb_f(&j, key, sinr_rx[rx]);
                }
            }
            jb_add(&j, ",\"subver\":%d", sv);
            jb_emit(&j);
            if (is_serving && scell_idx == 0) {
                serving_update(&g_lte, pci, earfcn, "B193");
                if (have_rsrp) g_lte.rsrp = rsrp;
                if (have_rsrq) g_lte.rsrq = rsrq;
                g_lte.rssi = NA_F;
                if (have_sinr) g_lte.sinr = sinr;
                g_lte.t_meas = mono_ms();
                if (have_sinr) g_lte.t_sinr = g_lte.t_meas;
                g_lte.sinr_rx_mask = sinr_mask;
                for (int rx = 0; rx < 4; rx++) g_lte.sinr_rx[rx] = sinr_rx[rx];
                snprintf(g_lte.sinr_agg, sizeof(g_lte.sinr_agg), "%s", have_sinr ? "max_rx" : "");
                snprintf(g_lte.src, sizeof(g_lte.src), "B193");
                snprintf(g_lte.sinr_src, sizeof(g_lte.sinr_src), "B193");
            }
        }
        neighbor_decoded(0xB193, emitted, power_count, quality_count, 0, 0);
        if (!emitted && ncells > 0) b193_unsettled_sample(sv, b, n);
    }
}

enum lte_neighbor_layout { LTE_B180, LTE_B192_FLAT, LTE_NEIGHBOR_IDENTITY, LTE_NEIGHBOR_RESPONSE };
enum { LTE_NEIGHBOR_CELL_LIMIT = 128 };

/* B179 carries calibrated filtered neighbor readings. Detected-only cells at the end carry timing, not RSRP/RSRQ. */
static void parse_lte_b179(const uint8_t *b, int n) {
    int version = n ? b[0] : 0;
    int narrow = version == 3;
    int header = narrow ? 22 : 28;
    if (n < header || (version != 3 && version != 4 && version != 56)) {
        unknown_layout(0xB179, version, b, n, "version or length");
        return;
    }
    uint32_t earfcn = narrow ? rd16(b + 8) : rd32(b + 8);
    int serving_pci = rd16(b + (narrow ? 10 : 12));
    int count = b[narrow ? 20 : 24], detected = b[narrow ? 21 : 25];
    if (earfcn > 262143 || serving_pci > 503 || count > LTE_NEIGHBOR_CELL_LIMIT ||
        n != header + 12 * count + 16 * detected) {
        unknown_layout(0xB179, version, b, n, "carrier or cell count");
        return;
    }
    layout_seen(0xB179, version, b, n);
    struct jb j; jb_init(&j, "lte_meas");
    jb_add(&j, ",\"src\":\"B179\",\"earfcn\":%u,\"subver\":%d,\"cells\":[", earfcn, version);
    int emitted = 0, power_count = 0, quality_count = 0;
    for (int i = 0; i < count; i++) {
        const uint8_t *cell = b + header + 12 * i;
        int pci = rd16(cell);
        if (pci > 503 || pci == serving_pci) continue;
        double rsrp = rd16(cell + 2) * 0.0625 - 180.0;
        double rsrq = rd16(cell + 6) * 0.0625 - 30.0;
        jb_add(&j, "%s{\"pci\":%d", emitted++ ? "," : "", pci);
        if (rsrp >= -160.0 && rsrp <= -20.0) { jb_f(&j, "rsrp", rsrp); power_count++; }
        if (rsrq >= -30.0 && rsrq <= 5.0) { jb_f(&j, "rsrq", rsrq); quality_count++; }
        jb_add(&j, "}");
    }
    jb_add(&j, "]");
    /* #119: the header's serving-cell reading keeps connected mode measured on
       modems whose B193 layout is not decoded (see lte_b179_serving.h). */
    struct lte_b179_serving sv;
    if (lte_b179_serving_read(b, n, &sv)) {
        jb_add(&j, ",\"serving_pci\":%d", sv.pci);
        jb_f(&j, "serving_rsrp", sv.rsrp);
        if (sv.has_rsrq) jb_f(&j, "serving_rsrq", sv.rsrq);
        int64_t tm = mono_ms();
        int known_pci = g_lte.pci == NA_I ? -1 : g_lte.pci;
        long known_earfcn = g_lte.arfcn < 0 ? -1 : g_lte.arfcn;
        if (lte_b179_serving_should_publish(tm, g_lte.t_meas, g_lte.src, known_pci, sv.pci,
                                           known_earfcn, sv.earfcn)) {
            serving_update(&g_lte, sv.pci, sv.earfcn, "B179");
            g_lte.rsrp = sv.rsrp;
            g_lte.rsrq = sv.has_rsrq ? sv.rsrq : NA_F;
            g_lte.rssi = NA_F; /* B179 carries no RSSI; do not keep an older source's value */
            g_lte.sinr = NA_F; /* B179 carries no SINR; don't retain an older B193 sample */
            g_lte.t_meas = tm;
            g_lte.t_sinr = 0;
            g_lte.sinr_src[0] = g_lte.sinr_agg[0] = 0;
            g_lte.sinr_rx_mask = 0;
            snprintf(g_lte.src, sizeof(g_lte.src), "B179");
        }
    }
    jb_emit(&j);
    neighbor_decoded(0xB179, emitted, power_count, quality_count, 0, 0);
}

static int b180_populated(const uint8_t *cell) {
    return rd32(cell) | rd32(cell + 4) | rd32(cell + 8) | rd32(cell + 12) | rd32(cell + 16) | rd32(cell + 20);
}

static void emit_lte_neighbors(uint16_t code, uint32_t earfcn, int version, const uint8_t *cells,
                               int count, int stride, enum lte_neighbor_layout layout) {
    struct jb j; jb_init(&j, "lte_meas");
    jb_add(&j, ",\"src\":\"%04X\",\"earfcn\":%u,\"subver\":%d,\"cells\":[", (unsigned)code, earfcn, version);
    int emitted = 0, power_count = 0, quality_count = 0;
    for (int i = 0; i < count; i++) {
        const uint8_t *cell = cells + i * stride;
        uint32_t word = rd32(cell);
        int pci = layout == LTE_B192_FLAT ? word >> 23 : word & 511;
        if (pci > 503) continue;
        if (layout == LTE_B180 && !b180_populated(cell)) continue;
        jb_add(&j, "%s{\"pci\":%d", emitted++ ? "," : "", pci);
        if (layout != LTE_NEIGHBOR_IDENTITY) {
            unsigned rp, rq;
            if (layout == LTE_NEIGHBOR_RESPONSE) {
                rp = rd16(cell + 12) & 4095;
                rq = (rd32(cell + 20) >> 10) & 1023;
            } else {
                rp = (layout == LTE_B180 ? word >> 20 : word) & 4095;
                rq = (rd32(cell + 8) >> 12) & 1023;
            }
            double rsrp = rp * 0.0625 - 180.0;
            double rsrq = rq * 0.0625 - 30.0;
            if (rsrp >= -160 && rsrp <= -20) { jb_f(&j, "rsrp", rsrp); power_count++; }
            if (rq && rsrq <= 5) { jb_f(&j, "rsrq", rsrq); quality_count++; }
        }
        jb_add(&j, "}");
    }
    if (emitted) { jb_add(&j, "]"); jb_emit(&j); }
    neighbor_decoded(code, emitted, power_count, quality_count, 0, 0);
}

/* LTE Neighbor Measurements. The version 5 stride and carrier match modem diagnostic prints. */
static void parse_lte_b180(const uint8_t *b, int n) {
    int version = n ? b[0] : 0;
    int header = version == 5 ? 12 : 8, stride = 32;
    if (n < header || (version != 4 && version != 5) || (version == 4 && b[1] > 1)) {
        unknown_layout(0xB180, version, b, n, "version or length");
        return;
    }
    int bytes = n - header, padded_layout = version == 4 && b[1] == 0;
    if (padded_layout && bytes && bytes % 28 == 0) {
        if (bytes % 32 == 0) { unknown_layout(0xB180, version, b, n, "ambiguous cell stride"); return; }
        stride = 28;
    }
    uint32_t earfcn = version == 5 ? rd32(b + 4) : rd16(b + 4);
    int count = bytes / stride;
    if (bytes % stride != 0 || earfcn > 262143 || count > LTE_NEIGHBOR_CELL_LIMIT) {
        unknown_layout(0xB180, version, b, n, "carrier or length");
        return;
    }
    int expected_count = count;
    if (padded_layout && stride == 32) {
        expected_count = 0;
        for (int i = 0; i < count; i++) expected_count += b180_populated(b + header + i * stride) != 0;
    }
    if (stride == 32 && b[version == 5 ? 8 : 6] >> 6 != expected_count % 4) {
        unknown_layout(0xB180, version, b, n, "cell count");
        return;
    }
    layout_seen(0xB180, version, b, n);
    emit_lte_neighbors(0xB180, earfcn, version, b + header, count, stride, LTE_B180);
}

/* B192 has both a flat LTE neighbor measurement and a subpacket-based ML1 response. */
static void parse_lte_neighbor_response(uint16_t code, const uint8_t *b, int n) {
    int connected = code == 0xB195;
    if (!connected && n >= 1 && (b[0] == 4 || b[0] == 5)) {
        int wide = b[0] == 5;
        int header = wide ? 12 : 8;
        if (n < header) return;
        uint32_t earfcn = wide ? rd32(b + 4) : rd16(b + 4);
        uint32_t count = (wide ? rd32(b + 8) : rd16(b + 6)) >> 6;
        int available = n - header;
        if (earfcn > 262143 || count > LTE_NEIGHBOR_CELL_LIMIT || count > (uint32_t)(available + 4) / 32) {
            unknown_layout(code, b[0], b, n, "carrier or cell count");
            return;
        }
        layout_seen(code, b[0], b, n);
        emit_lte_neighbors(code, earfcn, b[0], b + header, (int)count, 32, LTE_B192_FLAT);
        return;
    }
    if (n < 4 || b[0] != 1) { unknown_layout(code, n ? b[0] : 0, b, n, "version"); return; }
    int pos = 4;
    for (int i = 0; i < b[1] && pos + 4 <= n; i++) {
        int id = b[pos], version = b[pos + 1], size = rd16(b + pos + 2);
        if (size < 4 || size > n - pos) return;
        const uint8_t *sub = b + pos + 4;
        pos += size;
        if (id != (connected ? 31 : 27)) continue;
        int legacy = connected && (version == 3 || version == 4);
        int narrow = version == (connected ? 3 : 2);
        int supported = connected ? legacy || version == 40 || version == 56 || version == 57
                                  : narrow || version == 4 || version == 56;
        if (!supported) {
            unknown_layout(code, (uint32_t)version, sub, size - 4, "response subpacket version");
            continue;
        }
        int header = narrow ? 4 : 8;
        if (size - 4 < header) continue;
        uint32_t earfcn = narrow ? rd16(sub) : rd32(sub) & 0x3FFFF;
        int count = rd16(sub + (narrow ? 2 : 4));
        count &= connected ? 127 : 63;
        const int cell_size = 52;
        if (count > LTE_NEIGHBOR_CELL_LIMIT || count > (size - 4 - header) / cell_size) {
            unknown_layout(code, (uint32_t)version, sub, size - 4, "response cell count");
            continue;
        }
        layout_seen(code, version, sub, size - 4);
        /* The B192 v56 and B195 v57 field capture retains the 52-byte
         * per-cell response layout used by the older measurement subpackets. */
        int measured = !connected || legacy || version == 57;
        emit_lte_neighbors(code, earfcn, version, sub + header, count, cell_size,
                           measured ? LTE_NEIGHBOR_RESPONSE : LTE_NEIGHBOR_IDENTITY);
    }
}

/* --- 0xB96A NR ML1 Searcher FW Cell Meas Confirm --- */
struct nr_meas_window { uint32_t arfcn; int cells_off, count; };
enum { NR_MEAS_WINDOW_LIMIT = 5 * 7 };

static int b96a_raster_windows(const uint8_t *b, int n, uint32_t version, int cell_size,
                               struct nr_meas_window *windows) {
    int off = 24, window_count = 0;
    if (n < off) return -1;
    int max_rasters = version == 0x20006 ? 5 : 4;
    int max_cells = version == 0x20006 ? 12 : 48;
    int window_count_shift = version == 0x2000F ? 55 : 54;
    int rasters = b[16] & 7;
    if (rasters > max_rasters) return -1;
    for (int raster = 0; raster < rasters; raster++) {
        if (n - off < 24) return -1;
        int count = (rd64(b + off + 16) >> window_count_shift) & 7;
        off += 24;
        for (int window = 0; window < count; window++) {
            if (n - off < 8) return -1;
            uint32_t channel = rd32(b + off);
            int cells = (rd16(b + off + 4) >> 4) & 0x3F;
            off += 8;
            if ((cells && (!channel || channel > 3279165)) || cells > max_cells || cells > (n - off) / cell_size) return -1;
            windows[window_count++] = (struct nr_meas_window){ channel, off, cells };
            off += cells * cell_size;
        }
    }
    return off == n ? window_count : -1;
}

/* In flat 2.14/2.15 packets, the header identifies the measured PCI. */
static int b96a_flat_windows(const uint8_t *b, int n, struct nr_meas_window *windows) {
    int off = 48, count = 0;
    if (n < off) return -1;
    while (off < n) {
        if (n - off < 8 || count == NR_MEAS_WINDOW_LIMIT) return -1;
        uint32_t channel = rd32(b + off);
        int cells = (b[off + 4] >> 4) & 0xF;
        off += 8;
        if ((cells && (!channel || channel > 3279165)) || cells > (n - off) / 36) return -1;
        windows[count++] = (struct nr_meas_window){ channel, off, cells };
        off += cells * 36;
    }
    return count;
}

/* 0xB96D: NR measurement candidates, v3.5.
   Only the 60-byte single-candidate form is decoded, because that is the only
   form with two mutually consistent samples in the reference capture: they
   carry at offset 20 the SSB ARFCN of each of the two known carriers (633984
   and 627264) and at offset 36 PCI 899, the PCI those two carriers shared.
   Every other length stays a raw probe sample plus layout_seen: the candidate
   block length varies (38 / 60 / 102 bytes) and the 102-byte record's second
   block has no ARFCN/PCI at the same offsets, so a fixed record size would be
   a guess.
   The list includes the serving carriers themselves: these are cells the modem
   is about to measure, not measured neighbours, and no measurement value is
   present. */
static void parse_nr_b96d(const uint8_t *b, int n) {
    if (n < 4) return;
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    uint32_t ver = ((uint32_t)rel_maj << 16) | (uint32_t)rel_min;
    layout_seen(0xB96D, ver, b, n);
    if (rel_min != 5 || rel_maj != 3 || n != 60) return;
    long arfcn = (long)rd32(b + 20);
    int pci = (int)rd16(b + 36);
    if (arfcn < 1 || arfcn > 3279165 || pci > 1007) return;
    struct jb j; jb_init(&j, "nr_meas_candidate");
    jb_add(&j, ",\"src\":\"0xB96D\",\"rat\":\"NR\",\"ver\":\"3.5\",\"candidate\":0,\"arfcn\":%ld,\"pci\":%d",
           arfcn, pci);
    jb_emit(&j);
}

static void parse_nr_b96a(const uint8_t *b, int n) {
    if (n < 4) { unknown_layout(0xB96A, 0, b, n, "short header"); return; }
    uint32_t version = rd32(b);
    layout_seen(0xB96A, version, b, n);
    int cell_size = 32, window_count = -1, packet_pci = -1;
    struct nr_meas_window windows[NR_MEAS_WINDOW_LIMIT];
    switch (version) {
    case 0x20006: case 0x20008: case 0x2000A: case 0x2000D: case 0x2000E: case 0x2000F: break;
    default: unknown_layout(0xB96A, version, b, n, "version"); return;
    }
    if (version != 0x2000E) {
        if (version == 0x2000F) cell_size = 36;
        window_count = b96a_raster_windows(b, n, version, cell_size, windows);
        if (version == 0x2000D && window_count < 0) {
            cell_size = 36;
            window_count = b96a_raster_windows(b, n, version, cell_size, windows);
        }
    }
    if (window_count < 0 && (version == 0x2000E || version == 0x2000F)) {
        cell_size = 36;
        window_count = b96a_flat_windows(b, n, windows);
        if (window_count >= 0) {
            packet_pci = (rd16(b + 17) >> 5) & 0x3FF;
            if (packet_pci > 1007) window_count = -1;
        }
    }
    if (window_count < 0) {
        unknown_layout(0xB96A, version, b, n, "raster/window lengths or identity");
        return;
    }

    int candidates = 0, cells_with_sinr = 0, invalid_sinr = 0;
    for (int w = 0; w < window_count; w++) {
        const struct nr_meas_window *window = &windows[w];
        candidates += window->count;
        struct jb j; jb_init(&j, "nr_neighbor_sinr");
        jb_add(&j, ",\"rat\":\"NR\",\"src\":\"B96A\",\"ver\":\"%u.%u\",\"arfcn\":%u,\"cells\":[",
               version >> 16, version & 0xFFFF, window->arfcn);
        int emitted = 0;
        for (int i = 0; i < window->count; i++) {
            const uint8_t *cell = b + window->cells_off + i * cell_size;
            uint32_t identity = rd32(cell);
            int pci = packet_pci >= 0 ? packet_pci : (int)((identity >> 16) & 0x3FF);
            if (pci > 1007) continue;
            int rx0 = (int16_t)rd16(cell + 12), rx1 = (int16_t)rd16(cell + 14);
            if (rx0 < -23 * 128 || rx0 > 40 * 128) rx0 = INT16_MIN;
            if (rx1 < -23 * 128 || rx1 > 40 * 128) rx1 = INT16_MIN;
            int snr = rx0 > rx1 ? rx0 : rx1;
            if (snr == INT16_MIN) { invalid_sinr++; continue; }
            jb_add(&j, "%s{\"pci\":%d,\"sinr\":%.3f", emitted++ ? "," : "", pci, snr / 128.0);
            if (packet_pci < 0) jb_i(&j, "ssb", identity >> 26);
            jb_add(&j, "}");
        }
        if (emitted) { jb_add(&j, "]"); jb_emit(&j); }
        cells_with_sinr += emitted;
    }
    neighbor_decoded(0xB96A, candidates, 0, 0, cells_with_sinr, invalid_sinr);
}

/* --- 0xB97F NR ML1 measurement database update --- */
static int b97f_cell_count(const uint8_t *layer, int count_at, int use_index) {
    int count = layer[count_at];
    if (use_index && (count == 0 || count == 0xFF)) {
        int fallback = layer[count_at == 4 ? 5 : 8];
        if (fallback != 0xFF) return fallback;
    }
    return count == 0xFF ? 0 : count;
}

static int b97f_layout_fits(const uint8_t *b, int n, int off, int nlayers,
                            int lsz, int bsz, int count_at, int use_index) {
    for (int layer = 0; layer < nlayers; layer++) {
        if (n - off < lsz) return 0;
        const uint8_t *lb = b + off;
        uint32_t arfcn = rd32(lb);
        int serving_pci = rd16(lb + 6), cells = b97f_cell_count(lb, count_at, use_index);
        if (!arfcn || arfcn > 3279165 || (serving_pci > 1007 && serving_pci != 0xFFFF) || cells > 64) return 0;
        off += lsz;
        for (int cell = 0; cell < cells; cell++) {
            if (n - off < 16 || rd16(b + off) > 1007) return 0;
            unsigned beams = b[off + 4];
            if (beams > 64 || beams > (unsigned)(n - off - 16) / bsz) return 0;
            off += 16 + beams * bsz;
        }
    }
    if (n - off > 3 && !(rd32(b) == 0x30000 && n - off == 84)) return 0;
    while (off < n) if (b[off++] != 0) return 0;
    return 1;
}

static int b97f_neighbor_beam(const uint8_t *beams, unsigned count, int stride) {
    if (count == 1) return rd16(beams);
    int best = -1, tied = 0;
    double best_rsrp = -156.0;
    for (unsigned i = 0; i < count; i++) {
        const uint8_t *beam = beams + i * stride;
        int ssb = rd16(beam);
        double rsrp = q7(rd32(beam + stride - 16));
        if (ssb >= 64 || rsrp <= -156.0 || rsrp > -31.0) continue;
        if (rsrp > best_rsrp) {
            best = ssb;
            best_rsrp = rsrp;
            tied = 0;
        } else if (rsrp == best_rsrp && ssb != best) {
            tied = 1;
        }
    }
    return tied ? -1 : best;
}

static void parse_nr_b97f(const uint8_t *b, int n) {
    if (n < 20) { unknown_layout(0xB97F, 0, b, n, "short header"); return; }
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    uint32_t version = rd32(b);
    int nlayers, off, lsz, bsz, guess = 0;
    if (rel_maj == 2 && rel_min == 7) { nlayers = b[4]; off = 16; lsz = 32; bsz = 44; }
    else if (rel_maj == 2 && (rel_min == 9 || rel_min == 10)) { nlayers = b[8]; off = 20; lsz = 32; bsz = rel_min == 10 ? 84 : 44; }
    else if (rel_maj == 3) { nlayers = b[8]; off = 20; lsz = 40; bsz = 84; guess = rel_min != 0; }
    else { unknown_layout(0xB97F, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n, "version"); return; }
    if (nlayers <= 0 || nlayers > 16) { unknown_layout(0xB97F, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n, "num_layers"); return; }
    int count_at = rel_maj == 2 && rel_min == 7 ? 4 : 5, use_index = 0;
    int matched = 0;
    for (; use_index <= 1 && !matched; use_index++) {
        if (b97f_layout_fits(b, n, off, nlayers, lsz, bsz, count_at, use_index)) {
            matched = 1;
        } else if (rel_maj == 2 && count_at == 5 &&
                   b97f_layout_fits(b, n, off, nlayers, lsz, bsz, 4, use_index)) {
            /* Some 2.9/2.10 modems retain the 2.7 carrier field order. */
            count_at = 4;
            matched = 1;
        }
    }
    if (!matched) { unknown_layout(0xB97F, version, b, n, "carrier/cell/beam layout"); return; }
    use_index--;
    layout_seen(0xB97F, version, b, n);
    for (int L = 0; L < nlayers; L++) {
        const uint8_t *lb = b + off;
        long arfcn = rd32(lb);
        int ncells = b97f_cell_count(lb, count_at, use_index);
        int spci = rd16(lb + 6), sssb = lb[count_at == 4 ? 8 : 9];
        double layer_rsrp = q7(rd32(lb + 12));
        double rx0 = NA_F, rx1 = NA_F;
        off += lsz;
        int nonserv = (spci == 0xFFFF);
        struct jb j; jb_init(&j, "nr_meas");
        if (nonserv) jb_add(&j, ",\"src\":\"B97F\",\"layer\":%d,\"arfcn\":%ld,\"freq_mhz\":%.2f,\"serving\":0", L, arfcn, nr_freq(arfcn));
        else {
            jb_add(&j, ",\"src\":\"B97F\",\"layer\":%d,\"arfcn\":%ld,\"freq_mhz\":%.2f,\"pci\":%d", L, arfcn, nr_freq(arfcn), spci);
            if (sssb < 64) jb_i(&j, "ssb", sssb);
        }
        double srsrp = NA_F, srsrq = NA_F;
        jb_add(&j, ",\"cells\":[");
        int first = 1, neighbors = 0, power_count = 0, quality_count = 0;
        for (int c = 0; c < ncells; c++) {
            const uint8_t *cb = b + off;
            int pci = rd16(cb);
            unsigned nb = cb[4];
            double rp = q7(rd32(cb + 8)), rq = q7(rd32(cb + 12));
            if (rp == -156.0) rp = NA_F;
            if (rq == -43.0) rq = NA_F;
            if (pci == spci && sssb < 64) {
                /* The serving beam contains RX0/1. The layer header contains other RX chains. */
                for (uint32_t i = 0; i < nb; i++) {
                    const uint8_t *beam = cb + 16 + i * bsz;
                    if (rd16(beam) != sssb) continue;
                    rx0 = q7(rd32(beam + 20));
                    rx1 = q7(rd32(beam + 24));
                    break;
                }
            }
            off += 16 + nb * bsz;
            if (pci == spci && srsrp <= NA_F + 1) { srsrp = rp; srsrq = rq; }
            if (pci != spci && rp == NA_F && rq == NA_F) continue;
            if (pci != spci) { neighbors++; power_count += rp != NA_F; quality_count += rq != NA_F; }
            jb_add(&j, "%s{\"pci\":%d", first ? "" : ",", pci);
            jb_f(&j, "rsrp", rp); jb_f(&j, "rsrq", rq);
            if (pci != spci && !guess && nb) {
                int ssb = b97f_neighbor_beam(cb + 16, nb, bsz);
                if (ssb >= 0 && ssb < 64) jb_i(&j, "ssb", ssb);
            }
            jb_add(&j, "}");
            first = 0;
        }
        jb_add(&j, "]");
        if (!nonserv) {
            if (!guess && rx0 > -156 && rx0 < -20) jb_f(&j, "rsrp_rx0", rx0);
            if (!guess && rx1 > -156 && rx1 < -20) jb_f(&j, "rsrp_rx1", rx1);
            jb_f(&j, "rsrp", srsrp > NA_F + 1 ? srsrp : layer_rsrp);
            jb_f(&j, "rsrq", srsrq);
        }
        jb_add(&j, ",\"ver\":\"%d.%d\"", rel_maj, rel_min);
        if (guess) jb_add(&j, ",\"guess\":1");
        jb_emit(&j);
        if (!guess && !nonserv && (L == 0 || g_nr.arfcn == arfcn)) {
            serving_update(&g_nr, spci, arfcn, "B97F");
            g_nr.rsrp = srsrp > NA_F + 1 ? srsrp : layer_rsrp; g_nr.rsrq = srsrq;
            g_nr.t_meas = mono_ms(); snprintf(g_nr.src, sizeof(g_nr.src), "B97F");
        }
        if (!guess) neighbor_decoded(0xB97F, neighbors, power_count, quality_count, 0, 0);
    }
}

/* --- 0xB822 NR MIB (only PCI/ARFCN for state) --- */
static void parse_nr_mib(const uint8_t *b, int n) {
    if (n < 14) return;
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    (void)rel_min;
    /* SCAT: v0.x/v2.x '<HI' pci + nrarfcn at 4; v3.x? keep conservative */
    int pci = rd16(b + 4); long arfcn = rd32(b + 6);
    if (rel_maj > 3 || pci > 1007 || arfcn <= 0 || arfcn > 3279165) { unknown_layout(0xB822, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n, "sanity"); return; }
    struct jb j; jb_init(&j, "nr_mib");
    jb_add(&j, ",\"pci\":%d,\"arfcn\":%ld,\"ver\":\"%d.%d\"", pci, arfcn, rel_maj, rel_min);
    jb_emit(&j);
}

/* ------------------------------------------------------------------ */
/* 1.3 NR SINR / PDSCH parsers.                                         */
/* Layout sources (see static2/static_logcode_analysis.md):             */
/*  - MobileInsight dm_collector_c (B975 v2.1, B8DD v7, B888 v2.2)       */
/* No device sample yet -> every value here is tagged "tentative":1 and  */
/* cross-checked (PCI == serving PCI, RSRP close to B97F) before use.    */
/* ------------------------------------------------------------------ */
static inline int32_t rds32(const uint8_t *p) { return (int32_t)rd32(p); }

/* Linear SNR: convert the maximum valid Q10 sample (6..0x9C4000) to dB. */
static double snr_q10_max(const uint8_t *p, int n, int stride, int *nvalid, int *nbad) {
    int32_t best = 0; *nvalid = 0; *nbad = 0;
    for (int i = 0; i < n; i++) {
        int32_t v = rds32(p + i * stride);
        if (v == 0) continue;
        if (v >= 6 && v <= 0x9C4000) { (*nvalid)++; if (v > best) best = v; }
        else (*nbad)++;
    }
    if (best <= 0) return NA_F;
    return 10.0 * log10((double)best / 1024.0);
}

static void nr_set_sinr(double v, const char *src, int prio, int pci) {
    if (v < -23.0 || v > 40.0) return;
    if (pci >= 0 && g_nr.pci != NA_I && pci != g_nr.pci) return;
    int64_t now = mono_ms();
    /* Prefer B975 (3), then B8D8 (2), then B8DD (1). Lower priority can replace a sample after 3 s. */
    if (g_nr.t_sinr && prio < g_nr.sinr_prio && now - g_nr.t_sinr < 3000) return;
    g_nr.sinr = v; g_nr.t_sinr = now; g_nr.sinr_prio = prio;
    snprintf(g_nr.sinr_src, sizeof(g_nr.sinr_src), "%s", src);
}

static int64_t g_snr_line_t_by_sim[DIAG_SIM_STATES][8];
#define g_snr_line_t (g_snr_line_t_by_sim[g_cur_sim])
static int snr_throttle(int idx) {
    int64_t now = mono_ms();
    if (g_snr_line_t[idx] && now - g_snr_line_t[idx] < 1000) return 0;
    g_snr_line_t[idx] = now; return 1;
}

/* --- 0xB975 NR ML1 Serving Cell Beam Management --- */
/* 1.4: version-dispatched layouts (body offsets incl. the 4-byte version word).
   MobileInsight v2.1 documents RSRP at 12 and RSRQ at 16, without an SNR field.
   1.2        : pci@4(10b) rsrp@20 rsrq@24 snr@32 (Q16 linear)
   1.3/1.4/1.5: pci@4(10b) rsrp@12 rsrq@16 snr@24 (Q16 linear)
   2.1        : pci@4(10b) rsrp@12 rsrq@16 snr@24 (s32 /128 dB)
   other 2.x  : try the 2.1 layout, tagged tentative
   other      : old heuristic (both Q16 layouts), tagged tentative                                 */
static void parse_nr_b975(const uint8_t *b, int n) {
    if (n < 40) return;
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    uint32_t ver = ((uint32_t)rel_maj << 16 | (uint32_t)rel_min);
    layout_seen(0xB975, ver, b, n);
    static const int L[3][4] = { { 12, 16, 24, 0 }, { 20, 24, 32, 0 }, { 12, 16, 24, 1 } };  /* rsrp, rsrq, snr, snr_is_db128 */
    int cand[2], nc = 0, tentative = 0;
    if (rel_maj == 1 && rel_min >= 3 && rel_min <= 5) cand[nc++] = 0;
    else if (rel_maj == 1 && rel_min == 2) cand[nc++] = 1;
    else if (rel_maj == 2 && rel_min == 1) cand[nc++] = 2;
    else if (rel_maj >= 2) { cand[nc++] = 2; tentative = 1; }
    else { cand[nc++] = 0; cand[nc++] = 1; tentative = 1; }
    for (int c = 0; c < nc; c++) {
        int k = cand[c];
        if (n < L[k][2] + 4) continue;
        int pci = rd16(b + 4) & 0x3ff;
        double rsrp = rds32(b + L[k][0]) / 128.0, rsrq = rds32(b + L[k][1]) / 128.0;
        if (rsrp < -156 || rsrp > -31 || rsrq < -43 || rsrq > 20) continue;
        if (g_nr.pci != NA_I && pci != g_nr.pci) continue;
        if (tentative && g_nr.rsrp > NA_F + 1 && fabs(rsrp - g_nr.rsrp) > 12) continue;
        double snr;
        if (L[k][3]) { int32_t sv = rds32(b + L[k][2]); snr = (sv == 0 || sv == (int32_t)0x80000000) ? NA_F : sv / 128.0; }
        else { uint32_t sl = rd32(b + L[k][2]); snr = sl ? 10.0 * log10(sl / 65536.0) : NA_F; }
        if (snr > NA_F + 1 && (snr < -23 || snr > 40)) { if (tentative) continue; snr = NA_F; }
        if (snr_throttle(0)) {
            struct jb j; jb_init(&j, "nr_snr");
            jb_add(&j, ",\"src\":\"B975\",\"pci\":%d,\"layout\":\"%s\",\"ver\":\"%d.%d\",\"tentative\":%d", pci,
                   k == 0 ? "v1.3-1.5" : k == 1 ? "v1.2" : "v2.1", rel_maj, rel_min, tentative);
            jb_f(&j, "rsrp", rsrp); jb_f(&j, "rsrq", rsrq); jb_f(&j, "sinr", snr);
            jb_emit(&j);
        }
        if (!tentative && snr > NA_F + 1) nr_set_sinr(snr, "B975", 3, pci);
        return;
    }
}

static void emit_nr_snr(const char *source, uint32_t version, int pci, long arfcn, int carrier,
                        int trs, const uint8_t *samples, int stride, int throttle) {
    int valid, invalid;
    double snr = snr_q10_max(samples, 4, stride, &valid, &invalid);
    if (!valid || snr < -23.0 || snr > 40.0) return;
    if (carrier != 0 || pci != g_nr.pci || arfcn != g_nr.arfcn || pci < 0 || arfcn <= 0) return;
    if (snr_throttle(throttle)) {
        struct jb j;
        jb_init(&j, "nr_snr");
        jb_add(&j, ",\"rat\":\"NR\",\"src\":\"%s\",\"pci\":%d,\"arfcn\":%ld,\"rs\":\"%s\",\"carrier\":%d,\"ver\":\"%u.%u\",\"tentative\":0",
               source, pci, arfcn, trs ? "TRS" : "SSB", carrier, version >> 16, version & 0xffff);
        jb_f(&j, "sinr", snr);
        for (int i = 0; i < 4; i++) {
            int32_t sample = rds32(samples + i * stride);
            if (sample >= 6 && sample < 0x9C4000)
                jb_add(&j, ",\"sinr_rx%d\":%.2f", i, 10.0 * log10(sample / 1024.0));
        }
        jb_emit(&j);
    }
    if (!trs) nr_set_sinr(snr, source, !strcmp(source, "B8D8") ? 2 : 1, pci);
}

/* --- 0xB8D8 NR LL1 LOG Serving SNR --- */
struct scc_sinr_stats { unsigned long seen, filtered, invalid, limited, emitted; int64_t last_emit; };
static struct scc_sinr_stats g_scc_sinr[DIAG_SIM_STATES][16];

static void append_scc_sinr_stats(struct jb *j) {
    static const char columns[] =
        ",\"b8d8_scc\":{\"columns\":[\"sim\",\"cc\",\"seen\",\"filtered\",\"invalid\",\"rate_limited\",\"emitted\",\"last_emit_age_ms\"],\"rows\":[";
    int emitted_rows = 0, omitted = 0;
    int64_t now = mono_ms();
    for (int sim = 0; sim < DIAG_SIM_STATES; sim++) for (int cc = 1; cc < 16; cc++) {
        const struct scc_sinr_stats *s = &g_scc_sinr[sim][cc];
        if (!s->seen) continue;
        char row[256];
        int length = snprintf(row, sizeof(row), "%s[%d,%d,%lu,%lu,%lu,%lu,%lu,%lld]",
            emitted_rows ? "," : "", sim < DIAG_SIM_COUNT ? sim + 1 : 0, cc,
            s->seen, s->filtered, s->invalid, s->limited, s->emitted,
            s->last_emit ? (long long)(now - s->last_emit) : -1LL);
        /* Keep the status JSON complete, including the optional truncation marker and root brace. */
        int header = emitted_rows ? 0 : (int)sizeof(columns) - 1;
        if (length < 0 || length >= (int)sizeof(row) ||
            j->n + header + length + 32 >= (int)sizeof(j->b) - 2) {
            omitted++;
            continue;
        }
        if (!emitted_rows) jb_add(j, "%s", columns);
        jb_add(j, "%s", row);
        emitted_rows++;
    }
    if (emitted_rows) jb_add(j, "]%s}", omitted ? ",\"truncated\":true" : "");
}

static void parse_nr_b8d8(const uint8_t *b, int n) {
    if (n < 4) return;
    uint32_t version = rd32(b);
    layout_seen(0xB8D8, version, b, n);
    int sample_at, trs = 0;
    switch (version) {
    case 0x20000: case 0x30000: sample_at = 8; break;
    case 0x20001: case 0x20002: case 0x20003: case 0x30001: case 0x30002:
        sample_at = 12;
        break;
    default: unknown_layout(0xB8D8, version, b, n, "serving SNR version"); return;
    }
    if (n < sample_at + 16) { unknown_layout(0xB8D8, version, b, n, "serving SNR length"); return; }
    /* 1.5: layout checked against NR measurementReport SINR in run3.
       u32@4: bits0-15 slot counter, bits16-25 PCI, bits26-31 carrier index (0 = PCC)
       u32@8 bit0: 0 = SSB (-> serving "SSB SINR"), 1 = TRS/CSI-RS
       snr[4] s32@12, Q10 linear, valid 6..0x9C4000; SINR = 10log10(max/1024), [-23,40]
       run3: 33 MR samples, SSB max-rx vs MR serving SINR bias +1.1 dB, median abs diff 2.4 dB */
    uint32_t h = rd32(b + 4);
    int pci = (int)((h >> 16) & 0x3ff), carrier = (int)((h >> 26) & 0x3f);
    if (sample_at == 12) trs = b[8] & 1;
    if (carrier != 0) {
        /* 3.2 SCC frames carry CC and PCI but no ARFCN. Join to the live config in the app. */
        if (carrier >= 16) return;
        struct scc_sinr_stats *stats = &g_scc_sinr[g_cur_sim][carrier];
        stats->seen++;
        if (version != 0x30002 || n != 28 || pci > 1007 || trs) { stats->filtered++; return; }
        int valid, invalid;
        double snr = snr_q10_max(b + 12, 4, 4, &valid, &invalid);
        if (!valid || snr < -23.0 || snr > 40.0) { stats->invalid++; return; }
        int64_t now = mono_ms();
        if (stats->last_emit && now - stats->last_emit < 500) { stats->limited++; return; }
        stats->last_emit = now;
        stats->emitted++;
        struct jb j; jb_init(&j, "nr_snr");
        jb_add(&j, ",\"rat\":\"NR\",\"src\":\"B8D8\",\"ver\":\"3.2\",\"rs\":\"SSB\","
                   "\"pci\":%d,\"carrier\":%d,\"tentative\":0", pci, carrier);
        jb_f(&j, "sinr", snr);
        jb_emit(&j);
        return;
    }
    emit_nr_snr("B8D8", version, pci, g_nr.arfcn, carrier, trs, b + sample_at, 4, trs ? 4 : 1);
}

/* --- 0xB8DD NR LL1 FW Serving FTL --- */
/* 1.4: version 7 (u32 == 7), using bit positions also documented in MobileInsight v7:
   bitstream @4: skip14, cell id 10b (bits 14..23), rs type 1b (bit 24, 0=SSB 1=TRS), skip7, carrier 8b (bits 32..39),
   skip16, skip8, 10x50b + 12b reserved -> snr[4] u32 @76, Q10 linear, SINR = 10*log10(max/1024).
   Other versions: try offsets 68, 80 (stride 8), and 76. Emit SINR only if exactly one candidate passes. */
static void parse_nr_b8dd(const uint8_t *b, int n) {
    if (n < 24) return;
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    uint32_t ver = rd32(b);
    layout_seen(0xB8DD, ver, b, n);
    /* Exact 3.11 layout: serving carrier slot, TRS flag, four Q10 chains
       12 bytes apart. This version carries a slot index instead of PCI. */
    if (ver == 0x3000b) {
        if (n != 644) { unknown_layout(0xB8DD, ver, b, n, "serving FTL length"); return; }
        int carrier = b[8] & 7, trs = b[4] & 1;
        emit_nr_snr("B8DD", ver, g_nr.pci, g_nr.arfcn, carrier, trs, b + 80, 12, trs ? 5 : 2);
        return;
    }
    uint64_t h = rd64(b + 4);
    int trs = (int)((h >> 24) & 1);
    int pci = (int)((h >> 14) & 0x3ff);
    if (ver == 7) {
        if (n != 544) { unknown_layout(0xB8DD, ver, b, n, "serving FTL length"); return; }
        emit_nr_snr("B8DD", ver, pci, rd32(b + 92), 0, trs, b + 76, 4, trs ? 5 : 2);
        return;
    }
    int carrier = (int)((h >> 32) & 0x3f);
    static const int C[3][2] = { { 68, 4 }, { 80, 8 }, { 76, 4 } };
    int ok = -1, nok = 0; double snr = NA_F, cv[3] = { NA_F, NA_F, NA_F };
    for (int k = 0; k < 3; k++) {
        if (n < C[k][0] + 3 * C[k][1] + 4) continue;
        int nv, nb; double v = snr_q10_max(b + C[k][0], 4, C[k][1], &nv, &nb);
        if (!nb && nv) { if (ok < 0) { ok = k; snr = v; } cv[k] = v; nok++; }
    }
    if (ok < 0) return;
    if (snr_throttle(2)) {
        struct jb j; jb_init(&j, "nr_snr");
        jb_add(&j, ",\"src\":\"B8DD\",\"pci\":%d,\"rs\":\"%s\",\"carrier\":%d,\"ver\":\"%d.%d\",\"tentative\":1",
               pci, trs ? "TRS" : "SSB", carrier, rel_maj, rel_min);
        if (nok == 1) jb_f(&j, "sinr", snr);
        jb_f(&j, "cand68", cv[0]); jb_f(&j, "cand80s8", cv[1]); jb_f(&j, "cand76", cv[2]);
        jb_emit(&j);
    }
}

/* --- 0xB888 NR MAC PDSCH Stats (MobileInsight v2.2 layout) --- */
/* B888 NR5G ML1 PDSCH status. Counters are cumulative per carrier; 1.5 emits ~1 s deltas (BLER, Mbps).
   v2.2 (MobileInsight): header 28 bytes, nrec = byte 15. v3.0/3.1: header 20 bytes, nrec = byte 7.
   SM8550 v3.0 capture: byte 8 is timing data, not the carrier count; all 7231 rows validate at byte 7.
   record (72 B): carrier word, slots, decodes, crc_pass, crc_fail, retx, ack_as_nack, harq_fail;
                  v3.1's carrier word has flags above the low byte (e.g. 0x00010000 for CC 0);
                  u64 pass_bytes @32, fail_bytes @40, tb_bytes @48 (= pass+fail), pad @56, retx_bytes @64 */
struct pdsch_acc { int valid; uint32_t slots, dec, pass, fail, retx; uint64_t pbytes, tb_bytes, padding; };
static struct {
    struct pdsch_acc prev[8], base[8];
    int64_t time;
    int pci;
    long arfcn;
    uint32_t version;
} g_pd_by_sim[DIAG_SIM_STATES];
#define g_pd_prev (g_pd_by_sim[g_cur_sim].prev)
#define g_pd_base (g_pd_by_sim[g_cur_sim].base)
#define g_pd_t (g_pd_by_sim[g_cur_sim].time)
#define g_pd_pci (g_pd_by_sim[g_cur_sim].pci)
#define g_pd_arfcn (g_pd_by_sim[g_cur_sim].arfcn)
#define g_pd_version (g_pd_by_sim[g_cur_sim].version)
static void parse_nr_b888(const uint8_t *b, int n) {
    if (n < 28) return;
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    layout_seen(0xB888, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n);
    int hdr, nrec;
    if (rel_maj == 2 && rel_min == 2) { hdr = 28; nrec = b[15]; }
    else if (rel_maj == 3 && (rel_min == 0 || rel_min == 1)) { hdr = 20; nrec = b[7]; }
    else { unknown_layout(0xB888, ((uint32_t)rel_maj << 16 | (uint32_t)rel_min), b, n, "version"); return; }
    uint32_t version = rd32(b);
    int nrec_used = nrec;
    if (nrec <= 0 || nrec > 8 || hdr + nrec * 72 != n) {
        /* A fixed-capacity table can contain more rows than its active count.
         * Keep rejecting invalid counts, partial rows and truncated tables. */
        int derived = n > hdr ? (n - hdr) / 72 : 0;
        int usable = n > hdr && (n - hdr) % 72 == 0 && derived >= 1 && derived <= 8;
        if (usable && nrec <= 8 && derived > nrec) {
            nrec_used = derived;
        } else {
            unknown_layout(0xB888, version, b, n, "PDSCH counters length");
            return;
        }
    }
    unsigned seen = 0;
    for (int r = 0; r < nrec_used; r++) {
        const uint8_t *p = b + hdr + r * 72;
        uint32_t cc = version == 0x30001 ? p[0] : rd32(p);
        if (cc > 7 || (seen & (1u << cc))) {
            unknown_layout(0xB888, version, b, n, "PDSCH counters carrier");
            return;
        }
        uint64_t pass = rd64(p + 32), fail = rd64(p + 40), total = rd64(p + 48);
        if (rel_maj == 3 && (pass > total || fail != total - pass)) {
            unknown_layout(0xB888, version, b, n, "PDSCH counters total");
            return;
        }
        seen |= 1u << cc;
    }
    int64_t now = pkt_now_ms();
    if (!g_pd_t || now < g_pd_t || now - g_pd_t > 6000 || g_pd_pci != g_nr.pci ||
        g_pd_arfcn != g_nr.arfcn || g_pd_version != version) {
        memset(g_pd_prev, 0, sizeof(g_pd_prev));
        memset(g_pd_base, 0, sizeof(g_pd_base));
        g_pd_pci = g_nr.pci;
        g_pd_arfcn = g_nr.arfcn;
        g_pd_version = version;
        g_pd_t = now;
    }
    if (nrec_used != nrec) layout_variant(0xB888, version, n, nrec_used);
    for (int cc = 0; cc < 8; cc++) {
        if (!(seen & (1u << cc))) g_pd_prev[cc].valid = g_pd_base[cc].valid = 0;
    }
    for (int r = 0; r < nrec_used; r++) {
        const uint8_t *p = b + hdr + r * 72;
        uint32_t cc = version == 0x30001 ? p[0] : rd32(p);
        struct pdsch_acc a = { 1, rd32(p + 4), rd32(p + 8), rd32(p + 12), rd32(p + 16), rd32(p + 20),
            rd64(p + 32), rd64(p + 48), rd64(p + 56) };
        struct pdsch_acc *pv = &g_pd_prev[cc];
        if (pv->valid && (a.dec < pv->dec || a.retx < pv->retx ||
            a.pass < pv->pass || a.fail < pv->fail || a.pbytes < pv->pbytes ||
            a.tb_bytes < pv->tb_bytes || a.padding < pv->padding)) {
            g_pd_base[cc].valid = 0;
        }
        if (!g_pd_base[cc].valid) g_pd_base[cc] = a;
        *pv = a;
    }
    int64_t dt = now - g_pd_t;
    if (dt < 1000) return;
    struct jb j; jb_init(&j, "nr_pdsch");
    jb_add(&j, ",\"src\":\"B888\",\"rat\":\"NR\",\"ver\":\"%d.%d\",\"dt_ms\":%lld", rel_maj, rel_min, (long long)dt);
    if (g_pd_pci >= 0 && g_pd_arfcn > 0) {
        jb_i(&j, "pci", g_pd_pci);
        jb_i(&j, "arfcn", g_pd_arfcn);
    }
    jb_add(&j, ",\"recs\":[");
    int first = 1;
    for (int cc = 0; cc < 8; cc++) {
        struct pdsch_acc *pv = &g_pd_prev[cc], *bs = &g_pd_base[cc];
        if (!pv->valid || !bs->valid) continue;
        uint32_t dp = pv->pass - bs->pass, df = pv->fail - bs->fail, dd = pv->dec - bs->dec, dr = pv->retx - bs->retx, ds = pv->slots - bs->slots;
        uint64_t db = pv->pbytes - bs->pbytes;
        jb_add(&j, "%s{\"cc\":%d,\"slots\":%u,\"decodes\":%u,\"crc_pass\":%u,\"crc_fail\":%u,\"retx\":%u,\"pass_bytes\":%llu",
               first ? "" : ",", cc, ds, dd, dp, df, dr, (unsigned long long)db);
        jb_f(&j, "bler_pct", (dp + df) ? 100.0 * df / (dp + df) : NA_F);
        if (dd && dr <= dd) jb_f(&j, "retx_pct", 100.0 * dr / dd);
        jb_f(&j, "mbps", db * 0.008 / dt);
        uint64_t padding = pv->padding - bs->padding;
        if (padding <= db) jb_f(&j, "mac_mbps", (db - padding) * 0.008 / dt);
        uint64_t tb_delta = pv->tb_bytes - bs->tb_bytes;
        if (tb_delta >= db) jb_f(&j, "phy_tb_mbps", tb_delta * 0.008 / dt);
        jb_add(&j, "}");
        first = 0;
        *bs = *pv;
    }
    jb_add(&j, "]");
    g_pd_t = now;
    if (!first) jb_emit(&j);
}

/* LTE scheduling layouts checked against qcom-band-menu qbm_layouts.h. The
   X80 capture also verifies DL v50, UL v162 and PUSCH power v51. */
struct lte_schedule_carrier {
    unsigned tb, fail, rb_sum, layers, grants, mcs_sum, mcs_count, power_count, retransmissions;
    unsigned modulation[6];
    int power_sum;
    uint64_t bytes, crc_pass_bytes;
};

enum lte_schedule_kind { LTE_DL, LTE_UL, LTE_POWER, LTE_UL_TX, LTE_PUCCH_POWER, LTE_PUCCH_TX, LTE_SCHEDULE_KINDS };

struct lte_schedule_window {
    int64_t start, last;
    int pci, channel, version;
    struct lte_schedule_carrier carrier[8];
};
static struct lte_schedule_window g_lte_schedule_by_sim[DIAG_SIM_STATES][LTE_SCHEDULE_KINDS];
#define g_lte_schedule (g_lte_schedule_by_sim[g_cur_sim])

static void lte_schedule_emit(struct lte_schedule_window *window, enum lte_schedule_kind kind, int64_t now) {
    static const char *const types[] = {
        "lte_dl_sched", "lte_ul_sched", "lte_ul_pwr", "lte_ul_tx", "lte_pucch_power", "lte_pucch_tx"
    };
    static const char *const sources[] = { "B173", "B139", "B16E", "B16D", "B16F", "B13C" };
    static const char *const modulation[] = { "BPSK", "QPSK", "16QAM", "64QAM", "256QAM", "1024QAM" };
    int64_t dt = now - window->start;
    struct jb j;
    jb_init(&j, types[kind]);
    jb_add(&j, ",\"rat\":\"LTE\",\"src\":\"%s\",\"ver\":%d,\"dt_ms\":%lld",
           sources[kind], window->version, (long long)dt);
    if (window->pci >= 0 && window->channel >= 0) {
        jb_i(&j, "pci", window->pci);
        jb_i(&j, "earfcn", window->channel);
    }
    jb_add(&j, ",\"cc\":[");
    int first = 1;
    for (int cc = 0; cc < 8; cc++) {
        const struct lte_schedule_carrier *a = &window->carrier[cc];
        if (!a->tb && !a->power_count) continue;
        jb_add(&j, "%s{\"cc\":%d", first ? "" : ",", cc);
        first = 0;
        if (kind == LTE_POWER) {
            jb_f(&j, "pusch_dbm", (double)a->power_sum / a->power_count);
        } else if (kind == LTE_PUCCH_POWER || kind == LTE_PUCCH_TX) {
            jb_f(&j, "pucch_dbm", (double)a->power_sum / a->power_count);
        } else if (kind == LTE_UL_TX) {
            if (a->power_count) jb_f(&j, "pucch_dbm", (double)a->power_sum / a->power_count);
            if (a->mcs_count) jb_f(&j, "mcs_avg", (double)a->mcs_sum / a->mcs_count);
            if (a->tb) jb_f(&j, "retx_pct", 100.0 * a->retransmissions / a->tb);
        } else {
            jb_i(&j, "tb", a->tb);
            jb_f(&j, "rb_avg", (double)a->rb_sum / a->tb);
            jb_f(&j, "phy_tb_mbps", a->bytes * 0.008 / dt);
            if (kind == LTE_DL) {
                jb_f(&j, "bler_pct", 100.0 * a->fail / a->tb);
                jb_f(&j, "mac_crc_tb_mbps", a->crc_pass_bytes * 0.008 / dt);
                if (a->mcs_count) jb_f(&j, "mcs_avg", (double)a->mcs_sum / a->mcs_count);
                if (a->grants) jb_f(&j, "layers_avg", (double)a->layers / a->grants);
            } else if (window->version == 162) {
                jb_f(&j, "retx_pct", 100.0 * a->retransmissions / a->tb);
                if (a->power_count) jb_f(&j, "pusch_dbm", (double)a->power_sum / a->power_count);
            }
            int mode = 0;
            for (int i = 1; i < 6; i++) if (a->modulation[i] > a->modulation[mode]) mode = i;
            if (a->modulation[mode]) {
                jb_add(&j, ",\"mod\":\"%s\",\"mod_hist\":[%u,%u,%u,%u,%u,%u]", modulation[mode],
                       a->modulation[1], a->modulation[2], a->modulation[3], a->modulation[4],
                       a->modulation[5], a->modulation[0]);
            }
        }
        jb_add(&j, "}");
    }
    jb_add(&j, "]");
    if (!first) jb_emit(&j);
}

/* --- 0xB126 LTE PDSCH demapper config and 0xB184 LTE CA metrics ---
   Per-version bit positions are protocol facts cross-checked against the
   table published by qcom-band-menu (GPL-3.0). The tables, decoders and
   emitters below were written from those facts; no GPL code was copied.
   Payload-relative positions are in bits; field positions marked "rec" are
   relative to the start of one record. */

struct lte_b126_layout {
    uint8_t ver;
    int carrier_at, carrier_bits;   /* carrier slot; absent: slot 0 */
    int count_at, count_bits;       /* record count; absent: 1 */
    int rec_start, rec_bits;        /* payload bits before the first record / record size */
    int rnti_at, rnti_bits, tx_at, tx_bits, rx_at, rx_bits;   /* rec */
    int rank_at, rank_bits, scheme_at, scheme_bits;           /* rec */
};

static const struct lte_b126_layout k_lte_b126_layouts[] = {
    {   1, 0, 0, 0, 0, 0, 416, 48, 4, 56, 2, 58, 1, 62, 2, 59, 3 },
    {   2, 0, 0, 0, 0, 0, 448, 48, 4, 56, 2, 58, 1, 62, 2, 59, 3 },
    {  22, 0, 0, 0, 0, 0, 416, 48, 4, 56, 2, 58, 1, 62, 2, 59, 3 },
    {  23, 0, 0, 0, 0, 0, 416, 48, 4, 56, 2, 58, 1, 62, 2, 328, 4 },
    { 103, 0, 0, 0, 0, 0, 448, 48, 4, 56, 2, 58, 2, 62, 2, 328, 4 },
    { 122, 0, 0, 0, 0, 0, 480, 48, 4, 54, 2, 56, 2, 60, 2, 326, 4 },
    { 123, 0, 0, 0, 0, 0, 480, 48, 4, 54, 2, 56, 2, 60, 2, 326, 4 },
    { 124, 0, 0, 0, 0, 0, 480, 48, 4, 54, 2, 56, 2, 60, 2, 326, 4 },
    { 144, 8, 4, 12, 8, 64, 448, 23, 4, 27, 2, 29, 2, 50, 2, 60, 4 },
    { 161, 8, 4, 12, 8, 64, 416, 23, 4, 27, 2, 29, 2, 50, 2, 60, 4 },
    { 162, 8, 4, 12, 8, 64, 352, 14, 4, 18, 2, 20, 2, 32, 2, 42, 4 },
    { 163, 8, 4, 12, 8, 64, 384, 14, 4, 18, 2, 20, 2, 32, 2, 42, 4 },
    { 164, 8, 4, 12, 8, 64, 416, 347, 4, 14, 2, 16, 2, 32, 2, 41, 4 },
    { 165, 8, 4, 12, 8, 64, 448, 347, 4, 14, 2, 16, 2, 32, 2, 41, 4 },
};

/* Antenna codes as reported by the demapper: 0 = unknown for TX. */
static const int k_lte_tx_antennas[4] = { 1, 2, 4, 0 };
static const int k_lte_rx_antennas[4] = { 1, 2, 3, 4 };

struct lte_b126_sample { int carrier, rnti, tx_code, rx_code, rank, scheme; };

static int lte_b126_decode(const uint8_t *b, int n, struct lte_b126_sample *out, int max,
                           uint8_t *ver_out) {
    if (n < 1) return -1;
    const struct lte_b126_layout *l = NULL;
    for (size_t i = 0; i < sizeof(k_lte_b126_layouts) / sizeof(k_lte_b126_layouts[0]); i++)
        if (k_lte_b126_layouts[i].ver == b[0]) { l = &k_lte_b126_layouts[i]; break; }
    if (!l) return -1;
    *ver_out = l->ver;
    if ((l->carrier_bits && l->carrier_at + l->carrier_bits > n * 8) ||
        (l->count_bits && l->count_at + l->count_bits > n * 8)) return -1;
    int carrier = l->carrier_bits ? (int)lebits(b, l->carrier_at, l->carrier_bits) : 0;
    int count = l->count_bits ? (int)lebits(b, l->count_at, l->count_bits) : 1;
    int size = l->rec_bits / 8, pos = l->rec_start / 8;
    if (count <= 0 || size <= 0 || pos + size > n) return 0;
    int done = 0;
    for (int r = 0; r < count && done < max && pos + size <= n; r++, pos += size) {
        const uint8_t *rec = b + pos;
        struct lte_b126_sample *s = &out[done++];
        s->carrier = carrier;
        s->rnti = (int)lebits(rec, l->rnti_at, l->rnti_bits);
        s->tx_code = (int)lebits(rec, l->tx_at, l->tx_bits);
        s->rx_code = (int)lebits(rec, l->rx_at, l->rx_bits);
        s->rank = (int)lebits(rec, l->rank_at, l->rank_bits);
        s->scheme = (int)lebits(rec, l->scheme_at, l->scheme_bits);
    }
    return done;
}

struct lte_b184_layout {
    uint8_t ver;
    int count_at, count_bits;               /* payload: SCell count */
    int sc_start, sc_bits, pcell_at;        /* payload bits */
    int state_add;                          /* legacy 0/1 enum -> modern 1/2 */
    int p_earfcn_at, p_earfcn_bits, p_pci_at, p_pci_bits;
    int p_band_at, p_band_bits, p_bw_at, p_bw_bits;
    int s_earfcn_at, s_earfcn_bits, s_pci_at, s_pci_bits;
    int s_band_at, s_band_bits, s_bw_at, s_bw_bits;
    int s_state_at, s_state_bits, s_slot_at, s_slot_bits;
};

static const struct lte_b184_layout k_lte_b184_layouts[] = {
    {  1, 16, 8,  128,  64,  64, 1,
       0, 32, 32, 16, 48, 8,  0, 0,
       0, 32, 32, 16, 48, 8,  0, 0, 56, 8,  0, 0 },
    { 24, 16, 8,  160,  96,  64, 1,
       0, 32, 32, 16, 48, 8, 56, 8,
       0, 32, 32, 16, 48, 8, 56, 8, 64, 8,  0, 0 },
    { 25, 16, 8,  160,  96,  64, 0,
       0, 32, 32, 16, 48, 8, 56, 8,
       0, 32, 32, 16, 48, 8, 56, 8, 64, 8,  0, 0 },
    { 40, 16, 8,  160,  96,  64, 0,
       0, 32, 32, 16, 48, 8, 56, 8,
       0, 32, 32, 16, 48, 8, 56, 8, 64, 8, 88, 8 },
    { 48, 16, 8,  160,  96,  64, 0,
       0, 32, 32, 16, 48, 8, 56, 8,
       0, 32, 32, 16, 48, 8, 56, 8, 64, 8, 88, 8 },
    { 49, 16, 8,  160,  96,  64, 0,
       0, 32, 32, 16, 48, 8, 56, 8,
       0, 32, 32, 16, 48, 8, 56, 8, 64, 8, 88, 8 },
    { 50, 16, 8, 2624, 672,  64, 0,
       0, 32, 32, 16, 48, 8, 56, 8,
       0, 32, 32, 16, 48, 8, 56, 8, 64, 8, 88, 8 },
    { 51, 16, 8, 2624, 672,  64, 0,
       0, 32, 32, 16, 48, 8, 56, 8,
       0, 32, 32, 16, 48, 8, 56, 8, 64, 8, 88, 8 },
};

/* Normalized downlink carrier state: 0 absent, 1 deactivated, 2 activated. */
struct lte_ca_cell { int slot; long earfcn; int pci, band, bw_raw, state; };

static int lte_b184_decode(const uint8_t *b, int n, struct lte_ca_cell *out, int max,
                           uint8_t *ver_out) {
    if (n < 2) return -1;
    const struct lte_b184_layout *l = NULL;
    for (size_t i = 0; i < sizeof(k_lte_b184_layouts) / sizeof(k_lte_b184_layouts[0]); i++)
        if (k_lte_b184_layouts[i].ver == b[0]) { l = &k_lte_b184_layouts[i]; break; }
    if (!l) return -1;
    *ver_out = l->ver;
    int sc_bytes = l->sc_bits / 8;
    if (l->count_at + l->count_bits > n * 8) return -1;
    int count = (int)lebits(b, l->count_at, l->count_bits);
    if (count < 0 || count > 32 || sc_bytes <= 0) return -1;
    int pc = l->pcell_at / 8;
    if (pc + 8 > n || max < 1) return -1;
    const uint8_t *p = b + pc;
    int done = 0;
    out[done].slot = 0;
    out[done].earfcn = l->p_earfcn_bits ? (long)lebits(p, l->p_earfcn_at, l->p_earfcn_bits) : -1;
    out[done].pci = l->p_pci_bits ? (int)lebits(p, l->p_pci_at, l->p_pci_bits) : -1;
    out[done].band = l->p_band_bits ? (int)lebits(p, l->p_band_at, l->p_band_bits) : -1;
    out[done].bw_raw = l->p_bw_bits ? (int)lebits(p, l->p_bw_at, l->p_bw_bits) : -1;
    out[done].state = 2;                    /* the PCell is active while listed */
    done++;
    int start = l->sc_start / 8;
    if (start + count * sc_bytes > n) return -1;
    for (int i = 0; i < count && done < max; i++) {
        const uint8_t *c = b + start + i * sc_bytes;
        /* Some versions name the SCell's own carrier slot: during a swap a
           lone SCell can be listed first with slot 2. */
        int slot = l->s_slot_bits ? (int)lebits(c, l->s_slot_at, l->s_slot_bits) : i + 1;
        if (slot < 1 || slot >= 8) slot = i + 1;
        if (slot >= 8) continue;
        int duplicate = 0;
        for (int k = 0; k < done; k++) if (out[k].slot == slot) duplicate = 1;
        if (duplicate) { slot = i + 1; if (slot >= 8) continue; }
        struct lte_ca_cell *e = &out[done++];
        e->slot = slot;
        e->earfcn = l->s_earfcn_bits ? (long)lebits(c, l->s_earfcn_at, l->s_earfcn_bits) : -1;
        e->pci = l->s_pci_bits ? (int)lebits(c, l->s_pci_at, l->s_pci_bits) : -1;
        e->band = l->s_band_bits ? (int)lebits(c, l->s_band_at, l->s_band_bits) : -1;
        e->bw_raw = l->s_bw_bits ? (int)lebits(c, l->s_bw_at, l->s_bw_bits) : -1;
        int st = l->s_state_bits ? (int)lebits(c, l->s_state_at, l->s_state_bits) + l->state_add : -1;
        e->state = (st >= 0 && st <= 2) ? st : -1;
    }
    return done;
}

/* 0xB184 bandwidth reuses lte_bw_mhz: an RB count or a 0-5 index. */

/* Rank / antenna window: one second per report, like the scheduling windows. */
struct lte_rank_acc {
    unsigned n, rank_sum, rank_hist[4], scheme_hist[16];
    int tx, rx;
};

struct lte_rank_window {
    int64_t start, last;
    int version, pci, channel;
    struct lte_rank_acc cc[8];
};

static struct lte_rank_window g_lte_rank_by_sim[DIAG_SIM_STATES];
#define g_lte_rank (g_lte_rank_by_sim[g_cur_sim])

static void lte_rank_emit(struct lte_rank_window *w, int64_t now) {
    struct jb j;
    jb_init(&j, "lte_rank");
    jb_add(&j, ",\"rat\":\"LTE\",\"src\":\"B126\",\"ver\":%d,\"dt_ms\":%lld",
           w->version, (long long)(now - w->start));
    if (w->pci >= 0 && w->channel >= 0) {
        jb_i(&j, "pci", w->pci);
        jb_i(&j, "earfcn", w->channel);
    }
    jb_add(&j, ",\"cc\":[");
    int first = 1;
    for (int cc = 0; cc < 8; cc++) {
        const struct lte_rank_acc *a = &w->cc[cc];
        if (!a->n) continue;
        jb_add(&j, "%s{\"cc\":%d,\"n\":%u", first ? "" : ",", cc, a->n);
        first = 0;
        /* Rank 0 means "not reported"; it is counted in the histogram only. */
        unsigned reported = a->rank_hist[1] + a->rank_hist[2] + a->rank_hist[3];
        if (reported) jb_f(&j, "rank_avg", (double)a->rank_sum / reported);
        jb_add(&j, ",\"rank_hist\":[%u,%u,%u,%u]", a->rank_hist[0], a->rank_hist[1],
               a->rank_hist[2], a->rank_hist[3]);
        int mode = 0;
        for (int i = 1; i < 16; i++) if (a->scheme_hist[i] > a->scheme_hist[mode]) mode = i;
        if (a->scheme_hist[mode]) jb_i(&j, "scheme", mode);
        if (a->tx) jb_i(&j, "tx", a->tx);
        if (a->rx) jb_i(&j, "rx", a->rx);
        jb_add(&j, "}");
    }
    jb_add(&j, "]");
    if (!first) jb_emit(&j);
}

static void parse_lte_b126(const uint8_t *b, int n) {
    struct lte_b126_sample samples[8];
    uint8_t version = 0;
    int count = lte_b126_decode(b, n, samples, 8, &version);
    if (count < 0) { unknown_layout(0xB126, n ? b[0] : 0, b, n, "LTE demapper version"); return; }
    layout_seen(0xB126, version, b, n);
    if (!count) return;
    int64_t now = pkt_now_ms();
    struct lte_rank_window *w = &g_lte_rank;
    int reset = !w->start || now < w->last || now - w->last > 6000 ||
        w->version != version || w->pci != g_lte.pci || w->channel != g_lte.arfcn;
    if (reset || now - w->start >= 1000) {
        if (!reset) lte_rank_emit(w, now);
        memset(w, 0, sizeof(*w));
        w->start = now;
        w->version = version;
        w->pci = g_lte.pci;
        w->channel = g_lte.arfcn;
    }
    w->last = now;
    for (int i = 0; i < count; i++) {
        const struct lte_b126_sample *s = &samples[i];
        if (s->rnti > 1) continue;              /* C-RNTI and SPS C-RNTI only */
        struct lte_rank_acc *a = &w->cc[s->carrier & 7];
        a->n++;
        if (s->rank > 0 && s->rank < 4) {
            a->rank_sum += (unsigned)s->rank;
        }
        a->rank_hist[s->rank & 3]++;
        if (s->scheme < 16) a->scheme_hist[s->scheme]++;
        if (s->tx_code < 4 && k_lte_tx_antennas[s->tx_code])
            a->tx = k_lte_tx_antennas[s->tx_code];
        if (s->rx_code < 4) a->rx = k_lte_rx_antennas[s->rx_code];
    }
}

static struct { unsigned long long sig; int have_sig; int64_t emit_ms; } g_lte_ca_by_sim[DIAG_SIM_STATES];
#define g_lte_ca_sig (g_lte_ca_by_sim[g_cur_sim].sig)
#define g_lte_ca_have_sig (g_lte_ca_by_sim[g_cur_sim].have_sig)
#define g_lte_ca_emit_ms (g_lte_ca_by_sim[g_cur_sim].emit_ms)

/* 0xB184 can be sent every slot: emit on any change, otherwise once a second. */
static void parse_lte_b184(const uint8_t *b, int n) {
    struct lte_ca_cell cells[33];
    uint8_t version = 0;
    int count = lte_b184_decode(b, n, cells, 33, &version);
    if (count < 0) { unknown_layout(0xB184, n ? b[0] : 0, b, n, "LTE CA metrics version"); return; }
    layout_seen(0xB184, version, b, n);
    if (!count) return;
    unsigned long long sig = 1469598103934665603ULL;
    for (int i = 0; i < count; i++) {
        const struct lte_ca_cell *c = &cells[i];
        unsigned long long v = (unsigned long long)(c->slot & 7) |
            ((unsigned long long)(c->earfcn < 0 ? 0xffffffffu : (unsigned)c->earfcn) << 3) ^
            ((unsigned long long)(c->pci + 1) << 35) ^
            ((unsigned long long)(c->band + 1) << 45) ^
            ((unsigned long long)(c->bw_raw + 1) << 54) ^
            ((unsigned long long)(c->state + 1) << 60);
        sig ^= v;
        sig *= 1099511628211ULL;
    }
    int64_t now = pkt_now_ms();
    if (g_lte_ca_have_sig && sig == g_lte_ca_sig &&
        now >= g_lte_ca_emit_ms && now - g_lte_ca_emit_ms < 1000) return;
    g_lte_ca_sig = sig;
    g_lte_ca_have_sig = 1;
    g_lte_ca_emit_ms = now;
    struct jb j;
    jb_init(&j, "lte_ca");
    /* The PCell (always cells[0]) also names the serving cell so consumers can
       drop a list captured before the last handover. */
    jb_add(&j, ",\"rat\":\"LTE\",\"src\":\"B184\",\"ver\":%d", version);
    if (cells[0].pci >= 0) jb_i(&j, "pci", cells[0].pci);
    if (cells[0].earfcn >= 0) jb_i(&j, "earfcn", cells[0].earfcn);
    jb_add(&j, ",\"cells\":[");
    for (int i = 0; i < count; i++) {
        const struct lte_ca_cell *c = &cells[i];
        jb_add(&j, "%s{\"slot\":%d,\"role\":\"%s\"", i ? "," : "", c->slot,
               c->slot ? "scell" : "pcell");
        if (c->earfcn >= 0) jb_i(&j, "earfcn", c->earfcn);
        if (c->pci >= 0) jb_i(&j, "pci", c->pci);
        if (c->band > 0) jb_i(&j, "band", c->band);
        double bw = lte_bw_mhz(c->bw_raw);
        if (bw > 0) jb_f(&j, "bw_mhz", bw);
        if (c->state >= 0) jb_i(&j, "state", c->state);
        jb_add(&j, "}");
    }
    jb_add(&j, "]");
    jb_emit(&j);
}

static struct lte_schedule_carrier *lte_schedule_window(enum lte_schedule_kind kind, int version) {
    struct lte_schedule_window *window = &g_lte_schedule[kind];
    int64_t now = pkt_now_ms();
    int reset = !window->start || now < window->last || now - window->last > 6000 ||
        window->version != version || window->pci != g_lte.pci || window->channel != g_lte.arfcn;
    if (reset || now - window->start >= 1000) {
        if (!reset) lte_schedule_emit(window, kind, now);
        memset(window, 0, sizeof(*window));
        window->start = now;
        window->version = version;
        window->pci = g_lte.pci;
        window->channel = g_lte.arfcn;
    }
    window->last = now;
    return window->carrier;
}

static void parse_lte_b173(const uint8_t *b, int n) {
    if (n < 4) return;
    int version = b[0], count = b[1];
    layout_seen(0xB173, version, b, n);
    int size, tb_at = 12, tb_size = 12, size_at = 4, size_bits = 16, mod_at = 8;
    switch (version) {
    case 5: case 16: case 17: case 18: case 19:
        size = version == 17 ? 32 : version >= 18 ? 36 : 20;
        tb_at = version >= 18 ? 8 : 6;
        tb_size = version >= 17 ? 12 : 6;
        size_at = 2; size_bits = 14; mod_at = 0;
        break;
    case 6: case 24: case 25: case 32: case 33: case 34: case 35:
        size = version == 35 ? 32 : 24;
        tb_at = version == 35 ? 12 : 6;
        tb_size = 8; size_at = 2; size_bits = version == 6 ? 14 : 16; mod_at = 6;
        break;
    case 36: case 37: case 38: case 39: case 40: case 48: case 49: case 50:
        size = 40;
        break;
    default: unknown_layout(0xB173, version, b, n, "LTE DL schedule version"); return;
    }
    if (4 + count * size != n) { unknown_layout(0xB173, version, b, n, "LTE DL schedule length"); return; }
    int layer_at = version == 50 ? 2 : (version == 18 || version == 19) ? 5 : 3;
    struct lte_schedule_carrier *carrier = lte_schedule_window(LTE_DL, version);
    for (int i = 0; i < count; i++) {
        const uint8_t *record = b + 4 + i * size;
        int layers = record[layer_at], blocks = record[layer_at + 1];
        if (blocks > 2) continue;
        struct lte_schedule_carrier *a = &carrier[record[layer_at + 2] & 7];
        int scheduled = 0;
        for (int t = 0; t < blocks; t++) {
            const uint8_t *tb = record + tb_at + t * tb_size;
            if ((tb[1] & 15) > 1) continue;  /* C-RNTI and SPS C-RNTI */
            unsigned bytes = lebits(tb, size_at * 8, size_bits);
            int mcs = tb[size_at + 2], rb = tb[size_at + 3];
            if (!bytes || rb < 1 || rb > 110) continue;
            a->tb++;
            a->bytes += bytes;
            if (tb[0] & 0x80) a->crc_pass_bytes += bytes;
            else a->fail++;
            a->rb_sum += rb;
            int modulation = mod_at ? tb[mod_at] : 0;
            if (modulation >= 2 && modulation <= 10 && !(modulation & 1)) a->modulation[modulation / 2]++;
            if (mcs < 29 && !(mcs == 28 && modulation == 2)) {
                a->mcs_sum += mcs;
                a->mcs_count++;
            }
            scheduled = 1;
        }
        if (scheduled && layers >= 1 && layers <= 8) {
            a->layers += layers;
            a->grants++;
        }
    }
}

/* Periodic wideband CQI (PUCCH) and aperiodic wideband CQI (PUSCH).
   Layouts follow MobileInsight's LTE PHY CSI feedback dissectors. */
static void parse_lte_csf(uint16_t code, const uint8_t *b, int n) {
    if (n < 1) return;
    int version = b[0];
    layout_seen(code, version, b, n);
    int size = 0, cc_bit, cqi_bit, mode_bit, rank = 0;
    if (code == 0xB14D && version == 164) {
        /* Types 2 and 4 carry wideband CQI feedback. The v164
           samples have an extra low bit before this CQI field. */
        size = 36;
        if (n == size) {
            int type = lebits(b, 34, 4);
            if (type != 2 && type != 4) return;
        }
        cc_bit = 22;
        cqi_bit = 52;
        mode_bit = 64;
    } else if (code == 0xB14D) {
        switch (version) {
        case 22: size = 8; break;
        case 24: case 43: case 101: case 102: case 103: size = 12; break;
        case 142: size = 16; break;
        }
        if (size && n == size) {
            int type = version == 142 ? lebits(b, 34, 4) :
                version == 22 ? lebits(b, 27, 2) : lebits(b, 25, 4);
            if (type != (version == 22 ? 1 : 2)) return;
        }
        cc_bit = version == 142 ? 22 : 54;
        cqi_bit = version == 142 ? 51 : 42;
        mode_bit = version == 142 ? 64 : 58;
    } else if (version == 164) {
        /* v163 carrier, rank and CW0 prefix, validated by v164 samples. */
        size = 60;
        cc_bit = 22;
        cqi_bit = 47;
        mode_bit = 72;
        if (n == size) {
            if (lebits(b, 32, 3) > 4) return;
            rank = lebits(b, 36, 2) + 1;
        }
    } else {
        switch (version) {
        case 22: case 23: case 42: case 101: case 102: size = 36; break;
        case 103: size = 37; break;
        case 142: size = 40; break;
        }
        cc_bit = version == 142 ? 22 : (size - 1) * 8;
        cqi_bit = version == 142 ? 47 : 37;
        mode_bit = version == 142 ? 72 : 60;
        if (size && n == size) {
            if (version == 103) rank = lebits(b, 26, 2) + 1;
            if (version == 142) rank = lebits(b, 36, 2) + 1;
        }
    }
    if (!size || n != size) { unknown_layout(code, version, b, n, "LTE CSI feedback layout"); return; }
    if (lebits(b, 8, 4) > 9 || g_lte.pci < 0 || g_lte.arfcn < 0 ||
        !g_lte.t_seen || mono_ms() - g_lte.t_seen > 3000) return;
    int cc = lebits(b, cc_bit, 4), cqi = lebits(b, cqi_bit, 4);
    static struct { int64_t last[2][16]; int pci; long arfcn; } history[DIAG_SIM_STATES];
    if (history[g_cur_sim].pci != g_lte.pci || history[g_cur_sim].arfcn != g_lte.arfcn) {
        memset(history[g_cur_sim].last, 0, sizeof(history[g_cur_sim].last));
        history[g_cur_sim].pci = g_lte.pci;
        history[g_cur_sim].arfcn = g_lte.arfcn;
    }
    int64_t now = mono_ms();
    int64_t *last_report = &history[g_cur_sim].last[code == 0xB14E][cc];
    if (*last_report && now - *last_report < 500) return;
    *last_report = now;
    struct jb j; jb_init(&j, "lte_csf");
    jb_add(&j, ",\"rat\":\"LTE\",\"src\":\"0x%04X\",\"ver\":%d,\"pci\":%d,\"earfcn\":%ld,\"cc\":%d,\"cqi\":%d",
           code, version, g_lte.pci, g_lte.arfcn, cc, cqi);
    if (rank) jb_i(&j, "rank", rank);
    static const char *const modes[] = {
        NULL, "Single port", "Tx diversity", "Open-loop SM", "Closed-loop SM", "MU-MIMO",
        "Closed-loop Rank 1", "Single port (port 5)"
    };
    unsigned mode = lebits(b, mode_bit, 4);
    if (mode > 0 && mode < sizeof(modes) / sizeof(modes[0])) jb_add(&j, ",\"tx_mode\":\"%s\"", modes[mode]);
    jb_emit(&j);
}

static void parse_lte_b139(const uint8_t *b, int n) {
    if (n < 8) return;
    int version = b[0], count = lebits(b, 17, 5);
    layout_seen(0xB139, version, b, n);
    int size, rb_bit = 47, mod_bit = 160, mod_width = 2, drop_bit = 240;
    switch (version) {
    case 101: case 103: case 121: case 122: size = 68; rb_bit = 46; break;
    case 102: case 123: size = 68; break;
    case 124: size = 84; break;
    case 125: size = 80; rb_bit = 46; break;
    case 141: case 142: size = 84; mod_bit = 162; mod_width = 3; drop_bit = 241; break;
    case 143: case 144: case 145: case 161: case 162: case 163:
        size = 100; mod_bit = 290; mod_width = 3; drop_bit = 369; break;
    default: unknown_layout(0xB139, version, b, n, "LTE UL schedule version"); return;
    }
    if (8 + count * size != n) { unknown_layout(0xB139, version, b, n, "LTE UL schedule length"); return; }
    struct lte_schedule_carrier *carrier = lte_schedule_window(LTE_UL, version);
    for (int i = 0; i < count; i++) {
        const uint8_t *record = b + 8 + i * size;
        unsigned bytes = rd16(record + 8), rb = lebits(record, rb_bit, 7);
        if (!bytes || rb < 1 || rb > 110 || lebits(record, drop_bit, 1)) continue;
        struct lte_schedule_carrier *a = &carrier[record[2] & 3];
        a->tb++;
        a->bytes += bytes;
        a->rb_sum += rb;
        unsigned modulation = lebits(record, mod_bit, mod_width);
        if (modulation < 6) a->modulation[modulation]++;
        if (version == 162) {
            a->retransmissions += lebits(record, 23, 5) != 0; /* ReTxIndex */
            int power = (int)lebits(record, 370, 7);
            if (power & 64) power -= 128;
            if (power >= -50 && power <= 35) {
                a->power_count++;
                a->power_sum += power;
            }
        }
    }
}

static void parse_lte_b16e(const uint8_t *b, int n) {
    if (n < 4) return;
    int version = b[0], count = b[3], size = version == 51 ? 16 : version == 48 || version == 50 ? 12 : 0;
    layout_seen(0xB16E, version, b, n);
    if (!size || 4 + count * size != n) { unknown_layout(0xB16E, version, b, n, "LTE PUSCH power layout"); return; }
    struct lte_schedule_carrier *carrier = lte_schedule_window(LTE_POWER, version);
    for (int i = 0; i < count; i++) {
        const uint8_t *record = b + 4 + i * size;
        int power = (int8_t)lebits(record, 79, 8);
        if (power < -50 || power > 35) continue;
        struct lte_schedule_carrier *a = &carrier[record[0] & 7];
        a->power_count++;
        a->power_sum += power;
    }
}

/* Newer GM Tx reports append a 12-byte carrier aggregation block to some
   records. Validate the complete walk before updating any carrier. */
static void parse_lte_b16d(const uint8_t *b, int n) {
    if (n < 4) return;
    int version = b[0];
    layout_seen(0xB16D, version, b, n);
    int base = version == 49 ? 36 : version == 51 ? 44 : version == 52 ? 48 : 0;
    if (!base) { unknown_layout(0xB16D, version, b, n, "LTE GM Tx version"); return; }
    int pos = 4;
    for (int i = 0; i < b[3]; i++) {
        if (pos + base > n) return;
        int ca = lebits(b + pos, 57, 1);
        if (version == 51 && ca) { unknown_layout(0xB16D, version, b, n, "LTE GM Tx v51 carrier extension"); return; }
        pos += base + 12 * ca;
    }
    if (pos != n) { unknown_layout(0xB16D, version, b, n, "LTE GM Tx length"); return; }
    struct lte_schedule_carrier *carrier = lte_schedule_window(LTE_UL_TX, version);
    pos = 4;
    for (int i = 0; i < b[3]; i++) {
        const uint8_t *r = b + pos;
        int ca = lebits(r, 57, 1);
        pos += base + 12 * ca;
        struct lte_schedule_carrier *a = &carrier[lebits(r, 33, 3)];
        if (lebits(r, 32, 1)) {
            int mcs = lebits(r, 142 + 96 * ca, 5);
            a->tb++;
            a->retransmissions += lebits(r, 119 + 96 * ca, 5) != 0;
            if (mcs <= 28) { a->mcs_count++; a->mcs_sum += mcs; }
        } else if (version != 51) {
            int power = (int8_t)lebits(r, 86 + 96 * ca, 8);
            if (power >= -50 && power <= 35) { a->power_count++; a->power_sum += power; }
        }
    }
}

static void parse_lte_pucch_power(uint16_t code, const uint8_t *b, int n) {
    if (n < 4) return;
    int version = b[0], header, size, count, power_at;
    enum lte_schedule_kind kind;
    if (code == 0xB16F && (version == 48 || version == 49)) {
        /* v48 power control: 12-byte entries. v49's actual power
           agrees with all time-aligned B13C v162 PUCCH transmissions. */
        header = 4; size = 12; count = b[3]; power_at = 10;
        kind = LTE_PUCCH_POWER;
    } else if (code == 0xB13C && version == 162 && n >= 8) {
        header = 8; size = 68; count = lebits(b, 17, 5); power_at = 21;
        kind = LTE_PUCCH_TX;
    } else {
        unknown_layout(code, version, b, n, "LTE PUCCH power version");
        return;
    }
    layout_seen(code, version, b, n);
    if (header + count * size != n) {
        unknown_layout(code, version, b, n, "LTE PUCCH power length");
        return;
    }
    if (g_lte.pci < 0 || g_lte.arfcn < 0 || !g_lte.t_seen || mono_ms() - g_lte.t_seen > 3000) return;
    /* No verified secondary PUCCH identity in these layouts. */
    struct lte_schedule_carrier *a = lte_schedule_window(kind, version);
    for (int i = 0; i < count; i++) {
        const uint8_t *record = b + header + size * i;
        int power = (int8_t)record[power_at];
        if (power < -50 || power > 35) continue;
        a->power_count++;
        a->power_sum += power;
    }
}

/* NR layer totals from CellNinjia's versioned statistics and MobileInsight.
   https://github.com/NEMO-LAB-repo/CellNinjia_Asn1_Library/tree/main/asn1_group
   https://github.com/mobile-insight/mobileinsight-core/tree/master/dm_collector_c */
struct nr_layer_layout {
    uint16_t code;
    uint32_t version;
    const char *layer, *direction;
    int header, count_offset, count_mask, stride, bytes_offset, bytes_width;
};
static const struct nr_layer_layout NR_LAYER_LAYOUTS[] = {
    { 0xB842, 5,       "PDCP", "DL", 18,  4,   0, 116, 20, 4 },
    { 0xB842, 6,       "PDCP", "DL", 18,  4,   0, 122, 18, 4 },
    { 0xB860, 9,       "PDCP", "UL", 76,  5,  31, 128, 40, 4 },
    { 0xB860, 0x3000c, "PDCP", "UL", 76,  5,  31, 216, 104, 4 },
    { 0xB84D, 0x30000, "RLC",  "DL", 68,  4, 255, 100, 94, 4 },
    { 0xB84D, 0x30005, "RLC",  "DL", 564, 4, 255, 108, 102, 4 },
    { 0xB84D, 4,       "RLC",  "DL", 84,  4, 255, 100, 94, 4 },
    { 0xB868, 4,       "RLC",  "UL", 36,  5, 255, 104, 56, 4 },
    { 0xB868, 0x30006, "RLC",  "UL", 36,  5, 255, 160, 56, 4 },
    { 0xB881, 0x30001, "MAC",  "UL", 12,  7, 255,  80,  0, 4 },
    { 0xB881, 0x20000, "MAC",  "UL", 20, 15, 255,  92,  0, 8 },
    { 0xB881, 0x20001, "MAC",  "UL", 20, 15, 255,  96,  0, 8 },
};
enum { LAYER_MAX_RECORDS = 64 };
struct layer_snapshot {
    int64_t time;
    int count;
    uint64_t bytes[LAYER_MAX_RECORDS];
    uint16_t bearer[LAYER_MAX_RECORDS];
};
static struct layer_snapshot g_nr_layer_by_sim[DIAG_SIM_STATES][sizeof(NR_LAYER_LAYOUTS) / sizeof(NR_LAYER_LAYOUTS[0])];
#define g_nr_layer (g_nr_layer_by_sim[g_cur_sim])

static void layer_rate(struct layer_snapshot *previous, const struct layer_snapshot *next,
                       const char *rat, const char *layer, const char *direction, uint16_t code) {
    int64_t dt = next->time - previous->time;
    if (dt == 0 && next->count == previous->count) return;
    int comparable = previous->time && dt > 0 && dt <= 20000 && next->count == previous->count && next->count > 0;
    uint64_t change = 0;
    for (int r = 0; comparable && r < next->count; r++) {
        if (next->bearer[r] != previous->bearer[r] || next->bytes[r] < previous->bytes[r]) {
            comparable = 0;
            break;
        }
        uint64_t bytes = next->bytes[r] - previous->bytes[r];
        if (bytes > (uint64_t)dt * 2500000 - change) comparable = 0;
        else change += bytes;
    }
    *previous = *next;
    if (!comparable) return;
    struct jb j;
    jb_init(&j, "layer_throughput");
    jb_add(&j, ",\"rat\":\"%s\",\"layer\":\"%s\",\"dir\":\"%s\",\"src\":\"0x%04X\",\"dt_ms\":%lld",
           rat, layer, direction, code, (long long)dt);
    jb_f(&j, "mbps", change * 0.008 / dt);
    jb_emit(&j);
}

static void parse_nr_layer_stats(uint16_t code, const uint8_t *b, int n) {
    if (n < 4) return;
    uint32_t version = rd32(b);
    for (size_t i = 0; i < sizeof(NR_LAYER_LAYOUTS) / sizeof(NR_LAYER_LAYOUTS[0]); i++) {
        const struct nr_layer_layout *l = &NR_LAYER_LAYOUTS[i];
        if (l->code != code || l->version != version) continue;
        if (n < l->header) break;
        uint32_t count = l->count_mask ? b[l->count_offset] & l->count_mask : rd32(b + l->count_offset);
        if (count > LAYER_MAX_RECORDS || n != l->header + (int)count * l->stride) break;
        layout_seen(code, version, b, n);
        struct layer_snapshot next = { .time = g_rec_modem_ms ? g_rec_modem_ms : pkt_now_ms(), .count = (int)count };
        for (uint32_t r = 0; r < count; r++) {
            const uint8_t *record = b + l->header + r * l->stride;
            next.bytes[r] = l->bytes_width == 8 ? rd64(record + l->bytes_offset) : rd32(record + l->bytes_offset);
            next.bearer[r] = code == 0xB881 ? (uint8_t)r : record[0];
        }
        layer_rate(&g_nr_layer[i], &next, "NR", l->layer, l->direction, code);
        return;
    }
    unknown_layout(code, version, b, n, "layer byte counter layout");
}

/* Flat LTE statistics layouts verified against the X80 QMDL. DL PDCP uses
   received data PDU bytes and DL RLC uses its trailing received-byte
   counter. UL uses PDCP transmitted data and RLC new data PDU bytes. */
static const struct {
    uint16_t code;
    uint8_t version, header, count_offset, count_mask;
    uint16_t stride;
    uint8_t byte_offset, width, sub_id, sub_version, bearer_offset;
    const char *layer, *direction;
} LTE_LAYER_LAYOUTS[] = {
    { 0xB087, 50, 72, 4, 0xff, 100, 94, 4,   0,  0, 0, "RLC", "DL" },
    { 0xB097, 57, 12, 5, 0x1f,  64,  8, 4,   0,  0, 0, "RLC", "UL" },
    { 0xB0A4, 52, 18, 4, 0xff, 122, 18, 4,   0,  0, 0, "PDCP", "DL" },
    { 0xB0B4, 59, 12, 5, 0x1f, 108, 16, 8,   0,  0, 4, "PDCP", "UL" },
    /* Legacy subpacket layouts from MobileInsight's log_packet definitions. */
    { 0xB087,  1, 17, 8, 0xff, 182, 10, 4,  66,  2, 0, "RLC", "DL" },
    { 0xB087,  1, 17, 8, 0xff, 262, 10, 8,  66,  3, 0, "RLC", "DL" },
    { 0xB097,  1, 13, 8, 0xff, 126, 10, 4,  71,  1, 0, "RLC", "UL" },
    { 0xB0A4,  1, 21, 8, 0xff, 167, 15, 4, 196,  2, 0, "PDCP", "DL" },
    { 0xB0A4,  1, 33, 8, 0xff, 175, 15, 4, 196, 41, 0, "PDCP", "DL" },
    { 0xB0B4,  1, 13, 8, 0xff, 111, 15, 4, 197,  1, 0, "PDCP", "UL" },
    { 0xB0B4,  1, 13, 8, 0xff, 141, 21, 4, 197,  2, 0, "PDCP", "UL" },
    { 0xB0B4,  1, 13, 8, 0xff, 253, 25, 4, 197,  3, 0, "PDCP", "UL" },
    { 0xB0B4,  1, 13, 8, 0xff, 293, 25, 8, 197, 26, 0, "PDCP", "UL" },
};
static struct layer_snapshot g_lte_layer_by_sim[DIAG_SIM_STATES][sizeof(LTE_LAYER_LAYOUTS) / sizeof(LTE_LAYER_LAYOUTS[0])];
#define g_lte_layer (g_lte_layer_by_sim[g_cur_sim])

static void parse_lte_layer_stats(uint16_t code, const uint8_t *b, int n) {
    if (n < 6) return;
    int version = b[0];
    layout_seen(code, version, b, n);
    for (size_t i = 0; i < sizeof(LTE_LAYER_LAYOUTS) / sizeof(LTE_LAYER_LAYOUTS[0]); i++) {
        if (code != LTE_LAYER_LAYOUTS[i].code || version != LTE_LAYER_LAYOUTS[i].version) continue;
        if (LTE_LAYER_LAYOUTS[i].sub_id && (n < 9 || b[1] != 1 || b[4] != LTE_LAYER_LAYOUTS[i].sub_id ||
            b[5] != LTE_LAYER_LAYOUTS[i].sub_version || rd16(b + 6) != n - 4)) continue;
        int count = b[LTE_LAYER_LAYOUTS[i].count_offset] & LTE_LAYER_LAYOUTS[i].count_mask;
        int stride = LTE_LAYER_LAYOUTS[i].stride;
        int header = LTE_LAYER_LAYOUTS[i].header;
        if (count > LAYER_MAX_RECORDS || n != header + count * stride) break;
        struct layer_snapshot next = { .time = g_rec_modem_ms ? g_rec_modem_ms : pkt_now_ms(), .count = count };
        for (int r = 0; r < count; r++) {
            const uint8_t *record = b + header + r * stride;
            const uint8_t *counter = record + LTE_LAYER_LAYOUTS[i].byte_offset;
            next.bearer[r] = rd16(record + LTE_LAYER_LAYOUTS[i].bearer_offset);
            next.bytes[r] = LTE_LAYER_LAYOUTS[i].width == 8 ? rd64(counter) : rd32(counter);
        }
        layer_rate(&g_lte_layer[i], &next, "LTE", LTE_LAYER_LAYOUTS[i].layer, LTE_LAYER_LAYOUTS[i].direction, code);
        return;
    }
    unknown_layout(code, version, b, n, "LTE layer byte counter layout");
}

/* B063 v50 uses a flat list of TBs followed by each TB's SDU descriptors. */
static int lte_mac_dl_v50_bytes(const uint8_t *b, int n, uint64_t *bytes) {
    if (n < 8) return 0;
    int count = rd16(b + 4), pos = 8;
    if (count > (n - pos) / 16) return 0;
    for (int i = 0; i < count; i++) {
        if (n - pos < 16) return 0;
        const uint8_t *tb = b + pos;
        uint32_t size = rd32(tb), padding = rd32(tb + 4);
        if (padding > size) return 0;
        if (((rd32(tb + 8) >> 15) & 3) == 0) *bytes += size - padding;
        int sdus = tb[13];
        pos += 16;
        for (int s = 0; s < sdus; s++) {
            if (n - pos < 12) return 0;
            const uint8_t *sdu = b + pos;
            pos += 12;
            if (sdu[0] & 1) continue; /* fixed-size MAC control element */
            int nlo = rd16(sdu + 9);
            if (nlo > (n - pos) / 4) return 0;
            pos += 4 * nlo;
            if (sdu[8]) {
                int more;
                do {
                    if (n - pos < 4) return 0;
                    more = b[pos] & 1;
                    pos += 4;
                } while (more);
            }
        }
    }
    return pos == n;
}

/* The legacy v7 UL report omits the Sub ID and aligns to 4 bytes. */
struct lte_mac_control { int phr, bsr[4]; unsigned bsr_mask; };

/* LTE UL-SCH headers are followed by fixed control elements before SDUs. */
static void lte_mac_ul_control(const uint8_t *b, int n, struct lte_mac_control *out) {
    uint8_t headers[32];
    int count = 0, pos = 0;
    for (;;) {
        if (pos >= n || count >= (int)sizeof(headers)) return;
        uint8_t header = b[pos++];
        if (header & 0xc0) return; /* Only the ordinary one-byte LCID header. */
        unsigned lcid = header & 31;
        int more = header & 32;
        if (lcid >= 26 && lcid <= 30) headers[count++] = (uint8_t)lcid;
        else if (lcid <= 10) {
            headers[count++] = (uint8_t)lcid;
            if (more) {
                if (pos >= n) return;
                pos += (b[pos] & 0x80) ? 2 : 1;
            }
        } else if (lcid != 31) return;
        if (!more) break;
    }
    for (int i = 0; i < count && headers[i] >= 26; i++) {
        static const int ce_bytes[] = { 1, 2, 1, 1, 3 };
        unsigned lcid = headers[i];
        int size = ce_bytes[lcid - 26];
        if (size > n - pos) return;
        const uint8_t *ce = b + pos;
        pos += size;
        if (lcid == 26 && !(ce[0] & 0xc0)) out->phr = ce[0];
        if (lcid == 28 || lcid == 29) {
            int lcg = ce[0] >> 6;
            out->bsr[lcg] = ce[0] & 63;
            out->bsr_mask = 1u << lcg;
        } else if (lcid == 30) {
            uint32_t packed = ((uint32_t)ce[0] << 16) | ((uint32_t)ce[1] << 8) | ce[2];
            for (int g = 0; g < 4; g++) out->bsr[g] = (packed >> (18 - 6 * g)) & 63;
            out->bsr_mask = 15;
        }
    }
}

static int lte_mac_legacy_bytes(uint16_t code, const uint8_t *b, int n, uint64_t *bytes,
                               struct lte_mac_control *control) {
    int ul = code == 0xB064;
    int version = b[0], sub_version = b[5];
    int v7 = ul && sub_version == 7;
    int header = ul ? (sub_version == 2 ? 14 : 12 + v7) : (sub_version == 4 ? 14 : 12);
    if (version != 1 || b[1] != 1 || b[4] != (ul ? 8 : 7) || rd16(b + 6) != n - 4 ||
        (ul ? sub_version != 1 && sub_version != 2 && !v7 : sub_version != 2 && sub_version != 4)) {
        return 0;
    }
    int pos = 9;
    int rnti_at = ul ? header - 11 : header - 10;
    int tbs_at = header - (ul ? 8 : 6);
    for (int i = 0; i < b[8]; i++) {
        if (pos + header > n) return 0;
        const uint8_t *r = b + pos;
        unsigned size = rd16(r + tbs_at), padding = rd16(r + tbs_at + 3);
        if (padding > size) return 0;
        int logged = r[header - 1];
        if (logged > n - pos - header) return 0;
        if ((r[rnti_at] & 0xf) <= 1) {
            *bytes += size - padding;
            if (v7 && control) lte_mac_ul_control(r + header, logged, control);
        }
        pos += header + logged;
    }
    if (pos > n || n - pos > (v7 ? 3 : 0)) return 0;
    for (; pos < n; pos++) if (b[pos]) return 0;
    return 1;
}

static void emit_lte_mac_control(const struct lte_mac_control *control, int64_t now) {
    static struct { int pci; long earfcn; int64_t last[2]; } history[DIAG_SIM_STATES];
    int pci = history[g_cur_sim].pci;
    long earfcn = history[g_cur_sim].earfcn;
    int64_t *last = history[g_cur_sim].last;
    if (g_lte.pci < 0 || g_lte.arfcn < 0) return;
    if (g_lte.pci != pci || g_lte.arfcn != earfcn) {
        pci = g_lte.pci;
        earfcn = g_lte.arfcn;
        history[g_cur_sim].pci = pci;
        history[g_cur_sim].earfcn = earfcn;
        last[0] = last[1] = 0;
    }
    for (int kind = 0; kind < 2; kind++) {
        if (kind == 0 ? control->phr < 0 : !control->bsr_mask) continue;
        if (last[kind] && now >= last[kind] && now - last[kind] < 200) continue;
        struct jb j;
        jb_init(&j, kind ? "lte_bsr" : "lte_phr");
        jb_add(&j, ",\"rat\":\"LTE\",\"src\":\"B064\",\"pci\":%d,\"arfcn\":%ld", pci, earfcn);
        if (!kind) jb_i(&j, "ph_index", control->phr);
        else for (int g = 0; g < 4; g++) {
            static const char *const groups[] = { "lcg0", "lcg1", "lcg2", "lcg3" };
            if (control->bsr_mask & (1u << g)) jb_i(&j, groups[g], control->bsr[g]);
        }
        jb_emit(&j);
        last[kind] = now;
    }
}

static void parse_lte_mac_tb(uint16_t code, const uint8_t *b, int n) {
    if (n < 8) return;
    int ul = code == 0xB064;
    int version = b[0] == 1 ? 0x100 | b[5] : b[0];
    int v50 = !ul && rd32(b) == 50;
    uint64_t bytes = 0;
    struct lte_mac_control control = { .phr = -1 };
    layout_seen(code, version, b, n);
    if (!(v50 ? lte_mac_dl_v50_bytes(b, n, &bytes) : n >= 9 && lte_mac_legacy_bytes(code, b, n, &bytes, &control))) {
        unknown_layout(code, version, b, n, "LTE MAC transport block layout");
        return;
    }

    struct lte_mac_window {
        int64_t start, last;
        uint64_t bytes;
        int version, pci;
        long earfcn;
    };
    static struct lte_mac_window windows_by_sim[DIAG_SIM_STATES][2];
    struct lte_mac_window *windows = windows_by_sim[g_cur_sim];
    int64_t now = pkt_now_ms();
    if (control.phr >= 0 || control.bsr_mask) emit_lte_mac_control(&control, now);
    if (!windows[ul].start || now < windows[ul].last || now - windows[ul].last > 6000 ||
        windows[ul].version != version || windows[ul].pci != g_lte.pci || windows[ul].earfcn != g_lte.arfcn) {
        windows[ul].start = now;
        windows[ul].bytes = 0;
        windows[ul].version = version;
        windows[ul].pci = g_lte.pci;
        windows[ul].earfcn = g_lte.arfcn;
    }
    windows[ul].last = now;
    int64_t dt = now - windows[ul].start;
    if (dt >= 1000) {
        struct jb j;
        jb_init(&j, "layer_throughput");
        jb_add(&j, ",\"rat\":\"LTE\",\"layer\":\"MAC\",\"dir\":\"%s\",\"src\":\"0x%04X\",\"dt_ms\":%lld",
               ul ? "UL" : "DL", code, (long long)dt);
        if (g_lte.pci >= 0 && g_lte.arfcn >= 0) {
            jb_i(&j, "pci", g_lte.pci);
            jb_i(&j, "earfcn", g_lte.arfcn);
        }
        jb_f(&j, "mbps", windows[ul].bytes * 0.008 / dt);
        jb_emit(&j);
        windows[ul].start = now;
        windows[ul].bytes = 0;
    }
    windows[ul].bytes += bytes;
}

/* ===== 1.7: B8A7 / B825 / B887 / B884 from static analysis (see DiagCap_B887_B884_static_analysis.md) =====
   Layout facts (bit offsets, little-endian bit fields, relative to payload / record / item start, payload includes
   the 4-byte version word) were cross-checked. QBM refers to qcom-band-menu qbm_layouts.h
   (GPLv3; used as a reference for layout facts only, code here is our own).
   "tentative":0 only where two independent sources agree. */

static int pos_fits(int off, int bits, int nbytes) { return off + bits <= nbytes * 8; }

/* --- 0xB8A7 NR5G ML1 CSF report (RI, CRI, CQI, carrier ID; v3.5 matched run3/run4 samples) ---
   The versioned walk lives in nr_csf_window.h and keeps one CQI/Rank window per carrier. */
static struct nr_csf_window g_csf_by_sim[DIAG_SIM_STATES];
#define g_csf (g_csf_by_sim[g_cur_sim])
static void parse_nr_b8a7(const uint8_t *b, int n) {
    struct nr_csf_packet info;
    int rc = nr_csf_feed(&g_csf, b, n, &info);
    if (rc == NR_CSF_SHORT) return;
    if (rc == NR_CSF_VERSION) { unknown_layout(0xB8A7, info.ver, b, n, "version"); return; }
    layout_seen(0xB8A7, info.ver, b, n);
    if (rc == NR_CSF_LENGTH) { unknown_layout(0xB8A7, info.ver, b, n, "length"); return; }
    if (rc != NR_CSF_OK) return;
    int64_t now = mono_ms();
    if (!nr_csf_due(&g_csf, now)) return;
    struct nr_csf_result out[NR_CSF_CCS];
    int count = nr_csf_flush(&g_csf, out, NR_CSF_CCS, now);
    for (int i = 0; i < count; i++) {
        const struct nr_csf_result *r = &out[i];
        struct jb j; jb_init(&j, "nr_csf");
        jb_add(&j, ",\"src\":\"B8A7\",\"ver\":\"%d.%d\",\"tentative\":%d,\"cc\":%d,\"n\":%d,\"rank\":%d,\"cqi_min\":%d,\"cqi_max\":%d",
               info.rel_maj, info.rel_min, (info.ver == 0x30005) ? 0 : 1, r->cc, r->n, r->rank, r->cqi_min, r->cqi_max);
        jb_f(&j, "cqi_avg", r->cqi_avg);
        jb_add(&j, ",\"rank_hist\":[%d,%d,%d,%d],\"reports\":%d,\"rsrp_only\":%d",
               r->rank_hist[0], r->rank_hist[1], r->rank_hist[2], r->rank_hist[3], r->reports, r->rsrp_only);
        jb_emit(&j);
    }
}

/* --- 0xB825 NR5G RRC Configuration Info: serving cell list (QBM table 3.0-3.10; run3/run4 v3.8 hex matches) --- */
struct b825_l { uint32_t ver; int arrays_at, skip0, skip1, cnt_off, cell_bytes, has_scs, bw35; };
static const struct b825_l B825_L[] = {
    { 0x30000, 63, 464, 472, 480, 22, 0, 0 },
    { 0x30001, 71, 528, 536, 544, 23, 1, 0 }, { 0x30002, 71, 528, 536, 544, 23, 1, 0 }, { 0x30003, 71, 528, 536, 544, 23, 1, 1 },
    { 0x30004, 72, 536, 544, 552, 23, 1, 1 }, { 0x30005, 72, 536, 544, 552, 25, 1, 1 }, { 0x30006, 72, 536, 544, 552, 25, 1, 1 },
    { 0x30008, 72, 536, 544, 552, 26, 1, 1 }, { 0x30009, 72, 536, 544, 552, 26, 1, 1 }, { 0x3000a, 72, 536, 544, 552, 29, 1, 1 },
};
enum { B825_MAX_CELLS = 16, B825_KEY_BYTES = 128 + B825_MAX_CELLS * 128 };
/* A row is plausible when its identity, band and width are in range, its CC index is unique, and a band the
   SSB NR-ARFCN alone decides (nr_band_guess) agrees with the reported band. Same-band CCs (n41 + n41) are fine. */
static int b825_rows_plausible(const uint8_t *rows, int nc, const struct b825_l *L) {
    uint32_t seen = 0;
    for (int i = 0; i < nc; i++) {
        const uint8_t *c = rows + i * L->cell_bytes;
        int cc = c[0], pci = rd16(c + 1), band = rd16(c + 15), bwc = c[18];
        long dl = rd32(c + 3), ssb = rd32(c + 11);
        if (cc >= B825_MAX_CELLS || (seen & (1U << cc)) || pci > 1007) return 0;
        if (ssb <= 0 || ssb > 3279165 || dl <= 0 || dl > 3279165) return 0;
        if (band < 1 || band > 1024 || (L->bw35 ? bwc >= 17 : bwc >= 15)) return 0;
        int guessed = nr_band_guess(ssb);
        if (guessed && guessed != band) return 0;
        seen |= 1U << cc;
    }
    return 1;
}
static char g_b825_last_by_sim[DIAG_SIM_STATES][B825_KEY_BYTES];
static int64_t g_b825_emitted_by_sim[DIAG_SIM_STATES];
#define g_b825_last (g_b825_last_by_sim[g_cur_sim])
#define g_b825_emitted (g_b825_emitted_by_sim[g_cur_sim])
static void parse_nr_b825(const uint8_t *b, int n) {
    if (n < 4) return;
    int rel_min = rd16(b), rel_maj = rd16(b + 2);
    uint32_t ver = ((uint32_t)rel_maj << 16 | (uint32_t)rel_min);
    layout_seen(0xB825, ver, b, n);
    const struct b825_l *L = NULL;
    for (size_t i = 0; i < sizeof(B825_L) / sizeof(B825_L[0]); i++) if (B825_L[i].ver == ver) L = &B825_L[i];
    if (!L) { unknown_layout(0xB825, ver, b, n, "version"); return; }
    if (L->arrays_at > n || !pos_fits(L->cnt_off, 8, n)) return;
    int pos = L->arrays_at;
    int s0 = (int)lebits(b, L->skip0, 8), s1 = (int)lebits(b, L->skip1, 8);
    if (s0 > 64 || s1 > 64) {
        unknown_layout(0xB825, ver, b, n, "skip_count");
        return;
    }
    pos += 4 * (s0 + s1);
    int nc = (int)lebits(b, L->cnt_off, 8);
    int scg = ver == 0x30006 ? (int)lebits(b, 560, 8) : 0;
    if (nc > B825_MAX_CELLS || scg > B825_MAX_CELLS || nc + scg > B825_MAX_CELLS ||
        pos + (nc + scg) * L->cell_bytes > n) {
        unknown_layout(0xB825, ver, b, n, "cell_count_or_length");
        return;
    }
    static const int bw_a[] = { 5, 10, 15, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100, 200, 400 };              /* 3.0-3.2 */
    static const int bw_b[] = { 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 200, 400 };      /* 3.3+   */
    int state = b[12];
    /* v3.8 matched run3/run4 hex. v3.6 (SM8650, #130) matched an independent anchor set: one 1-cell sample
       decoded to PCI 18 / SSB 504990 / n41 / 100 MHz / 30 kHz / DL centre 513000, which agrees with that cell's
       B97F layer, MIB (scs 30) and SIB1 (273 RB at 30 kHz, offsetToPointA 30 -> centre 513000). The multi-cell
       stride (25 B, shared with v3.5) is not yet confirmed by a raw CA frame, so every v3.6 row must also pass
       b825_row_plausible(); one implausible row keeps the whole packet tentative. */
    int trusted = ver == 0x30008 || (ver == 0x30006 && nc > 0 && b825_rows_plausible(b + pos, nc, L));
    struct jb j; jb_init(&j, "nr_cfg");
    const int key_at = j.n;
    jb_add(&j, ",\"src\":\"B825\",\"ver\":\"%d.%d\",\"tentative\":%d,\"state\":\"%s\",\"ncells\":%d",
           rel_maj, rel_min,
           (ver == 0x30008 || (ver == 0x30006 && (nc + scg) > 0 &&
                               b825_rows_plausible(b + pos, nc + scg, L))) ? 0 : 1,
           state == 2 ? "connected" : state == 4 ? "idle" : "?", nc + scg);
    if (nc > 0) jb_add(&j, ",\"pci\":%u,\"ssb_arfcn\":%lu", (unsigned)rd16(b + pos + 1), (unsigned long)rd32(b + pos + 11));
    if (ver == 0x30008 && nc > 0) jb_i(&j, "nrb", b[18]);
    jb_add(&j, ",\"cells\":[");
    for (int i = 0; i < nc + scg; i++) {
        const uint8_t *c = b + pos + i * L->cell_bytes;
        int cc = c[0], pci = rd16(c + 1), band = rd16(c + 15), bwc = c[18], scs = L->has_scs ? c[20] : -1, ml = L->has_scs ? c[21] : c[20];
        long dl = rd32(c + 3), ssb = rd32(c + 11);
        int bw = L->bw35 ? (bwc < 17 ? bw_b[bwc] : 0) : (bwc < 15 ? bw_a[bwc] : 0);
        jb_add(&j, "%s{\"cc\":%d,\"pci\":%d,\"band\":%d,\"dl_arfcn\":%ld,\"ssb_arfcn\":%ld,\"bw_mhz\":%d,\"scs_khz\":%d,\"max_layers\":%d}",
               i ? "," : "", cc, pci, band, dl, ssb, bw, (scs >= 0 && scs < 5) ? 15 << scs : 0, ml);
    }
    jb_add(&j, "]");
    const char *key = j.b + key_at;
    if (j.n - key_at >= (int)sizeof(g_b825_last)) return;
    int64_t now = mono_ms();
    if (!strcmp(key, g_b825_last) && now - g_b825_emitted < 10000) return;
    g_b825_emitted = now;
    snprintf(g_b825_last, sizeof(g_b825_last), "%s", key);
    jb_emit(&j);
}

        /* 3.1 (SM8650, #130): 144 B = 5 slots, b[8] = slots, b[9] = active count; real rows decode to
           CC0 PCI 28 / 152650 / n28 and CC1 PCI 412 / 524910 / n41, matching B97F and SIB1 of those cells. */
        { 0x20003, 5 }, { 0x20004, 9 }, { 0x30000, 9 }, { 0x30001, 9 }, { 0x30002, 9 },
static void parse_nr_b9a7(const uint8_t *b, int n) {
    enum { HEADER = 24, STRIDE = 24, MAX_CC = 16 };
    static const struct { uint32_t version; int count_at; } layouts[] = {
        /* 3.1 (SM8650, #130): 144 B = 5 slots, b[8] = slots, b[9] = active count; real rows decode to`n           CC0 PCI 28 / 152650 / n28 and CC1 PCI 412 / 524910 / n41, matching B97F and SIB1 of those cells. */`n        { 0x20003, 5 }, { 0x20004, 9 }, { 0x30000, 9 }, { 0x30001, 9 }, { 0x30002, 9 },
    };
    uint32_t ver = n >= 4 ? rd32(b) : 0;
    int count_at = -1;
    for (size_t i = 0; i < sizeof(layouts) / sizeof(layouts[0]); i++) {
        if (layouts[i].version == ver) { count_at = layouts[i].count_at; break; }
    }
    if (n < HEADER || count_at < 0) {
        unknown_layout(NR_CA_STATE_CODE, ver, b, n, n < HEADER ? "header" : "version");
        return;
    }
    int count = b[count_at];
    int count_used = count;
    if (count > MAX_CC || n != HEADER + count * STRIDE) {
        /* Only infer additional complete rows for an in-range active count.
         * A shorter table remains truncation even if the count is oversized. */
        int derived = n > HEADER ? (n - HEADER) / STRIDE : 0;
        int usable = n > HEADER && (n - HEADER) % STRIDE == 0 && derived >= 1 && derived <= MAX_CC;
        if (usable && count <= MAX_CC && derived > count) {
            /* Fixed-capacity firmware (e.g. SM8750 v3.2 240B = 9 slots) pads
             * unused trailing slots with all-zero bytes while keeping b[count_at]
             * as the active carrier count. Only promote count_used when a
             * trailing slot actually carries non-zero carrier data. */
            int tail_all_zero = 1;
            for (int off = HEADER + count * STRIDE; off < n; off++) {
                if (b[off] != 0) { tail_all_zero = 0; break; }
            }
            if (!tail_all_zero) count_used = derived;
        } else {
            unknown_layout(NR_CA_STATE_CODE, ver, b, n, "count/length");
            return;
        }
    }
    uint32_t seen = 0;
    for (int i = 0; i < count_used; i++) {
        const uint8_t *c = b + HEADER + i * STRIDE;
        unsigned cc = c[0], dl = rd16(c + 4), ul = rd16(c + 16);
        unsigned pci = rd16(c + 2);
        uint32_t ssb = rd32(c + 8);
        unsigned band = (unsigned)rd16(c + 12) + 1;
        int sul = band == 80 || band == 81 || band == 82 || band == 83 || band == 84 ||
                  band == 86 || band == 89 || band == 95 || band == 97 || band == 98 || band == 99;
        /* PCC and SUL can omit the DL identity; their placeholder fields are not joined. */
        int needs_identity = cc != 0 && !sul && (dl == 1 || dl == 2 || ul == 1 || ul == 2);
        if (cc >= MAX_CC || (seen & (1U << cc)) || dl > 3 || ul > 3 ||
            (needs_identity && (pci > 1007 || ssb == 0 || ssb > 3279165))) {
            unknown_layout(NR_CA_STATE_CODE, ver, b, n, "carrier/state/identity");
            return;
        }
        seen |= 1U << cc;
    }
    if (count_used != count) layout_variant(NR_CA_STATE_CODE, ver, n, count_used);
    layout_seen(NR_CA_STATE_CODE, ver, b, n);
    struct jb j; jb_init(&j, "nr_ca_state");
    jb_add(&j, ",\"rat\":\"NR\",\"src\":\"B9A7\",\"ver\":\"%u.%u\",\"tentative\":0,\"cc\":[",
           ver >> 16, ver & 0xffff);
    for (int i = 0; i < count_used; i++) {
        const uint8_t *c = b + HEADER + i * STRIDE;
        jb_add(&j, "%s{\"cc\":%u,\"pci\":%u,\"ssb_arfcn\":%lu,\"band\":%u,\"dl\":%u,\"ul\":%u}",
               i ? "," : "", (unsigned)c[0], (unsigned)rd16(c + 2), (unsigned long)rd32(c + 8),
               (unsigned)rd16(c + 12) + 1, (unsigned)rd16(c + 4), (unsigned)rd16(c + 16));
    }
    jb_add(&j, "]");
    jb_emit(&j);
}

/* --- 0xB887 NR5G MAC PDSCH Status: one item per TB ---
   Common item fields:
     pci{32,10} arfcn{42,22} tb_size{69,18} bytes  scs_mu{87,3}  mcs{90,5}  rbs{96,9}  rnti{114,4} (0 C-RNTI, 3 CS-RNTI)
     layers{125,2}+1  crc{128,1} (1 pass)  new_tx{129,1}
   Per version: record count / start, item size, scell, bw code, modulation, rx count, FR2 flag. */
struct b887_l { uint32_t ver; int rc_off, rec_start, item_bytes, scell_off, bw_off, mod_off, rx_off, rx_bits, bt_off, two_src; };
static const struct b887_l B887_L[] = {
    { 0x20001, 120, 16, 20, 4, 25, -1, -1, 0, 29, 0 }, { 0x20002, 120, 16, 20, 4, 25, -1, -1, 0, 29, 0 },
    { 0x20003, 120, 16, 20, 4, 25, 146, 150, 2, 29, 0 },
    { 0x20004, 120, 16, 20, 4, 25, 146, 150, 2, 29, 1 }, { 0x20005, 120, 16, 20, 4, 25, 146, 150, 2, 29, 1 },
    { 0x30000, 56, 8, 20, 4, 25, 146, 150, 2, 29, 0 },
    { 0x30002, 56, 8, 20, 4, 25, 146, 150, 2, 29, 1 }, { 0x30003, 56, 8, 20, 4, 25, 146, 150, 2, 29, 1 },
    { 0x30004, 56, 8, 20, 4, 25, 146, 149, 3, 29, 0 },
    { 0x30005, 56, 8, 24, 4, 25, 146, 149, 3, 29, 0 },
    { 0x30006, 56, 8, 24, 4, 25, 146, 149, 3, 29, 1 }, { 0x30007, 56, 8, 24, 4, 25, 146, 149, 3, 29, 1 },
    { 0x30008, 56, 8, 24, 4, 25, 146, 149, 3, 29, 0 },   /* QBM: "decoded with 3.6's layout" */
    { 0x3000a, 56, 8, 28, 4, 25, 146, 149, 3, 29, 1 },
    { 0x3000d, 56, 8, 36, 1, 22, 147, 150, 3, -1, 1 }, { 0x3000e, 56, 8, 36, 1, 22, 147, 150, 3, -1, 0 },
};
struct dl_acc { int used, pci, bw, scs, bt; long arfcn; uint32_t tb, fail, mcs_n, mcs_sum, mcs_max, rb_sum, lay_sum, newtx;
                uint64_t pass_bytes, all_bytes; uint32_t mcs_hist[32], mod[5], rx[4], m64, m256, mchk; };
static struct {
    struct dl_acc cc[8];
    int64_t time, last;
    int pci, bad, other_rnti;
    long arfcn;
    uint32_t version;
} g_dl_by_sim[DIAG_SIM_STATES];
#define g_dl (g_dl_by_sim[g_cur_sim].cc)
#define g_dl_t (g_dl_by_sim[g_cur_sim].time)
#define g_dl_last (g_dl_by_sim[g_cur_sim].last)
#define g_dl_pci (g_dl_by_sim[g_cur_sim].pci)
#define g_dl_arfcn (g_dl_by_sim[g_cur_sim].arfcn)
#define g_dl_ver (g_dl_by_sim[g_cur_sim].version)
#define g_dl_bad (g_dl_by_sim[g_cur_sim].bad)
#define g_dl_other_rnti (g_dl_by_sim[g_cur_sim].other_rnti)
static int mod_for_mcs(int mcs, int t256) {   /* 38.214 Table 5.1.3.1-1 (64QAM) / -2 (256QAM); -1 = reserved */
    if (t256) { if (mcs <= 4) return 0; if (mcs <= 10) return 1; if (mcs <= 19) return 2; if (mcs <= 27) return 3; return -1; }
    if (mcs <= 9) return 0;
    if (mcs <= 16) return 1;
    if (mcs <= 28) return 2;
    return -1;
}
static void dl_flush(int64_t now) {
    int64_t dt = now - g_dl_t;
    struct jb j; jb_init(&j, "nr_dl_sched");
    const struct b887_l *L = NULL;
    for (size_t i = 0; i < sizeof(B887_L) / sizeof(B887_L[0]); i++) if (B887_L[i].ver == g_dl_ver) L = &B887_L[i];
    jb_add(&j, ",\"src\":\"B887\",\"ver\":\"%u.%u\",\"tentative\":%d,\"dt_ms\":%lld,\"bad_pkts\":%d,\"other_rnti_tb\":%d",
           g_dl_ver >> 16, g_dl_ver & 0xffff, (L && L->two_src) ? 0 : 1, (long long)dt, g_dl_bad, g_dl_other_rnti);
    if (g_dl_pci >= 0 && g_dl_arfcn > 0) {
        jb_i(&j, "pci", g_dl_pci);
        jb_i(&j, "arfcn", g_dl_arfcn);
    }
    jb_add(&j, ",\"cc\":[");
    static const int bwt[13] = { 5, 10, 15, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100 };
    int first = 1;
    for (int c = 0; c < 8; c++) {
        struct dl_acc *a = &g_dl[c];
        if (!a->used || !a->tb) continue;
        int mode = 0; for (int m = 1; m < 32; m++) if (a->mcs_hist[m] > a->mcs_hist[mode]) mode = m;
        int bw = a->bt ? (a->bw == 1 ? 100 : 0) : (a->bw < 13 ? bwt[a->bw] : 0);
        jb_add(&j, "%s{\"cc\":%d,\"pci\":%d,\"arfcn\":%ld,\"bw_mhz\":%d,\"scs_khz\":%d,\"tb\":%u,\"crc_fail\":%u",
               first ? "" : ",", c, a->pci, a->arfcn, bw, a->scs < 4 ? 15 << a->scs : 0, a->tb, a->fail);
        jb_f(&j, "bler_pct", 100.0 * a->fail / a->tb);
        jb_f(&j, "mcs_avg", a->mcs_n ? (double)a->mcs_sum / a->mcs_n : NA_F);
        jb_add(&j, ",\"mcs_max\":%u,\"mcs_mode\":%d", a->mcs_max, mode);
        if (L && L->mod_off >= 0) {
            static const char *const names[] = { "QPSK", "16QAM", "64QAM", "256QAM", "1024QAM" };
            int modulation = 0;
            for (int m = 1; m < 5; m++) if (a->mod[m] > a->mod[modulation]) modulation = m;
            if (a->mod[modulation]) jb_add(&j, ",\"mod\":\"%s\"", names[modulation]);
            jb_add(&j, ",\"mod_hist\":[%u,%u,%u,%u,%u]", a->mod[0], a->mod[1], a->mod[2], a->mod[3], a->mod[4]);
        }
        if (L && L->rx_off >= 0) jb_add(&j, ",\"rx_hist\":[%u,%u,%u,%u]", a->rx[0], a->rx[1], a->rx[2], a->rx[3]);
        jb_f(&j, "rb_avg", (double)a->rb_sum / a->tb);
        jb_f(&j, "layers_avg", (double)a->lay_sum / a->tb);
        jb_add(&j, ",\"newtx\":%u,\"pass_bytes\":%llu", a->newtx, (unsigned long long)a->pass_bytes);
        double passed_mbps = dt > 0 ? a->pass_bytes * 0.008 / dt : NA_F;
        jb_f(&j, "phy_mbps", passed_mbps);
        if (!c || (g_dl_pci >= 0 && g_dl_arfcn > 0)) jb_f(&j, "mac_crc_tb_mbps", passed_mbps);
        jb_f(&j, "phy_tb_mbps", dt > 0 ? a->all_bytes * 0.008 / dt : NA_F);
        if (a->mchk) jb_add(&j, ",\"mod_mcs_check\":{\"n\":%u,\"t64\":%u,\"t256\":%u}", a->mchk, a->m64, a->m256);
        jb_add(&j, "}");
        first = 0;
    }
    jb_add(&j, "]");
    if (!first) jb_emit(&j);
    memset(g_dl, 0, sizeof(g_dl)); g_dl_bad = 0; g_dl_other_rnti = 0; g_dl_t = now;
}
static void parse_nr_b887(const uint8_t *b, int n) {
    if (n < 4) return;
    uint32_t ver = (uint32_t)(rd16(b + 2) << 16 | rd16(b));
    layout_seen(0xB887, ver, b, n);
    const struct b887_l *L = NULL;
    for (size_t i = 0; i < sizeof(B887_L) / sizeof(B887_L[0]); i++) if (B887_L[i].ver == ver) L = &B887_L[i];
    if (!L) { unknown_layout(0xB887, ver, b, n, "version"); return; }
    if (!pos_fits(L->rc_off, 8, n)) return;
    int recs = (int)lebits(b, L->rc_off, 8);
    /* walk first: record header 8 B, item count = record byte 4, items fixed size; must end exactly at n */
    int p = L->rec_start;
    for (int r = 0; r < recs; r++) {
        if (p + 8 > n) { g_dl_bad++; return; }
        int k = b[p + 4]; p += 8 + k * L->item_bytes;
        if (k > 32 || p > n) { g_dl_bad++; return; }
    }
    if (p != n) { g_dl_bad++; unknown_layout(0xB887, ver, b, n, "length"); return; }
    int64_t now = pkt_now_ms();
    if (!g_dl_t || now < g_dl_last || now - g_dl_last > 6000 || g_dl_ver != ver ||
        g_dl_pci != g_nr.pci || g_dl_arfcn != g_nr.arfcn) {
        memset(g_dl, 0, sizeof(g_dl));
        g_dl_bad = g_dl_other_rnti = 0;
        g_dl_t = now;
        g_dl_pci = g_nr.pci;
        g_dl_arfcn = g_nr.arfcn;
    } else if (now - g_dl_t >= 1000) {
        dl_flush(now);
    }
    g_dl_last = now;
    g_dl_ver = ver;
    p = L->rec_start;
    for (int r = 0; r < recs; r++) {
        int k = b[p + 4]; p += 8;
        for (int i = 0; i < k; i++, p += L->item_bytes) {
            const uint8_t *it = b + p;
            int rnti = (int)lebits(it, 114, 4);
            if (rnti != 0 && rnti != 3) { g_dl_other_rnti++; continue; }
            int cc = (int)lebits(it, L->scell_off, 4);
            if (cc > 7) continue;
            int pci = (int)lebits(it, 32, 10);
            long arfcn = (long)lebits(it, 42, 22);
            if (cc == 0 && g_dl_pci >= 0 && g_dl_arfcn > 0 &&
                (pci != g_dl_pci || arfcn != g_dl_arfcn)) continue;
            struct dl_acc *a = &g_dl[cc];
            if (a->used && (a->pci != pci || a->arfcn != arfcn)) memset(a, 0, sizeof(*a));
            a->used = 1;
            a->pci = pci; a->arfcn = arfcn;
            a->bw = (int)lebits(it, L->bw_off, 4); a->scs = (int)lebits(it, 87, 3);
            a->bt = L->bt_off >= 0 ? (int)lebits(it, L->bt_off, 1) : 0;
            uint32_t tbs = lebits(it, 69, 18);
            int mcs = (int)lebits(it, 90, 5), crc = (int)lebits(it, 128, 1), newtx = (int)lebits(it, 129, 1);
            a->tb++; a->all_bytes += tbs;
            if (crc) a->pass_bytes += tbs; else a->fail++;
            if (newtx) a->newtx++;
            if (!(!newtx && mcs >= 28)) { a->mcs_n++; a->mcs_sum += mcs; a->mcs_hist[mcs]++; if ((uint32_t)mcs > a->mcs_max) a->mcs_max = mcs; }
            a->rb_sum += lebits(it, 96, 9);
            a->lay_sum += lebits(it, 125, 2) + 1;
            if (L->mod_off >= 0) {
                int m = (int)lebits(it, L->mod_off, 3);
                if (m < 5) a->mod[m]++;
                if (newtx && mcs < 28 && m < 5) { a->mchk++; if (mod_for_mcs(mcs, 0) == m) a->m64++; if (mod_for_mcs(mcs, 1) == m) a->m256++; }
            }
            if (L->rx_off >= 0) { int x = (int)lebits(it, L->rx_off, L->rx_bits); if (x < 4) a->rx[x]++; }
        }
    }
}

/* --- 0xB884 NR5G MAC UL Physical Channel Power Control (QBM 3.3/3.5) ---
   header 8 B (records = byte 7); record 12 B (carriers = record byte 4); carrier 4 B (channels = byte 0);
   channel 16 B: carrier bits0-3, type bits4-7 (1..5; QBM: 4 = PUSCH, 5 = PUCCH), power s12 @8, max s12 @44 (0.1 dB);
   transmitted power = min(power, max).
   1.8: s12 @20 (0.1 dB) = DL path loss, averaged over PUSCH (type 4) blocks;
   run5: PL + serving RSRP stays near-constant (see run5 analysis). Single source -> reported, flagged in the md. */
struct ul_acc { int used; uint32_t n[6], capped[6]; double sum[6], mn[6], mx[6], pmax_sum[6], pl_sum[6]; };
static struct {
    struct ul_acc cc[8];
    int64_t time;
    uint32_t version;
    int pci;
    long arfcn;
} g_ul_by_sim[DIAG_SIM_STATES];
#define g_ul (g_ul_by_sim[g_cur_sim].cc)
#define g_ul_t (g_ul_by_sim[g_cur_sim].time)
#define g_ul_ver (g_ul_by_sim[g_cur_sim].version)
#define g_ul_pci (g_ul_by_sim[g_cur_sim].pci)
#define g_ul_arfcn (g_ul_by_sim[g_cur_sim].arfcn)
static int s12(uint32_t v) { return v >= 2048 ? (int)v - 4096 : (int)v; }
static void ul_flush(int64_t now) {
    struct jb j; jb_init(&j, "nr_ul_pwr");
    jb_add(&j, ",\"src\":\"B884\",\"ver\":\"%u.%u\",\"tentative\":%d,\"dt_ms\":%lld", g_ul_ver >> 16, g_ul_ver & 0xffff,
           (g_ul_ver == 0x30003 || g_ul_ver == 0x30005) ? 0 : 1, (long long)(now - g_ul_t));
    if (g_ul_pci >= 0 && g_ul_arfcn > 0) {
        jb_i(&j, "pci", g_ul_pci);
        jb_i(&j, "arfcn", g_ul_arfcn);
    }
    jb_add(&j, ",\"cc\":[");
    int first = 1;
    for (int c = 0; c < 8; c++) {
        struct ul_acc *a = &g_ul[c];
        if (!a->used) continue;
        jb_add(&j, "%s{\"cc\":%d", first ? "" : ",", c);
        static const char *nm[6] = { "t0", "t1", "t2", "t3", "pusch", "pucch" };
        for (int t = 1; t < 6; t++) if (a->n[t]) {
            jb_add(&j, ",\"%s_n\":%u", nm[t], a->n[t]);
            char k[24]; snprintf(k, sizeof(k), "%s_dbm", nm[t]); jb_f(&j, k, a->sum[t] / a->n[t]);
            snprintf(k, sizeof(k), "%s_min", nm[t]); jb_f(&j, k, a->mn[t]);
            snprintf(k, sizeof(k), "%s_max", nm[t]); jb_f(&j, k, a->mx[t]);
            snprintf(k, sizeof(k), "%s_pcmax", nm[t]); jb_f(&j, k, a->pmax_sum[t] / a->n[t]);
            snprintf(k, sizeof(k), "%s_capped_pct", nm[t]); jb_f(&j, k, 100.0 * a->capped[t] / a->n[t]);
            if (t == 4) jb_f(&j, "pathloss_db", a->pl_sum[t] / a->n[t]);
            if (t == 5) jb_f(&j, "pucch_pathloss_db", a->pl_sum[t] / a->n[t]);
        }
        jb_add(&j, "}");
        first = 0;
    }
    jb_add(&j, "]");
    if (!first) jb_emit(&j);
    memset(g_ul, 0, sizeof(g_ul)); g_ul_t = now;
}
static void parse_nr_b884(const uint8_t *b, int n) {
    if (n < 8) return;
    uint32_t ver = (uint32_t)(rd16(b + 2) << 16 | rd16(b));
    layout_seen(0xB884, ver, b, n);
    if (ver < 0x30003 || ver > 0x30005) { unknown_layout(0xB884, ver, b, n, "version"); return; }
    /* walk first */
    int p = 8;
    for (int r = 0; r < b[7]; r++) {
        if (p + 12 > n) return;
        int nc = b[p + 4]; p += 12;
        for (int c = 0; c < nc; c++) {
            if (p + 4 > n) return;
            int nch = b[p]; p += 4;
            for (int k = 0; k < nch; k++, p += 16) {
                if (p + 16 > n) return;
                int t = b[p] >> 4;
                if (t < 1 || t > 5) { unknown_layout(0xB884, ver, b, n, "chan_type"); return; }
            }
        }
    }
    if (p != n) { unknown_layout(0xB884, ver, b, n, "length"); return; }
    int64_t now = pkt_now_ms();
    if (!g_ul_t || now < g_ul_t || now - g_ul_t > 6000 ||
        g_ul_ver != ver || g_ul_pci != g_nr.pci || g_ul_arfcn != g_nr.arfcn) {
        memset(g_ul, 0, sizeof(g_ul));
        g_ul_t = now;
        g_ul_pci = g_nr.pci; g_ul_arfcn = g_nr.arfcn;
    } else if (now - g_ul_t >= 1000) {
        ul_flush(now);
    }
    g_ul_ver = ver;
    p = 8;
    for (int r = 0; r < b[7]; r++) {
        int nc = b[p + 4]; p += 12;
        for (int c = 0; c < nc; c++) {
            int nch = b[p]; p += 4;
            for (int k = 0; k < nch; k++, p += 16) {
                const uint8_t *q = b + p;
                int cc = q[0] & 15, t = q[0] >> 4;
                if (cc > 7) continue;
                int pw = s12(lebits(q, 8, 12)), mx = s12(lebits(q, 44, 12));
                double v = (pw < mx ? pw : mx) / 10.0;
                struct ul_acc *a = &g_ul[cc];
                if (!a->n[t]) { a->mn[t] = v; a->mx[t] = v; }
                a->used = 1; a->n[t]++; a->sum[t] += v; a->pmax_sum[t] += mx / 10.0; if (pw > mx) a->capped[t]++;
                a->pl_sum[t] += s12(lebits(q, 20, 12)) / 10.0;   /* 1.8: DL path loss, s12 @20 in 0.1 dB */
                if (v < a->mn[t]) a->mn[t] = v;
                if (v > a->mx[t]) a->mx[t] = v;
            }
        }
    }
}

/* --- 0xB883 NR5G MAC UL Physical Channel Schedule Report (1.9) ---
   Layout facts: qcom-band-menu qbm_layouts.h (2.11, 3.15-3.27; own code here), MobileInsight (2.8/2.11 field list),
   Payload: records -> carriers -> carrier header + channel blocks selected by a mask
   (1 PUSCH fixed, 2 PUCCH count-prefixed, 4 SRS count-prefixed, 8 PRACH fixed, 16 = unknown -> reject).
   The whole packet is walked first and only used when the walk ends exactly at the packet end.
   UL BLER = HARQ-retransmitted PUSCH bytes / all PUSCH bytes (QBM: matches NSG's MAC UL BLER within 0.3 points). */
struct bp { uint16_t off; uint8_t bits; };
struct b883_l { uint32_t ver; struct bp rc; uint16_t rs; struct bp cc; uint16_t ca, hb; struct bp car, mask;
                uint16_t pusch, pucch_b, pucch_i, srs_b, srs_i, prach;
                struct bp tb, mcs, tbl, txm, rbs, mod, p0, p1; uint8_t m28; struct bp txt; uint8_t retx, guess; };
#define B883_3X(v, srsi, tbl, mask, txtw, g) { v, { 56, 8 }, 64, { 26, 6 }, 32, 160, { 0, 4 }, { mask, 5 }, 288, 32, 128, 32, srsi, 64, \
    { 64, 18 }, { 16, 5 }, { tbl, 3 }, { 21, 2 }, { 32, 9 }, { 189, 3 }, { 101, 4 }, { 105, 4 }, 0x09, { 4, txtw }, 3, g }
static const struct b883_l B883_L[] = {
    { 0x2000b, { 120, 8 }, 128, { 32, 8 }, 64, 32, { 0, 3 }, { 7, 5 }, 320, 32, 128, 32, 128, 64,
      { 43, 18 }, { 13, 5 }, { 18, 3 }, { 64, 2 }, { 32, 9 }, { 237, 3 }, { 220, 4 }, { 224, 4 }, 0x11, { 72, 2 }, 1, 0 },
    B883_3X(0x3000f, 128, 61, 8, 5, 0),     /* 3.15 */
    B883_3X(0x30010, 128, 61, 8, 5, 1),     /* 3.16: tentative, using the identical 3.15 and 3.17 layouts */
    B883_3X(0x30011, 128, 61, 8, 5, 0),     /* 3.17 */
    B883_3X(0x30012, 128, 61, 8, 5, 1),     /* 3.18 guess */
    B883_3X(0x30013, 128, 61, 8, 6, 1),     /* 3.19 guess */
    B883_3X(0x30014, 128, 61, 8, 6, 0),     /* 3.20 */
    B883_3X(0x30015, 128, 61, 8, 6, 0),     /* 3.21 */
    B883_3X(0x30016, 256, 61, 8, 6, 0),     /* 3.22 */
    B883_3X(0x30017, 256, 61, 8, 6, 0),     /* 3.23 */
    B883_3X(0x30018, 256, 58, 8, 6, 0),     /* 3.24 */
    B883_3X(0x30019, 256, 61, 8, 6, 0),     /* 3.25 */
    B883_3X(0x3001a, 256, 58, 11, 6, 0),    /* 3.26 */
    B883_3X(0x3001b, 256, 58, 11, 6, 0),    /* 3.27 */
};
static inline uint32_t bpv(const uint8_t *p, struct bp f) { return f.bits ? lebits(p, f.off, f.bits) : 0; }
struct us_acc {
    int used, txm;
    uint32_t tb, mcs_n, pucch, srs, prach, mod[6], rank_hist[3], unknown_tx;
    uint64_t bytes, retx, new_bytes, rb_sum, lay_sum, mcs_sum;
};
static struct {
    struct us_acc cc[8];
    int64_t time;
    uint32_t version;
    int pci, bad;
    long arfcn;
} g_us_by_sim[DIAG_SIM_STATES];
#define g_us (g_us_by_sim[g_cur_sim].cc)
#define g_us_t (g_us_by_sim[g_cur_sim].time)
#define g_us_ver (g_us_by_sim[g_cur_sim].version)
#define g_us_bad (g_us_by_sim[g_cur_sim].bad)
#define g_us_pci (g_us_by_sim[g_cur_sim].pci)
#define g_us_arfcn (g_us_by_sim[g_cur_sim].arfcn)
static void us_flush(int64_t now) {
    int64_t dt = now - g_us_t;
    const struct b883_l *L = NULL;
    for (size_t i = 0; i < sizeof(B883_L) / sizeof(B883_L[0]); i++) if (B883_L[i].ver == g_us_ver) L = &B883_L[i];
    static const char *modn[6] = { "BPSK", "QPSK", "16QAM", "64QAM", "256QAM", "1024QAM" };
    static const char *txmn[3] = { "SISO", "SMSL", "SMDL" };
    struct jb j; jb_init(&j, "nr_ul_sched");
    jb_add(&j, ",\"src\":\"B883\",\"ver\":\"%u.%u\",\"tentative\":%d,\"dt_ms\":%lld,\"bad_pkts\":%d",
           g_us_ver >> 16, g_us_ver & 0xffff, g_us_ver != 0x2000b && g_us_ver != 0x3001a,
           (long long)dt, g_us_bad);
    if (L && L->guess) jb_add(&j, ",\"guess\":1");
    if (g_us_pci >= 0 && g_us_arfcn > 0) {
        jb_i(&j, "pci", g_us_pci);
        jb_i(&j, "arfcn", g_us_arfcn);
    }
    uint64_t tot = 0; for (int c = 0; c < 8; c++) tot += g_us[c].bytes;
    jb_f(&j, "ul_mbps", dt > 0 ? tot * 8.0 / dt / 1000.0 : NA_F);
    unsigned blocks = 0, unknown_tx = 0;
    uint64_t new_bytes = 0;
    for (int c = 0; c < 8; c++) {
        blocks += g_us[c].tb;
        unknown_tx += g_us[c].unknown_tx;
        new_bytes += g_us[c].new_bytes;
    }
    /* First transmissions of scheduled MAC TBs include MAC overhead and padding.
       Keep this separate from the PHY rate, which includes HARQ retransmissions. */
    if (L && !L->guess && L->ver >= 0x30000 && blocks && !unknown_tx && dt > 0)
        jb_f(&j, "mac_new_tb_mbps", new_bytes * 0.008 / dt);
    jb_add(&j, ",\"cc\":[");
    int first = 1;
    for (int c = 0; c < 8; c++) {
        struct us_acc *a = &g_us[c];
        if (!a->used) continue;
        jb_add(&j, "%s{\"cc\":%d,\"tb\":%u,\"bytes\":%llu,\"retx_bytes\":%llu", first ? "" : ",", c, a->tb,
               (unsigned long long)a->bytes, (unsigned long long)a->retx);
        jb_f(&j, "ul_mbps", dt > 0 ? a->bytes * 8.0 / dt / 1000.0 : NA_F);
        if (a->bytes) jb_f(&j, "bler_pct", 100.0 * a->retx / a->bytes);
        if (a->mcs_n) jb_f(&j, "mcs_avg", (double)a->mcs_sum / a->mcs_n);
        if (a->tb) {
            jb_f(&j, "rb_avg", (double)a->rb_sum / a->tb);
            uint32_t ranked = a->rank_hist[1] + a->rank_hist[2];
            if (ranked) {
                jb_f(&j, "layers_avg", (double)a->lay_sum / ranked);
                if (L && !L->guess) jb_i(&j, "rank", a->rank_hist[2] > a->rank_hist[1] ? 2 : 1);
            }
            int m = 0; for (int k = 1; k < 6; k++) if (a->mod[k] > a->mod[m]) m = k;
            jb_add(&j, ",\"mod\":\"%s\",\"mod_hist\":[%u,%u,%u,%u,%u,%u]", modn[m], a->mod[0], a->mod[1], a->mod[2], a->mod[3], a->mod[4], a->mod[5]);
        }
        if (a->txm >= 1 && a->txm <= 3) jb_add(&j, ",\"tx_mode\":\"%s\"", txmn[a->txm - 1]);
        jb_add(&j, ",\"pucch_n\":%u,\"srs_n\":%u,\"prach_n\":%u}", a->pucch, a->srs, a->prach);
        first = 0;
    }
    jb_add(&j, "]");
    if (!first) jb_emit(&j);
    memset(g_us, 0, sizeof(g_us)); g_us_bad = 0; g_us_t = now;
}
/* length of a count-prefixed block (count = first byte), -1 if it does not fit */
static int b883_counted(const uint8_t *p, int avail, int base_bits, int item_bits) {
    int base = base_bits / 8, item = item_bits / 8;
    if (base > avail || avail <= 0 || !item) return -1;
    int k = p[0];
    if (k > (avail - base) / item) return -1;
    return base + k * item;
}
/* walk = 0: validate only; walk = 1: accumulate */
static int b883_walk(const struct b883_l *L, const uint8_t *b, int n, int acc) {
    if (L->rc.off + L->rc.bits > n * 8) return -1;
    int recs = (int)bpv(b, L->rc), p = L->rs / 8;
    for (int r = 0; r < recs; r++) {
        int rec = p;
        if (rec > n || (L->cc.off + L->cc.bits) > (n - rec) * 8) return -1;
        int nc = (int)bpv(b + rec, L->cc);
        p = rec + L->ca / 8;
        for (int c = 0; c < nc; c++) {
            int hb = L->hb / 8;
            if (hb > n - p) return -1;
            int car = (int)bpv(b + p, L->car), mask = (int)bpv(b + p, L->mask);
            p += hb;
            if (mask & 16) return -1;
            if (mask & 1) {
                int sz = L->pusch / 8;
                if (sz > n - p) return -1;
                if (acc && car < 8 && bpv(b + p, L->tb)) {
                    const uint8_t *q = b + p;
                    struct us_acc *a = &g_us[car];
                    uint32_t tbs = bpv(q, L->tb);
                    int mcs = (int)bpv(q, L->mcs), tbl = (int)bpv(q, L->tbl), mod = (int)bpv(q, L->mod), txm = (int)bpv(q, L->txm);
                    a->used = 1; a->tb++; a->bytes += tbs;
                    int tx_type = (int)bpv(q, L->txt);
                    if (tx_type == L->retx) a->retx += tbs;
                    else if (tx_type == 0) a->new_bytes += tbs;
                    else a->unknown_tx++;
                    a->rb_sum += bpv(q, L->rbs);
                    int rank = (bpv(q, L->p0) != 15) + (bpv(q, L->p1) != 15);
                    a->rank_hist[rank]++;
                    a->lay_sum += rank;
                    if (mcs <= (((L->m28 >> tbl) & 1) ? 28 : 27)) { a->mcs_sum += mcs; a->mcs_n++; }
                    if (mod < 6) a->mod[mod]++;
                    if (txm < 3) a->txm = txm + 1;
                }
                p += sz;
            }
            if (mask & 2) { int sz = b883_counted(b + p, n - p, L->pucch_b, L->pucch_i); if (sz < 0) return -1; if (acc && car < 8) { g_us[car].used = 1; g_us[car].pucch++; } p += sz; }
            if (mask & 4) { int sz = b883_counted(b + p, n - p, L->srs_b, L->srs_i); if (sz < 0) return -1; if (acc && car < 8) { g_us[car].used = 1; g_us[car].srs++; } p += sz; }
            if (mask & 8) { int sz = L->prach / 8; if (sz > n - p) return -1; if (acc && car < 8) { g_us[car].used = 1; g_us[car].prach++; } p += sz; }
        }
    }
    return p;
}
static void parse_nr_b883(const uint8_t *b, int n) {
    if (n < 8) return;
    uint32_t ver = (uint32_t)(rd16(b + 2) << 16 | rd16(b));
    layout_seen(0xB883, ver, b, n);
    const struct b883_l *L = NULL;
    for (size_t i = 0; i < sizeof(B883_L) / sizeof(B883_L[0]); i++) if (B883_L[i].ver == ver) L = &B883_L[i];
    if (!L) { unknown_layout(0xB883, ver, b, n, "version"); return; }
    if (b883_walk(L, b, n, 0) != n) { g_us_bad++; unknown_layout(0xB883, ver, b, n, "length"); return; }
    int64_t now = pkt_now_ms();
    if (!g_us_t || now < g_us_t || now - g_us_t > 6000 || g_us_ver != ver ||
        g_us_pci != g_nr.pci || g_us_arfcn != g_nr.arfcn) {
        memset(g_us, 0, sizeof(g_us));
        g_us_t = now;
        g_us_pci = g_nr.pci;
        g_us_arfcn = g_nr.arfcn;
    } else if (now - g_us_t >= 1000) us_flush(now);
    g_us_ver = ver;
    b883_walk(L, b, n, 1);
}

/* ------------------------------------------------------------------ */
/* IMS (1.9): SIP messages 0x156E, session setup 0x1830, registration 0x1832; RTP/RTCP/voice stats raw only.
   0x156E v1 header (SCAT diag1xlogparser, 16 B):
     u8 ver, u8 dir (0 DL / 1 UL), u8 has_sdp, u8 call_id_len, u16 len, u16 sip_len, u16 msg_type, u16 status, u32 ?
     then call_id[call_id_len] (NUL included), then the SIP text [sip_len] (NUL included).
   Summary fields never carry URIs, numbers, identities or IP addresses; Call-ID is a 32-bit hash.
   The private detail tree is retained only in the live signaling view and removed from diagnostics exports. */
static uint32_t fnv1a(const char *p, int n) { uint32_t h = 2166136261u; for (int i = 0; i < n; i++) { h ^= (uint8_t)p[i]; h *= 16777619u; } return h; }

/* SIP records already emitted, so the Samsung logcat summary does not duplicate
   a pcap record of the same message. The old rule suppressed every logcat line
   for 10 s once the sniffer had produced any SIP, which silently dropped
   INVITE/200/BYE whenever the capture path missed one (cross-packet
   reassembly gaps, packet loss); with ESP unwrapping working this became easy
   to hit. Dedup is per message now and lives in sip_sniff.h so it is unit
   tested. All timestamps come from mono_ms() (CLOCK_MONOTONIC): mixing it with
   now_ms() made the window dead. pcap records always go out, so nothing is
   ever lost. */
static struct sip_dup_table g_sip_dup;

static int is_hexc(int c) { return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'); }
/* copy a short free-text field with identifiers removed and JSON-unsafe chars replaced */
static void redact(const char *in, int n, char *out, int cap) {
    int o = 0;
    for (int i = 0; i < n && o < cap - 8; ) {
        const char *s = in + i; int rem = n - i;
        if ((rem > 4 && !strncasecmp(s, "sip:", 4)) || (rem > 5 && !strncasecmp(s, "sips:", 5)) ||
            (rem > 4 && !strncasecmp(s, "tel:", 4)) || (rem > 4 && !strncasecmp(s, "urn:", 4))) {
            o += snprintf(out + o, cap - o, "<uri>");
            while (i < n && !strchr(" >;,\"\r\n", in[i])) i++;
            continue;
        }
        if (is_hexc((uint8_t)s[0]) || s[0] == '+' || s[0] == '[') {
            int k = 0, dig = 0, col = 0, dot = 0, alpha = 0;
            while (k < rem && (is_hexc((uint8_t)s[k]) || strchr(":.+-[]", s[k]))) {
                if (s[k] >= '0' && s[k] <= '9') dig++; else if (s[k] == ':') col++; else if (s[k] == '.') dot++; else if (is_hexc((uint8_t)s[k])) alpha++;
                k++;
            }
            int word_before = i > 0 && (isalpha((uint8_t)in[i - 1]));
            int word_after = k < rem && isalpha((uint8_t)s[k]);
            if (col >= 2 && dig + alpha >= 4) { o += snprintf(out + o, cap - o, "<ip>"); i += k; continue; }
            if (dot == 3 && dig >= 4 && !alpha) { o += snprintf(out + o, cap - o, "<ip>"); i += k; continue; }
            if (dig >= 5 && !word_before) { o += snprintf(out + o, cap - o, "<num>"); i += k; continue; }
            if (alpha && (word_before || word_after)) { /* ordinary word: copy the run */ }
            for (int t = 0; t < k && o < cap - 8; t++) out[o++] = s[t];
            i += k;
            continue;
        }
        char c = s[0];
        if (c == '@') { /* user@host: drop the host too (may be an IP or a personal domain) */
            o += snprintf(out + o, cap - o, "@<host>");
            i++; while (i < n && !strchr(" >;,\"\r\n", in[i])) i++;
            continue;
        }
        out[o++] = (c == '"' || c == '\\' || (uint8_t)c < 0x20 || (uint8_t)c >= 0x7f) ? ' ' : c;
        i++;
    }
    out[o] = 0;
}
/* header value (first occurrence, case-insensitive name incl. compact form); returns length, -1 if absent */
static int sip_hdr(const char *t, int n, const char *name, const char *compact, const char **val) {
    int ln = (int)strlen(name), lc = compact ? (int)strlen(compact) : 0;
    for (int i = 0; i < n; ) {
        int e = i; while (e < n && t[e] != '\n') e++;
        int le = e; if (le > i && t[le - 1] == '\r') le--;
        if (le == i) break;   /* end of headers */
        const char *l = t + i; int L = le - i, nl = -1;
        if (L > ln && !strncasecmp(l, name, ln) && (l[ln] == ':' || l[ln] == ' ' || l[ln] == '\t')) nl = ln;
        else if (lc && L > lc && !strncasecmp(l, compact, lc) && (l[lc] == ':' || l[lc] == ' ')) nl = lc;
        if (nl >= 0) {
            int k = nl; while (k < L && (l[k] == ' ' || l[k] == '\t')) k++;
            if (k < L && l[k] == ':') k++;
            while (k < L && (l[k] == ' ' || l[k] == '\t')) k++;
            *val = l + k; return L - k;
        }
        i = e + 1;
    }
    return -1;
}
/* SDP: first audio m-line payload type -> rtpmap name/rate; video present */
static void sdp_codec(const char *t, int n, char *codec, int cap, int *video) {
    codec[0] = 0; *video = 0;
    const char *body = NULL;
    for (int i = 0; i + 3 < n; i++) if (t[i] == '\n' && (t[i + 1] == '\n' || (t[i + 1] == '\r' && t[i + 2] == '\n'))) { body = t + i + 1; break; }
    if (!body) return;
    int bn = (int)(t + n - body), pt = -1;
    for (int i = 0; i < bn; ) {
        int e = i; while (e < bn && body[e] != '\n') e++;
        const char *l = body + i; int L = e - i; if (L && l[L - 1] == '\r') L--;
        if (L > 8 && !strncmp(l, "m=video ", 8)) *video = 1;
        if (pt < 0 && L > 8 && !strncmp(l, "m=audio ", 8)) {
            int sp = 0, k = 8; for (; k < L && sp < 2; k++) if (l[k] == ' ') sp++;
            if (sp == 2) pt = atoi(l + k);
        }
        if (pt >= 0 && !codec[0] && L > 9 && !strncmp(l, "a=rtpmap:", 9) && atoi(l + 9) == pt) {
            const char *s = memchr(l, ' ', L);
            if (s) {   /* codec name/rate/channels: printable token chars only (no identifiers in an rtpmap) */
                int m = 0; for (const char *q = s + 1; q < l + L && m < cap - 1; q++) { char ch = *q; if (isalnum((uint8_t)ch) || ch == '/' || ch == '-' || ch == '.' || ch == '_') codec[m++] = ch; else break; }
                codec[m] = 0;
            }
        }
        i = e + 1;
    }
}
/* EPS fallback / RAT context from the RRC parsers */
static int64_t g_t_nr_rrc, g_t_lte_rrc, g_t_nr_leave; static char g_nr_leave_msg[32];
struct ims_call { int used, mo, state, efb_watch, efb, sa, video; uint32_t h; int64_t t0, t_alert, t_conn, t_last; char codec[32], pani[32]; };
static struct ims_call g_calls[4];
static char g_ims_reg[16] = "unknown"; static int g_reg_inferred;   /* 2.3 */
static int g_ims_reg_expires = -1;
/* 2.0: QoS-based voice bearer state (NAS section below) */
static int64_t g_voice_t0; static int g_voice_on, g_voice_5qi; static char g_voice_rat[8]; static int g_ims_pdn;
/* 2.1: unified call record (Samsung AP logcat SIP + NAS voice bearer + RRC cause) */
struct ucall {
    int active, ended, dir, have_sip, bye_tx, final_tx, final_code, cancel, sip_cause, err, crbt_video, video_lost, b_qi, n, ims_reason;
    int64_t t_start, t_inv, t_100, t_183, t_180, t_200, t_ack, t_bye, t_end, b_up, b_down, v_up, v_down, t_nr_leave;
    char dir_src[8], b_rat[12], codec[16], reason[32], rrc_cause[24];
};
static struct ucall g_uc; static int g_uc_n;
static int g_efb_return_pending; static int64_t g_t_lte_rel_ev, g_t_call_end_ev, g_t_ims_pdu_ev;   /* 2.2 */
static int64_t ev_ms(void) { return pkt_now_ms(); }
static int on_nr_sa(void);
static void ims_state_emit(const char *why) {
    struct ims_call *c = NULL;
    for (int i = 0; i < 4; i++) if (g_calls[i].used && g_calls[i].state < 4 && (!c || g_calls[i].t_last > c->t_last)) c = &g_calls[i];
    static const char *stn[5] = { "idle", "calling", "alerting", "connected", "ended" };
    struct jb j; jb_init(&j, "ims_state");
    jb_add(&j, ",\"why\":\"%s\",\"reg\":\"%s\",\"ims_pdn\":%d", why, g_ims_reg, g_ims_pdn);
    if (g_reg_inferred && !strcmp(g_ims_reg, "registered")) jb_add(&j, ",\"reg_inferred\":1");
    if (g_voice_on) jb_add(&j, ",\"voice_bearer\":\"%s\",\"voice_qi\":%d", g_voice_rat, g_voice_5qi);
    if (g_ims_reg_expires >= 0) jb_add(&j, ",\"reg_expires\":%d", g_ims_reg_expires);
    if (!c && g_uc.active && g_uc.have_sip && !g_uc.ended) {
        const char *st = g_uc.t_200 ? "connected" : g_uc.t_180 ? "alerting" : "calling";
        jb_add(&j, ",\"call\":\"%s\",\"call_src\":\"logcat\",\"dir\":\"%s\",\"rat\":\"%s\"", st,
               g_uc.dir == 1 ? "MO" : g_uc.dir == 2 ? "MT" : "?", g_uc.b_rat[0] ? g_uc.b_rat : on_nr_sa() ? "NR" : "LTE");
        if (g_uc.codec[0]) jb_add(&j, ",\"codec\":\"%s\"", g_uc.codec);
        if (g_voice_5qi == 2 || g_uc.v_up > g_uc.v_down) jb_add(&j, ",\"video_flow\":1");
        if (g_uc.crbt_video) jb_add(&j, ",\"crbt_video\":1");
    } else if (c) {
        jb_add(&j, ",\"call\":\"%s\",\"dir\":\"%s\",\"call_id\":\"%08x\"", stn[c->state], c->mo ? "MO" : "MT", c->h);
        if (c->codec[0]) jb_add(&j, ",\"codec\":\"%s\"", c->codec);
        if (c->pani[0]) jb_add(&j, ",\"access\":\"%s\"", c->pani);
        jb_add(&j, ",\"rat\":\"%s\"", c->efb ? "LTE(EPSFB)" : c->sa ? "NR" : "LTE");
        if (c->video) jb_add(&j, ",\"video\":1");
    } else if (g_uc.active && g_uc.ended) jb_add(&j, ",\"call\":\"idle\",\"ending\":1");
    else if (g_voice_on) jb_add(&j, ",\"call\":\"connected\",\"call_src\":\"qos\",\"rat\":\"%s\"%s", g_voice_rat, g_voice_5qi == 2 ? ",\"video\":1" : "");
    else jb_add(&j, ",\"call\":\"idle\"");
    jb_emit(&j);
}
static void ims_event(struct ims_call *c, const char *ev, const char *extra) {
    struct jb j; jb_init(&j, "event");
    jb_add(&j, ",\"rat\":\"IMS\",\"event\":\"%s\",\"msg\":\"%s\"", ev, extra ? extra : "");
    if (c) {
        jb_add(&j, ",\"call_id\":\"%08x\",\"dir\":\"%s\"", c->h, c->mo ? "MO" : "MT");
        if (c->codec[0]) jb_add(&j, ",\"codec\":\"%s\"", c->codec);
    }
    jb_add(&j, ",\"tentative\":1");
    jb_emit(&j);
}
static struct ims_call *call_find(uint32_t h, int create) {
    struct ims_call *free_c = NULL, *old = NULL;
    for (int i = 0; i < 4; i++) {
        if (g_calls[i].used && g_calls[i].h == h) return &g_calls[i];
        if (!g_calls[i].used && !free_c) free_c = &g_calls[i];
        if (!old || g_calls[i].t_last < old->t_last) old = &g_calls[i];
    }
    if (!create) return NULL;
    struct ims_call *c = free_c ? free_c : old;
    memset(c, 0, sizeof(*c)); c->used = 1; c->h = h;
    return c;
}
static int on_nr_sa(void) { return g_t_nr_rrc && g_t_nr_rrc >= g_t_lte_rrc; }
/* called from the RRC parsers (msg may be "") */
static void ims_rrc_hook(int nr, const char *msg) {
    int64_t now = mono_ms();
    if (nr && !strcmp(msg, "mobilityFromNRCommand") && g_uc.active && !g_uc.ended && !g_uc.t_nr_leave) g_uc.t_nr_leave = ev_ms();
    if (!nr && (!strcmp(msg, "rrcConnectionRelease") || !strcmp(msg, "mobilityFromEUTRACommand"))) g_t_lte_rel_ev = ev_ms();
    if (nr && g_efb_return_pending && !(g_uc.active && !g_uc.ended)) {   /* 2.2: back on NR after an EPS fallback call */
        int64_t t = ev_ms();
        g_efb_return_pending = 0;
        struct jb j; jb_init(&j, "event");
        jb_add(&j, ",\"rat\":\"IMS\",\"event\":\"eps_fb_return\",\"msg\":\"%s\"", msg);
        if (g_t_lte_rel_ev && t - g_t_lte_rel_ev < 15000 && g_t_lte_rel_ev >= g_t_call_end_ev - 60000) jb_add(&j, ",\"lte_release_to_nr_ms\":%lld", (long long)(t - g_t_lte_rel_ev));
        if (g_t_call_end_ev) jb_add(&j, ",\"call_end_to_nr_ms\":%lld", (long long)(t - g_t_call_end_ev));
        jb_emit(&j);
    }
    if (nr) {
        g_t_nr_rrc = now;
        if (!strcmp(msg, "mobilityFromNRCommand") || !strcmp(msg, "rrcRelease")) { g_t_nr_leave = now; snprintf(g_nr_leave_msg, sizeof(g_nr_leave_msg), "%s", msg); }
        return;
    }
    g_t_lte_rrc = now;
    for (int i = 0; i < 4; i++) {
        struct ims_call *c = &g_calls[i];
        if (!c->used || !c->efb_watch) continue;
        c->efb_watch = 0;
        if (now - c->t0 > 20000 || c->state >= 4) continue;
        c->efb = 1;
        const char *trig = (g_t_nr_leave && g_t_nr_leave >= c->t0 && now - g_t_nr_leave <= 5000) ? g_nr_leave_msg : "lte_rrc";
        struct jb j; jb_init(&j, "event");
        jb_add(&j, ",\"rat\":\"IMS\",\"event\":\"eps_fallback\",\"msg\":\"%s\",\"call_id\":\"%08x\",\"dir\":\"%s\",\"delay_ms\":%lld,\"call_state\":%d,\"tentative\":1",
               trig, c->h, c->mo ? "MO" : "MT", (long long)(now - c->t0), c->state);
        jb_emit(&j);
        ims_state_emit("eps_fallback");
    }
}
static void uc_sip(int64_t t, int tx, const char *method, int code, const char *cseq_m, long cseq);
/* Shared SIP text decoder. The DIAG 0x156E path and the AF_PACKET sniffing
   thread both land here, so both sources emit one record schema, drive the
   same registration/call state machine and keep the same privacy rules:
   decoded_tree_private is for the live view only and is stripped at export
   time (see excludedDiagnosticKeys in RootDiagViewModel.kt), and the Call-ID
   is reduced to a 32-bit hash before it reaches any JSON. */
static int sip_addr_known(const struct sip_sniff_addr *addr) {
    for (int i = 0; i < (addr->v6 ? 16 : 4); i++) if (addr->b[i]) return 1;
    return 0;
}

static void sip_apply(const char *t, int tn, int dir, int has_sdp, uint32_t h,
                      int mtype, int hdr_status, const char *src,
                      const struct sip_sniff_pkt *transport) {
    int e = 0; while (e < tn && t[e] != '\r' && t[e] != '\n') e++;
    char method[24] = "", reason[64] = "", cseqm[24] = "", rsn[96] = "", codec[32] = "", pani[32] = "";
    int code = 0, video = 0, expires = -1;
    if (e > 8 && !strncmp(t, "SIP/2.0 ", 8)) {
        code = atoi(t + 8);
        int k = 8; while (k < e && t[k] != ' ') k++;
        if (k < e) redact(t + k + 1, e - k - 1 > 40 ? 40 : e - k - 1, reason, sizeof(reason));
    } else {
        int k = 0; while (k < e && k < 20 && t[k] >= 'A' && t[k] <= 'Z') { method[k] = t[k]; k++; }
        method[k] = 0;
    }
    const char *v; int vl;
    long cseqn = -1;
    if ((vl = sip_hdr(t, tn, "CSeq", NULL, &v)) > 0) {
        cseqn = strtol(v, NULL, 10);
        int k = 0; while (k < vl && v[k] != ' ') k++;
        while (k < vl && v[k] == ' ') k++;
        int m = 0; while (k < vl && m < 20 && v[k] >= 'A' && v[k] <= 'Z') cseqm[m++] = v[k++];
        cseqm[m] = 0;
    }
    if ((vl = sip_hdr(t, tn, "Reason", NULL, &v)) > 0) redact(v, vl > 80 ? 80 : vl, rsn, sizeof(rsn));
    if ((vl = sip_hdr(t, tn, "P-Access-Network-Info", NULL, &v)) > 0) {
        int m = 0; while (m < vl && m < 30 && v[m] != ';' && v[m] != ' ' && v[m] != ',') m++;
        redact(v, m, pani, sizeof(pani));
    }
    if ((vl = sip_hdr(t, tn, "Expires", NULL, &v)) > 0) expires = atoi(v);
    else if ((vl = sip_hdr(t, tn, "Contact", "m", &v)) > 0) {
        for (int k = 0; k + 8 < vl; k++) if (!strncasecmp(v + k, "expires=", 8)) { expires = atoi(v + k + 8); break; }
    }
    int max_forwards = -1;
    char content_type[64] = "";
    if ((vl = sip_hdr(t, tn, "Max-Forwards", NULL, &v)) > 0) {
        int mf = atoi(v);
        if (mf >= 0 && mf <= 255) max_forwards = mf;
    }
    if ((vl = sip_hdr(t, tn, "Content-Type", "c", &v)) > 0) {
        int m = 0;
        for (int i = 0; i < vl && m < (int)sizeof(content_type) - 1; i++) {
            unsigned char ch = (unsigned char)v[i];
            if (ch == ';' || ch == ' ' || ch == '\t') break;
            if (isalnum(ch) || ch == '/' || ch == '-' || ch == '+' || ch == '.') content_type[m++] = (char)ch;
            else { m = 0; break; }
        }
        content_type[m] = 0;
        if (!strchr(content_type, '/')) content_type[0] = 0;
    }
    if (has_sdp || strstr(t, "application/sdp")) sdp_codec(t, tn, codec, sizeof(codec), &video);
    struct jb j; jb_init(&j, "sip");
    jb_add(&j, ",\"src\":\"%s\",\"dir\":\"%s\",\"call_id\":\"%08x\",\"len\":%d,\"sip_key\":\"%08x\"",
           src, dir ? "UL" : "DL", h, tn, sip_msg_key(dir ? 1 : 0, code, method, cseqn, cseqm));
    if (transport) {
        char source[INET6_ADDRSTRLEN] = "", destination[INET6_ADDRSTRLEN] = "";
        if (sip_addr_known(&transport->src))
            inet_ntop(transport->src.v6 ? AF_INET6 : AF_INET, transport->src.b, source, sizeof(source));
        if (sip_addr_known(&transport->dst))
            inet_ntop(transport->dst.v6 ? AF_INET6 : AF_INET, transport->dst.b, destination, sizeof(destination));
        jb_add(&j, ",\"transport\":\"%s\",\"src_port\":%d,\"dst_port\":%d",
               transport->proto == 6 ? "TCP" : "UDP", transport->sport, transport->dport);
        if (source[0]) jb_add(&j, ",\"src_ip\":\"%s\"", source);
        if (destination[0]) jb_add(&j, ",\"dst_ip\":\"%s\"", destination);
    }
    if (mtype > 0) jb_add(&j, ",\"msg_type\":%d", mtype);
    if (code) jb_add(&j, ",\"status\":%d,\"reason\":\"%s\"", code, reason); else jb_add(&j, ",\"method\":\"%s\"", method);
    if (hdr_status && !code) jb_add(&j, ",\"hdr_status\":%d", hdr_status);
    if (cseqm[0]) jb_add(&j, ",\"cseq\":\"%s\"", cseqm);
    if (cseqn >= 0) jb_add(&j, ",\"cseq_num\":%ld", cseqn);
    if (max_forwards >= 0) jb_i(&j, "max_forwards", max_forwards);
    if (content_type[0]) jb_add(&j, ",\"content_type\":\"%s\"", content_type);
    if (has_sdp) jb_add(&j, ",\"sdp\":1");
    if (codec[0]) jb_add(&j, ",\"codec\":\"%s\"", codec);
    if (video) jb_add(&j, ",\"video\":1");
    if (pani[0]) jb_add(&j, ",\"access\":\"%s\"", pani);
    if (expires >= 0) jb_add(&j, ",\"expires\":%d", expires);
    if (rsn[0]) jb_add(&j, ",\"reason_hdr\":\"%s\"", rsn);
    int json_n = j.n;
    memcpy(g_signal_json, j.b, (size_t)json_n);
    json_n += snprintf(g_signal_json + json_n, sizeof(g_signal_json) - (size_t)json_n,
                       ",\"decoded_tree_private\":");
    signal_json_string(&json_n, t);
    g_signal_json[json_n++] = '}';
    g_signal_json[json_n] = 0;
    emit_locked(g_signal_json);
    sip_dup_note(&g_sip_dup, sip_msg_key(dir ? 1 : 0, code, method, cseqn, cseqm), h, mono_ms());
    uc_sip(ev_ms(), dir == 1, method, code, cseqm, cseqn);

    int64_t now = mono_ms();
    /* registration */
    static int reg_req_expires = -1;
    if (!code && !strcmp(method, "REGISTER") && dir == 1) reg_req_expires = expires;
    if (code && !strcmp(cseqm, "REGISTER")) {
        char ex[48];
        if (code >= 200 && code < 300) {
            int exp = expires >= 0 ? expires : reg_req_expires;
            snprintf(g_ims_reg, sizeof(g_ims_reg), "%s", exp == 0 ? "deregistered" : "registered"); g_reg_inferred = 0;
            g_ims_reg_expires = exp;
            snprintf(ex, sizeof(ex), "%d expires=%d", code, exp);
            ims_event(NULL, exp == 0 ? "ims_deregister" : "ims_register", ex);
            ims_state_emit("register");
        } else if (code >= 300 && code != 401 && code != 407) {
            snprintf(g_ims_reg, sizeof(g_ims_reg), "failed"); g_reg_inferred = 0;
            snprintf(ex, sizeof(ex), "%d %s", code, reason);
            ims_event(NULL, "ims_register_fail", ex);
            ims_state_emit("register");
        }
    }
    /* calls */
    struct ims_call *c = NULL;
    if (!code && !strcmp(method, "INVITE")) {
        c = call_find(h, 0);
        if (!c || c->state >= 4) {
            c = call_find(h, 1);
            c->mo = dir == 1; c->state = 1; c->t0 = now; c->sa = on_nr_sa(); c->efb_watch = c->sa;
            if (pani[0]) snprintf(c->pani, sizeof(c->pani), "%s", pani);
            if (codec[0]) snprintf(c->codec, sizeof(c->codec), "%s", codec);
            c->video = video; c->t_last = now;
            char ex[64]; snprintf(ex, sizeof(ex), "%s%s", c->sa ? "on NR" : "on LTE", c->video ? " video" : "");
            ims_event(c, "call_start", ex);
            ims_state_emit("call_start");
            return;
        }
    }
    c = call_find(h, 0);
    if (!c || c->state >= 4) return;
    c->t_last = now;
    if (codec[0]) snprintf(c->codec, sizeof(c->codec), "%s", codec);
    if (pani[0] && !c->pani[0]) snprintf(c->pani, sizeof(c->pani), "%s", pani);
    char ex[160];
    if (code && !strcmp(cseqm, "INVITE")) {
        if (code >= 180 && code < 190 && c->state < 2) {
            c->state = 2; c->t_alert = now;
            snprintf(ex, sizeof(ex), "%d setup_ms=%lld", code, (long long)(now - c->t0));
            ims_event(c, "call_alerting", ex);
            ims_state_emit("alerting");
        } else if (code >= 200 && code < 300 && c->state < 3) {
            c->state = 3; c->t_conn = now; c->efb_watch = 0;
            snprintf(ex, sizeof(ex), "%d setup_ms=%lld rat=%s", code, (long long)(now - c->t0), c->efb ? "LTE(EPSFB)" : c->sa ? "NR" : "LTE");
            ims_event(c, "call_connected", ex);
            ims_state_emit("connected");
        } else if (code >= 300 && code != 401 && code != 407 && c->state < 3) {
            c->state = 4;
            snprintf(ex, sizeof(ex), "%d %s%s%s after_ms=%lld%s", code, reason, rsn[0] ? " | " : "", rsn, (long long)(now - c->t0), c->efb_watch ? " efb_pending" : "");
            ims_event(c, code == 487 ? "call_cancelled" : "call_fail", ex);
            ims_state_emit("fail");
        }
    } else if (!code && !strcmp(method, "CANCEL")) {
        c->state = 4;
        snprintf(ex, sizeof(ex), "by=%s after_ms=%lld", dir ? "local" : "remote", (long long)(now - c->t0));
        ims_event(c, "call_cancelled", ex);
        ims_state_emit("cancel");
    } else if (!code && !strcmp(method, "BYE")) {
        int conn = c->state == 3;
        c->state = 4;
        int abn = rsn[0] && (strcasestr(rsn, "RTP") || strcasestr(rsn, "timeout") || strcasestr(rsn, "cause=503") || strcasestr(rsn, "cause=408") ||
                             strcasestr(rsn, "cause=41") || strcasestr(rsn, "cause=38") || strcasestr(rsn, "cause=47"));
        snprintf(ex, sizeof(ex), "by=%s dur_s=%lld%s%s%s", dir ? "local" : "remote", conn ? (long long)((now - c->t_conn) / 1000) : 0LL,
                 rsn[0] ? " reason=" : "", rsn, abn ? " abnormal" : "");
        ims_event(c, abn ? "call_drop" : "call_end", ex);
        ims_state_emit("end");
    }
}
/* DIAG 0x156E v1: binary header + call_id + SIP text; delegates the text to
   the shared decoder so pcap and DIAG records stay byte-identical in schema. */
static void parse_ims_sip(const uint8_t *b, int n) {
    if (n < 16) return;
    layout_seen(0x156E, b[0], b, n < 16 ? n : 16);   /* header only: never dump SIP text into JSON */
    if (b[0] != 1) { unknown_layout(0x156E, b[0], b, 4, "version"); return; }
    int dir = b[1], has_sdp = b[2], cil = b[3], sl = rd16(b + 6), mtype = rd16(b + 8), status = rd16(b + 10);
    if (16 + cil + sl > n || dir > 1) { unknown_layout(0x156E, b[0], b, 4, "length"); return; }
    const char *cid = (const char *)b + 16; int cidn = cil;
    while (cidn > 0 && !cid[cidn - 1]) cidn--;
    if (sl > 16384) return;
    char text[16385];
    memcpy(text, b + 16 + cil, (size_t)sl);
    text[sl] = 0;
    int tn = sl;
    while (tn > 0 && !text[tn - 1]) tn--;
    sip_apply(text, tn, dir, has_sdp, fnv1a(cid, cidn), mtype, status, "0x156E", NULL);
    g_diag_ims_pkts++;
}
/* length-prefixed (u8) string inside an IMS log; returns new pos or -1 */
static int ims_lpstr(const uint8_t *b, int n, int p, const char **s, int *sl) {
    if (p >= n) return -1;
    int l = b[p]; if (p + 1 + l > n) return -1;
    *s = (const char *)b + p + 1; *sl = l; while (*sl > 0 && !(*s)[*sl - 1]) (*sl)--;
    return p + 1 + l;
}
/* 0x1830 IMS VoLTE Session Setup v2 (SCAT only): dialed(lp) dir(u8) call_id(lp) call_type(u32) orig(lp) term(lp) result(u16) delay(u32) u8.
   Only non-identifying fields are emitted. */
static void parse_ims_1830(const uint8_t *b, int n) {
    if (n < 2) return;
    layout_seen(0x1830, b[0], b, 2);
    if (b[0] != 2) { unknown_layout(0x1830, b[0], b, 2, "version"); return; }
    const char *s, *cid; int sl, cl, p = 1;
    if ((p = ims_lpstr(b, n, p, &s, &sl)) < 0 || p + 1 > n) goto bad;
    int dir = b[p++];
    if ((p = ims_lpstr(b, n, p, &cid, &cl)) < 0 || p + 4 > n) goto bad;
    uint32_t ctype = rd32(b + p); p += 4;
    if ((p = ims_lpstr(b, n, p, &s, &sl)) < 0) goto bad;
    if ((p = ims_lpstr(b, n, p, &s, &sl)) < 0 || p + 7 > n) goto bad;
    {
        struct jb j; jb_init(&j, "ims_session");
        jb_add(&j, ",\"src\":\"0x1830\",\"dir\":%d,\"call_id\":\"%08x\",\"call_type\":%u,\"result\":%u,\"setup_delay\":%u,\"tentative\":1",
               dir, fnv1a(cid, cl), ctype, rd16(b + p), rd32(b + p + 2));
        jb_emit(&j);
    }
    return;
bad:
    unknown_layout(0x1830, b[0], b, 2, "length");
}
/* 0x1832 IMS Registration v1 (SCAT only): reg_type(u8) call_id(lp) request_uri(lp) to(lp) result(u16) */
static void parse_ims_1832(const uint8_t *b, int n) {
    if (n < 3) return;
    layout_seen(0x1832, b[0], b, 2);
    if (b[0] != 1) { unknown_layout(0x1832, b[0], b, 2, "version"); return; }
    const char *s, *cid; int sl, cl, p = 2;
    if ((p = ims_lpstr(b, n, p, &cid, &cl)) < 0 || (p = ims_lpstr(b, n, p, &s, &sl)) < 0 ||
        (p = ims_lpstr(b, n, p, &s, &sl)) < 0 || p + 2 > n) { unknown_layout(0x1832, b[0], b, 2, "length"); return; }
    struct jb j; jb_init(&j, "ims_reg_log");
    jb_add(&j, ",\"src\":\"0x1832\",\"reg_type\":%d,\"call_id\":\"%08x\",\"result\":%u,\"tentative\":1", b[1], fnv1a(cid, cl), rd16(b + p));
    jb_emit(&j);
}
/* RTP / RTCP / voice-stats logs: layouts multi-version and not cross-checked -> raw only; per-call log counts */
static uint32_t g_ims_media[4]; static int64_t g_ims_media_t;
static void ims_media_count(int k, uint16_t code, const uint8_t *b, int n) {
    if (n >= 1) layout_seen(code, b[0], b, n < 8 ? n : 8);   /* 8-byte head only: payload may contain addresses */
    g_ims_media[k]++;
    int64_t now = mono_ms();
    if (!g_ims_media_t) g_ims_media_t = now;
    if (now - g_ims_media_t >= 5000) {
        struct jb j; jb_init(&j, "ims_media");
        jb_add(&j, ",\"dt_ms\":%lld,\"rtp_logs\":%u,\"rtp_loss_logs\":%u,\"rtcp_logs\":%u,\"voice_stats_logs\":%u,\"tentative\":1",
               (long long)(now - g_ims_media_t), g_ims_media[0], g_ims_media[1], g_ims_media[2], g_ims_media[3]);
        jb_emit(&j);
        memset(g_ims_media, 0, sizeof(g_ims_media)); g_ims_media_t = now;
    }
}

/* ------------------------------------------------------------------ */
/* 2.0: voice-bearer based call detection from plain NAS (works without any modem IMS/SIP log).
   Samsung's IMS stack runs on the AP, so 0x156E & co. never arrive on this phone (run6: 0 packets);
   the network still has to add a GBR QoS flow (5QI 1 voice / 2 video) to the IMS PDU session for every VoNR call
   (LTE: dedicated EPS bearer QCI 1 on the IMS APN), and that is visible in the plain NAS logs:
     NR 0xB80A/0xB80B: u32 ver, 3 B std ver, then the NAS PDU (SCAT); 5GSM inside UL/DL NAS TRANSPORT (24.501).
     LTE 0xB0E2/0xB0E3: u8 ver, 3 B std ver, then the ESM PDU (SCAT); 24.301.
   run6 (real VoNR call): PSI 2 DNN "IMS" accept, then PDU SESSION MODIFICATION COMMAND creating QFI 2 5QI 1
   (GFBR/MFBR 52 kbps), deleted 17.6 s later. Only DNN/APN, PSI/EBI, QFI, 5QI/QCI and bit rates are emitted. */
struct psi_st {
    int used, ims, pdu_type, ssc_mode, sst, sd_present;
    uint32_t sd;
    char dnn[24], ipv4[INET_ADDRSTRLEN], ipv6[INET6_ADDRSTRLEN];
    int qfi5qi[64];
};
static struct psi_st g_psi[DIAG_SIM_STATES][16];
static char g_nas_tmsi[DIAG_SIM_STATES][9];
struct ebi_st { int used, ims, qci, linked; };
static struct ebi_st g_ebi[DIAG_SIM_STATES][16];
static void update_ims_bearer(const char *why) {
    int inferred = 0, established = 0;
    for (int sim = 0; sim < DIAG_SIM_STATES; sim++)
    for (int i = 0; i < 16; i++) {
        if (g_psi[sim][i].used) {
            established |= g_psi[sim][i].ims == 1;
            inferred |= g_psi[sim][i].ims == 2;
        }
        if (g_ebi[sim][i].used && !g_ebi[sim][i].linked) {
            established |= g_ebi[sim][i].ims == 1;
            inferred |= g_ebi[sim][i].ims == 2;
        }
    }
    int state = established ? 1 : inferred ? 2 : 0;
    if (state != g_ims_pdn) {
        g_ims_pdn = state;
        ims_state_emit(why);
    }
}
static void nas_dnn(const uint8_t *v, int l, char *out, int cap) {
    int o = 0;
    for (int p = 0; p < l && o < cap - 1; ) {
        int k = v[p++]; if (o && o < cap - 1) out[o++] = '.';
        for (int i = 0; i < k && p < l && o < cap - 1; i++, p++) { char c = (char)v[p]; out[o++] = (isalnum((uint8_t)c) || c == '-' || c == '_') ? c : '?'; }
    }
    out[o] = 0;
}
static int is_ims_name(const char *s) { return !strncasecmp(s, "ims", 3) && (s[3] == 0 || s[3] == '.'); }
static void uc_emit(const char *why) {
    struct ucall *u = &g_uc;
    if (!u->active) return;
    struct jb j; jb_init(&j, "ims_call");
    jb_add(&j, ",\"n\":%d,\"dir\":\"%s\",\"dir_src\":\"%s\",\"src\":\"%s\",\"t_start\":%lld", u->n,
           u->dir == 1 ? "MO" : u->dir == 2 ? "MT" : "unknown", u->dir_src[0] ? u->dir_src : "none",
           u->have_sip && u->b_up ? "sip+nas" : u->have_sip ? "sip" : "nas", (long long)u->t_start);
    if (u->b_rat[0]) jb_add(&j, ",\"rat\":\"%s\",\"qi\":%d", u->b_rat, u->b_qi);
    if (u->codec[0]) jb_add(&j, ",\"codec\":\"%s\"", u->codec);
    if (u->t_inv) {
        if (u->t_100) jb_add(&j, ",\"inv_100_ms\":%lld", (long long)(u->t_100 - u->t_inv));
        if (u->t_183) jb_add(&j, ",\"inv_183_ms\":%lld", (long long)(u->t_183 - u->t_inv));
        if (u->t_180) jb_add(&j, ",\"inv_180_ms\":%lld", (long long)(u->t_180 - u->t_inv));
        if (u->t_200) jb_add(&j, ",\"inv_200_ms\":%lld", (long long)(u->t_200 - u->t_inv));
        if (u->b_up) jb_add(&j, ",\"inv_bearer_ms\":%lld", (long long)(u->b_up - u->t_inv));
    }
    int64_t tend = u->t_bye ? u->t_bye : u->t_end ? u->t_end : u->b_down;
    if (u->t_200 && tend > u->t_200) jb_add(&j, ",\"talk_s\":%.1f", (tend - u->t_200) / 1000.0);
    if (u->b_up && u->b_down > u->b_up) jb_add(&j, ",\"bearer_s\":%.1f", (u->b_down - u->b_up) / 1000.0);
    if (u->v_up) jb_add(&j, ",\"video_flow_s\":%.1f", ((u->v_down > u->v_up ? u->v_down : ev_ms()) - u->v_up) / 1000.0);
    const char *end = u->cancel ? "cancel" : u->final_code >= 300 ? "rejected" : u->t_bye ? (u->bye_tx ? "local_bye" : "remote_bye")
                    : u->b_down ? "bearer_down" : why;
    jb_add(&j, ",\"end\":\"%s\"", end);
    /* 2.3: who ended it (UE sent the final >=300 / CANCEL / BYE = local) and how long it rang without an answer */
    if (u->cancel || u->t_bye) jb_add(&j, ",\"end_by\":\"%s\"", u->bye_tx ? "local" : "remote");
    else if (u->final_code >= 300) jb_add(&j, ",\"end_by\":\"%s\"", u->final_tx ? "local" : "remote");
    if (u->t_180 && !u->t_200 && u->t_end > u->t_180) jb_add(&j, ",\"ring_s\":%.1f", (u->t_end - u->t_180) / 1000.0);
    if (u->final_code) jb_add(&j, ",\"final_code\":%d", u->final_code);
    if (u->sip_cause) jb_add(&j, ",\"reason_cause\":%d", u->sip_cause);
    if (u->reason[0]) jb_add(&j, ",\"reason\":\"%s\"", u->reason);
    if (u->err) jb_add(&j, ",\"err\":%d", u->err);
    if (u->crbt_video) jb_add(&j, ",\"crbt_video\":1");
    if (u->video_lost) jb_add(&j, ",\"video_bearer_lost\":1");
    if (u->rrc_cause[0]) jb_add(&j, ",\"rrc_cause\":\"%s\"", u->rrc_cause);
    if (u->ims_reason) jb_add(&j, ",\"ims_reason\":%d", u->ims_reason);
    if (u->t_nr_leave && u->t_inv) jb_add(&j, ",\"inv_to_epsfb_ms\":%lld", (long long)(u->t_nr_leave - u->t_inv));
    if (!u->have_sip) jb_add(&j, ",\"tentative\":1");
    if (!strncmp(u->b_rat, "LTE(EPS", 7)) g_efb_return_pending = 1;
    g_t_call_end_ev = u->t_bye ? u->t_bye : u->b_down ? u->b_down : ev_ms();
    jb_emit(&j);
    u->active = 0;
    ims_state_emit("call_record");
}
static void uc_start(int64_t t, int dir, const char *src) {
    if (g_uc.active) uc_emit("superseded");
    memset(&g_uc, 0, sizeof(g_uc));
    g_uc.active = 1; g_uc.n = ++g_uc_n; g_uc.t_start = t; g_uc.dir = dir;
    snprintf(g_uc.dir_src, sizeof(g_uc.dir_src), "%s", dir ? src : "");
    if (g_setup_cause_t && mono_ms() - g_setup_cause_t < 5000) snprintf(g_uc.rrc_cause, sizeof(g_uc.rrc_cause), "%s", g_setup_cause);
}
static void uc_tick(int64_t t) {
    if (!g_uc.active) return;
    if (g_uc.ended && t - g_uc.t_end > 5000) uc_emit("timeout");
    else if (!g_uc.ended && g_uc.have_sip && !g_uc.b_up && !g_uc.t_200 && t - g_uc.t_inv > 180000) uc_emit("timeout");
}
static void uc_dialog_end(int64_t t) {
    g_uc.ended = 1; g_uc.t_end = t;
    if (!g_uc.b_up || g_uc.b_down) uc_emit("sip_end");   /* else wait for the bearer release (or 5 s) */
    else ims_state_emit("call_end");
}
/* NAS voice bearer up/down (called from voice_update) */
static void uc_bearer(int on, const char *rat, int q) {
    int64_t t = ev_ms(); uc_tick(t);
    if (on) {
        if (!g_uc.active || (g_uc.ended && g_uc.b_down)) {
            int dir = 0;
            if (g_setup_cause_t && mono_ms() - g_setup_cause_t < 5000) dir = !strcmp(g_setup_cause, "mt-Access") ? 2 : strstr(g_setup_cause, "mo-Voice") || strstr(g_setup_cause, "mo-Video") ? 1 : 0;
            uc_start(t, dir, "rrc");
        }
        if (!g_uc.b_up) { g_uc.b_up = t; g_uc.b_qi = q; snprintf(g_uc.b_rat, sizeof(g_uc.b_rat), "%s", rat); }
    } else if (g_uc.active) {
        g_uc.b_down = t;
        if (!g_uc.have_sip || g_uc.ended) uc_emit("bearer_down");
    }
}
static void uc_video(int on) {
    int64_t t = ev_ms();
    if (!g_uc.active) return;
    if (on && !(g_uc.v_up > g_uc.v_down)) { g_uc.v_up = t; g_uc.v_down = 0; }
    else if (!on && g_uc.v_up > g_uc.v_down) g_uc.v_down = t;
}
/* 2.2: IMS registration flow (MMTel profile only; RCS ignored) */
static struct { int64_t t_req, t_401, t_200, t_air_off; int done, dereg_cseq, lc_imsregi; double kpi_sip, kpi_total, kpi_pdn; } g_reg = { .dereg_cseq = -1 };
static void reg_set(const char *st, const char *why) {
    if (strcmp(g_ims_reg, st) || g_reg_inferred) { snprintf(g_ims_reg, sizeof(g_ims_reg), "%s", st); g_reg_inferred = 0; ims_state_emit(why); }
}
static void reg_record(const char *result, int reason) {
    struct jb j; jb_init(&j, "ims_reg");
    jb_add(&j, ",\"result\":\"%s\",\"src\":\"logcat\"", result);
    if (reason >= 0) jb_add(&j, ",\"reason\":%d", reason);
    if (!strcmp(result, "registered")) {
        if (g_reg.t_req && g_reg.t_200 >= g_reg.t_req) jb_add(&j, ",\"register_to_200_ms\":%lld", (long long)(g_reg.t_200 - g_reg.t_req));
        if (g_reg.t_req && g_reg.t_401 >= g_reg.t_req) jb_add(&j, ",\"register_to_401_ms\":%lld", (long long)(g_reg.t_401 - g_reg.t_req));
        if (g_reg.t_air_off && g_reg.t_200 > g_reg.t_air_off) jb_add(&j, ",\"airplane_off_to_200_ms\":%lld", (long long)(g_reg.t_200 - g_reg.t_air_off));
        if (g_t_ims_pdu_ev && g_reg.t_req && g_reg.t_req - g_t_ims_pdu_ev > -5000 && g_reg.t_req - g_t_ims_pdu_ev < 60000)
            jb_add(&j, ",\"ims_pdu_to_register_ms\":%lld", (long long)(g_reg.t_req - g_t_ims_pdu_ev));
        if (g_reg.kpi_sip > 0) jb_add(&j, ",\"kpi_sip_reg_s\":%.3f", g_reg.kpi_sip);
        if (g_reg.kpi_total > 0) jb_add(&j, ",\"kpi_total_s\":%.3f", g_reg.kpi_total);
        if (g_reg.kpi_pdn > 0) jb_add(&j, ",\"kpi_pdn_setup_s\":%.3f", g_reg.kpi_pdn);
        g_reg.t_air_off = 0; g_reg.kpi_sip = g_reg.kpi_total = 0;
    }
    jb_emit(&j);
}
/* SIP message seen in the AP log. tx = sent by the UE. */
static void uc_sip(int64_t t, int tx, const char *method, int code, const char *cseq_m, long cseq) {
    uc_tick(t);
    if (method[0]) {
        if (!strcmp(method, "REGISTER")) {
            if (tx && (g_reg.done || !g_reg.t_req)) { g_reg.t_req = t; g_reg.t_401 = g_reg.t_200 = 0; g_reg.done = 0; }
            return;
        }
        if (!strcmp(method, "INVITE")) {
            if (g_uc.active && !g_uc.have_sip && !g_uc.ended && t - g_uc.t_start < 5000) {   /* NAS saw the bearer first */
                g_uc.dir = tx ? 1 : 2; snprintf(g_uc.dir_src, sizeof(g_uc.dir_src), "sip");
            } else if (g_uc.active && g_uc.have_sip && !g_uc.ended) return;                    /* re-INVITE */
            else uc_start(t, tx ? 1 : 2, "sip");
            g_uc.have_sip = 1; g_uc.t_inv = t;
            if (g_uc.t_start > t) g_uc.t_start = t;
            /* 2.3: an MMTel INVITE (sent or received) needs a registered IMS; capture started while registered (run9) */
            if (!strcmp(g_ims_reg, "unknown")) { snprintf(g_ims_reg, sizeof(g_ims_reg), "registered"); g_reg_inferred = 1; }
            ims_state_emit("sip");
        } else if (!g_uc.active || !g_uc.have_sip) return;
        else if (!strcmp(method, "ACK")) { if (!g_uc.t_ack) g_uc.t_ack = t; }
        else if (!strcmp(method, "BYE")) { if (!g_uc.t_bye) { g_uc.t_bye = t; g_uc.bye_tx = tx; } }
        else if (!strcmp(method, "CANCEL")) { g_uc.cancel = 1; g_uc.bye_tx = tx; if (!g_uc.t_bye) g_uc.t_bye = t; }
        return;
    }
    if (!strcmp(cseq_m, "REGISTER")) {
        if (code == 401 || code == 407) { if (!g_reg.t_401) g_reg.t_401 = t; return; }
        if (code == 200) {
            if (cseq == g_reg.dereg_cseq) { reg_set("deregistered", "deregister"); g_reg.done = 1; return; }
            g_reg.t_200 = t; g_reg.done = 1;
            reg_set("registered", "register");
            if (!g_reg.lc_imsregi) reg_record("registered", -1);
        } else if (code >= 300) { g_reg.done = 1; reg_set("failed", "register"); struct jb j; jb_init(&j, "ims_reg"); jb_add(&j, ",\"result\":\"failed\",\"code\":%d,\"src\":\"logcat\"", code); jb_emit(&j); }
        return;
    }
    if (!g_uc.active || !g_uc.have_sip || g_uc.ended) return;
    if (!strcmp(cseq_m, "INVITE")) {
        if (code == 100 && !g_uc.t_100) g_uc.t_100 = t;
        else if (code == 183 && !g_uc.t_183) g_uc.t_183 = t;
        else if (code == 180 && !g_uc.t_180) { g_uc.t_180 = t; ims_state_emit("alerting"); }
        else if (code == 200 && !g_uc.t_200) { g_uc.t_200 = t; ims_state_emit("connected"); }
        else if (code >= 300 && !g_uc.t_200) { g_uc.final_code = code; g_uc.final_tx = tx; uc_dialog_end(t); }
    } else if ((!strcmp(cseq_m, "BYE") || !strcmp(cseq_m, "CANCEL")) && code >= 200) uc_dialog_end(t);
}

static void emit_ims_provider(const char *name, const char *status, const char *available, const char *detail) {
    struct jb j; jb_init(&j, "ims_provider");
    jb_add(&j, ",\"name\":\"%s\",\"status\":\"%s\"", name, status);
    if (available) jb_add(&j, ",\"available\":%s", available);
    if (detail && detail[0]) jb_add(&j, ",\"detail\":\"%s\"", detail);
    jb_emit(&j);
}

static void emit_sip_with_private(struct jb *j, const char *private_text) {
    int n = j->n;
    memcpy(g_signal_json, j->b, (size_t)n);
    if (private_text && private_text[0]) {
        n += snprintf(g_signal_json + n, sizeof(g_signal_json) - (size_t)n,
                      ",\"raw_text_private\":");
        signal_json_string(&n, private_text);
    }
    g_signal_json[n++] = '}';
    g_signal_json[n] = 0;
    emit_locked(g_signal_json);
}

static void apply_lc_event(const struct lc_event *e, const char *private_sip) {
    if (!e) return;
    switch (e->kind) {
    case LC_SIP_SAMSUNG: {
        int64_t msg_t = mono_ms();
        uint32_t key = sip_msg_key(e->tx ? 1 : 0, e->code, e->method, e->cseq, e->cseq_m);
        if (!sip_dup_has(&g_sip_dup, key, e->call_hash, msg_t, 3000)) {
            struct jb j; jb_init(&j, "sip");
            jb_add(&j, ",\"src\":\"logcat\",\"fmt\":\"samsung\",\"dir\":\"%s\",\"sip_key\":\"%08x\"",
                   e->tx ? "UL" : "DL", sip_msg_key(e->tx ? 1 : 0, e->code, e->method, e->cseq, e->cseq_m));
            if (e->call_hash) jb_add(&j, ",\"call_id\":\"%08x\"", e->call_hash);
            if (e->code) jb_add(&j, ",\"status\":%d,\"reason\":\"%s\"", e->code, e->reason);
            else jb_add(&j, ",\"method\":\"%s\"", e->method);
            if (e->cseq >= 0) jb_add(&j, ",\"cseq\":\"%ld %s\"", e->cseq, e->cseq_m);
            if (g_uc.active && g_uc.have_sip && !g_uc.ended) jb_add(&j, ",\"call_n\":%d", g_uc.n);
            if (e->raw && e->raw[0]) {
                /* The Samsung IMS stack logs the SIP line it is about to send or
                   has received, on the AP, before any IPSec/TLS protection.
                   decoded_tree_private carries the redacted line for the live
                   detail view; sip_text is the same line with the Call-ID
                   hashed, safe for the journal and the export. */
                char exportable[4200];
                sip_export_text(e->raw, exportable, sizeof(exportable));
                int json_n = j.n;
                memcpy(g_signal_json, j.b, (size_t)json_n);
                json_n += snprintf(g_signal_json + json_n, sizeof(g_signal_json) - (size_t)json_n,
                                   ",\"sip_text\":");
                signal_json_string(&json_n, exportable);
                json_n += snprintf(g_signal_json + json_n, sizeof(g_signal_json) - (size_t)json_n,
                                   ",\"decoded_tree_private\":");
                signal_json_string(&json_n, e->raw);
                if (private_sip && private_sip[0]) {
                    json_n += snprintf(g_signal_json + json_n, sizeof(g_signal_json) - (size_t)json_n,
                                       ",\"raw_text_private\":");
                    signal_json_string(&json_n, private_sip);
                }
                g_signal_json[json_n++] = '}';
                g_signal_json[json_n] = 0;
                emit_locked(g_signal_json);
            } else {
                emit_sip_with_private(&j, private_sip);
            }
        }
        uc_sip(e->t_ms, e->tx == 1, e->method, e->code, e->cseq_m, e->cseq);
        g_lc_sip++;
        break;
    }
    case LC_SIP_GENERIC: {
        struct jb j; jb_init(&j, "sip");
        jb_add(&j, ",\"src\":\"logcat\",\"tentative\":1");
        if (e->code) jb_add(&j, ",\"status\":%d", e->code); else jb_add(&j, ",\"method\":\"%s\"", e->method);
        emit_sip_with_private(&j, private_sip);
        g_lc_sip++;
        break;
    }
    case LC_RCS_SKIP:
        g_lc_rcs++;
        break;
    case LC_CODEC:
        if (e->codec[0] && g_uc.active && strcmp(e->codec, g_uc.codec)) {
            snprintf(g_uc.codec, sizeof(g_uc.codec), "%s", e->codec);
            ims_state_emit("codec");
        }
        break;
    case LC_CALL_STATE:
        if (!g_uc.active) break;
        if (e->reason[0]) snprintf(g_uc.reason, sizeof(g_uc.reason), "%s", e->reason);
        if (e->err) g_uc.err = e->err;
        if (e->crbt_video) g_uc.crbt_video = 1;
        if (!g_uc.dir && e->dir) {
            g_uc.dir = e->dir;
            snprintf(g_uc.dir_src, sizeof(g_uc.dir_src), "csm");
        }
        break;
    case LC_IMS_CAUSE:
        if (g_uc.active) g_uc.sip_cause = e->sip_cause;
        break;
    case LC_BEARER_LOST_QCI2:
        if (g_uc.active) g_uc.video_lost = 1;
        break;
    case LC_DEREG_CSEQ:
        g_reg.dereg_cseq = e->dereg_cseq;
        break;
    case LC_IMS_REASON:
        if (g_uc.active) g_uc.ims_reason = e->ims_reason;
        break;
    case LC_KPI_SIP: g_reg.kpi_sip = e->kpi; break;
    case LC_KPI_TOTAL: g_reg.kpi_total = e->kpi; break;
    case LC_KPI_PDN: g_reg.kpi_pdn = e->kpi; break;
    case LC_IMSREGI_REGISTERED:
        g_reg.lc_imsregi = 1;
        reg_set("registered", "register_ap");
        reg_record("registered", -1);
        break;
    case LC_IMSREGI_DEREGISTERED:
        g_reg.lc_imsregi = 1;
        reg_set("deregistered", "deregister_ap");
        reg_record("deregistered", e->reg_reason);
        break;
    case LC_AIRPLANE: {
        if (!e->airplane_on) g_reg.t_air_off = e->t_ms;
        struct jb j; jb_init(&j, "event");
        jb_add(&j, ",\"rat\":\"IMS\",\"event\":\"%s\",\"msg\":\"\"", e->airplane_on ? "airplane_on" : "airplane_off");
        jb_emit(&j);
        break;
    }
    case LC_REGISTER_AP:
        if (strcmp(g_ims_reg, "registered") || g_reg_inferred) {
            snprintf(g_ims_reg, sizeof(g_ims_reg), "registered");
            g_reg_inferred = 0;
            ims_state_emit("register_ap");
        }
        break;
    case LC_DEREGISTER_AP:
        if (strcmp(g_ims_reg, "deregistered")) {
            snprintf(g_ims_reg, sizeof(g_ims_reg), "deregistered");
            g_reg_inferred = 0;
            ims_state_emit("register_ap");
        }
        break;
    default:
        break;
    }
}

static void lc_wait_ms(int ms) {
    int64_t end = now_ms() + ms;
    while (!g_stop) {
        int64_t left = end - now_ms();
        if (left <= 0) return;
        if (left > 200) left = 200;
        struct timespec ts = { 0, (long)left * 1000000L };
        nanosleep(&ts, NULL);
    }
}

static void *logcat_thread(void *arg) {
    (void)arg;
    int backoff = 2000;
    long fd_limit = sysconf(_SC_OPEN_MAX);
    while (!g_stop) {
        int pfd[2];
        if (pipe2(pfd, O_CLOEXEC) != 0) {
            pthread_mutex_lock(&g_mu);
            emit_ims_provider("samsung_logcat", "unavailable", "false", "pipe_failed");
            pthread_mutex_unlock(&g_mu);
            lc_wait_ms(backoff);
            if (backoff < 30000) backoff *= 2;
            continue;
        }
        pid_t pid = fork();
        if (pid == 0) {
            if (dup2(pfd[1], STDOUT_FILENO) < 0) _exit(127);
            int dn = open("/dev/null", O_RDWR);
            if (dn < 0 || dup2(dn, STDIN_FILENO) < 0 || dup2(dn, STDERR_FILENO) < 0) _exit(127);
            // Vendor libdiag may open its router connection without CLOEXEC.
#ifdef __NR_close_range
            if (syscall(__NR_close_range, 3U, ~0U, 0U) != 0)
#endif
                for (long fd = 3; fd < (fd_limit > 0 ? fd_limit : 1024); fd++) close((int)fd);
            char *argv[] = { "logcat", "-b", "radio", "-b", "main", "-v", "epoch", "-T", "1", NULL };
            execv("/system/bin/logcat", argv);
            _exit(127);
        }
        close(pfd[1]);
        if (pid < 0) {
            close(pfd[0]);
            pthread_mutex_lock(&g_mu);
            emit_ims_provider("samsung_logcat", "unavailable", "false", "fork_failed");
            pthread_mutex_unlock(&g_mu);
            lc_wait_ms(backoff);
            if (backoff < 30000) backoff *= 2;
            continue;
        }
        g_lc_pid = pid;
        g_lc_alive = 1;
        FILE *in = fdopen(pfd[0], "r");
        if (!in) {
            close(pfd[0]);
            kill(pid, SIGTERM);
            waitpid(pid, NULL, 0);
            g_lc_pid = -1;
            g_lc_alive = 0;
            lc_wait_ms(backoff);
            if (backoff < 30000) backoff *= 2;
            continue;
        }
        elog("IMS logcat reader started (pid %d); raw lines are not stored", (int)pid);
        pthread_mutex_lock(&g_mu);
        emit_ims_provider("samsung_logcat", "starting", NULL, "");
        if (!g_lc_fmt && !g_reg.lc_imsregi) g_lc_start = now_ms();
        pthread_mutex_unlock(&g_mu);
        char line[4096], red[4200];
        while (!g_stop && fgets(line, sizeof(line), in)) {
            g_lc_read++;
            if (!lc_keep_line(line) || lc_is_noisy(line)) continue;
            g_lc_lines++;
            lc_redact_line(line, red, sizeof(red));
            struct lc_event ev;
            int fmt = g_lc_fmt;
            if (!lc_parse_line(red, fmt, &fmt, &ev)) continue;
            char private_sip[4096];
            lc_extract_sip_text(line, private_sip, sizeof(private_sip));
            pthread_mutex_lock(&g_mu);
            if (fmt) g_lc_fmt = 1;
            apply_lc_event(&ev, private_sip);
            pthread_mutex_unlock(&g_mu);
        }
        fclose(in);
        waitpid(pid, NULL, 0);
        if (g_lc_pid == pid) g_lc_pid = -1;
        g_lc_alive = 0;
        elog("IMS logcat ended: read %lu, kept %lu, sip %lu, rcs skipped %lu, fmt %s",
             g_lc_read, g_lc_lines, g_lc_sip, g_lc_rcs, g_lc_fmt ? "samsung" : "none");
        if (g_stop) break;
        pthread_mutex_lock(&g_mu);
        emit_ims_provider("samsung_logcat", "reconnecting", NULL, "logcat_exited");
        pthread_mutex_unlock(&g_mu);
        lc_wait_ms(backoff);
        if (backoff < 30000) backoff *= 2;
    }
    return NULL;
}

/* --- AF_PACKET SIP sniffer ------------------------------------------ */
/* Samsung's IMS stack runs on the AP: SIP leaves the phone as plain UDP/TCP
   datagrams on the IMS PDN and never shows up as DIAG log code 0x156E. That was
   verified twice on an SM-S9370 QMDL (run6 and run10: real VoNR/EPS-fallback
   calls, 0x156E subscribed in the mask, zero packets). Cellular-Pro reads the
   same datagrams with a renamed tcpdump (dcidaemon, libpcap 1.9.0); the
   collector already runs as root, so it sniffs port 5060 itself instead of
   shipping a capture binary. Records go through the same sip_apply() as the
   DIAG path, so the live detail view, the export redaction and the
   registration/call state machine behave identically for both sources.
   TCP streams are reassembled by Content-Length (see sip_sniff.h). */
#define PCAP_BUF 65536

/* Counters live in the sniffer thread and are published once a second under
   g_mu, so the status line never races with packet processing. The first
   version bound ETH_P_IP/ETH_P_IPV6 on the packet socket and saw zero packets:
   rmnet data devices are RAWIP, they have no ethertype, so the kernel delivers
   nothing to an ETH_P_IP socket. It now binds ETH_P_ALL and sorts v4/v6 by the
   version nibble, which is what tcpdump does on the same devices. SIP is also
   accepted on a non-5060 port when the first line is a SIP request/status
   line, because operators pick the P-CSCF port from the network. */
struct pcap_port_stat { int port; unsigned long n; };
struct pcap_snapshot {
    unsigned long pkts, sip, ip, ip4, ip6, udp, tcp, esp, esp4, esp6, esp_null, sip_offport;
    struct pcap_port_stat ports[8];
};
static int g_pcap_started;
static pthread_t g_pcap_th;
static struct pcap_snapshot g_pcap_snap;   /* published under g_mu */
static struct pcap_snapshot l_pcap;        /* owned by the sniffer thread */
static struct sip_tcp_flow g_pcap_tcp[SIP_TCP_FLOWS];

static void pcap_port_note(int port) {
    if (port <= 0) return;
    for (int i = 0; i < 8; i++)
        if (l_pcap.ports[i].n && l_pcap.ports[i].port == port) { l_pcap.ports[i].n++; return; }
    int slot = -1;
    unsigned long min = ~0UL;
    for (int i = 0; i < 8; i++) {
        if (!l_pcap.ports[i].n) { slot = i; break; }
        if (l_pcap.ports[i].n < min) { min = l_pcap.ports[i].n; slot = i; }
    }
    if (slot >= 0) { l_pcap.ports[slot].port = port; l_pcap.ports[slot].n = 1; }
}

static void pcap_publish(void) {
    pthread_mutex_lock(&g_mu);
    g_pcap_snap = l_pcap;
    pthread_mutex_unlock(&g_mu);
}

static void pcap_sip_record(const uint8_t *raw, int len, int ul,
                            const struct sip_sniff_pkt *transport) {
    if (len <= 0 || len > 16384) return;   /* same cap as the 0x156E path */
    char text[16385];
    memcpy(text, raw, (size_t)len);
    text[len] = 0;
    if (!sip_sniff_is_sip(text, len)) return;
    /* Same FNV1a over the Call-ID value as the 0x156E path, so both sources
       join the same call record when both are available. */
    uint32_t h = 0;
    const char *v;
    int vl = sip_hdr(text, len, "Call-ID", "i", &v);
    if (vl > 0) {
        int n = 0;
        while (n < vl && v[n] != '\r' && v[n] != '\n' && v[n] != ' ' && v[n] != ';') n++;
        h = fnv1a(v, n);
    }
    int has_sdp = 0;
    for (int i = 0; i + 3 < len; i++)
        if (text[i] == 'm' && text[i + 1] == '=' && (text[i + 2] == 'a' || text[i + 2] == 'v')) { has_sdp = 1; break; }
    pthread_mutex_lock(&g_mu);
    sip_apply(text, len, ul ? 1 : 0, has_sdp, h, 0, 0, "pcap", transport);
    pthread_mutex_unlock(&g_mu);
    l_pcap.sip++;
}

static void pcap_tcp_cb(const char *text, int len, int ul, void *ctx) {
    pcap_sip_record((const uint8_t *)text, len, ul,
                    (const struct sip_sniff_pkt *)ctx);
}

/* Final next-header of an IPv6 packet, following extension headers (0/43/60/
   51) so an ESP-protected IMS bearer is visible by next header 50 wherever the
   ESP header sits. Returns -1 when the chain cannot be walked. */
/* Returns the IPv6 L4 offset and protocol number, walking the extension-header
   chain (0/43/60, AH 51); fragments are rejected. -1 when the chain is broken. */
static int pcap_ipv6_l4(const uint8_t *p, int n, int *nh_out) {
    if (n < 40) return -1;
    int nh = p[6];
    int off = 40;
    int rem = n - 40;
    for (int hops = 0; hops < 8; hops++) {
        if (nh == 6 || nh == 17 || nh == 50) break;
        if (nh == 44 || rem < 8) return -1;
        int hlen;
        if (nh == 0 || nh == 43 || nh == 60) hlen = (p[off + 1] + 1) * 8;
        else if (nh == 51) hlen = (p[off + 1] + 2) * 4;
        else return -1;
        if (hlen < 8 || hlen > rem) return -1;
        nh = p[off];
        off += hlen;
        rem -= hlen;
    }
    *nh_out = nh;
    return off;
}

/* One IMS signalling datagram/segment. UDP is a whole message; TCP goes to the
   reassembler. Off-port traffic is accepted when the first line is a SIP
   request/status line (UDP) or the connection adopts on its first segment
   (TCP, see sip_tcp_feed). */
static void pcap_sip_handle(struct sip_sniff_pkt *p, int trusted, int ul) {
    /* sip_tcp_feed selects its per-direction stream slot from p->ul. Keep the
       AF_PACKET direction on the parsed packet before handing off TCP data. */
    p->ul = ul ? 1 : 0;
    int hit = sip_sniff_port_hit(p);
    if (p->proto == 17) {
        l_pcap.udp++;
        pcap_port_note(p->dport);
        if (hit) {
            l_pcap.pkts++;
            pcap_sip_record(p->payload, p->payload_len, ul, p);
        } else if (sip_sniff_is_sip((const char *)p->payload, p->payload_len)) {
            /* The P-CSCF port is network-assigned; accept any plaintext
               datagram whose first line is a SIP request/status line. */
            l_pcap.sip_offport++;
            l_pcap.pkts++;
            pcap_sip_record(p->payload, p->payload_len, ul, p);
        }
    } else {
        l_pcap.tcp++;
        pcap_port_note(p->dport);
        int looks_sip = p->payload_len >= 8 &&
                        sip_sniff_is_sip((const char *)p->payload, p->payload_len > 128 ? 128 : p->payload_len);
        /* trusted marks an ESP-unwrapped IMS bearer: the UE side of the TCP
           connection uses a random port (8101 in the reference capture), so
           only the flow table can decide whether a later segment belongs to an
           adopted SIP stream. Untrusted traffic must look like SIP up front. */
        if (!hit && !looks_sip && !trusted) return;
        l_pcap.pkts++;
        sip_tcp_feed(g_pcap_tcp, SIP_TCP_FLOWS, p, trusted || hit, pcap_tcp_cb, p, mono_ms());
    }
}

/* ESP with NULL encryption: the inner TCP/UDP header and the SIP payload are
   in clear behind the 8-byte ESP header (this is the SM-S9370 / China Telecom
   signalling bearer; tcpdump shows plaintext SIP there with port-s=5062). A
   real cipher leaves garbage where the TCP header would be, so sip_sniff_tcp
   fails and nothing is emitted. */
static void pcap_handle_esp(const uint8_t *pkt, int esp_off, int ip_total, int v6, int ul) {
    int esp_len = ip_total - esp_off;
    const uint8_t *inner;
    int inner_len, nh;
    l_pcap.esp++;
    if (!sip_sniff_esp_null(pkt + esp_off, esp_len, &inner, &inner_len, &nh)) return;
    l_pcap.esp_null++;
    struct sip_sniff_pkt p;
    memset(&p, 0, sizeof(p));
    if (nh == 6) {
        /* The inner packet hides the addresses; the port pair alone keys the
           flow table, which is enough for the single signalling connection. */
        if (!sip_sniff_tcp(inner, inner_len, &p)) return;
        if (v6) {
            p.src.v6 = p.dst.v6 = 1;
            memcpy(p.src.b, pkt + 8, 16);
            memcpy(p.dst.b, pkt + 24, 16);
        } else {
            memcpy(p.src.b, pkt + 12, 4);
            memcpy(p.dst.b, pkt + 16, 4);
        }
    } else {
        if (!sip_sniff_udp(inner, inner_len, &p)) return;
        if (v6) {
            p.src.v6 = p.dst.v6 = 1;
            memcpy(p.src.b, pkt + 8, 16);
            memcpy(p.dst.b, pkt + 24, 16);
        } else {
            memcpy(p.src.b, pkt + 12, 4);
            memcpy(p.dst.b, pkt + 16, 4);
        }
    }
    p.ul = ul;   /* direction comes from the outer ESP packet, not the inner one */
    pcap_sip_handle(&p, 1, ul);
}

static void pcap_handle(const uint8_t *pkt, int n, int ul) {
    if (n < 20) return;
    int ver = pkt[0] >> 4;
    if (ver != 4 && ver != 6) return;             /* not IP */
    l_pcap.ip++;
    if (ver == 4) {
        l_pcap.ip4++;
        int ihl = (pkt[0] & 15) * 4;
        int total = (pkt[2] << 8) | pkt[3];
        if (ihl < 20 || total < ihl || total > n) return;
        int frag = ((pkt[6] & 0x1f) << 8) | pkt[7];
        if (frag & 0x1fff) return;
        if (pkt[9] == 50) { l_pcap.esp4++; pcap_handle_esp(pkt, ihl, total, 0, ul); return; }
        struct sip_sniff_pkt p;
        if (!sip_sniff_ipv4(pkt, n, &p)) return;
        p.ul = ul;
        pcap_sip_handle(&p, sip_sniff_port_hit(&p), ul);
    } else {
        l_pcap.ip6++;
        int total = 40 + ((pkt[4] << 8) | pkt[5]);
        if (total > n) total = n;
        int nh = 0;
        int off = pcap_ipv6_l4(pkt, total, &nh);
        if (off < 0) return;
        if (nh == 50) { l_pcap.esp6++; pcap_handle_esp(pkt, off, total, 1, ul); return; }
        struct sip_sniff_pkt p;
        if (!sip_sniff_ipv6(pkt, n, &p)) return;
        p.ul = ul;
        pcap_sip_handle(&p, sip_sniff_port_hit(&p), ul);
    }
}

static void *pcap_thread(void *arg) {
    (void)arg;
    char *buf = malloc(PCAP_BUF);
    if (!buf) return NULL;
    int backoff = 2000;
    while (!g_stop) {
        int fd = socket(AF_PACKET, SOCK_DGRAM | SOCK_CLOEXEC, htons(ETH_P_ALL));
        if (fd < 0) {
            char why[48];
            snprintf(why, sizeof(why), "socket_errno:%d", errno);
            pthread_mutex_lock(&g_mu);
            emit_ims_provider("af_packet", "unavailable", "false", why);
            pthread_mutex_unlock(&g_mu);
            lc_wait_ms(backoff);
            if (backoff < 60000) backoff *= 2;
            continue;
        }
        elog("SIP sniffer started (fd=%d, ETH_P_ALL)", fd);
        pthread_mutex_lock(&g_mu);
        emit_ims_provider("af_packet", "available", "true", "sip_any_port");
        pthread_mutex_unlock(&g_mu);
        backoff = 2000;
        while (!g_stop) {
            struct pollfd pf = { .fd = fd, .events = POLLIN };
            int ready = poll(&pf, 1, 500);
            if (ready < 0 && errno != EINTR) break;
            if (ready > 0 && (pf.revents & POLLIN)) {
                for (int burst = 0; burst < 128; burst++) {
                    struct sockaddr_ll sll;
                    socklen_t sln = sizeof(sll);
                    ssize_t n = recvfrom(fd, buf, PCAP_BUF, MSG_DONTWAIT, (struct sockaddr *)&sll, &sln);
                    if (n <= 0) break;
                    int ul = (sll.sll_pkttype == PACKET_OUTGOING) ? 1 : 0;
                    pcap_handle((const uint8_t *)buf, (int)n, ul);
                }
            }
            pcap_publish();
        }
        close(fd);
        pcap_publish();
        elog("SIP sniffer stopped: ip %lu, udp %lu, tcp %lu, esp4 %lu, sip %lu (off-port %lu)",
             l_pcap.ip, l_pcap.udp, l_pcap.tcp, l_pcap.esp4, l_pcap.sip, l_pcap.sip_offport);
        if (!g_stop) lc_wait_ms(backoff);
    }
    free(buf);
    return NULL;
}

static void pcap_start(void) {
    if (g_pcap_started) return;
    g_pcap_started = 1;
    if (pthread_create(&g_pcap_th, NULL, pcap_thread, NULL) != 0) {
        g_pcap_started = 0;
        elog("SIP sniffer thread could not be started");
    }
}

static void pcap_stop(void) {
    if (!g_pcap_started) return;
    /* g_stop is already set; the poll loop wakes within 500 ms. */
    pthread_join(g_pcap_th, NULL);
    g_pcap_started = 0;
}

static void logcat_start(void) {
    if (g_lc_started) return;
    g_lc_start = now_ms();
    if (pthread_create(&g_lc_th, NULL, logcat_thread, NULL) == 0) g_lc_started = 1;
    else {
        emit_ims_provider("samsung_logcat", "unavailable", "false", "thread_failed");
    }
}

static void logcat_stop(void) {
    if (g_lc_pid > 0) {
        kill(g_lc_pid, SIGTERM);
        waitpid(g_lc_pid, NULL, 0);
        g_lc_pid = -1;
    }
    if (g_lc_started) {
        pthread_join(g_lc_th, NULL);
        g_lc_started = 0;
    }
}

static struct diag_grant_window g_grants_by_sim[DIAG_SIM_STATES][2];
#define g_grants (g_grants_by_sim[g_cur_sim])

static void parse_dci_grants(uint16_t code, const uint8_t *body, int size) {
    int nr = code == 0xB885;
    struct diag_grant_packet packet;
    uint32_t version = size >= (nr ? 4 : 1) ? (nr ? rd32(body) : body[0]) : 0;
    layout_seen(code, version, body, size);
    int result = nr ? diag_grant_nr(body, size, &packet) : diag_grant_lte(body, size, &packet);
    if (result != DIAG_GRANT_OK) {
        diag_grant_reset(&g_grants[nr]);
        unknown_layout(code, version, body, size, result == DIAG_GRANT_VERSION ?
                       "dci_grant_version" : result == DIAG_GRANT_FIELD ?
                       "dci_grant_field" : "dci_grant_length");
        return;
    }
    const struct serving *serving = nr ? &g_nr : &g_lte;
    if (serving->pci < 0 || serving->arfcn < (nr ? 1 : 0)) {
        diag_grant_reset(&g_grants[nr]);
        return;
    }
    struct diag_grant_window ready;
    if (!diag_grant_accumulate(&g_grants[nr], &packet, serving->pci, serving->arfcn,
                               pkt_now_ms(), &ready)) return;
    struct jb j;
    jb_init(&j, nr ? "nr_grants" : "lte_grants");
    jb_add(&j, ",\"rat\":\"%s\",\"src\":\"0x%04X\",\"ver\":%u,\"pci\":%d,\"%s\":%ld,\"dt_ms\":%lld,\"cc\":[",
           nr ? "NR" : "LTE", code, ready.version, ready.pci, nr ? "arfcn" : "earfcn",
           ready.channel, (long long)(ready.last - ready.start));
    int first = 1;
    for (int cc = 0; cc < DIAG_GRANT_CCS; cc++) {
        if (!(ready.carriers & (1u << cc))) continue;
        jb_add(&j, "%s{\"cc\":%d,\"ul_grants\":%llu,\"dl_grants\":%llu}", first ? "" : ",", cc,
               (unsigned long long)ready.count[DIAG_GRANT_UL][cc],
               (unsigned long long)ready.count[DIAG_GRANT_DL][cc]);
        first = 0;
    }
    jb_add(&j, "]");
    jb_emit(&j);
}

static void nr_statistics_reset(void) {
    memset(g_pd_prev, 0, sizeof(g_pd_prev));
    memset(g_pd_base, 0, sizeof(g_pd_base));
    g_pd_t = 0;
    memset(g_nr_layer, 0, sizeof(g_nr_layer));
    nr_csf_reset(&g_csf);
    g_dl_t = g_dl_last = g_ul_t = g_us_t = 0;
    memset(g_dl, 0, sizeof(g_dl));
    memset(g_ul, 0, sizeof(g_ul));
    memset(g_us, 0, sizeof(g_us));
    g_dl_bad = g_dl_other_rnti = g_us_bad = 0;
    diag_grant_reset(&g_grants[1]);
}

static void *decode_worker(void *arg) {
    (void)arg;
    uint8_t tmp[DIAG_Q_SLOT];
    struct diag_epoch_barrier nr_epochs[DIAG_SIM_STATES] = {0};
    struct diag_epoch_barrier lte_grant_epochs[DIAG_SIM_STATES] = {0};
    /* Let cumulative snapshots through often enough to keep a PHY rate, without
       putting them ahead of signalling or ahead of a short run of CQI/TB samples. */
    int samples_since_cumulative = 0;
    for (;;) {
        pthread_mutex_lock(&g_dq_mu);
        while (!g_stop && diag_q_empty(&g_dq) && diag_q_empty(&g_dq_lo) && !diag_latest_pending(&g_latest))
            pthread_cond_wait(&g_dq_cv, &g_dq_mu);
        if (diag_q_empty(&g_dq) && diag_q_empty(&g_dq_lo) && !diag_latest_pending(&g_latest)) {
            pthread_mutex_unlock(&g_dq_mu);
            break;
        }
        struct diag_q_item it;
        int high = !diag_q_empty(&g_dq);
        int coalesced = 0;
        int got;
        if (high) got = diag_q_pop(&g_dq, &it);
        else if (!diag_q_empty(&g_dq_lo) &&
                 (samples_since_cumulative < 16 || !diag_latest_pending(&g_latest))) {
            got = diag_q_pop(&g_dq_lo, &it);
            if (got) samples_since_cumulative++;
        } else {
            got = diag_latest_pop(&g_latest, &it);
            coalesced = 1;
            if (got) samples_since_cumulative = 0;
        }
        if (!got) {
            pthread_mutex_unlock(&g_dq_mu);
            continue;
        }
        uint16_t n = it.len;
        memcpy(tmp, it.data, n);
        uint64_t timestamp = n >= 12 ? rd64(tmp + 4) : 0;
        int sim = diag_sim_state(it.sim);
        struct diag_epoch_barrier *nr_epoch = &nr_epochs[sim];
        if (!high && (!diag_epoch_allows(nr_epoch, timestamp) ||
            (n >= 4 && rd16(tmp + 2) == 0xB16C && !diag_epoch_allows(&lte_grant_epochs[sim], timestamp)))) {
            if (coalesced) diag_latest_drop_epoch(&g_latest, n);
            else diag_q_drop_epoch(&g_dq_lo, n);
            pthread_mutex_unlock(&g_dq_mu);
            continue;
        }
        pthread_mutex_unlock(&g_dq_mu);
        pthread_mutex_lock(&g_mu);
        g_cur_sim = sim;
        int previous_pci = g_nr.pci;
        long previous_arfcn = g_nr.arfcn;
        int previous_lte_pci = g_lte.pci;
        long previous_lte_arfcn = g_lte.arfcn;
        handle_record(tmp, n, it.sim, it.recording);
        if (high && (previous_lte_pci != g_lte.pci || previous_lte_arfcn != g_lte.arfcn)) {
            diag_epoch_mark(&lte_grant_epochs[sim], timestamp);
            diag_grant_reset(&g_grants[0]);
        } else if (high && lte_grant_epochs[sim].active && !lte_grant_epochs[sim].timestamp && timestamp) {
            diag_epoch_mark(&lte_grant_epochs[sim], timestamp);
        }
        if (high && (previous_pci != g_nr.pci || previous_arfcn != g_nr.arfcn)) {
            diag_epoch_mark(nr_epoch, timestamp);
            nr_statistics_reset();
        } else if (high && nr_epoch->active && !nr_epoch->timestamp && timestamp) {
            /* An untimed transition stays closed until a timed high-priority
               record provides a conservative boundary for later statistics. */
            diag_epoch_mark(nr_epoch, timestamp);
        }
        pthread_mutex_unlock(&g_mu);
    }
    return NULL;
}

static void voice_update(const char *rat, int on, int q, const char *why) {
    char ex[96];
    int64_t now = mono_ms();
    if (on && !g_voice_on) {
        g_voice_on = 1; g_voice_t0 = now; g_voice_5qi = q; snprintf(g_voice_rat, sizeof(g_voice_rat), "%s", rat);
        snprintf(ex, sizeof(ex), "%s %s=%d %s", rat, strcmp(rat, "NR") ? "QCI" : "5QI", q, why);
        ims_event(NULL, q == 2 ? "video_bearer_up" : "voice_bearer_up", ex);
        uc_bearer(1, rat, q);
        /* EPS fallback without SIP: LTE voice bearer shortly after the UE left NR (tentative) */
        if (!strcmp(rat, "LTE") && g_t_nr_rrc && now - g_t_nr_rrc <= 20000 && g_t_lte_rrc >= g_t_nr_rrc) {
            int sip_efb = 0; for (int i = 0; i < 4; i++) if (g_calls[i].used && g_calls[i].efb && now - g_calls[i].t0 < 30000) sip_efb = 1;
            if (!sip_efb) {
                struct jb j; jb_init(&j, "event");
                jb_add(&j, ",\"rat\":\"IMS\",\"event\":\"eps_fallback\",\"msg\":\"qos\",\"src\":\"qos\",\"nr_to_bearer_ms\":%lld,\"tentative\":1", (long long)(now - g_t_nr_rrc));
                jb_emit(&j);
                snprintf(g_voice_rat, sizeof(g_voice_rat), "LTE*");
                snprintf(g_uc.b_rat, sizeof(g_uc.b_rat), "LTE(EPSFB)");
            }
        }
        ims_state_emit("voice_bearer");
    } else if (!on && g_voice_on) {
        g_voice_on = 0;
        snprintf(ex, sizeof(ex), "%s dur_s=%.1f %s", g_voice_rat, (now - g_voice_t0) / 1000.0, why);
        ims_event(NULL, "voice_bearer_down", ex);
        uc_bearer(0, g_voice_rat, 0);
        ims_state_emit("voice_bearer");
    }
}
/* 3GPP TS 24.501 §9.11.4.14. The same two-octet value is used in each direction. */
static double ambr_mbps(const uint8_t *field) {
    static const double units[] = {
        0, .001, .004, .016, .064, .256, 1, 4, 16, 64, 256,
        1000, 4000, 16000, 64000, 256000, 1000000, 4000000, 16000000,
        64000000, 256000000, 1000000000, 4000000000., 16000000000.,
        64000000000., 256000000000.,
    };
    unsigned int unit = field[0];
    if (!unit || unit >= sizeof(units) / sizeof(units[0])) return NA_F;
    return units[unit] * ((field[1] << 8) | field[2]);
}

/* Deduplicate repeated nas_release bursts for the same (rat, session_id)
 * within 2 s: Qualcomm emits both embedded 5GMM NAS Transport (0xB80A/0xB80B)
 * and plain 5GSM (0xB800/0xB801) for Release Command (0xD3) and Release
 * Complete (0xD4), which previously emitted 4 identical nas_release events.
 * Cleared on fresh session establishment (0xC2 / 0xC1 / 0xC5). */
static int64_t g_last_nas_release_ms[2][DIAG_SIM_STATES][16];
static void emit_nas_release(int nr, int id, int cause, const char *kind) {
    int64_t now = mono_ms();
    int64_t *last = (id >= 0 && id < 16) ? &g_last_nas_release_ms[nr ? 1 : 0][g_cur_sim][id] : NULL;
    if (last && *last && now >= *last && now - *last < 2000) return;
    if (last) *last = now ? now : 1;
    struct jb j; jb_init(&j, "nas_release");
    jb_add(&j, ",\"rat\":\"%s\",\"%s\":%d,\"release\":\"%s\"", nr ? "NR" : "LTE", nr ? "psi" : "ebi", id, kind);
    /* The cause is on the air and already parsed for the detail tree; carrying
       it here is what lets the ledger tell a regular deactivation (36 / 0x24)
       from a network-initiated teardown for some other reason. */
    if (cause >= 0) jb_add(&j, ",\"cause\":%d", cause);
    jb_emit(&j);
}

/* A session or bearer request was rejected. The cause is the message's own
   cause IE; the reject kinds are stable English tokens the Kotlin ledger maps. */
static void emit_nas_reject(int nr, int id, const char *reject, int cause) {
    struct jb j; jb_init(&j, "nas_reject");
    jb_add(&j, ",\"rat\":\"%s\",\"%s\":%d,\"reject\":\"%s\"", nr ? "NR" : "LTE", nr ? "psi" : "ebi", id, reject);
    if (cause >= 0) jb_add(&j, ",\"cause\":%d", cause);
    jb_emit(&j);
}
static void nr_5gsm(const uint8_t *sm, int n, int dl) {
    if (n < 4 || sm[0] != 0x2e) return;
    int psi = sm[1] & 15, mt = sm[3], p;
    if (!psi) return;
    struct psi_st *s = &g_psi[g_cur_sim][psi];
    double dl_ambr = NA_F, ul_ambr = NA_F;
    if (mt == 0xc2) {   /* PDU SESSION ESTABLISHMENT ACCEPT: sel type/SSC (1), QoS rules LV-E, AMBR LV */
        p = 5; if (p + 2 > n) return;
        p += 2 + (sm[p] << 8 | sm[p + 1]); if (p >= n) return;
        int ambr_len = sm[p++];
        if (ambr_len > n - p) return;
        if (ambr_len == 6) {
            dl_ambr = ambr_mbps(sm + p);
            ul_ambr = ambr_mbps(sm + p + 3);
        }
        p += ambr_len;
        g_last_nas_release_ms[1][g_cur_sim][psi] = 0;
        memset(s, 0, sizeof(*s)); s->used = 1;
        s->pdu_type = sm[4] & 7;
        s->ssc_mode = (sm[4] >> 4) & 7;
    } else if (mt == 0xcb) p = 4;            /* MODIFICATION COMMAND */
    else if (mt == 0xc3) {                   /* ESTABLISHMENT REJECT */
        int stale_ims = s->ims;
        emit_nas_reject(1, psi, "establishment", n >= 5 ? sm[4] : -1);
        /* A rejected establishment leaves no session on this PSI, so a stale
           record from an earlier session must not survive it. */
        memset(s, 0, sizeof(*s));
        if (stale_ims) update_ims_bearer("ims_pdu");
        return;
    } else if (mt == 0xca) {                 /* MODIFICATION REJECT */
        emit_nas_reject(1, psi, "modification", n >= 5 ? sm[4] : -1);
        return;                              /* the existing session stays */
    } else if (mt == 0xd3 || mt == 0xd4) {   /* RELEASE COMMAND / COMPLETE */
        int had = 0; for (int q = 0; q < 64; q++) if (s->qfi5qi[q] == 1 || s->qfi5qi[q] == 2) had = 1;
        if (s->ims && mt == 0xd3) ims_event(NULL, "ims_pdu_session_release", "");
        emit_nas_release(1, psi, mt == 0xd3 && n >= 5 ? sm[4] : -1, mt == 0xd3 ? "command" : "complete");
        memset(s, 0, sizeof(*s));
        update_ims_bearer("ims_pdu");
        if (had) voice_update("NR", 0, 0, "pdu_release");
        return;
    } else return;
    int voice_add = 0, voice_del = 0, vq = 0;
    int config_changed = mt == 0xc2;
    int qos_changed = mt == 0xc2;
    const struct nas_ie *ies = mt == 0xc2 ? k5s_estacc : k5s_modcmd;
    while (p < n) {
        int iei = sm[p], l, header;
        if (iei >= 0x80) { p++; continue; }
        const struct nas_ie *ie = ies;
        while (ie->name && ie->iei != iei) ie++;
        int fmt = ie->name ? ie->fmt : ((iei & 0xf0) == 0x70 ? 5 : 4);
        if (fmt == 3) { header = 1; l = ie->len - 1; }
        else if (fmt == 4 && n - p >= 2) { header = 2; l = sm[p + 1]; }
        else if (fmt == 5 && n - p >= 3) { header = 3; l = sm[p + 1] << 8 | sm[p + 2]; }
        else break;
        if (l > n - p - header) break;
        const uint8_t *v = sm + p + header;
        p += header + l;
        if (mt == 0xc2 && iei == 0x25) {
            nas_dnn(v, l, s->dnn, sizeof(s->dnn));
            s->ims = is_ims_name(s->dnn);
        }
        if (mt == 0xc2 && iei == 0x29 && l >= 1) {
            int address_type = v[0] & 7;
            s->ipv4[0] = s->ipv6[0] = 0;
            int ipv4_offset = address_type == 3 ? 9 : 1;
            if ((address_type == 1 && l == 5) ||
                (address_type == 3 && l == 13)) {
                if (!inet_ntop(AF_INET, v + ipv4_offset, s->ipv4, sizeof(s->ipv4))) s->ipv4[0] = 0;
            }
            if ((address_type == 2 && l == 9) || (address_type == 3 && l == 13)) {
                int offset = 1;
                uint8_t full[16] = { 0 };
                memcpy(full + 8, v + offset, 8);
                if (!inet_ntop(AF_INET6, full, s->ipv6, sizeof(s->ipv6))) s->ipv6[0] = 0;
            }
        }
        if (mt == 0xc2 && iei == 0x22 && (l == 1 || l == 2 || l == 4 || l == 5 || l == 8)) {
            s->sst = v[0];
            if (l >= 4) {
                s->sd = ((uint32_t)v[1] << 16) | ((uint32_t)v[2] << 8) | v[3];
                s->sd_present = s->sd != 0xffffff;
            }
        }
        if (mt == 0xcb && iei == 0x2a && l == 6) {
            dl_ambr = ambr_mbps(v);
            ul_ambr = ambr_mbps(v + 3);
            config_changed = 1;
        }
        if (iei == 0x79) {  /* authorized QoS flow descriptions */
            for (int q = 0; q + 3 <= l; ) {
                int qfi = v[q] & 0x3f, op = v[q + 1] >> 5, np = v[q + 2] & 0x3f, fiveqi = -1; q += 3;
                int k;
                for (k = 0; k < np && q + 2 <= l; k++) {
                    int id = v[q], pl = v[q + 1];
                    q += 2;
                    if (pl > l - q) break;
                    if (id == 1 && pl == 1) fiveqi = v[q];
                    q += pl;
                }
                if (k != np) break;
                if (!qfi) continue;
                if ((op == 1 || op == 3) && fiveqi > 0) { s->qfi5qi[qfi] = fiveqi; qos_changed = 1; }
                if ((op == 1 || op == 3) && (s->qfi5qi[qfi] == 1 || s->qfi5qi[qfi] == 2)) { voice_add = 1; vq = s->qfi5qi[qfi]; }
                if (op == 2) { if (s->qfi5qi[qfi] == 1 || s->qfi5qi[qfi] == 2) voice_del = 1; s->qfi5qi[qfi] = 0; qos_changed = 1; }
            }
        }
    }
    if (config_changed) {
        struct jb j; jb_init(&j, "nas_pdu");
        jb_add(&j, ",\"rat\":\"NR\",\"psi\":%d,\"dnn\":\"%s\",\"ims\":%d%s",
               psi, s->dnn, s->ims, mt == 0xcb ? ",\"modified\":true" : "");
        if (s->pdu_type >= 1 && s->pdu_type <= 5) jb_i(&j, "pdu_type", s->pdu_type);
        if (s->ipv4[0]) jb_add(&j, ",\"ipv4\":\"%s\"", s->ipv4);
        if (s->ipv6[0]) jb_add(&j, ",\"ipv6\":\"%s\"", s->ipv6);
        if (s->ssc_mode >= 1 && s->ssc_mode <= 3) jb_i(&j, "ssc_mode", s->ssc_mode);
        if (s->sst) jb_i(&j, "sst", s->sst);
        if (s->sd_present) jb_add(&j, ",\"sd\":\"%06X\"", s->sd);
        jb_f(&j, "ambr_dl_mbps", dl_ambr);
        jb_f(&j, "ambr_ul_mbps", ul_ambr);
        jb_emit(&j);
        if (mt == 0xc2) {
            if (s->ims) { g_t_ims_pdu_ev = ev_ms(); char ex[48]; snprintf(ex, sizeof(ex), "PSI %d DNN %s", psi, s->dnn); ims_event(NULL, "ims_pdu_session_up", ex); }
            update_ims_bearer("ims_pdu");
        }
    }
    if (qos_changed) {
        if (voice_add && !s->ims && !s->dnn[0] && vq == 1) {
            s->used = 1;
            s->ims = 2;
            update_ims_bearer("ims_pdu_inferred");
        }
        struct jb j; jb_init(&j, "nas_qos");
        jb_add(&j, ",\"rat\":\"NR\",\"psi\":%d,\"ims\":%d,\"voice_add\":%d,\"voice_del\":%d,\"flows\":[", psi, s->ims, voice_add, voice_del);
        int f = 0; for (int q = 0; q < 64; q++) if (s->qfi5qi[q]) { jb_add(&j, "%s{\"qfi\":%d,\"5qi\":%d}", f ? "," : "", q, s->qfi5qi[q]); f = 1; }
        jb_add(&j, "]"); jb_emit(&j);
        if (voice_add) voice_update("NR", 1, vq, s->ims == 1 ? "ims_pdu" : s->ims == 2 ? "ims_pdu_inferred" : "pdu");
        else if (voice_del) {
            int still = 0; for (int q = 0; q < 64; q++) if (s->qfi5qi[q] == 1 || s->qfi5qi[q] == 2) still = 1;
            if (!still) voice_update("NR", 0, 0, "qos_flow_deleted");
        }
        int vid = 0; for (int q = 0; q < 64; q++) if (s->qfi5qi[q] == 2) vid = 1;
        uc_video(vid);
    }
    (void)dl;
}
static void parse_nr_nas_plain(const uint8_t *b, int n, int dl) {
    if (n < 10 || rd32(b) != 1) return;
    const uint8_t *m = b + 7; int ml = n - 7;
    if (m[0] == 0x2e) { nr_5gsm(m, ml, dl); return; }
    if (m[0] != 0x7e || m[1] != 0x00) return;            /* plain 5GMM only */
    if ((m[2] == 0x67 || m[2] == 0x68) && ml >= 6 && (m[3] & 15) == 1) {   /* NAS transport, container = N1 SM */
        int l = m[4] << 8 | m[5];
        if (6 + l <= ml) nr_5gsm(m + 6, l, dl);
    }
}
/* LTE ESM: activate default (0xC1) / dedicated (0xC5) bearer request, deactivate request (0xCD) */
static void parse_lte_esm_plain(const uint8_t *b, int n, int dl) {
    if (n < 4 + 3) return;
    const uint8_t *m = b + 4; int ml = n - 4;
    if ((m[0] & 15) != 2) return;
    int ebi = m[0] >> 4, mt = m[2];
    struct ebi_st *e = &g_ebi[g_cur_sim][ebi];
    if (mt == 0xc1 && dl && ml >= 5) {          /* EPS QoS LV at 3, APN LV next */
        int ql = m[3], qci = ql ? m[4] : 0, p = 4 + ql;
        if (p >= ml) return;
        char apn[101] = ""; int al = m[p];
        if (al < 1 || p + 1 + al >= ml) return;
        nas_dnn(m + p + 1, al, apn, sizeof(apn));
        /* Skip the PDN address LV, then pick up the optional APN-AMBR (0x5E) so
           an EPS-fallback session shows its bit rates like the 5GS one does. */
        double dl_kbps = 0, ul_kbps = 0;
        int q = p + 1 + al;
        if (m[q] < 1 || m[q] > ml - q - 1) return;
        q += 1 + m[q];
        lte_apn_ambr(m + q, ml - q, &dl_kbps, &ul_kbps);
        g_last_nas_release_ms[0][g_cur_sim][ebi] = 0;
        memset(e, 0, sizeof(*e)); e->used = 1; e->qci = qci; e->ims = is_ims_name(apn);
        struct jb j; jb_init(&j, "nas_pdu");
        jb_add(&j, ",\"rat\":\"LTE\",\"ebi\":%d,\"apn\":\"%s\",\"qci\":%d,\"ims\":%d", ebi, apn, qci, e->ims);
        if (dl_kbps > 0) jb_add(&j, ",\"ambr_dl_mbps\":%.3f", dl_kbps / 1000.0);
        if (ul_kbps > 0) jb_add(&j, ",\"ambr_ul_mbps\":%.3f", ul_kbps / 1000.0);
        jb_emit(&j);
        if (e->ims) ims_event(NULL, "ims_pdn_up", "LTE");
        update_ims_bearer("ims_pdu");
    } else if (mt == 0xc5 && dl && ml >= 5) {   /* linked EBI in byte 3 low nibble, EPS QoS LV at 4 */
        int linked = m[3] & 15, ql = m[4], qci = ql ? (ml > 5 ? m[5] : 0) : 0;
        g_last_nas_release_ms[0][g_cur_sim][ebi] = 0;
        memset(e, 0, sizeof(*e)); e->used = 1; e->qci = qci; e->linked = linked; e->ims = g_ebi[g_cur_sim][linked].ims;
        /* 2.2: after N1 interworking (EPS fallback) the IMS default bearer was never activated on LTE: infer it from QCI 1 */
        if (!e->ims && qci == 1 && !g_ebi[g_cur_sim][linked].used && linked) {
            g_ebi[g_cur_sim][linked].used = 1; g_ebi[g_cur_sim][linked].ims = 2; e->ims = 2;
            update_ims_bearer("ims_pdu_inferred");
        } else if (!e->ims && g_ebi[g_cur_sim][linked].ims) e->ims = g_ebi[g_cur_sim][linked].ims;
        struct jb j; jb_init(&j, "nas_qos");
        jb_add(&j, ",\"rat\":\"LTE\",\"ebi\":%d,\"linked_ebi\":%d,\"qci\":%d,\"ims\":%d", ebi, linked, qci, e->ims);
        jb_emit(&j);
        if (qci == 1) voice_update("LTE", 1, 1, "dedicated_bearer");
        else if (qci == 2) { if (!g_voice_on) voice_update("LTE", 1, 2, "dedicated_bearer"); uc_video(1); }
    } else if (mt == 0xc3 && !dl) {             /* ACTIVATE DEFAULT EPS BEARER CONTEXT REJECT (UE -> network) */
        int q = e->used ? e->qci : 0;
        emit_nas_reject(0, ebi, "default_bearer", ml >= 4 ? m[3] : -1);
        /* The bearer this EBI would have carried was not established. */
        memset(e, 0, sizeof(*e));
        update_ims_bearer("nas_reject");
        if (q == 1 || q == 2) {
            int still1 = 0, still2 = 0;
            for (int i = 0; i < 16; i++) if (g_ebi[g_cur_sim][i].used) {
                if (g_ebi[g_cur_sim][i].qci == 1) still1 = 1;
                if (g_ebi[g_cur_sim][i].qci == 2) still2 = 1;
            }
            if ((q == 1 && !still1) || (q == 2 && !still1 && !still2))
                voice_update("LTE", 0, 0, "bearer_rejected");
            if (q == 2) uc_video(still2);
        }
    } else if (mt == 0xc7 && !dl) {             /* ACTIVATE DEDICATED EPS BEARER CONTEXT REJECT (UE -> network) */
        int q = e->used ? e->qci : 0;
        emit_nas_reject(0, ebi, "dedicated_bearer", ml >= 4 ? m[3] : -1);
        memset(e, 0, sizeof(*e));
        update_ims_bearer("nas_reject");
        if (q == 1 || q == 2) {
            int still1 = 0, still2 = 0;
            for (int i = 0; i < 16; i++) if (g_ebi[g_cur_sim][i].used) {
                if (g_ebi[g_cur_sim][i].qci == 1) still1 = 1;
                if (g_ebi[g_cur_sim][i].qci == 2) still2 = 1;
            }
            if ((q == 1 && !still1) || (q == 2 && !still1 && !still2))
                voice_update("LTE", 0, 0, "bearer_rejected");
            if (q == 2) uc_video(still2);
        }
    } else if (mt == 0xcd && dl) {
        int q = e->used ? e->qci : 0;
        emit_nas_release(0, ebi, ml >= 4 ? m[3] : -1, "command");
        memset(e, 0, sizeof(*e));
        update_ims_bearer("ims_pdu");
        int still1 = 0, still2 = 0;
        for (int i = 0; i < 16; i++) if (g_ebi[g_cur_sim][i].used) { if (g_ebi[g_cur_sim][i].qci == 1) still1 = 1; if (g_ebi[g_cur_sim][i].qci == 2) still2 = 1; }
        if (q == 2) uc_video(still2);
        /* 2.2: a QCI 2 (video / video ringback) bearer going away must not end the voice call */
        if ((q == 1 && !still1) || (q == 2 && !still1 && !still2)) voice_update("LTE", 0, 0, "bearer_deactivated");
    }
}

/* Plain NAS summary fields omit mobile identities; the detail tree has the explicit private-field view. */
static void add_nas_detail(struct jb *j, int nr, int pd, const uint8_t *p, int n) {
    if (nr && pd == 0x2e && n >= 4) {
        jb_add(j, ",\"psi\":%d,\"pti\":%d", p[1], p[2]);
        if ((p[3] == 0xc3 || p[3] == 0xcd || p[3] == 0xd3) && n >= 5)
            jb_add(j, ",\"cause\":%d", p[4]);
    } else if (nr && pd == 0x7e && n >= 4) {
        switch (p[2]) {
        case 0x41:
            jb_add(j, ",\"registration_type\":%d,\"follow_on_request\":%s,\"ngksi\":%d",
                   p[3] & 7, p[3] & 8 ? "true" : "false", (p[3] >> 4) & 7);
            break;
        case 0x42:
            if (p[3] == 1 && n >= 5) jb_add(j, ",\"registration_result\":%d", p[4] & 7);
            break;
        case 0x44: case 0x4d: case 0x59: case 0x5f: case 0x64:
            jb_add(j, ",\"cause\":%d", p[3]);
            break;
        case 0x67: case 0x68:
            if (n >= 6) {
                int kind = p[3] & 15, len = p[4] << 8 | p[5];
                jb_add(j, ",\"payload_container_type\":%d,\"payload_length\":%d", kind, len);
                if (kind == 1 && len >= 4 && len <= n - 6 && p[6] == 0x2e) {
                    jb_add(j, ",\"n1_sm\":{\"message_type\":%d", p[9]);
                    add_nas_detail(j, 1, 0x2e, p + 6, len);
                    jb_add(j, "}");
                }
            }
            break;
        }
    } else if (!nr && pd == 2 && n >= 3) {
        jb_add(j, ",\"ebi\":%d,\"pti\":%d", p[0] >> 4, p[1]);
        if (p[2] == 0xc1 && n >= 5 && p[3] && p[3] + 4 < n) {
            int offset = 4 + p[3], len = p[offset];
            char apn[24] = "";
            if (len < n - offset) nas_dnn(p + offset + 1, len, apn, sizeof(apn));
            jb_add(j, ",\"qci\":%u,\"apn\":\"%s\"", p[4], apn);
        }
        if (p[2] == 0xc5 && n >= 6 && p[4] && p[4] <= n - 5)
            jb_add(j, ",\"linked_ebi\":%d,\"qci\":%u", p[3] & 15, p[5]);
        if (p[2] == 0xcd && n >= 4) jb_add(j, ",\"cause\":%u", p[3]);
    } else if (!nr && pd == 7 && n >= 3) {
        if (p[1] == 0x41) jb_add(j, ",\"attach_type\":%d,\"ksi\":%d", p[2] & 7, (p[2] >> 4) & 7);
        else if (p[1] == 0x42) jb_add(j, ",\"attach_result\":%d", p[2] & 7);
        else if (p[1] == 0x44 || p[1] == 0x4b || p[1] == 0x4e) jb_add(j, ",\"cause\":%u", p[2]);
    }
}
static void emit_nas_mobility(int nr, int ul, int pd, const uint8_t *p, int n) {
    if (pd != (nr ? 0x7e : 7) || n < (nr ? 3 : 2)) return;
    int mt = p[nr ? 2 : 1];
    const char *state = NULL;
    if (mt == 0x42 && !ul) {
        /* TS 24.501: the mandatory LV's value distinguishes 3GPP from non-3GPP access. */
        if (nr ? n >= 5 && p[3] == 1 && ((p[4] & 7) == 1 || (p[4] & 7) == 3) : n >= 3)
            state = "Registered";
    }
    /* An NR deregistration accept carries no access type. Track the corresponding
       request on the cellular path instead (TS 24.501, de-registration type IE). */
    if (nr ? n >= 4 && (mt == (ul ? 0x45 : 0x47)) && ((p[3] & 3) == 1 || (p[3] & 3) == 3)
           : mt == 0x46) state = "Deregistered";
    if (!state) return;
    if (nr && mt == 0x42 && n >= 6) {
        /* Registration Accept may carry a 5G-GUTI (TLV-E IEI 0x77).
         * Accept only its specified 11-octet identity payload and type nibble. */
        g_nas_tmsi[g_cur_sim][0] = 0;
        for (int i = 4; i + 13 < n; i++) {
            if (p[i] != 0x77 || (p[i + 1] << 8 | p[i + 2]) != 11 || (p[i + 3] & 7) != 2)
                continue;
            snprintf(g_nas_tmsi[g_cur_sim], sizeof(g_nas_tmsi[g_cur_sim]), "%02X%02X%02X%02X",
                     p[i + 10], p[i + 11], p[i + 12], p[i + 13]);
            break;
        }
    }
    if (!strcmp(state, "Deregistered")) g_nas_tmsi[g_cur_sim][0] = 0;
    struct jb j; jb_init(&j, "nas_mm");
    jb_add(&j, ",\"rat\":\"%s\",\"state\":\"%s\"", nr ? "NR" : "LTE", state);
    if (g_nas_tmsi[g_cur_sim][0]) jb_add(&j, ",\"tmsi\":\"%s\"", g_nas_tmsi[g_cur_sim]);
    add_nas_detail(&j, nr, pd, p, n);
    jb_emit(&j);
}

static void emit_nas(uint16_t code, const uint8_t *body, int len) {
    int nr = code == 0xB800 || code == 0xB801 || code == 0xB80A || code == 0xB80B;
    int ul = code == 0xB801 || code == 0xB80B || code == 0xB0E3 || code == 0xB0ED;
    int offset = nr ? 7 : 4;
    if (len <= offset) return;
    if (nr && rd32(body) != 1) { unknown_layout(code, rd32(body), body, len, "version"); return; }
    const uint8_t *pdu = body + offset;
    int remaining = len - offset;
    int type_offset;
    int pd = nr ? pdu[0] : (pdu[0] & 15);
    int plain;
    if (nr) {
        if (pd != 0x7E && pd != 0x2E) return;
        type_offset = pd == 0x7E ? 2 : 3;
        plain = pd != 0x7E || (remaining >= 2 && (pdu[1] & 15) == 0);
    } else {
        if (pd != 7 && pd != 2) return;
        type_offset = pd == 7 ? 1 : 2;
        plain = pd != 7 || (pdu[0] >> 4) == 0;
    }
    struct jb j; jb_init(&j, "nas");
    jb_add(&j, ",\"rat\":\"%s\",\"dir\":\"%s\",\"src\":\"0x%04X\",\"len\":%d,\"ver\":%u,\"std_version\":\"%u.%u.%u\"",
           nr ? "NR" : "LTE", ul ? "UL" : "DL", code, remaining,
           body[0], body[offset - 3], body[offset - 2], body[offset - 1]);
    if (plain && type_offset < remaining) {
        jb_add(&j, ",\"msg\":\"%s 0x%02X\"",
               nr ? (pd == 0x7E ? "5GMM" : "5GSM") : (pd == 7 ? "EMM" : "ESM"), pdu[type_offset]);
        add_nas_detail(&j, nr, pd, pdu, remaining);
    }
    char name[96];
    nas_msg_name(pdu, remaining, !ul, name, sizeof(name));
    struct sd_out out = { g_signal_tree, 0, sizeof(g_signal_tree), 0 };
    struct sd_out private_out = { g_signal_tree_private, 0, sizeof(g_signal_tree_private), 0 };
    int incomplete = nas_render(&out, pdu, remaining, !ul, 0, 0, 0) != 0 || out.trunc;
    if (strstr(out.b, "已隐藏")) nas_render(&private_out, pdu, remaining, !ul, 0, 0, 1);
    emit_signaling(&j, &out, &private_out, incomplete, name, NULL, pdu, remaining);
    if (plain && type_offset < remaining) emit_nas_mobility(nr, ul, pd, pdu, remaining);
}

/* B88A's TA is meaningful only when Msg2 (RAR) was captured. Layouts from
 * qcom-band-menu, with the 3.18 layout also checked against our QMDL. */
static int nr_rach_ta(const uint8_t *body, int len) {
    static const struct {
        uint32_t version;
        int length, message_mask, ta_offset;
    } layouts[] = {
        { 0x20007, 108, 23, 64 },
        { 0x30008, 160, 16, 104 },
        { 0x3000a, 180, 19, 120 },
        { 0x3000e, 196, 19, 140 },
        { 0x30012, 232, 19, 176 },
        { 0x30013, 240, 19, 184 },
    };
    if (len < 4) return -1;
    uint32_t version = rd32(body);
    for (size_t i = 0; i < sizeof(layouts) / sizeof(layouts[0]); i++) {
        if (layouts[i].version != version) continue;
        if (len != layouts[i].length || !(body[layouts[i].message_mask] & 2)) break;
        int ta = rd16(body + layouts[i].ta_offset);
        return ta <= 3846 ? ta : -1;
    }
    return -1;
}

/* B168 LTE RACH MSG2: the RAR's timing advance. Version 24 only (the X60/X70/
 * X80/X85 generations send it; v1 never appeared in a log). The 11-byte body
 * after the version byte carries: bit@24..26 cell index (0 = PCell, so an
 * SCell's own RACH does not replace the serving value), bit@50 the
 * timing_advance_included flag (clear on a failed RACH), TA = bit@72..87, a
 * 16-bit index <= 1282 (0xFFFF is the modem's "not present" filler). Layout
 * from qcom-band-menu, itself verified on X60-X85 logs. */
static void publish_new_serving_locked(struct serving *s);

static void handle_record(const uint8_t *rec, int len, int sim, struct diag_record_ref recording) {
    /* log record: len(2) code(2) ts(8) body */
    if (len < 12) return;
    g_decoding_record = recording;
    g_cur_sim = diag_sim_state(sim);
    g_sim_pkts[g_cur_sim]++;
    uint16_t code = rd16(rec + 2);
    const uint8_t *body = rec + 12;
    int blen = len - 12;
    struct code_stat *s = stat_for(code);
    if (s) { s->count++; s->bytes += (unsigned long)len; }
    g_total_pkts++;
    uint64_t qts = rd64(rec + 4);
    clk_feed((int64_t)((qts >> 16) * 1.25 + (qts & 0xffff) / 40960.0 * 1.25) + 315964800000LL);
    g_in_rec = 1;
    g_last_pkt_mono = mono_ms();
    if (!g_first_pkt_mono) g_first_pkt_mono = g_last_pkt_mono;
    int64_t previous_lte = g_lte.t_meas, previous_nr = g_nr.t_meas;
    struct neighbor_stat *neighbor = neighbor_stat_for(code);
    if (neighbor) {
        neighbor_received(neighbor, blen, g_last_pkt_mono);
        if (neighbor->probe || code == 0xB96A) emit_neighbor_sample(neighbor, body, blen, g_last_pkt_mono);
    }
    switch (code) {
    case 0xB0C0: parse_lte_rrc(body, blen); break;
    case 0xB0C1: parse_lte_mib(body, blen); break;
    case 0xB0C2: parse_lte_cellinfo(body, blen); break;
    case 0xB17F: parse_lte_b17f(body, blen); break;
    case 0xB179: parse_lte_b179(body, blen); break;
    case 0xB180: parse_lte_b180(body, blen); break;
    case 0xB193: parse_lte_b193(body, blen); break;
    case 0xB192: case 0xB195: parse_lte_neighbor_response(code, body, blen); break;
    case 0xB139: parse_lte_b139(body, blen); break;
    case 0xB14D: case 0xB14E: parse_lte_csf(code, body, blen); break;
    case 0xB13C: case 0xB16F: parse_lte_pucch_power(code, body, blen); break;
    case 0xB16D: parse_lte_b16d(body, blen); break;
    case 0xB16E: parse_lte_b16e(body, blen); break;
    case 0xB173: parse_lte_b173(body, blen); break;
    case 0xB16C: case 0xB885: parse_dci_grants(code, body, blen); break;
    case 0xB126: parse_lte_b126(body, blen); break;
    case 0xB184: parse_lte_b184(body, blen); break;
    case 0xB087: case 0xB097: case 0xB0A4: case 0xB0B4:
        parse_lte_layer_stats(code, body, blen); break;
    case 0xB063: case 0xB064: parse_lte_mac_tb(code, body, blen); break;
    case 0xB821: parse_nr_rrc(body, blen); break;
    case 0xB822: parse_nr_mib(body, blen); break;
    case 0xB823: parse_nr_cellinfo(body, blen); break;
    case 0xB97F: parse_nr_b97f(body, blen); break;
    case 0xB975: parse_nr_b975(body, blen); break;
    case 0xB8D8: parse_nr_b8d8(body, blen); break;
    case 0xB8DD: parse_nr_b8dd(body, blen); break;
    case 0xB888: parse_nr_b888(body, blen); break;
    case 0xB842: case 0xB860: case 0xB84D: case 0xB868: case 0xB881:
        parse_nr_layer_stats(code, body, blen); break;
    case 0xB8A7: parse_nr_b8a7(body, blen); break;
    case 0xB825: parse_nr_b825(body, blen); break;
    case NR_CA_STATE_CODE: parse_nr_b9a7(body, blen); break;
    case 0xB887: parse_nr_b887(body, blen); break;
    case 0xB884: parse_nr_b884(body, blen); break;
    case 0xB883: parse_nr_b883(body, blen); break;
    case 0x156E: parse_ims_sip(body, blen); break;
    case 0xB800: case 0xB80A: emit_nas(code, body, blen); parse_nr_nas_plain(body, blen, 1); break;
    case 0xB801: case 0xB80B: emit_nas(code, body, blen); parse_nr_nas_plain(body, blen, 0); break;
    case 0xB0E2: emit_nas(code, body, blen); parse_lte_esm_plain(body, blen, 1); break;
    case 0xB0E3: emit_nas(code, body, blen); parse_lte_esm_plain(body, blen, 0); break;
    case 0xB0EC: case 0xB0ED: emit_nas(code, body, blen); break;
    case 0xB168: {
        /* LTE RACH MSG2: the RAR's timing advance, PCell only. */
        if (blen < 12) break;
        if (body[0] != 24) { layout_seen(code, body[0], body, blen < 12 ? blen : 12); break; }
        int ta = lte_rach_ta(body, blen);
        if (ta < 0) break;
        struct jb j; jb_init(&j, "lte_rach");
        jb_add(&j, ",\"rat\":\"LTE\",\"src\":\"0xB168\",\"msg\":\"RACH MSG2\",\"display_msg\":\"RACH MSG2 TA %d\""
                   ",\"ver\":%u,\"ta\":%d,\"len\":%d", ta, body[0], ta, blen);
        if (g_lte.pci >= 0 && g_lte.arfcn >= 0 && g_lte.t_seen && mono_ms() - g_lte.t_seen <= 3000) {
            jb_i(&j, "pci", g_lte.pci);
            jb_i(&j, "arfcn", (int)g_lte.arfcn);
        }
        jb_emit(&j);
        break;
    }
    case 0x1830: parse_ims_1830(body, blen); break;
    case 0x1832: parse_ims_1832(body, blen); break;
    case 0x1568: ims_media_count(0, code, body, blen); break;
    case 0x1569: ims_media_count(1, code, body, blen); break;
    case 0x156A: ims_media_count(2, code, body, blen); break;
    case 0x17F2: ims_media_count(3, code, body, blen); break;
    case 0x1831: if (blen >= 1) layout_seen(code, body[0], body, blen < 2 ? blen : 2); break;
    case 0xB889: case 0xB88A: {
        if (blen < 4) break;
        struct jb j; jb_init(&j, "nr_rach");
        jb_add(&j, ",\"rat\":\"NR\",\"src\":\"0x%04X\",\"msg\":\"%s\",\"ver\":\"%u.%u\",\"len\":%d",
               code, code == 0xB889 ? "RACH trigger" : "RACH attempt", rd16(body + 2), rd16(body), blen);
        if (code == 0xB88A) {
            layout_seen(code, rd32(body), body, blen);
            int ta = nr_rach_ta(body, blen);
            if (ta >= 0) jb_i(&j, "ta", ta);
            if (ta >= 0 && g_nr.pci >= 0 && g_nr.arfcn > 0 &&
                g_nr.t_seen && mono_ms() - g_nr.t_seen <= 3000) {
                jb_i(&j, "pci", g_nr.pci);
                jb_i(&j, "arfcn", g_nr.arfcn);
            }
        }
        jb_emit(&j);
        break;
    }
    case 0xB96A: parse_nr_b96a(body, blen); break;
    case 0xB96D: parse_nr_b96d(body, blen); break;
    case 0xB119: case 0xB123:
        if (blen >= 1) layout_seen(code, body[0], body, blen);
        break;
    case 0xB96E: case 0xB96F: case 0xB970: case 0xB992:
        if (blen >= 4) layout_seen(code, rd32(body), body, blen);
        break;
    default: break; /* saved raw only; counted in status */
    }
    g_in_rec = 0;
    if (g_lte.t_meas != previous_lte) publish_new_serving_locked(&g_lte);
    if (g_nr.t_meas != previous_nr) publish_new_serving_locked(&g_nr);
}

/* DCI log callback (libdiag read thread). One or more log records per call. */
static int feed_logs(unsigned char *ptr, int len, atomic_ulong *bad_frames, int64_t callback_mono,
                     unsigned long callback_id) {
    const int64_t callback_ms = now_ms();
    int pos = 0, parsed, records = 0;
    struct diag_log_view log;
    while ((parsed = diag_log_next(ptr, len, &pos, &log)) > 0) {
        records++;
        int sim = log.sim;
        int rl = log.len;
        const uint8_t *rec = log.record;
        struct diag_record_ref recording = qmdl_submit_sim(rec, (uint16_t)rl, sim);
        recording.callback_ms = callback_ms;
        recording.callback_mono_ms = callback_mono;
        // One-based position in the original buffer, including non-signaling records.
        recording.callback_id = callback_id;
        recording.callback_index = records;
        recording.callback_bytes = len;
        if (log.extended && sim == DIAG_SIM_UNKNOWN) {
            /* Keep the raw record, but do not mix unsupported subscriptions
               with untagged state or discard later frames in this callback. */
            atomic_fetch_add_explicit(&g_sim_unsupported_logs, 1, memory_order_relaxed);
            continue;
        }
        atomic_fetch_add_explicit(log.extended ? &g_sim_tagged_logs : &g_sim_untagged_logs,
                                  1, memory_order_relaxed);
        if (!g_dq_started || rl > DIAG_Q_SLOT) {
            pthread_mutex_lock(&g_mu);
            handle_record(rec, rl, sim, recording);
            pthread_mutex_unlock(&g_mu);
            if (rl > DIAG_Q_SLOT) {
                pthread_mutex_lock(&g_dq_mu);
                g_dq.stats.oversized++;
                pthread_mutex_unlock(&g_dq_mu);
            }
        } else {
            /* log record = len(2) code(2) ts(8) body; route by code priority. */
            uint16_t code = rd16(rec + 2);
            pthread_mutex_lock(&g_dq_mu);
            if (diag_code_lane(code) == DIAG_LANE_COALESCE)
                diag_latest_push(&g_latest, code, rec, (uint16_t)rl, (uint8_t)sim);
            else {
                if (diag_code_lane(code) == DIAG_LANE_LOW)
                    diag_q_push_sample(&g_dq_lo, code, rec, (uint16_t)rl, (uint8_t)sim);
                else {
                    unsigned slot = g_dq.head;
                    if (diag_q_push(&g_dq, rec, (uint16_t)rl, (uint8_t)sim))
                        g_dq.items[slot].recording = recording;
                }
            }
            pthread_cond_signal(&g_dq_cv);
            pthread_mutex_unlock(&g_dq_mu);
        }
    }
    if (parsed < 0 || !records) atomic_fetch_add_explicit(bad_frames, 1, memory_order_relaxed);
    return records;
}

static void on_log(unsigned char *ptr, int len) {
    long long start = mono_ms();
    long long previous = atomic_exchange(&g_log_start_ms, start);
    if (previous && start - previous >= 2000) {
        atomic_store(&g_log_last_gap_ms, start - previous);
        atomic_store(&g_log_resume_ms, start);
        atomic_fetch_add(&g_log_gaps, 1);
    }
    atomic_fetch_add(&g_log_inflight, 1);
    unsigned long id = atomic_fetch_add_explicit(&g_dci_callbacks, 1, memory_order_relaxed) + 1;
    feed_logs(ptr, len, &g_dci_bad_frames, start, id);
    long long work = mono_ms() - start;
    long long peak = atomic_load(&g_log_max_work_ms);
    while (work > peak && !atomic_compare_exchange_weak(&g_log_max_work_ms, &peak, work)) {}
    atomic_fetch_sub(&g_log_inflight, 1);
}

static unsigned long diag_activity(void) {
    return atomic_load(&g_dci_callbacks) + atomic_load(&g_legacy_records);
}

static void on_event(unsigned char *data, int len);

/* Legacy callback payloads vary between libdiag revisions: some contain the
 * DCI record directly, others prepend a small 0x98 envelope. Try the payload
 * as-is first, then only scan a handful of aligned offsets for a valid record
 * header. This keeps malformed vendor traffic out of the decoder. */
static void on_legacy_log(unsigned char *ptr, int len) {
    atomic_fetch_add_explicit(&g_legacy_callbacks, 1, memory_order_relaxed);
    if (!ptr || len <= 0) {
        atomic_fetch_add_explicit(&g_legacy_bad_frames, 1, memory_order_relaxed);
        return;
    }
    atomic_fetch_add_explicit(&g_legacy_bytes, (unsigned long)len, memory_order_relaxed);
    if (atomic_load_explicit(&g_dci_callbacks, memory_order_relaxed) > 0) return;
    int expected = 0;
    if (!atomic_compare_exchange_strong_explicit(&g_legacy_dispatch, &expected, 1,
                                                  memory_order_acquire, memory_order_relaxed)) return;
    /* Decoding is asynchronous. Only this callback's frame boundaries tell us
       whether the payload has already been submitted. */
    int records = feed_logs(ptr, len, &g_legacy_bad_frames, 0, 0);
    if (!records) {
        int limit = len < 32 ? len : 32;
        for (int off = 1; off < limit; off++) {
            if (len - off < 12) break;
            unsigned size = (unsigned)ptr[off] | ((unsigned)ptr[off + 1] << 8);
            if (size < 12 || size > (unsigned)(len - off)) continue;
            if ((ptr[off + 2] & 0xF0) != 0xB0 && ptr[off + 2] != 0x15) continue;
            records = feed_logs(ptr + off, len - off, &g_legacy_bad_frames, 0, 0);
            if (records) break;
        }
    }
    if (records) atomic_fetch_add_explicit(&g_legacy_records, (unsigned long)records, memory_order_relaxed);
    atomic_store_explicit(&g_legacy_dispatch, 0, memory_order_release);
}

static void on_legacy_event(unsigned char *ptr, int len) {
    atomic_fetch_add_explicit(&g_legacy_events, 1, memory_order_relaxed);
    on_event(ptr, len);
}
static void on_event(unsigned char *data, int len) {
    atomic_fetch_add_explicit(&g_event_callbacks, 1, memory_order_relaxed);
    if (!atomic_load_explicit(&g_events_enabled, memory_order_relaxed)) return;
    if (!data || len < 2) {
        atomic_fetch_add_explicit(&g_event_bad_frames, 1, memory_order_relaxed);
        return;
    }

    int pos = 0;
    struct diag_event_view event;
    pthread_mutex_lock(&g_mu);
    for (;;) {
        int start = pos;
        int parsed = diag_event_next(data, len, &pos, &event);
        if (parsed == 0) break;
        if (parsed < 0) {
            atomic_fetch_add_explicit(&g_event_bad_frames, 1, memory_order_relaxed);
            static int warned;
            if (warned < 3) {
                warned++;
                struct jb j;
                jb_init(&j, "unknown_layout");
                int bytes = parsed == DIAG_EVENT_BAD_ITEM ? pos - start : len - start;
                jb_add(&j, ",\"code\":\"event\",\"ver\":\"0\",\"len\":%d,\"offset\":%d,\"why\":\"event %s\"",
                       bytes, start, parsed == DIAG_EVENT_BAD_ITEM ? "payload" : "framing");
                jb_hex(&j, "head", data + start, bytes, 32);
                jb_emit(&j);
            }
            if (parsed == DIAG_EVENT_BAD_ITEM) continue;
            break;
        }
        atomic_fetch_add_explicit(&g_event_packets, 1, memory_order_relaxed);
        const char *name = diag_event_name(event.id);
        const char *rat = diag_event_rat(event.id);
        struct jb j;
        jb_init(&j, "event");
        if (event.extended) {
            atomic_fetch_add_explicit(&g_event_extended, 1, memory_order_relaxed);
            jb_add(&j, ",\"dci_extended\":true,\"subscription_id\":%u,\"sim\":%u,\"dci_source\":\"%s\"",
                   event.subscription, event.sim, event.sim ? "tagged" : "unsupported");
            if (!event.sim) atomic_fetch_add_explicit(&g_event_unknown_subscription, 1, memory_order_relaxed);
        } else jb_subscription(&j, DIAG_SIM_UNKNOWN);
        jb_add(&j, ",\"rat\":\"%s\",\"event\":\"%s\",\"msg\":\"%s\",\"display_msg\":\"%s\""
                   ",\"src\":\"EVENT\",\"event_id\":%u,\"payload_len\":%u"
                   ",\"time_raw\":%llu,\"time_bytes\":%u",
               rat[0] ? rat : "EVENT", name, name, name, event.id, event.payload_len,
               (unsigned long long)event.time_raw, event.time_bytes);
        jb_emit(&j);
    }
    pthread_mutex_unlock(&g_mu);
}

static void emit_serving_locked(const struct serving *s) {
    if (s->pci == NA_I) return;
    const int64_t now = mono_ms();
    if (!s->t_seen || now - s->t_seen > 20000) return;
    struct jb j; jb_init(&j, "serving");
    jb_subscription(&j, g_cur_sim);
    jb_add(&j, ",\"rat\":\"%s\",\"pci\":%d,\"seen_age_ms\":%lld", s->rat, s->pci,
           (long long)(now - s->t_seen));
    jb_add(&j, ",\"meas_age_ms\":%lld", s->t_meas ? (long long)(now - s->t_meas) : -1LL);
    if (s->arfcn >= 0) jb_add(&j, ",\"arfcn\":%ld", s->arfcn);
    if (s->band > 0 && s->t_cell) jb_add(&j, ",\"band\":%d", s->band);
    if (s->freq > 0) jb_f(&j, "freq_mhz", s->freq);
    if (s->bw_mhz > 0) jb_f(&j, "bw_mhz", s->bw_mhz);
    if (s->t_meas && now - s->t_meas <= 15000) {
        jb_f(&j, "rsrp", s->rsrp); jb_f(&j, "rsrq", s->rsrq); jb_f(&j, "rssi", s->rssi);
        if (s->src[0]) jb_add(&j, ",\"meas_src\":\"%s\"", s->src);
    }
    if (s->t_meas && now - (s->t_sinr ? s->t_sinr : s->t_meas) <= 15000) {
        jb_f(&j, "sinr", s->sinr);
        if (s->sinr_src[0] && s->sinr > NA_F + 1) jb_add(&j, ",\"sinr_src\":\"%s\"", s->sinr_src);
        if (s->sinr > NA_F + 1 && s->sinr_agg[0]) jb_add(&j, ",\"sinr_agg\":\"%s\"", s->sinr_agg);
        if (s->sinr > NA_F + 1) {
            for (int rx = 0; rx < 4; rx++) {
                if (!(s->sinr_rx_mask & (1 << rx))) continue;
                char key[16];
                snprintf(key, sizeof(key), "sinr_rx%d", rx);
                jb_f(&j, key, s->sinr_rx[rx]);
            }
        }
    }
    if (s->tac >= 0) jb_add(&j, ",\"tac\":%ld", s->tac);
    if (s->cid) jb_add(&j, ",\"cid\":%llu", s->cid);
    if (s->mcc >= 0 && s->mnc >= 0) jb_add(&j, ",\"mcc\":%d,\"mnc\":%d,\"mnc_digits\":%d", s->mcc, s->mnc, s->mnc_digits);
    jb_emit(&j);
}

/* Skip the one-second snapshot wait on first acquisition and after a gap.
 * Each SIM and RAT has its own measurement clock. */
static void publish_new_serving_locked(struct serving *s) {
    if (!s->t_meas || !s->t_seen || s->pci < 0 || s->arfcn < 0 ||
        !(s->rsrp >= -160 && s->rsrp <= -20) || s->t_meas - s->t_seen > 15000) return;
    if (!g_first_measurement_mono) g_first_measurement_mono = s->t_meas;
    if (!s->t_valid_meas || s->t_meas - s->t_valid_meas > 15000) emit_serving_locked(s);
    s->t_valid_meas = s->t_meas;
}

static int64_t g_start_mono;

/* Keep per-subscription measurements separate from the already large status line. */
static void emit_sim_measurements_locked(int64_t now) {
    static int emitted;
    static int64_t last_emit;
    if (emitted && now - last_emit < 5000) return;
    emitted = 1;
    last_emit = now;
    for (int sim = 0; sim < DIAG_SIM_STATES; sim++) {
        struct jb j; jb_init(&j, "sim_measurement_status");
        jb_subscription(&j, sim);
        jb_add(&j, ",\"packets\":%lu,\"codes\":{", g_sim_pkts[sim]);
        const char *sep = "";
        for (unsigned i = 0; i < sizeof(g_neighbor_stats) / sizeof(g_neighbor_stats[0]); i++) {
            const struct neighbor_stat *stat = &g_neighbor_stats[i];
            const struct neighbor_sim_stat *sub = &stat->by_sim[sim];
            if (!sub->received) continue;
            jb_add(&j, "%s\"0x%04X\":{\"received\":%lu,\"layout_errors\":%lu,\"decoded_blocks\":%lu"
                       ",\"cells\":%lu,\"rsrp\":%lu,\"rsrq\":%lu,\"sinr\":%lu"
                       ",\"last_age_ms\":%lld,\"last_length\":%d}",
                   sep, stat->code, sub->received, sub->layout_errors, sub->decoded_blocks,
                   sub->cells, sub->rsrp, sub->rsrq, sub->sinr,
                   (long long)(now - sub->last_seen), sub->last_len);
            sep = ",";
        }
        jb_add(&j, "}");
        jb_emit(&j);
    }
}

/* Snapshot-loop stall accounting. A 2026-11-28 export showed the periodic
 * "status" line missing for up to 754 s while other records still arrived;
 * these two values name the slow step (lock wait vs QMDL flush) on the next
 * status line so the stall is measurable instead of inferred. */
static long long g_snap_lock_ms, g_snap_qmdl_ms;

struct dci_mask_result { int count, batch_rc, accepted; };
static struct dci_mask_result g_base_mask, g_details_mask, g_nr_bootstrap_mask;
static int g_dci_init_rc = -1, g_dci_init_errno;
static int g_dci_setver_rc = -1;   /* diag_dci_set_version(1) result: -1 not queried */
static int g_dci_client_rc = -1, g_dci_support_rc = -1, g_dci_stream_rc = -1, g_dci_stream_per_client;
static int g_dci_signal_data_rc = -1, g_dci_signal_data_signal = -1;
static atomic_ulong g_dci_signal_data_notifications;
static int g_legacy_callback_rc = -1, g_legacy_switch_rc = -1;
static atomic_int g_legacy_callback_registered = ATOMIC_VAR_INIT(0);
static int g_dci_client_id = -1, g_dci_support_mask = -1;
static atomic_int g_dci_use_dev_node = ATOMIC_VAR_INIT(-1);
static atomic_int g_dci_realtime_vote_rc = ATOMIC_VAR_INIT(-1);
static atomic_int g_dci_realtime_status_rc = ATOMIC_VAR_INIT(-1);
static atomic_int g_dci_realtime_status = ATOMIC_VAR_INIT(-1);
static atomic_int g_diag_device_present = ATOMIC_VAR_INIT(-1);
static atomic_int g_diag_device_access_rc = ATOMIC_VAR_INIT(-1);
static atomic_int g_diag_device_access_errno = ATOMIC_VAR_INIT(0);
static atomic_int g_diag_device_mode = ATOMIC_VAR_INIT(-1);
static atomic_int g_diag_device_uid = ATOMIC_VAR_INIT(-1);
static atomic_int g_diag_device_gid = ATOMIC_VAR_INIT(-1);
static atomic_int g_collector_uid = ATOMIC_VAR_INIT(-1);
static atomic_int g_collector_euid = ATOMIC_VAR_INIT(-1);
static atomic_int g_collector_gid = ATOMIC_VAR_INIT(-1);
static atomic_int g_collector_egid = ATOMIC_VAR_INIT(-1);
static int g_diag_lifecycle_rc = -999;
static int g_dci_reregister_rc = -999;
static unsigned g_dci_client_generation;
static int g_dci_reregister_pending;
static int g_live_details_before_first_packet;
static atomic_int g_diag_recovery_attempts = ATOMIC_VAR_INIT(0);
static atomic_int g_diag_recovery_last_rc = ATOMIC_VAR_INIT(-2);
static atomic_llong g_diag_recovery_last_ms = ATOMIC_VAR_INIT(0);
static atomic_llong g_diag_recovery_silent_ms = ATOMIC_VAR_INIT(0);
static atomic_ulong g_diag_recovery_callbacks = ATOMIC_VAR_INIT(0);

static int g_dci_notice_pipe[2] = {-1, -1}, g_dci_notice_rc = -1;
static atomic_int g_dci_notice_overflow = ATOMIC_VAR_INIT(0);
_Static_assert(ATOMIC_INT_LOCK_FREE == 2, "signal handler requires lock-free atomics");
static atomic_int g_dci_channel = ATOMIC_VAR_INIT(DIAG_CHANNEL_UNKNOWN);
static atomic_uint g_dci_channel_generation = ATOMIC_VAR_INIT(0);
static atomic_llong g_dci_closed_at = ATOMIC_VAR_INIT(0);
/* Notice accounting is owned by the control loop, which also emits status. */
static unsigned long g_dci_notices, g_dci_notice_overflows;
static unsigned long g_dci_opens, g_dci_closes;
static uint32_t g_dci_last_notice;
static int64_t g_dci_notice_at;
static int g_dci_reopen_pending;
static atomic_uint g_live_requested = ATOMIC_VAR_INIT(0);

enum dci_health_reason {
    DCI_HEALTH_START = 1, DCI_HEALTH_PERIODIC = 2, DCI_HEALTH_CHANNEL = 4,
    DCI_HEALTH_BEFORE_RECOVERY = 8, DCI_HEALTH_AFTER_RECOVERY = 16
};
static struct {
    struct diag_dci_health counters;
    unsigned long queries, failures;
    int available, rc, valid, quiet_probe_ok;
    unsigned generation, reason_flags;
    int64_t sampled_at, finished_at, duration_ms;
} g_health = {.rc = -1};
static atomic_llong g_health_query_at = ATOMIC_VAR_INIT(0);

static const char *dci_channel_name(int state) {
    return state == DIAG_CHANNEL_OPEN ? "open" : state == DIAG_CHANNEL_CLOSED ? "closed" : "unknown";
}

static void dci_health_status_locked(struct jb *j, int64_t now) {
    jb_add(j, ",\"dci_health\":{\"available\":%s,\"rc\":%d,\"queries\":%lu,\"failures\":%lu",
           g_health.available ? "true" : "false", g_health.rc, g_health.queries, g_health.failures);
    if (g_health.finished_at)
        jb_add(j, ",\"query_age_ms\":%lld,\"duration_ms\":%lld,\"reason_flags\":%u",
               (long long)(now - g_health.finished_at), (long long)g_health.duration_ms, g_health.reason_flags);
    int64_t query_at = atomic_load(&g_health_query_at);
    if (query_at) jb_add(j, ",\"inflight_ms\":%lld", (long long)(now - query_at));
    if (g_health.valid)
        jb_add(j, ",\"sample_age_ms\":%lld,\"log_dropped\":%u,\"event_dropped\":%u"
                  ",\"log_received\":%u,\"event_received\":%u",
               (long long)(now - g_health.sampled_at), g_health.counters.log_dropped,
               g_health.counters.event_dropped, g_health.counters.log_received, g_health.counters.event_received);
    jb_add(j, "}");
    if (g_health.valid)
        jb_add(j, ",\"dci_router_log_drops\":%u,\"dci_router_event_drops\":%u",
               g_health.counters.log_dropped, g_health.counters.event_dropped);
}

static void emit_status_locked(const char *state, int rc) {
    struct jb j; jb_init(&j, "status");
    int64_t now = mono_ms();
    jb_add(&j, ",\"collector_revision\":\"20261215-dci-drain-v6\"");
    if (g_first_pkt_mono) jb_add(&j, ",\"first_packet_ms\":%lld", (long long)(g_first_pkt_mono - g_start_mono));
    if (g_first_measurement_mono) jb_add(&j, ",\"first_measurement_ms\":%lld",
                                         (long long)(g_first_measurement_mono - g_start_mono));
    jb_add(&j, ",\"state\":\"%s\",\"rc\":%d,\"uptime_s\":%lld,\"pkts\":%lu",
           state, rc, (long long)((mono_ms() - g_start_mono) / 1000), g_total_pkts);
    jb_add(&j, ",\"dci_callbacks\":%lu,\"dci_bad_frames\":%lu",
           atomic_load_explicit(&g_dci_callbacks, memory_order_relaxed),
           atomic_load_explicit(&g_dci_bad_frames, memory_order_relaxed));
    long long last_log = atomic_load(&g_log_start_ms);
    jb_add(&j, ",\"dci_last_log_mono_ms\":%lld,\"dci_resume_mono_ms\":%lld",
           last_log, atomic_load(&g_log_resume_ms));
    jb_add(&j, ",\"dci_log_age_ms\":%lld,\"dci_log_inflight\":%lu,\"dci_log_max_work_ms\":%lld"
               ",\"dci_log_gaps_2s\":%lu,\"dci_log_last_gap_ms\":%lld",
           last_log ? (now > last_log ? now - last_log : 0LL) : -1LL,
           atomic_load(&g_log_inflight), atomic_load(&g_log_max_work_ms),
           atomic_load(&g_log_gaps), atomic_load(&g_log_last_gap_ms));
    if (g_legacy_callback_rc != -1) {
        jb_add(&j, ",\"legacy_callback_rc\":%d,\"legacy_switch_rc\":%d"
                  ",\"legacy_callbacks\":%lu,\"legacy_bytes\":%lu,\"legacy_records\":%lu"
                  ",\"legacy_bad_frames\":%lu,\"legacy_events\":%lu",
               g_legacy_callback_rc, g_legacy_switch_rc,
               atomic_load_explicit(&g_legacy_callbacks, memory_order_relaxed),
               atomic_load_explicit(&g_legacy_bytes, memory_order_relaxed),
               atomic_load_explicit(&g_legacy_records, memory_order_relaxed),
               atomic_load_explicit(&g_legacy_bad_frames, memory_order_relaxed),
               atomic_load_explicit(&g_legacy_events, memory_order_relaxed));
    }
    jb_add(&j, ",\"output_write_ms\":%lld,\"output_write_max_ms\":%lld,\"output_write_over_16ms\":%lu",
           (long long)g_output_write_ms, (long long)g_output_write_max_ms, g_output_slow_writes);
     jb_i(&j, "output_write_failures", (long long)g_output_write_failures);
     jb_i(&j, "output_write_last_slow_mono_ms", g_output_write_last_slow_ms);
     jb_i(&j, "output_write_last_fail_mono_ms", g_output_write_last_fail_ms);
     if (g_dci_init_rc >= 0) jb_i(&j, "dci_init_rc", g_dci_init_rc);
    if (g_dci_init_errno) jb_i(&j, "dci_init_errno", g_dci_init_errno);
    if (g_diag_lifecycle_rc != -999) jb_i(&j, "diag_lifecycle_rc", g_diag_lifecycle_rc);
    if (g_dci_reregister_rc != -999) jb_i(&j, "dci_reregister_rc", g_dci_reregister_rc);
    jb_i(&j, "dci_client_generation", (int)g_dci_client_generation);
    if (g_dci_client_rc >= 0) jb_i(&j, "dci_client_rc", g_dci_client_rc);
    if (g_dci_client_id >= 0) jb_i(&j, "dci_client_id", g_dci_client_id);
    int use_dev_node = atomic_load(&g_dci_use_dev_node);
    if (use_dev_node >= 0) jb_i(&j, "dci_use_dev_node", use_dev_node);
    int device_present = atomic_load(&g_diag_device_present);
    if (device_present >= 0) {
        jb_add(&j, ",\"diag_device_present\":%d,\"diag_device_access_rc\":%d,\"diag_device_access_errno\":%d",
               device_present, atomic_load(&g_diag_device_access_rc),
               atomic_load(&g_diag_device_access_errno));
        int mode = atomic_load(&g_diag_device_mode);
        int uid = atomic_load(&g_diag_device_uid);
        int gid = atomic_load(&g_diag_device_gid);
        if (mode >= 0) jb_i(&j, "diag_device_mode", mode);
        if (uid >= 0) jb_i(&j, "diag_device_uid", uid);
        if (gid >= 0) jb_i(&j, "diag_device_gid", gid);
    }
    int collector_uid = atomic_load(&g_collector_uid);
    if (collector_uid >= 0) {
        jb_add(&j, ",\"collector_uid\":%d,\"collector_euid\":%d,\"collector_gid\":%d,\"collector_egid\":%d",
               collector_uid, atomic_load(&g_collector_euid), atomic_load(&g_collector_gid),
               atomic_load(&g_collector_egid));
    }
    int realtime_vote_rc = atomic_load(&g_dci_realtime_vote_rc);
    if (realtime_vote_rc != -1) {
        jb_add(&j, ",\"dci_realtime_vote_rc\":%d,\"dci_realtime_status_rc\":%d,\"dci_realtime_status\":%d",
               realtime_vote_rc, atomic_load(&g_dci_realtime_status_rc),
               atomic_load(&g_dci_realtime_status));
    }
    jb_add(&j, ",\"dci_proc\":%d,\"dci_proc_name\":\"%s\"",
           atomic_load(&g_proc), diag_proc_name(atomic_load(&g_proc)));
    if (g_dci_support_rc >= 0) jb_i(&j, "dci_support_rc", g_dci_support_rc);
    if (g_dci_support_mask >= 0) jb_i(&j, "dci_support_mask", g_dci_support_mask);
    if (g_dci_signal_data_rc != -1) {
        jb_add(&j, ",\"dci_signal_data_rc\":%d,\"dci_signal_data_signal\":%d,\"dci_signal_data_notifications\":%lu",
               g_dci_signal_data_rc, g_dci_signal_data_signal,
               atomic_load_explicit(&g_dci_signal_data_notifications, memory_order_relaxed));
    }
    jb_add(&j, ",\"dci_notify_rc\":%d,\"dci_channel\":\"%s\",\"dci_channel_notices\":%lu"
               ",\"dci_channel_opens\":%lu,\"dci_channel_closes\":%lu,\"dci_notice_overflows\":%lu",
           g_dci_notice_rc, dci_channel_name(atomic_load(&g_dci_channel)), g_dci_notices,
           g_dci_opens, g_dci_closes, g_dci_notice_overflows);
    if (g_dci_notice_at)
        jb_add(&j, ",\"dci_last_notice\":%u,\"dci_notice_age_ms\":%lld",
               g_dci_last_notice, (long long)(now - g_dci_notice_at));
    dci_health_status_locked(&j, now);
    if (g_dci_stream_rc >= 0) {
        jb_i(&j, "dci_stream_rc", g_dci_stream_rc);
        jb_add(&j, ",\"dci_stream_per_client\":%s", g_dci_stream_per_client ? "true" : "false");
    }
    if (g_dci_setver_rc != -1) {
        jb_add(&j, ",\"dci_sim_tags\":%s,\"dci_setver_rc\":%d,\"dci_sim1_pkts\":%lu,\"dci_sim2_pkts\":%lu",
               g_sim_tags && atomic_load_explicit(&g_sim_tagged_logs, memory_order_relaxed) > 0 ? "true" : "false",
               g_dci_setver_rc, g_sim_pkts[0], g_sim_pkts[1]);
    }
    jb_add(&j, ",\"dci_untagged_logs\":%lu,\"dci_unsupported_subscription_logs\":%lu,\"dci_unknown_pkts\":%lu",
           atomic_load_explicit(&g_sim_untagged_logs, memory_order_relaxed),
           atomic_load_explicit(&g_sim_unsupported_logs, memory_order_relaxed),
           g_sim_pkts[DIAG_SIM_UNKNOWN]);
    if (g_base_mask.count)
        jb_add(&j, ",\"dci_base_mask\":{\"requested\":%d,\"batch_rc\":%d,\"accepted\":%d}",
               g_base_mask.count, g_base_mask.batch_rc, g_base_mask.accepted);
    if (g_nr_bootstrap_mask.count)
        jb_add(&j, ",\"dci_nr_bootstrap\":{\"requested\":%d,\"last_rc\":%d,\"accepted\":%d}",
               g_nr_bootstrap_mask.count, g_nr_bootstrap_mask.batch_rc, g_nr_bootstrap_mask.accepted);
    if (g_details_mask.count)
        jb_add(&j, ",\"dci_details_mask\":{\"requested\":%d,\"batch_rc\":%d,\"accepted\":%d,\"before_first_packet\":%s}",
               g_details_mask.count, g_details_mask.batch_rc, g_details_mask.accepted,
               g_live_details_before_first_packet ? "true" : "false");
    if (g_event_subscribe_rc != -1) {
        jb_add(&j, ",\"events_enabled\":%s,\"event_subscribe_rc\":%d"
                   ",\"event_accepted\":%d,\"event_partial\":%s"
                   ",\"event_callbacks\":%lu,\"event_packets\":%lu,\"event_bad_frames\":%lu",
               atomic_load_explicit(&g_events_enabled, memory_order_relaxed) ? "true" : "false",
               g_event_subscribe_rc, g_events_accepted,
               g_events_partial ? "true" : "false",
               atomic_load_explicit(&g_event_callbacks, memory_order_relaxed),
               atomic_load_explicit(&g_event_packets, memory_order_relaxed),
               atomic_load_explicit(&g_event_bad_frames, memory_order_relaxed));
        jb_add(&j, ",\"event_extended\":%lu,\"event_unknown_subscription\":%lu",
               atomic_load_explicit(&g_event_extended, memory_order_relaxed),
               atomic_load_explicit(&g_event_unknown_subscription, memory_order_relaxed));
    }
    int recovery_attempts = atomic_load_explicit(&g_diag_recovery_attempts, memory_order_relaxed);
    int recovery_rc = atomic_load_explicit(&g_diag_recovery_last_rc, memory_order_relaxed);
    int64_t recovery_last_ms = atomic_load_explicit(&g_diag_recovery_last_ms, memory_order_relaxed);
    if (recovery_attempts) jb_i(&j, "diag_recovery_attempts", recovery_attempts);
    if (recovery_rc != -2) jb_i(&j, "diag_recovery_last_rc", recovery_rc);
    if (recovery_last_ms) jb_i(&j, "diag_recovery_age_s", (now - recovery_last_ms) / 1000);
    jb_add(&j, ",\"nr_v26_unknown_19_22\":[%lu,%lu,%lu,%lu]", g_nr_v26_unknown[0], g_nr_v26_unknown[1],
           g_nr_v26_unknown[2], g_nr_v26_unknown[3]);
    pthread_mutex_lock(&g_dq_mu);
    jb_add(&j, ",\"decode_queued\":%u,\"decode_dropped\":%lu,\"decode_high_water\":%u,\"decode_oversized\":%lu",
           diag_q_count(&g_dq) + diag_q_count(&g_dq_lo) + diag_latest_count(&g_latest),
           g_dq.stats.dropped + g_dq_lo.stats.dropped,
           g_dq.stats.high_water > g_dq_lo.stats.high_water ? g_dq.stats.high_water : g_dq_lo.stats.high_water,
           g_dq.stats.oversized);
    jb_add(&j, ",\"decode_queued_hi\":%u,\"decode_queued_lo\":%u,\"decode_dropped_hi\":%lu,\"decode_dropped_lo\":%lu",
           diag_q_count(&g_dq), diag_q_count(&g_dq_lo),
           g_dq.stats.dropped, g_dq_lo.stats.dropped);
    jb_add(&j, ",\"decode_queue_dropped_lo\":%lu,\"decode_epoch_dropped_lo\":%lu",
           g_dq_lo.stats.dropped - g_dq_lo.stats.epoch_dropped, g_dq_lo.stats.epoch_dropped);
    jb_add(&j, ",\"decode_epoch_dropped\":%lu,\"decode_coalesced\":%lu",
           g_dq_lo.stats.epoch_dropped + g_latest.epoch_dropped, g_latest.superseded);
    jb_add(&j, ",\"decode_drops_by_code\":{\"B16C\":%lu,\"B885\":%lu,\"B193\":%lu,\"other_samples\":%lu}",
           g_dq_lo.stats.dropped_b16c, g_dq_lo.stats.dropped_b885, g_dq_lo.stats.dropped_b193,
           g_dq_lo.stats.shed_samples);
    pthread_mutex_unlock(&g_dq_mu);
    jb_add(&j, ",\"logcat_alive\":%d,\"logcat_fmt\":%s,\"logcat_sip\":%lu,\"logcat_rcs_skipped\":%lu,\"diag_ims_pkts\":%d,"
               "\"pcap_pkts\":%lu,\"pcap_sip\":%lu,\"pcap_ip_pkts\":%lu,\"pcap_ip4\":%lu,\"pcap_ip6\":%lu,"
               "\"pcap_udp\":%lu,\"pcap_tcp\":%lu,\"pcap_esp\":%lu,\"pcap_esp4\":%lu,\"pcap_esp6\":%lu,"
               "\"pcap_esp_null\":%lu,\"pcap_sip_offport\":%lu",
           g_lc_alive, g_lc_fmt ? "true" : "false", g_lc_sip, g_lc_rcs, g_diag_ims_pkts,
           g_pcap_snap.pkts, g_pcap_snap.sip, g_pcap_snap.ip, g_pcap_snap.ip4, g_pcap_snap.ip6,
           g_pcap_snap.udp, g_pcap_snap.tcp, g_pcap_snap.esp, g_pcap_snap.esp4, g_pcap_snap.esp6,
           g_pcap_snap.esp_null, g_pcap_snap.sip_offport);
    if (g_pcap_snap.ip) {
        char ports[200];
        int pn = 0;
        for (int i = 0; i < 8; i++) {
            if (!g_pcap_snap.ports[i].n) continue;
            pn += snprintf(ports + pn, sizeof(ports) - (size_t)pn, "%s%d:%lu",
                           pn ? "," : "", g_pcap_snap.ports[i].port, g_pcap_snap.ports[i].n);
            if (pn >= (int)sizeof(ports) - 40) break;
        }
        if (pn) jb_add(&j, ",\"pcap_ports\":\"%s\"", ports);
    }
    if (g_last_pkt_mono) jb_add(&j, ",\"last_pkt_age_s\":%lld",
                                (long long)((mono_ms() - g_last_pkt_mono) / 1000));
    if (g_snap_lock_ms > 0) jb_add(&j, ",\"snap_lock_ms\":%lld", g_snap_lock_ms);
    if (g_snap_qmdl_ms > 0) jb_add(&j, ",\"snap_qmdl_ms\":%lld", g_snap_qmdl_ms);
    if (g_nr_ca_subscribe_attempted) jb_i(&j, "b9a7_subscribe_rc", g_nr_ca_subscribe_rc);
    jb_add(&j, ",\"log_counts\":{");
    const char *separator = "";
    for (int i = 0; i < g_nstats; i++) {
        const struct code_stat *stat = &g_stats[i];
        if (stat->count == 0) continue;
        jb_add(&j, "%s\"0x%04X\":%lu", separator, (unsigned)stat->code, stat->count);
        separator = ",";
    }
    jb_add(&j, "}");
    jb_add(&j, ",\"neighbor_diagnostics_rev\":2,\"qmdl_active\":%s,\"neighbor_codes\":{",
           atomic_load(&g_qmdl_active) ? "true" : "false");
    for (unsigned i = 0; i < sizeof(g_neighbor_stats) / sizeof(g_neighbor_stats[0]); i++) {
        const struct neighbor_stat *s = &g_neighbor_stats[i];
        jb_add(&j, "%s\"0x%04X\":{\"mode\":\"live\",\"role\":\"%s\",\"received\":%lu,\"layout_errors\":%lu,"
                   "\"decoded_blocks\":%lu,\"cells\":%lu,\"rsrp\":%lu,\"rsrq\":%lu,\"sinr\":%lu,\"invalid_sinr\":%lu,\"samples\":%lu",
               i ? "," : "", (unsigned)s->code, s->probe ? "probe" : s->serving_reference == 2 ? "serving_and_neighbor" :
               s->serving_reference ? "serving" : "neighbor", s->received,
               s->layout_errors, s->decoded_blocks, s->cells, s->rsrp, s->rsrq, s->sinr, s->invalid_sinr, s->samples);
        if (s->subscription_attempted) jb_add(&j, ",\"subscribe_rc\":%d", s->subscription_rc);
        if (s->received) jb_add(&j, ",\"first_uptime_ms\":%lld,\"last_age_ms\":%lld,\"last_length\":%d",
                               (long long)(s->first_seen - g_start_mono), (long long)(now - s->last_seen), s->last_len);
        jb_add(&j, "}");
    }
    jb_add(&j, "}");
    append_scc_sinr_stats(&j);
    jb_emit(&j);
    emit_sim_measurements_locked(now);
}

/* ------------------------------------------------------------------ */
/* libdiag DCI                                                          */
/* ------------------------------------------------------------------ */
typedef uint8_t boolean;
typedef boolean (*fn_init)(uint8_t *);
typedef boolean (*fn_deinit)(void);
typedef int (*fn_reg_client)(int *, uint16_t *, int, void *);
typedef int (*fn_rel_client)(int *);
typedef int (*fn_reg_stream)(void (*)(unsigned char *, int), void (*)(unsigned char *, int));
typedef int (*fn_reg_stream_proc)(int, void (*)(unsigned char *, int), void (*)(unsigned char *, int));
typedef int (*fn_log_cfg)(int, int, uint16_t *, int);
typedef int (*fn_event_cfg)(int, int, int *, int);
typedef int (*fn_support)(int, uint16_t *);
typedef int (*fn_set_version)(int, int);
typedef int (*fn_health)(int, struct diag_dci_health *, int);
typedef int (*fn_vote_real_time)(int, int);
typedef int (*fn_get_real_time_status)(int *);
typedef int (*fn_reg_legacy_callback)(void (*)(unsigned char *, int), void (*)(unsigned char *, int));
typedef int (*fn_switch_logging)(int, void (*)(int));
/* Some vendor libdiag builds require a separate signal-data registration to
 * wake the DCI read path when /dev/diag is used directly.  It is deliberately
 * resolved dynamically because older builds do not export these symbols. */
typedef int (*fn_reg_signal_data)(int, int);
typedef int (*fn_dereg_signal_data)(int);
#define DCI_OK 1001

static void *g_lib;
static fn_init p_init; static fn_deinit p_deinit; static fn_reg_client p_reg; static fn_rel_client p_rel;
static fn_set_version p_setver;
static fn_reg_stream p_stream; static fn_reg_stream_proc p_stream_proc; static fn_log_cfg p_logcfg;
static fn_event_cfg p_eventcfg; static fn_support p_support;
static fn_health p_health;
static fn_vote_real_time p_vote_real_time;
static fn_get_real_time_status p_get_real_time_status;
static fn_reg_legacy_callback p_reg_legacy_callback;
static fn_switch_logging p_switch_logging;
static fn_reg_signal_data p_reg_signal_data;
static fn_dereg_signal_data p_dereg_signal_data;
static int *p_use_dev_node;

static void legacy_enable(const char *phase) {
    if (!p_reg_legacy_callback || atomic_exchange_explicit(&g_legacy_callback_registered, 1,
                                                             memory_order_acq_rel)) return;
    /* The Qualcomm API is void-returning; reaching the return means the
     * callback pointers were accepted by libdiag. */
    p_reg_legacy_callback(on_legacy_log, on_legacy_event);
    g_legacy_callback_rc = 0;
    if (p_switch_logging) g_legacy_switch_rc = p_switch_logging(1, NULL);
    elog("%s legacy diag_register_callback -> %d; diag_switch_logging(1) -> %d",
         phase, g_legacy_callback_rc, g_legacy_switch_rc);
}

static int g_client = -1, g_inited, g_enabled_count, g_neighbor_probes_enabled;
static const int k_event_codes[] = {
    417, 418, 557, 558,
    1607, 1608, 1612, 1613, 1807, 1808, 2201,
    1721, 1741, 1742, 1820,
    3189, 3243, 3270, 3271, 3272, 3274, 3275, 3279, 3281,
};
#define N_EVENT_CODES ((int)(sizeof(k_event_codes) / sizeof(k_event_codes[0])))

/* No logging, mutexes or vendor calls in signal context. A single <= PIPE_BUF
 * write preserves ordering across threads. Overflow invalidates the cached
 * state in the control loop instead of leaving it permanently CLOSED. */
static void dci_channel_signal(int signo, siginfo_t *info, void *context) {
    (void)signo;
    (void)context;
    int saved = errno;
    if (info && info->si_code != SI_USER && info->si_code != SI_TKILL) {
        uint32_t notice = (uint32_t)info->si_int;
        if (notice & (DIAG_DCI_STATUS_OPEN | DIAG_DCI_STATUS_CLOSED)) {
            if (write(g_dci_notice_pipe[1], &notice, sizeof notice) != sizeof notice)
                atomic_store_explicit(&g_dci_notice_overflow, 1, memory_order_relaxed);
        } else {
            /* Data-arrival notifications share the registered signal with
             * the modem channel notices on older libdiag builds.  Keep a
             * counter here; callbacks still run in libdiag's worker thread. */
            atomic_fetch_add_explicit(&g_dci_signal_data_notifications, 1, memory_order_relaxed);
        }
    }
    errno = saved;
}

static void dci_start_notifications(void) {
    if (pipe2(g_dci_notice_pipe, O_NONBLOCK | O_CLOEXEC) != 0) {
        g_dci_notice_rc = -errno;
        return;
    }
    struct sigaction action = {.sa_sigaction = dci_channel_signal, .sa_flags = SA_SIGINFO};
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGCONT, &action, NULL) != 0) {
        g_dci_notice_rc = -errno;
        close(g_dci_notice_pipe[0]);
        close(g_dci_notice_pipe[1]);
        g_dci_notice_pipe[0] = g_dci_notice_pipe[1] = -1;
        return;
    }
    g_dci_notice_rc = 0;
}

/* Ask this DCI client for real-time delivery and record the modem-side state. */
static void dci_vote_for_realtime(int client, int enable, const char *phase) {
    /* This vote belongs to our DCI client on both transports. It does not
       switch the system logging mode or register the direct-device signal. */
    int vote_rc = p_vote_real_time ? p_vote_real_time(client, enable) : -2;
    int status = -1;
    int status_rc = p_get_real_time_status ? p_get_real_time_status(&status) : -2;
    atomic_store(&g_dci_realtime_vote_rc, vote_rc);
    atomic_store(&g_dci_realtime_status_rc, status_rc);
    atomic_store(&g_dci_realtime_status, status_rc == DCI_OK ? status : -1);
    elog("%s diag_dci_vote_real_time(client=%d, vote=%d) -> %d; status -> rc=%d value=%d",
         phase, client, enable, vote_rc, status_rc, status_rc == DCI_OK ? status : -1);
}

/* Some libdiag builds expose an opt-in DCI buffering control path. Probe for
 * the complete API at runtime and use it only on the socket-backed modem DCI
 * client. Never change peripheral buffering or global logging mode here. */
static int (*p_dci_drain)(int proc, int peripheral);
static int (*p_dci_watch)(int proc, void (*notify)(int));
static int g_buffer_target;
static atomic_int g_buffer_mode = ATOMIC_VAR_INIT(-1);
static atomic_uint g_buffer_notices;
static atomic_int g_buffer_watched;
static atomic_int g_drain_rejected;

static void dci_buffer_changed(int mode) {
    atomic_store(&g_buffer_mode, mode);
    atomic_fetch_add(&g_buffer_notices, 1);
}

static void dci_buffer_watch(void) {
    if (!g_buffer_target) return;
    atomic_store(&g_buffer_watched, 0);
    atomic_store(&g_drain_rejected, 0);
    atomic_store(&g_buffer_mode, -1);
    int proc = atomic_load(&g_proc);
    const char *skip = NULL;
    if (proc != 0 || atomic_load(&g_dci_use_dev_node) != 0) skip = "transport";
    else if (!p_dci_watch || !p_dci_drain) skip = "missing_api";
    else if (g_dci_support_rc != DCI_OK || !(g_dci_support_mask & DIAG_DCI_MODEM)) skip = "no_mpss";
    else if (g_dci_stream_rc != DCI_OK) skip = "stream";
    int rc = skip ? -2 : p_dci_watch(0, dci_buffer_changed);
    atomic_store(&g_buffer_watched, rc == DCI_OK);
    pthread_mutex_lock(&g_mu);
    struct jb j;
    jb_init(&j, "dci_buffer");
    jb_add(&j, ",\"phase\":\"watch\",\"rc\":%d,\"dci_proc\":%d,\"peripheral\":0", rc, proc);
    if (skip) jb_add(&j, ",\"skip\":\"%s\"", skip);
    jb_emit(&j);
    pthread_mutex_unlock(&g_mu);
}

/* Register the data-arrival signal used by direct /dev/diag transports.
 * Qualcomm's vendor library returns DCI_OK even when the registration is a
 * no-op, so keep the result in diagnostics and continue if the optional API
 * is absent. */
static void dci_register_signal_data(int client, const char *phase) {
    if (!diag_direct_compat(atomic_load(&g_dci_use_dev_node))) {
        dci_buffer_watch();
        return;
    }
    int rc = p_reg_signal_data ? p_reg_signal_data(client, SIGCONT) : -2;
    g_dci_signal_data_rc = rc;
    g_dci_signal_data_signal = p_reg_signal_data ? SIGCONT : -1;
    elog("%s diag_register_dci_signal_data(client=%d, signal=%d) -> %d",
         phase, client, p_reg_signal_data ? SIGCONT : -1, rc);
}

static void dci_deregister_signal_data(int client, const char *phase) {
    if (!diag_direct_compat(atomic_load(&g_dci_use_dev_node))) return;
    if (!p_dereg_signal_data || client < 0) return;
    int rc = p_dereg_signal_data(client);
    elog("%s diag_deregister_dci_signal_data(client=%d) -> %d", phase, client, rc);
}

static pthread_mutex_t g_health_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_health_cond = PTHREAD_COND_INITIALIZER;
static pthread_t g_health_thread;
static int g_health_started, g_health_exit;
static unsigned g_health_pending;
/* Only the optional health worker waits on this gate. Recovery uses trylock:
 * a stuck vendor query must not block masks, heartbeats or recording stop. */
static pthread_mutex_t g_dci_client_mu = PTHREAD_MUTEX_INITIALIZER;

static void dci_health_request(unsigned reason) {
    if (!g_health_started) return;
    pthread_mutex_lock(&g_health_mu);
    g_health_pending |= reason;
    pthread_cond_signal(&g_health_cond);
    pthread_mutex_unlock(&g_health_mu);
}

static void *dci_health_worker(void *unused) {
    (void)unused;
    int64_t previous_query = 0;
    pthread_mutex_lock(&g_health_mu);
    while (!g_health_exit) {
        while (!g_health_exit && !g_health_pending) pthread_cond_wait(&g_health_cond, &g_health_mu);
        if (g_health_exit) break;
        int64_t remaining = previous_query ? 5000 - (mono_ms() - previous_query) : 0;
        if (remaining > 0) {
            struct timespec until;
            clock_gettime(CLOCK_REALTIME, &until);
            until.tv_sec += remaining / 1000;
            until.tv_nsec += (remaining % 1000) * 1000000;
            if (until.tv_nsec >= 1000000000) { until.tv_sec++; until.tv_nsec -= 1000000000; }
            pthread_cond_timedwait(&g_health_cond, &g_health_mu, &until);
            continue;
        }
        unsigned reasons = g_health_pending;
        g_health_pending = 0;
        pthread_mutex_unlock(&g_health_mu);
        pthread_mutex_lock(&g_dci_client_mu);
        struct diag_dci_health sample = {0};
        int64_t started = mono_ms();
        previous_query = started;
        unsigned generation = atomic_load(&g_dci_channel_generation);
        atomic_store(&g_health_query_at, started);
        /* Peripheral zero is MPSS on the local processor, not the SIM number.
         * This optional vendor call can block; it owns no collector locks and
         * has its own worker so subscriptions, heartbeats and stop ACKs run. */
        int rc = g_client >= 0 ? p_health(g_client, &sample, 0) : -2;
        int realtime = -1, realtime_rc = -2, revoted = 0;
        if ((reasons & DCI_HEALTH_BEFORE_RECOVERY) && g_client >= 0 && p_get_real_time_status) {
            realtime_rc = p_get_real_time_status(&realtime);
            if (realtime_rc == DCI_OK && realtime == 0 && p_vote_real_time &&
                generation == atomic_load(&g_dci_channel_generation)) {
                dci_vote_for_realtime(g_client, 1, "quiet probe");
                revoted = 1;
            }
        }
        int64_t finished = mono_ms();
        atomic_store(&g_health_query_at, 0);
        pthread_mutex_lock(&g_mu);
        struct diag_dci_health delta = {0};
        int continuous = g_health.valid && generation == g_health.generation &&
            generation == atomic_load(&g_dci_channel_generation) &&
            diag_dci_health_delta(&g_health.counters, &sample, &delta);
        struct jb j;
        jb_init(&j, "dci_health");
        jb_add(&j, ",\"dci_proc\":%d", atomic_load(&g_proc));
        jb_add(&j, ",\"rc\":%d,\"reason_flags\":%u,\"peripheral\":0,\"reset_requested\":false"
                   ",\"duration_ms\":%lld,\"channel_generation\":%u",
               rc, reasons, (long long)(finished - started), generation);
        if (reasons & DCI_HEALTH_BEFORE_RECOVERY)
            jb_add(&j, ",\"realtime_query\":\"default\",\"realtime_probe_rc\":%d,\"realtime_before\":%d,\"realtime_revote_attempted\":%s",
                   realtime_rc, realtime_rc == DCI_OK ? realtime : -1, revoted ? "true" : "false");
        g_health.queries++;
        g_health.rc = rc;
        g_health.reason_flags = reasons;
        g_health.finished_at = finished;
        g_health.duration_ms = finished - started;
        g_health.quiet_probe_ok = rc == DCI_OK && continuous && !delta.log_dropped && !delta.event_dropped;
        if (rc == DCI_OK) {
            jb_add(&j, ",\"log_dropped\":%u,\"event_dropped\":%u,\"log_received\":%u,\"event_received\":%u",
                   sample.log_dropped, sample.event_dropped, sample.log_received, sample.event_received);
            jb_add(&j, ",\"delta_valid\":%s", continuous ? "true" : "false");
            if (continuous)
                jb_add(&j, ",\"log_drop_delta\":%u,\"event_drop_delta\":%u"
                           ",\"log_receive_delta\":%u,\"event_receive_delta\":%u",
                       delta.log_dropped, delta.event_dropped, delta.log_received, delta.event_received);
            g_health.counters = sample;
            g_health.generation = generation;
            g_health.sampled_at = finished;
            g_health.valid = 1;
        } else {
            g_health.failures++;
            /* Keep the last successful counters and their age for diagnosis. */
        }
        jb_emit(&j);
        pthread_mutex_unlock(&g_mu);
        pthread_mutex_unlock(&g_dci_client_mu);
        pthread_mutex_lock(&g_health_mu);
    }
    pthread_mutex_unlock(&g_health_mu);
    return NULL;
}

static void dci_health_start(void) {
    if (!p_health || g_client < 0 || g_health_started) return;
    int rc = pthread_create(&g_health_thread, NULL, dci_health_worker, NULL);
    if (rc) { elog("DCI health worker unavailable (%d)", rc); return; }
    g_health_started = 1;
    dci_health_request(DCI_HEALTH_START);
}

static void dci_health_stop(void) {
    if (!g_health_started) return;
    pthread_mutex_lock(&g_health_mu);
    g_health_exit = 1;
    pthread_cond_signal(&g_health_cond);
    pthread_mutex_unlock(&g_health_mu);
    /* The process-wide shutdown alarm bounds a vendor call that never returns.
     * Keep the client and library alive until the worker has stopped. */
    pthread_join(g_health_thread, NULL);
    g_health_started = 0;
}

static void record_subscriptions(const uint16_t *codes, int count, int result) {
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < count; i++) {
        struct neighbor_stat *s = neighbor_stat_for(codes[i]);
        if (s) { s->subscription_attempted = 1; s->subscription_rc = result; }
    }
    pthread_mutex_unlock(&g_mu);
}

static int dci_enable_logs(uint16_t *codes, int count, struct dci_mask_result *status) {
    int batch_rc = p_logcfg(g_client, 1, codes, count);
    int accepted = batch_rc == DCI_OK ? count : 0;
    record_subscriptions(codes, count, batch_rc);
    if (batch_rc != DCI_OK) {
        for (int i = 0; i < count && !g_stop; i++) {
            int rc = count == 1 ? batch_rc : p_logcfg(g_client, 1, &codes[i], 1);
            record_subscriptions(&codes[i], 1, rc);
            if (rc == DCI_OK) accepted++;
            else elog("code 0x%04X rejected (%d)", codes[i], rc);
        }
    }
    if (status) {
        pthread_mutex_lock(&g_mu);
        *status = (struct dci_mask_result){ count, batch_rc, accepted };
        pthread_mutex_unlock(&g_mu);
    }
    elog("diag_log_stream_config(ENABLE, %d codes) -> %d; accepted %d", count, batch_rc, accepted);
    return accepted;
}

static void dci_enable_events(void) {
    if (!p_eventcfg) {
        g_event_subscribe_rc = -2;
        return;
    }
    if (g_client < 0) return;
    int rc = p_eventcfg(g_client, 1, (int *)k_event_codes, N_EVENT_CODES);
    int accepted = rc == DCI_OK ? N_EVENT_CODES : 0;
    if (rc != DCI_OK) {
        for (int i = 0; i < N_EVENT_CODES; i++) {
            int event_id = k_event_codes[i];
            int item_rc = p_eventcfg(g_client, 1, &event_id, 1);
            if (item_rc == DCI_OK) accepted++;
            else elog("event 0x%04X rejected (%d)", (unsigned)event_id, item_rc);
        }
    }
    pthread_mutex_lock(&g_mu);
    g_event_subscribe_rc = rc;
    g_events_accepted = accepted;
    g_events_partial = accepted > 0 && accepted < N_EVENT_CODES;
    atomic_store_explicit(&g_events_enabled, accepted > 0, memory_order_relaxed);
    pthread_mutex_unlock(&g_mu);
    elog("diag_event_stream_config(ENABLE, %d events) -> %d; accepted %d", N_EVENT_CODES, rc, accepted);
}

/*
 * A crashed DCI client can leave diag-router's mask state behind even though
 * a fresh libdiag client still registers successfully. The router's two
 * lifecycle messages clear that stale state without restarting the device.
 */
static int diag_router_lifecycle_reset(void) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -errno;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    int rc = connect(fd, (struct sockaddr *)&addr, sizeof(addr));
    if (rc != 0 && errno == EINPROGRESS) {
        struct pollfd pfd = { .fd = fd, .events = POLLOUT };
        rc = poll(&pfd, 1, 500);
        if (rc > 0) {
            int error = 0;
            socklen_t error_len = sizeof(error);
            int get_rc = getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &error_len);
            if (get_rc == 0 && error == 0) {
                rc = 0;
            } else {
                if (get_rc == 0) errno = error;
                rc = -1;
            }
        } else {
            if (rc == 0) errno = ETIMEDOUT;
            rc = -1;
        }
    }
    if (rc != 0) {
        int saved = errno;
        close(fd);
        return -saved;
    }

    int flags = fcntl(fd, F_GETFL, 0);
    if (flags >= 0) fcntl(fd, F_SETFL, flags & ~O_NONBLOCK);
    static const uint8_t clear_masks[] = { 0x28, 0x00, 0x00, 0x00 };
    static const uint8_t lifecycle[] = { 0x33, 0x00, 0x00, 0x00 };
    ssize_t cleared = write(fd, clear_masks, sizeof(clear_masks));
    ssize_t marked = write(fd, lifecycle, sizeof(lifecycle));
    int saved = errno;
    close(fd);
    if (cleared != (ssize_t)sizeof(clear_masks) || marked != (ssize_t)sizeof(lifecycle)) {
        return -(saved ? saved : EIO);
    }
    return 0;
}

static int dci_register_attempt(int *cid, int proc, const char *phase, int fallback) {
    int sigtype = SIGCONT;
    uint16_t list = 0xffff;
    *cid = -1;
    int rc = p_reg(cid, &list, proc, &sigtype);
    pthread_mutex_lock(&g_mu);
    struct jb j;
    jb_init(&j, "dci_registration");
    jb_add(&j, ",\"phase\":\"%s\",\"fallback\":%s,\"dci_proc\":%d,\"dci_proc_name\":\"%s\""
               ",\"dci_use_dev_node\":%d,\"rc\":%d,\"client_id\":%d,\"success\":%s",
           phase, fallback ? "true" : "false", proc, diag_proc_name(proc),
           atomic_load(&g_dci_use_dev_node), rc, *cid, rc == DCI_OK && *cid >= 0 ? "true" : "false");
    jb_emit(&j);
    pthread_mutex_unlock(&g_mu);
    return rc;
}

static int dci_start(void) {
    struct stat diag_stat;
    errno = 0;
    int stat_rc = stat("/dev/diag", &diag_stat);
    int stat_errno = stat_rc == 0 ? 0 : errno;
    int access_errno = 0;
    int access_rc = -1;
    if (stat_rc == 0) {
        errno = 0;
        access_rc = access("/dev/diag", R_OK | W_OK);
        access_errno = access_rc == 0 ? 0 : errno;
    }
    atomic_store(&g_diag_device_present, stat_rc == 0 ? 1 : 0);
    atomic_store(&g_diag_device_access_rc, access_rc);
    atomic_store(&g_diag_device_access_errno, stat_rc == 0 ? access_errno : stat_errno);
    atomic_store(&g_diag_device_mode, stat_rc == 0 ? (int)(diag_stat.st_mode & 07777) : -1);
    atomic_store(&g_diag_device_uid, stat_rc == 0 ? (int)diag_stat.st_uid : -1);
    atomic_store(&g_diag_device_gid, stat_rc == 0 ? (int)diag_stat.st_gid : -1);
    atomic_store(&g_collector_uid, (int)getuid());
    atomic_store(&g_collector_euid, (int)geteuid());
    atomic_store(&g_collector_gid, (int)getgid());
    atomic_store(&g_collector_egid, (int)getegid());
    elog("collector identity uid=%d euid=%d gid=%d egid=%d; /dev/diag present=%d access=%d errno=%d mode=%04o uid=%d gid=%d",
         (int)getuid(), (int)geteuid(), (int)getgid(), (int)getegid(), stat_rc == 0,
         access_rc, access_rc == 0 ? stat_errno : access_errno,
         stat_rc == 0 ? (unsigned)(diag_stat.st_mode & 07777) : 0,
         stat_rc == 0 ? (int)diag_stat.st_uid : -1, stat_rc == 0 ? (int)diag_stat.st_gid : -1);
    dci_start_notifications();
    const char *paths[] = { "/vendor/lib64/libdiag.so", "libdiag.so", "/system/vendor/lib64/libdiag.so", NULL };
    g_diag_lifecycle_rc = diag_router_lifecycle_reset();
    elog("diag-router lifecycle reset -> %d", g_diag_lifecycle_rc);
    for (int i = 0; paths[i] && !g_lib; i++) {
        g_lib = dlopen(paths[i], RTLD_NOW | RTLD_GLOBAL);
        if (g_lib) elog("dlopen %s ok", paths[i]);
        else elog("dlopen %s: %s", paths[i], dlerror());
    }
    if (!g_lib) return 2;
    p_init = (fn_init)dlsym(g_lib, "Diag_LSM_Init");
    p_deinit = (fn_deinit)dlsym(g_lib, "Diag_LSM_DeInit");
    p_reg = (fn_reg_client)dlsym(g_lib, "diag_register_dci_client");
    p_rel = (fn_rel_client)dlsym(g_lib, "diag_release_dci_client");
    p_stream = (fn_reg_stream)dlsym(g_lib, "diag_register_dci_stream");
    p_stream_proc = (fn_reg_stream_proc)dlsym(g_lib, "diag_register_dci_stream_proc");
    p_logcfg = (fn_log_cfg)dlsym(g_lib, "diag_log_stream_config");
    p_eventcfg = (fn_event_cfg)dlsym(g_lib, "diag_event_stream_config");
    p_support = (fn_support)dlsym(g_lib, "diag_get_dci_support_list_proc");
    p_setver = (fn_set_version)dlsym(g_lib, "diag_dci_set_version");
    p_health = (fn_health)dlsym(g_lib, "diag_get_health_stats_proc");
    p_vote_real_time = (fn_vote_real_time)dlsym(g_lib, "diag_dci_vote_real_time");
    p_get_real_time_status = (fn_get_real_time_status)dlsym(g_lib, "diag_dci_get_real_time_status");
    p_reg_legacy_callback = (fn_reg_legacy_callback)dlsym(g_lib, "diag_register_callback");
    p_switch_logging = (fn_switch_logging)dlsym(g_lib, "diag_switch_logging");
    p_reg_signal_data = (fn_reg_signal_data)dlsym(g_lib, "diag_register_dci_signal_data");
    p_dereg_signal_data = (fn_dereg_signal_data)dlsym(g_lib, "diag_deregister_dci_signal_data");
    p_use_dev_node = (int *)dlsym(g_lib, "diag_use_dev_node");
#ifdef __ANDROID__
    p_dci_drain = (int (*)(int, int))dlsym(g_lib, "diag_dci_drain_buffer");
    p_dci_watch = (int (*)(int, void (*)(int)))dlsym(g_lib, "diag_dci_register_for_buffering_mode_status");
    g_buffer_target = p_dci_drain != NULL && p_dci_watch != NULL;
    elog("diag_dci_buffer_capability(drain=%d, watch=%d, enabled=%d)",
         p_dci_drain != NULL, p_dci_watch != NULL, g_buffer_target);
#endif
    g_health.available = p_health != NULL;
    if (!p_init || !p_deinit || !p_reg || !p_rel || !p_logcfg || (!p_stream && !p_stream_proc)) { elog("required libdiag symbols missing"); return 3; }
    errno = 0;
    g_dci_init_rc = p_init(NULL);
    if (!g_dci_init_rc) {
        g_dci_init_errno = errno;
        elog("Diag_LSM_Init failed errno=%d %s", g_dci_init_errno, strerror(g_dci_init_errno));
        return 4;
    }
    g_inited = 1;
    int use_dev_node = p_use_dev_node ? *p_use_dev_node : -1;
    atomic_store(&g_dci_use_dev_node, use_dev_node);
    /* Socket DCI already owns delivery. Never change its global logging mode. */
    if (diag_direct_compat(use_dev_node)) legacy_enable("startup");
    elog("Diag_LSM_Init ok; transport=%s", use_dev_node == 1 ? "/dev/diag" :
         use_dev_node == 0 ? "abstract socket" : "unknown");
    int cid;
    int proc = diag_preferred_proc(use_dev_node);
    atomic_store(&g_proc, proc);
    int r = g_dci_client_rc = dci_register_attempt(&cid, proc, "startup", 0);
    elog("diag_register_dci_client(proc=%d/%s) -> %d client=%d", proc, diag_proc_name(proc), r, cid);
    /* Some vendors only accept one processor. */
    if (r != DCI_OK) {
        int fallback = proc == 1 ? 0 : 1;
        int fallback_rc = dci_register_attempt(&cid, fallback, "startup", 1);
        elog("diag_register_dci_client fallback(proc=%d/%s) -> %d client=%d",
             fallback, diag_proc_name(fallback), fallback_rc, cid);
        if (fallback_rc == DCI_OK) {
            proc = fallback;
            r = fallback_rc;
            atomic_store(&g_proc, proc);
            g_dci_client_rc = r;
        }
    }
    if (r != DCI_OK || cid < 0) return 5;
    g_client = cid;
    g_dci_client_id = cid;
    dci_vote_for_realtime(cid, 1, "startup");
    /* The extended header names each log's subscription (dual SIM). Older
       routers/libdiag refuse it; the collector then stays single-stream. */
    if (p_setver) {
        int sv = g_dci_setver_rc = p_setver(cid, 1);
        g_sim_tags = sv == DCI_OK;
        elog("diag_dci_set_version(1) -> %d%s", sv, g_sim_tags ? " (per-SIM tags)" : "");
    } else {
        elog("diag_dci_set_version missing; single-stream SIM 1");
    }
    if (p_support) {
        uint16_t support = 0;
        int rc = g_dci_support_rc = p_support(proc, &support);
        if (rc == DCI_OK) {
            g_dci_support_mask = support;
            elog("dci support list -> %d mask=0x%04x", rc, support);
        }
        else elog("dci support list unavailable -> %d", rc);
    }
    g_dci_stream_per_client = p_stream_proc != NULL;
    r = g_dci_stream_rc = p_stream_proc ? p_stream_proc(cid, on_log, on_event) : p_stream(on_log, on_event);
    elog("register dci stream -> %d", r);
    if (r != DCI_OK) return 6;
    dci_register_signal_data(cid, "startup");
    g_enabled_count = N_LIVE_BASE;
    if (!dci_enable_logs(g_codes, N_LIVE_BASE, &g_base_mask)) return 6;
    return 0;
}

static void dci_enable_optional_live(void) {
    g_neighbor_probes_enabled = 1;
    dci_enable_logs(k_neighbor_probe_codes, N_NEIGHBOR_PROBES, NULL);
    if (g_stop) return;
    int ca_rc = p_logcfg(g_client, 1, &g_nr_ca_state_code, 1);
    pthread_mutex_lock(&g_mu);
    g_nr_ca_subscribe_rc = ca_rc;
    g_nr_ca_subscribe_attempted = 1;
    pthread_mutex_unlock(&g_mu);
    elog("optional live B9A7 subscription -> %d", ca_rc);
}

enum live_mask_action {
    LIVE_MASK_NONE = 0,
    LIVE_MASK_ADD_DETAILS = 1,
    LIVE_MASK_ADD_OPTIONAL = 2,
    LIVE_MASK_RECOVER = 4,
    LIVE_MASK_REOPEN = 8,
    LIVE_MASK_ADD_NR_BOOTSTRAP = 16,
};

static unsigned live_mask_actions(int64_t elapsed_ms, unsigned long packets, unsigned requested, int use_dev_node) {
    unsigned ready = packets ? LIVE_MASK_ADD_DETAILS | LIVE_MASK_ADD_OPTIONAL : LIVE_MASK_NONE;
    if (!packets && (use_dev_node == 0 || elapsed_ms >= NR_BOOTSTRAP_DELAY_MS)) ready |= LIVE_MASK_ADD_NR_BOOTSTRAP;
    return ready & ~requested;
}

static void dci_enable_nr_bootstrap(void) {
    int accepted = 0, last_rc = -1;
    for (int i = 0; i < N_NR_BOOTSTRAP && !g_stop; i++) {
        last_rc = p_logcfg(g_client, 1, &k_nr_bootstrap_codes[i], 1);
        if (last_rc == DCI_OK) accepted++;
        record_subscriptions(&k_nr_bootstrap_codes[i], 1, last_rc);
        elog("NR bootstrap code 0x%04X -> %d", k_nr_bootstrap_codes[i], last_rc);
    }
    pthread_mutex_lock(&g_mu);
    g_nr_bootstrap_mask = (struct dci_mask_result){ N_NR_BOOTSTRAP, last_rc, accepted };
    pthread_mutex_unlock(&g_mu);
}

static void dci_enable_live_details(void) {
    g_enabled_count = N_DEFAULT;
    dci_enable_logs(g_codes + N_LIVE_BASE, N_DEFAULT - N_LIVE_BASE, &g_details_mask);
    if (!g_stop) dci_enable_events();
}

/* Called only by the mask worker. Reopen restores this client's masks; it
 * never restarts the shared router just because MPSS is coming back online. */
static void dci_resubscribe_open(void) {
    unsigned generation = atomic_load(&g_dci_channel_generation);
    if (g_stop || atomic_load(&g_dci_channel) != DIAG_CHANNEL_OPEN) return;
    uint16_t support = 0;
    int proc = atomic_load(&g_proc);
    int support_rc = p_support ? p_support(proc, &support) : -2;
    int stream_rc = -2, accepted = 0;
    if (!g_stop && generation == atomic_load(&g_dci_channel_generation)) {
        stream_rc = p_stream_proc ? p_stream_proc(g_client, on_log, on_event) : p_stream(on_log, on_event);
        if (stream_rc == DCI_OK && !g_stop && generation == atomic_load(&g_dci_channel_generation))
            accepted = dci_enable_logs(g_codes, N_LIVE_BASE, &g_base_mask);
    }
    unsigned wanted = atomic_load(&g_live_requested);
    if (!g_stop && generation == atomic_load(&g_dci_channel_generation) && accepted) {
        if (wanted & LIVE_MASK_ADD_DETAILS) dci_enable_live_details();
        if (!g_stop && generation == atomic_load(&g_dci_channel_generation) &&
            (wanted & LIVE_MASK_ADD_OPTIONAL)) dci_enable_optional_live();
        if (!g_stop && generation == atomic_load(&g_dci_channel_generation) &&
            (wanted & LIVE_MASK_ADD_NR_BOOTSTRAP) && !(wanted & LIVE_MASK_ADD_DETAILS))
            dci_enable_nr_bootstrap();
    }
    pthread_mutex_lock(&g_mu);
    g_dci_support_rc = support_rc;
    if (support_rc == DCI_OK) g_dci_support_mask = support;
    if (stream_rc != -2) g_dci_stream_rc = stream_rc;
    struct jb j;
    jb_init(&j, "dci_channel");
    jb_add(&j, ",\"action\":\"resubscribe\",\"generation\":%u,\"support_rc\":%d,\"support_mask\":%u"
               ",\"stream_rc\":%d,\"base_accepted\":%d,\"superseded\":%s",
           generation, support_rc, support, stream_rc, accepted,
           generation != atomic_load(&g_dci_channel_generation) ? "true" : "false");
    jb_emit(&j);
    pthread_mutex_unlock(&g_mu);
}

/* Drop and re-register this process's DCI client in place instead of
 * restarting the whole collector. Mask worker only; the caller re-enables the
 * masks on the new client.
 *
 * Recovery never restarts diag-router (`setprop ctl.restart`) on its own
 * any more (#113): that restart is now a manual button in Settings, so a
 * collector that stops receiving packets (for example while QXDM owns DIAG
 * over USB) cannot take the modem's DIAG service down by itself. */
static int dci_reregister_client(void) {
    if (!p_reg || !p_rel || (!p_stream && !p_stream_proc)) return -2;
    int locked = pthread_mutex_trylock(&g_dci_client_mu);
    if (locked) return -locked;
    int rc = -ECANCELED;
    if (g_stop) goto done;
    if (g_client >= 0) {
        int id = g_client;
        dci_vote_for_realtime(id, 0, "recovery release");
        dci_deregister_signal_data(id, "recovery release");
        int released = p_rel(&id);
        elog("recovery: diag_release_dci_client -> %d", released);
        if (released != DCI_OK) {
            dci_vote_for_realtime(g_client, 1, "recovery release rollback");
            dci_register_signal_data(g_client, "recovery release rollback");
            rc = released;
            goto done;
        }
        g_client = -1;
    }
    pthread_mutex_lock(&g_mu);
    g_dci_client_id = -1;
    g_dci_client_generation++;
    g_health.valid = 0;
    g_sim_tags = 0;
    g_dci_setver_rc = g_dci_stream_rc = -2;
    pthread_mutex_unlock(&g_mu);
    int cid;
    /* Router idle periods do not imply that the processor changed. */
    int current_proc = atomic_load(&g_proc);
    int target_proc = diag_rebuild_proc(atomic_load(&g_dci_use_dev_node), current_proc);
    rc = dci_register_attempt(&cid, target_proc, "recovery", 0);
    elog("recovery: diag_register_dci_client(proc=%d/%s) -> %d client=%d",
         target_proc, diag_proc_name(target_proc), rc, cid);
    if (rc != DCI_OK) {
        target_proc = 1 - target_proc;
        rc = dci_register_attempt(&cid, target_proc, "recovery", 1);
        elog("recovery: diag_register_dci_client fallback(proc=%d/%s) -> %d client=%d",
             target_proc, diag_proc_name(target_proc), rc, cid);
    }
    pthread_mutex_lock(&g_mu);
    g_dci_client_rc = rc;
    pthread_mutex_unlock(&g_mu);
    if (rc != DCI_OK) goto done;
    if (cid < 0) { rc = -EINVAL; goto done; }
    atomic_store(&g_proc, target_proc);
    g_client = cid;
    dci_vote_for_realtime(cid, 1, "recovery register");
    pthread_mutex_lock(&g_mu);
    g_dci_client_id = cid;
    pthread_mutex_unlock(&g_mu);
    int setver = -2;
    if (p_setver) {
        setver = p_setver(cid, 1);
    }
    pthread_mutex_lock(&g_mu);
    g_dci_setver_rc = setver;
    g_sim_tags = setver == DCI_OK;
    pthread_mutex_unlock(&g_mu);
    rc = p_stream_proc ? p_stream_proc(cid, on_log, on_event) : p_stream(on_log, on_event);
    pthread_mutex_lock(&g_mu);
    g_dci_stream_rc = rc;
    pthread_mutex_unlock(&g_mu);
    elog("recovery: register dci stream -> %d", rc);
    if (rc == DCI_OK) dci_register_signal_data(cid, "recovery");
done:
    pthread_mutex_unlock(&g_dci_client_mu);
    return rc;
}

static void dci_resubscribe_base(int attempt) {
    dci_health_request(DCI_HEALTH_BEFORE_RECOVERY);
    unsigned long callbacks = diag_activity();
    if (callbacks) g_dci_reregister_pending = 0;
    int reregistered = 0;
    if (diag_client_rebuild_allowed(attempt, callbacks, atomic_load(&g_dci_channel)))
        g_dci_reregister_pending = 1;
    if (g_dci_reregister_pending && !callbacks && !g_stop &&
        atomic_load(&g_dci_channel) != DIAG_CHANNEL_CLOSED) {
        int reregister_rc = dci_reregister_client();
        pthread_mutex_lock(&g_mu);
        g_dci_reregister_rc = reregister_rc;
        pthread_mutex_unlock(&g_mu);
        elog("recovery: re-register DCI client -> %d", reregister_rc);
        if (reregister_rc != -EBUSY) g_dci_reregister_pending = 0;
        if (reregister_rc != DCI_OK && reregister_rc != -EBUSY) {
            /* No usable client: let the app start a fresh collector. */
            pthread_mutex_lock(&g_mu);
            emit_status_locked("restarting", 7);
            pthread_mutex_unlock(&g_mu);
            g_stop = 1;
            return;
        }
        reregistered = reregister_rc == DCI_OK;
    }
    int stream_rc = -2;
    int rebind = callbacks && attempt == 2 && !g_stop && g_client >= 0 &&
        atomic_load(&g_dci_callbacks) && atomic_load(&g_dci_channel) != DIAG_CHANNEL_CLOSED &&
        diag_activity() == atomic_load(&g_diag_recovery_callbacks);
    if (rebind) {
        dci_vote_for_realtime(g_client, 1, "quiet stream");
        stream_rc = p_stream_proc ? p_stream_proc(g_client, on_log, on_event) : p_stream(on_log, on_event);
    }
    struct dci_mask_result result = {0};
    int accepted = dci_enable_logs(g_codes, N_LIVE_BASE, &result);
    unsigned wanted = atomic_load(&g_live_requested);
    if (!g_stop && atomic_load(&g_dci_channel) != DIAG_CHANNEL_CLOSED) {
        if (wanted & LIVE_MASK_ADD_DETAILS) dci_enable_live_details();
        if (!g_stop && (wanted & LIVE_MASK_ADD_OPTIONAL)) dci_enable_optional_live();
        if (!g_stop && (wanted & LIVE_MASK_ADD_NR_BOOTSTRAP) && !(wanted & LIVE_MASK_ADD_DETAILS))
            dci_enable_nr_bootstrap();
    }
    int64_t now = mono_ms();
    int64_t silent_ms = atomic_load_explicit(&g_diag_recovery_silent_ms, memory_order_relaxed);
    atomic_store_explicit(&g_diag_recovery_last_rc, result.batch_rc, memory_order_relaxed);
    atomic_store_explicit(&g_diag_recovery_last_ms, now, memory_order_relaxed);

    pthread_mutex_lock(&g_mu);
    struct jb j;
    jb_init(&j, "diag_recovery");
    jb_add(&j, ",\"reason\":\"no_diag_output\",\"attempt\":%d,\"silent_ms\":%lld,\"callbacks\":%lu"
               ",\"channel\":\"%s\""
               ",\"requested\":%d,\"batch_rc\":%d,\"accepted\":%d,\"result\":\"%s\""
               ",\"action\":\"%s\",\"stream_rc\":%d,\"restored_scopes\":%u,\"details_accepted\":%d,\"nr_bootstrap_accepted\":%d"
               ",\"event_subscribe_rc\":%d,\"event_accepted\":%d",
           attempt, (long long)silent_ms, callbacks, dci_channel_name(atomic_load(&g_dci_channel)),
           result.count, result.batch_rc, accepted,
           accepted == result.count ? "ok" : accepted ? "partial" : "failed",
           reregistered ? "reregister" : g_dci_reregister_pending ? "reregister_deferred" :
               rebind ? "rebind_stream" : "resubscribe", stream_rc,
           wanted, g_details_mask.accepted, g_nr_bootstrap_mask.accepted,
           g_event_subscribe_rc, g_events_accepted);
    jb_emit(&j);
    pthread_mutex_unlock(&g_mu);
    dci_health_request(DCI_HEALTH_AFTER_RECOVERY);
}

static void dci_stop(void) {
    if (atomic_load_explicit(&g_events_enabled, memory_order_relaxed) && p_eventcfg && g_client >= 0) {
        int disabled = 0;
        for (int i = 0; i < N_EVENT_CODES; i++) {
            int event_id = k_event_codes[i];
            if (p_eventcfg(g_client, 0, &event_id, 1) == DCI_OK) disabled++;
        }
        elog("diag_event_stream_config(DISABLE) -> %d/%d", disabled, N_EVENT_CODES);
        atomic_store_explicit(&g_events_enabled, 0, memory_order_relaxed);
    }
    if (g_nr_ca_subscribe_attempted && g_nr_ca_subscribe_rc == DCI_OK && p_logcfg && g_client >= 0)
        p_logcfg(g_client, 0, &g_nr_ca_state_code, 1);
    if (g_neighbor_probes_enabled && p_logcfg && g_client >= 0)
        p_logcfg(g_client, 0, k_neighbor_probe_codes, N_NEIGHBOR_PROBES);
    if (g_nr_bootstrap_mask.count && p_logcfg && g_client >= 0)
        p_logcfg(g_client, 0, k_nr_bootstrap_codes, N_NR_BOOTSTRAP);
    if (g_enabled_count && p_logcfg && g_client >= 0) {
        int r = p_logcfg(g_client, 0, g_codes, g_enabled_count);
        elog("diag_log_stream_config(DISABLE) -> %d", r);
        g_enabled_count = 0;
    }
    if (g_client >= 0 && p_rel) {
        int id = g_client;
        dci_vote_for_realtime(id, 0, "shutdown");
        dci_deregister_signal_data(id, "shutdown");
        int r = p_rel(&id);
        elog("diag_release_dci_client -> %d", r);
        g_client = -1;
    }
    if (g_inited && p_deinit) { boolean ok = p_deinit(); elog("Diag_LSM_DeInit -> %d", (int)ok); g_inited = 0; }
}

/* A stalled optional vendor subscription must not block file writes or stop ACKs. */
static pthread_mutex_t g_qmdl_mask_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_qmdl_mask_cond = PTHREAD_COND_INITIALIZER;
static pthread_t g_qmdl_mask_thread;
static int g_qmdl_mask_started, g_qmdl_mask_wanted, g_qmdl_mask_exit, g_live_mask_queued;
static unsigned g_pending_live_mask;

/* Control thread schedules, mask worker sends. A ticket is valid only for
 * the gap that created it. No writes to the modem on the callback thread. */
struct dci_drain_ticket {
    unsigned long callbacks;
    unsigned generation;
    long long last_log;
};
static struct dci_drain_ticket g_pending_drain; /* g_qmdl_mask_mu */
static long long g_drain_sent_at; /* g_mu */
static struct dci_drain_ticket g_sent_drain;

static int dci_drain_due(struct dci_drain_ticket ticket, long long now) {
    return ticket.callbacks && ticket.last_log > 0 && now - ticket.last_log >= 2000 &&
        now - ticket.last_log < DIAG_RECOVERY_FIRST_MS && !g_stop &&
        !atomic_load(&g_drain_rejected) &&
        atomic_load(&g_buffer_watched) && atomic_load(&g_dci_use_dev_node) == 0 &&
        atomic_load(&g_proc) == 0 && atomic_load(&g_dci_channel) != DIAG_CHANNEL_CLOSED &&
        atomic_load(&g_dci_channel_generation) == ticket.generation &&
        !atomic_load(&g_diag_recovery_attempts) && !atomic_load(&g_log_inflight) &&
        !atomic_load(&g_health_query_at) &&
        atomic_load(&g_dci_callbacks) == ticket.callbacks && atomic_load(&g_log_start_ms) == ticket.last_log;
}

static void dci_send_drain(struct dci_drain_ticket ticket) {
    if (!p_dci_drain || g_client < 0 || g_dci_support_rc != DCI_OK ||
        !(g_dci_support_mask & DIAG_DCI_MODEM) || g_dci_stream_rc != DCI_OK) return;
    long long sent = mono_ms();
    if (!dci_drain_due(ticket, sent)) return;
    /* MSM, MPSS. DCI_OK only confirms the socket submission. */
    int rc = p_dci_drain(0, 0);
    long long finished = mono_ms();
    pthread_mutex_lock(&g_mu);
    struct jb j;
    jb_init(&j, "dci_buffer");
    jb_add(&j, ",\"phase\":\"request\",\"rc\":%d,\"request_mono_ms\":%lld,\"silent_ms\":%lld"
               ",\"callback_before\":%lu,\"duration_ms\":%lld,\"channel_generation\":%u,\"buffer_mode\":%d",
           rc, sent, sent - ticket.last_log, ticket.callbacks, finished - sent, ticket.generation,
           atomic_load(&g_buffer_mode));
    jb_emit(&j);
    if (rc == DCI_OK) {
        g_drain_sent_at = sent;
        g_sent_drain = ticket;
    } else {
        /* A vendor rejection disables this optional path for this registration. */
        atomic_store(&g_drain_rejected, 1);
    }
    pthread_mutex_unlock(&g_mu);
}

static void dci_buffer_observe_locked(long long now) {
    static unsigned previous_notices;
    unsigned notices = atomic_load(&g_buffer_notices);
    if (notices != previous_notices) {
        previous_notices = notices;
        struct jb j;
        jb_init(&j, "dci_buffer");
        jb_add(&j, ",\"phase\":\"mode\",\"notices\":%u,\"buffer_mode\":%d",
               notices, atomic_load(&g_buffer_mode));
        jb_emit(&j);
    }
    if (!g_drain_sent_at) return;
    long long resume = atomic_load(&g_log_resume_ms);
    int changed = g_sent_drain.generation != atomic_load(&g_dci_channel_generation) ||
        atomic_load(&g_diag_recovery_attempts) || atomic_load(&g_dci_channel) == DIAG_CHANNEL_CLOSED;
    int resumed = resume >= g_drain_sent_at && resume - g_drain_sent_at <= 5000 &&
        atomic_load(&g_dci_callbacks) != g_sent_drain.callbacks;
    if (!changed && !resumed && now - g_drain_sent_at < 5000) return;
    struct jb j;
    jb_init(&j, "dci_buffer");
    jb_add(&j, ",\"phase\":\"%s\",\"request_mono_ms\":%lld,\"callback_before\":%lu,\"callbacks_observed\":%lu",
           changed ? "superseded" : resumed ? "resumed" : "timeout",
           g_drain_sent_at, g_sent_drain.callbacks, atomic_load(&g_dci_callbacks));
    if (!changed && resumed)
        jb_add(&j, ",\"resume_mono_ms\":%lld,\"resume_after_ms\":%lld", resume, resume - g_drain_sent_at);
    jb_emit(&j);
    g_drain_sent_at = 0;
}

static void *qmdl_mask_worker(void *unused) {
    (void)unused;
    int enabled = 0;
    unsigned applied_generation = 0;
    pthread_mutex_lock(&g_qmdl_mask_mu);
    while (!g_qmdl_mask_exit) {
        while (!g_qmdl_mask_exit && enabled == g_qmdl_mask_wanted && !g_pending_drain.callbacks &&
               g_pending_live_mask == LIVE_MASK_NONE &&
               (!enabled || applied_generation == atomic_load(&g_qmdl_mask_generation)))
            pthread_cond_wait(&g_qmdl_mask_cond, &g_qmdl_mask_mu);
        if (g_qmdl_mask_exit) break;
        if (enabled == g_qmdl_mask_wanted &&
            (!enabled || applied_generation == atomic_load(&g_qmdl_mask_generation))) {
            unsigned actions = g_pending_live_mask;
            struct dci_drain_ticket drain = g_pending_drain;
            g_pending_drain.callbacks = 0;
            g_pending_live_mask = LIVE_MASK_NONE;
            g_live_mask_queued = 0;
            pthread_mutex_unlock(&g_qmdl_mask_mu);
            /* A concurrent subscription change or recovery supersedes a drain. */
            if (actions == LIVE_MASK_NONE && drain.callbacks) dci_send_drain(drain);
            if ((actions & LIVE_MASK_REOPEN) && !g_stop) {
                dci_resubscribe_open();
                pthread_mutex_lock(&g_qmdl_mask_mu);
                int recording = g_qmdl_mask_wanted;
                pthread_mutex_unlock(&g_qmdl_mask_mu);
                if (recording && !g_stop && atomic_load(&g_dci_channel) == DIAG_CHANNEL_OPEN) {
                    atomic_store(&g_qmdl_mask_done, 0);
                    atomic_store(&g_qmdl_mask_accepted, 0);
                    atomic_store(&g_qmdl_mask_rejected, 0);
                    atomic_fetch_add(&g_qmdl_mask_generation, 1);
                }
            } else if (atomic_load(&g_dci_channel) != DIAG_CHANNEL_CLOSED) {
                if ((actions & LIVE_MASK_ADD_NR_BOOTSTRAP) && !g_stop) dci_enable_nr_bootstrap();
                if ((actions & LIVE_MASK_ADD_DETAILS) && !g_stop) dci_enable_live_details();
                if ((actions & LIVE_MASK_ADD_OPTIONAL) && !g_stop) dci_enable_optional_live();
            }
            if ((actions & LIVE_MASK_RECOVER) && !(actions & LIVE_MASK_REOPEN) && !g_stop &&
                diag_activity() == atomic_load(&g_diag_recovery_callbacks) &&
                diag_channel_recovery_allowed(atomic_load(&g_dci_channel),
                    atomic_load(&g_dci_closed_at), mono_ms()))
                dci_resubscribe_base(atomic_fetch_add_explicit(
                    &g_diag_recovery_attempts, 1, memory_order_relaxed) + 1);
            pthread_mutex_lock(&g_qmdl_mask_mu);
            continue;
        }
        enabled = g_qmdl_mask_wanted;
        unsigned mask_generation = atomic_load(&g_qmdl_mask_generation);
        applied_generation = mask_generation;
        pthread_mutex_unlock(&g_qmdl_mask_mu);
        int result = atomic_load(&g_dci_channel) == DIAG_CHANNEL_CLOSED
            ? -1 : p_logcfg(g_client, enabled, k_qmdl_codes, N_QMDL_CODES);
        int accepted = enabled && result == DCI_OK ? N_QMDL_CODES : 0;
        int rejected = enabled && atomic_load(&g_dci_channel) == DIAG_CHANNEL_CLOSED ? N_QMDL_CODES : 0;
        if (enabled && result != DCI_OK && !rejected) {
            for (int i = 0; i < N_QMDL_CODES; i++) {
                pthread_mutex_lock(&g_qmdl_mask_mu);
                int wanted = g_qmdl_mask_wanted && !g_qmdl_mask_exit &&
                    mask_generation == atomic_load(&g_qmdl_mask_generation);
                pthread_mutex_unlock(&g_qmdl_mask_mu);
                if (!wanted) break;
                int rc = p_logcfg(g_client, 1, &k_qmdl_codes[i], 1);
                if (rc == DCI_OK) accepted++; else rejected++;
                if (rc != DCI_OK) elog("QMDL code 0x%04X rejected (%d)", k_qmdl_codes[i], rc);
            }
        }
        if (enabled && mask_generation == atomic_load(&g_qmdl_mask_generation)) {
            atomic_store(&g_qmdl_mask_accepted, accepted);
            atomic_store(&g_qmdl_mask_rejected, rejected);
            atomic_store(&g_qmdl_mask_done, 1);
        }
        pthread_mutex_lock(&g_qmdl_mask_mu);
    }
    pthread_mutex_unlock(&g_qmdl_mask_mu);
    return NULL;
}

static int request_mask_work(int qmdl_enabled, unsigned live_actions) {
    if (!g_qmdl_mask_started) {
        int rc = pthread_create(&g_qmdl_mask_thread, NULL, qmdl_mask_worker, NULL);
        if (rc != 0) {
            elog("QMDL optional mask worker unavailable (%d)", rc);
            return 0;
        }
        g_qmdl_mask_started = 1;
    }
    pthread_mutex_lock(&g_qmdl_mask_mu);
    if (live_actions != LIVE_MASK_NONE) {
        if (g_live_mask_queued) {
            pthread_mutex_unlock(&g_qmdl_mask_mu);
            return 0;
        }
        g_pending_live_mask |= live_actions;
        g_live_mask_queued = 1;
    }
    else g_qmdl_mask_wanted = qmdl_enabled;
    pthread_cond_signal(&g_qmdl_mask_cond);
    pthread_mutex_unlock(&g_qmdl_mask_mu);
    return 1;
}

static void qmdl_request_mask(int enabled) {
    request_mask_work(enabled, LIVE_MASK_NONE);
}

static void dci_schedule_drain(long long now) {
    static unsigned long handled;
    static long long scheduled;
    static unsigned generation;
    if (!g_qmdl_mask_started || !atomic_load(&g_buffer_watched)) return;
    struct dci_drain_ticket ticket = {
        atomic_load(&g_dci_callbacks), atomic_load(&g_dci_channel_generation), atomic_load(&g_log_start_ms)
    };
    if (generation != ticket.generation) {
        generation = ticket.generation;
        handled = ticket.callbacks; /* wait for fresh traffic after a channel transition */
        return;
    }
    if (ticket.callbacks == handled || (scheduled && now - scheduled < 5000) ||
        !dci_drain_due(ticket, now)) return;
    pthread_mutex_lock(&g_qmdl_mask_mu);
    if (!g_qmdl_mask_exit && !g_live_mask_queued && !g_pending_live_mask && !g_pending_drain.callbacks) {
        handled = ticket.callbacks;
        scheduled = now;
        g_pending_drain = ticket;
        pthread_cond_signal(&g_qmdl_mask_cond);
    }
    pthread_mutex_unlock(&g_qmdl_mask_mu);
}

static void qmdl_stop_mask_worker(void) {
    if (!g_qmdl_mask_started) return;
    pthread_mutex_lock(&g_qmdl_mask_mu);
    g_qmdl_mask_exit = 1;
    pthread_cond_signal(&g_qmdl_mask_cond);
    pthread_mutex_unlock(&g_qmdl_mask_mu);
    pthread_join(g_qmdl_mask_thread, NULL);
    /* Client release removes any masks still enabled. */
}

/* Return true when a real modem state transition resets the silence window. */
static int dci_drain_notifications(void) {
    int changed = 0;
    uint32_t notices[32];
    pthread_mutex_lock(&g_mu);
    for (int batch = 0; batch < 16 && g_dci_notice_pipe[0] >= 0; batch++) {
        ssize_t bytes = read(g_dci_notice_pipe[0], notices, sizeof notices);
        if (bytes < 0 && errno == EINTR) continue;
        if (bytes <= 0) break;
        for (unsigned i = 0; i < (unsigned)bytes / sizeof notices[0]; i++) {
            uint32_t notice = notices[i];
            int state = diag_dci_notice_state(notice);
            g_dci_notices++;
            g_dci_last_notice = notice;
            g_dci_notice_at = mono_ms();
            if (state == DIAG_CHANNEL_UNKNOWN || state == atomic_load(&g_dci_channel)) continue;
            changed = 1;
            atomic_store(&g_dci_channel, state);
            unsigned generation = atomic_fetch_add(&g_dci_channel_generation, 1) + 1;
            if (state == DIAG_CHANNEL_OPEN) {
                g_dci_opens++;
                g_dci_reopen_pending = 1;
                atomic_store(&g_diag_recovery_attempts, 0);
            } else {
                g_dci_closes++;
                g_dci_reopen_pending = 0;
                atomic_store(&g_dci_closed_at, g_dci_notice_at);
            }
            struct jb j;
            jb_init(&j, "dci_channel");
            jb_add(&j, ",\"action\":\"notice\",\"channel\":\"%s\",\"notice\":%u"
                       ",\"peripherals\":%u,\"generation\":%u",
                   dci_channel_name(state), notice, notice & 0xffffu, generation);
            jb_emit(&j);
        }
    }
    if (atomic_exchange_explicit(&g_dci_notice_overflow, 0, memory_order_relaxed)) {
        g_dci_notice_overflows++;
        atomic_store(&g_dci_channel, DIAG_CHANNEL_UNKNOWN);
        atomic_fetch_add(&g_dci_channel_generation, 1);
        g_dci_reopen_pending = 0;
        struct jb j;
        jb_init(&j, "dci_channel");
        jb_add(&j, ",\"action\":\"notice_overflow\",\"channel\":\"unknown\"");
        jb_emit(&j);
    }
    pthread_mutex_unlock(&g_mu);
    if (changed) dci_health_request(DCI_HEALTH_CHANNEL);
    return changed;
}

static int recording_open(void *unused, unsigned index) {
    (void)unused;
    char path[1152];
    int n = g_record_files.segmented
        ? snprintf(path, sizeof path, "%s/part-%06u.%s", g_record_files.path,
                   index, g_record_files.raw ? "dlf" : "qmdl")
        : snprintf(path, sizeof path, "%s", g_record_files.path);
    if (n < 0 || n >= (int)sizeof path) return -ENAMETOOLONG;
    if (!g_record_files.segmented && index != 1) return -EFBIG;
    int flags = O_WRONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK;
    if (index > 1) flags |= O_CREAT | O_EXCL;
    int fd = open(path, flags, 0600);
    if (fd < 0) return -errno;
    struct stat info;
    int error = 0;
    if (fstat(fd, &info) != 0) error = errno;
    else if (!S_ISREG(info.st_mode) || info.st_size != 0) error = EINVAL;
    if (!error && index == 1) {
        g_record_files.uid = info.st_uid;
        g_record_files.gid = info.st_gid;
        g_record_files.label_size = fgetxattr(fd, "security.selinux",
                                             g_record_files.label, sizeof g_record_files.label);
        if (g_record_files.label_size < 0) {
            if (errno != ENODATA && errno != ENOTSUP) error = errno;
            g_record_files.label_size = 0;
        }
    } else if (!error) {
        /* Root-created volumes must remain readable by the app, including MLS categories. */
        if (fchown(fd, g_record_files.uid, g_record_files.gid) != 0) error = errno;
        if (!error && g_record_files.label_size > 0 &&
            fsetxattr(fd, "security.selinux", g_record_files.label, g_record_files.label_size, 0) != 0)
            error = errno;
    }
    struct statvfs space;
    if (!error && fstatvfs(fd, &space) != 0) error = errno;
    if (!error && (uint64_t)space.f_bavail * space.f_frsize < 8ULL * 1024 * 1024) error = ENOSPC;
    if (error) { close(fd); return -error; }
    return fd;
}

static long long recording_write(void *unused, int fd, const uint8_t *data, size_t size) {
    (void)unused;
    ssize_t n = write(fd, data, size);
    return n < 0 ? -errno : n;
}

static int recording_truncate(void *unused, int fd, uint64_t size) {
    (void)unused;
    return ftruncate(fd, (off_t)size) == 0 ? 0 : -errno;
}

static int recording_close(void *unused, int fd) {
    (void)unused;
    int error = 0;
    while (fsync(fd) != 0) {
        if (errno == EINTR) continue;
        error = errno;
        break;
    }
    if (close(fd) != 0 && !error) error = errno;
    return -error;
}

static int recording_index_flush(void) {
    if (g_record_files.index_error) return -g_record_files.index_error;
    if (g_record_files.index_fd < 0 || !g_record_files.index_pending) return 0;
    size_t wrote = 0;
    while (wrote < g_record_files.index_pending) {
        ssize_t n = write(g_record_files.index_fd, g_record_files.index_buffer + wrote,
                           g_record_files.index_pending - wrote);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) {
            g_record_files.index_error = n < 0 ? errno : EIO;
            return -g_record_files.index_error;
        }
        wrote += (size_t)n;
    }
    g_record_files.index_pending = 0;
    return 0;
}

static int recording_journal(void *unused, const struct diag_rec_segment *segment,
                              const char *reason, int error) {
    (void)unused;
    if (!g_record_files.segmented) return 0;
    int index_result = recording_index_flush();
    if (index_result < 0) return index_result;
    if (g_record_files.index_fd >= 0 && fsync(g_record_files.index_fd) != 0) return -errno;
    char path[1152], row[1024];
    int n = snprintf(path, sizeof path, "%s/segments.jsonl", g_record_files.path);
    if (n < 0 || n >= (int)sizeof path) return -ENAMETOOLONG;
    pthread_mutex_lock(&g_record_mu);
    uint64_t dropped = g_record_queue.dropped;
    if (error && g_record_queue.accepted > g_record_sink.packets)
        dropped += g_record_queue.accepted - g_record_sink.packets;
    unsigned high_water = g_record_queue.high_water;
    pthread_mutex_unlock(&g_record_mu);
    n = snprintf(row, sizeof row,
        "{\"segment\":%u,\"file\":\"part-%06u.%s\",\"reason\":\"%s\",\"rc\":%d"
        ",\"bytes\":%llu,\"packets\":%llu,\"first_sequence\":%llu,\"last_sequence\":%llu"
        ",\"start_wall_ms\":%lld,\"end_wall_ms\":%lld,\"start_mono_ms\":%lld,\"end_mono_ms\":%lld"
        ",\"dropped_records\":%llu,\"queue_high_water\":%u}\n",
        segment->index, segment->index, g_record_files.raw ? "dlf" : "qmdl", reason, error,
        (unsigned long long)segment->bytes, (unsigned long long)segment->packets,
        (unsigned long long)segment->first_sequence, (unsigned long long)segment->last_sequence,
        (long long)segment->start_wall_ms, (long long)segment->end_wall_ms,
        (long long)segment->start_mono_ms, (long long)segment->end_mono_ms,
        (unsigned long long)dropped, high_water);
    if (n < 0 || n >= (int)sizeof row) return -EOVERFLOW;
    int fd = open(path, O_WRONLY | O_APPEND | O_CREAT | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
    if (fd < 0) return -errno;
    struct stat info;
    int rc = fstat(fd, &info) != 0 ? -errno : !S_ISREG(info.st_mode) ? -EINVAL : 0;
    if (!rc && fchown(fd, g_record_files.uid, g_record_files.gid) != 0) rc = -errno;
    if (!rc && g_record_files.label_size > 0 &&
        fsetxattr(fd, "security.selinux", g_record_files.label, g_record_files.label_size, 0) != 0)
        rc = -errno;
    for (size_t offset = 0; rc == 0 && offset < (size_t)n;) {
        long long wrote = recording_write(NULL, fd, (const uint8_t *)row + offset, n - offset);
        if (wrote == -EINTR) continue;
        if (wrote <= 0) { rc = wrote < 0 ? (int)wrote : -EIO; break; }
        offset += (size_t)wrote;
    }
    int closed = recording_close(NULL, fd);
    return rc < 0 ? rc : closed;
}

static int recording_index(void *unused, const struct diag_rec_item *item,
                           unsigned segment, uint64_t offset, size_t size) {
    (void)unused;
    if (!g_record_files.segmented) return 0;
    if (g_record_files.index_fd < 0) {
        char path[1152];
        int n = snprintf(path, sizeof path, "%s/record-index.bin", g_record_files.path);
        if (n < 0 || n >= (int)sizeof path) return -ENAMETOOLONG;
        int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
        if (fd < 0) return -errno;
        if (fchown(fd, g_record_files.uid, g_record_files.gid) != 0 ||
            (g_record_files.label_size > 0 && fsetxattr(fd, "security.selinux", g_record_files.label,
                                                      g_record_files.label_size, 0) != 0)) {
            int error = errno; close(fd); return -error;
        }
        g_record_files.index_fd = fd;
    }
    uint8_t row[48] = {0};
    uint64_t values[] = { item->sequence, offset, (uint64_t)item->wall_ms, (uint64_t)item->mono_ms };
    for (int i = 0; i < 4; i++) for (int byte = 0; byte < 8; byte++) row[i * 8 + byte] = (uint8_t)(values[i] >> (byte * 8));
    uint32_t small[] = { segment, (uint32_t)size, item->sim, 0 };
    for (int i = 0; i < 4; i++) for (int byte = 0; byte < 4; byte++) row[32 + i * 4 + byte] = (uint8_t)(small[i] >> (byte * 8));
    if (g_record_files.index_pending + sizeof row > sizeof g_record_files.index_buffer) {
        int rc = recording_index_flush();
        if (rc < 0) return rc;
    }
    memcpy(g_record_files.index_buffer + g_record_files.index_pending, row, sizeof row);
    g_record_files.index_pending += sizeof row;
    return 0;
}

static const struct diag_rec_ops k_recording_ops = {
    recording_open, recording_write, recording_truncate, recording_close, recording_journal, recording_index,
};

static void recording_publish(int state) {
    pthread_mutex_lock(&g_record_mu);
    g_record_status.state = state;
    g_record_status.error = g_record_sink.error;
    g_record_status.file_open = g_record_sink.fd >= 0;
    g_record_status.bytes = g_record_sink.bytes;
    g_record_status.packets = g_record_sink.packets;
    g_record_status.segment = g_record_sink.segment.index;
    pthread_mutex_unlock(&g_record_mu);
}

static void *recording_worker(void *unused) {
    (void)unused;
    struct diag_rec_item item;
    for (;;) {
        pthread_mutex_lock(&g_record_mu);
        while (!g_record_start && !g_record_exit) pthread_cond_wait(&g_record_cond, &g_record_mu);
        if (!g_record_start && g_record_exit) { pthread_mutex_unlock(&g_record_mu); break; }
        g_record_start = 0;
        pthread_mutex_unlock(&g_record_mu);
        int ok = diag_rec_begin(&g_record_sink, &k_recording_ops, NULL,
                               g_record_files.raw, g_record_files.limit, now_ms(), mono_ms());
        g_record_sink.duration_ms = g_record_files.duration_ms;
        recording_publish(2);
        int64_t flushed_at = mono_ms();
        while (ok) {
            pthread_mutex_lock(&g_record_mu);
            if (!g_record_queue.count && !g_record_stop) {
                struct timespec deadline;
                clock_gettime(CLOCK_REALTIME, &deadline);
                deadline.tv_nsec += 250000000;
                if (deadline.tv_nsec >= 1000000000) { deadline.tv_sec++; deadline.tv_nsec -= 1000000000; }
                pthread_cond_timedwait(&g_record_cond, &g_record_mu, &deadline);
            }
            int has_record = diag_rec_pop(&g_record_queue, &item);
            int done = !has_record && g_record_stop;
            int rotate = has_record && g_record_rotate;
            if (rotate) g_record_rotate = 0;
            pthread_mutex_unlock(&g_record_mu);
            if (done) break;
            if (rotate && g_record_sink.segment.bytes + g_record_sink.pending > 0)
                ok = diag_rec_rotate_reason(&g_record_sink, &item, "manual");
            if (has_record && ok) ok = diag_rec_append(&g_record_sink, &item);
            if (ok && mono_ms() - flushed_at >= 250) {
                ok = diag_rec_flush(&g_record_sink);
                flushed_at = mono_ms();
            }
            recording_publish(2);
        }
        pthread_mutex_lock(&g_record_mu);
        atomic_store(&g_qmdl_active, 0);
        g_record_stop = 1;
        int queue_error = g_record_queue_error;
        g_record_queue.count = 0;
        pthread_mutex_unlock(&g_record_mu);
        diag_rec_finish(&g_record_sink, queue_error);
        if (g_record_files.index_fd >= 0) {
            /* Index entries can lead a buffered data write. Never keep references past the
               confirmed packet count or a partial index entry after an I/O error. */
            struct stat info;
            if (fstat(g_record_files.index_fd, &info) == 0) {
                uint64_t complete = (uint64_t)info.st_size / 48;
                if (complete > g_record_sink.packets) complete = g_record_sink.packets;
                if (ftruncate(g_record_files.index_fd, (off_t)(complete * 48)) != 0 && !g_record_sink.error)
                    g_record_sink.error = errno;
            } else if (!g_record_sink.error) g_record_sink.error = errno;
            int rc = recording_close(NULL, g_record_files.index_fd);
            g_record_files.index_fd = -1;
            if (rc < 0 && !g_record_sink.error) g_record_sink.error = -rc;
        }
        pthread_mutex_lock(&g_record_mu);
        if (g_record_queue.accepted > g_record_sink.packets)
            g_record_queue.dropped += g_record_queue.accepted - g_record_sink.packets;
        pthread_mutex_unlock(&g_record_mu);
        recording_publish(3); /* Final ACK follows file and journal sync/close. */
        pthread_mutex_lock(&g_record_mu);
        g_record_busy = 0;
        atomic_store(&g_qmdl_mask_stop, 1);
        pthread_mutex_unlock(&g_record_mu);
    }
    return NULL;
}

static void qmdl_start(const char *path) {
    if (!path) return;
    pthread_mutex_lock(&g_record_mu);
    if (g_record_busy) { pthread_mutex_unlock(&g_record_mu); return; }
    memset(&g_record_files, 0, sizeof g_record_files);
    g_record_files.index_fd = -1;
    g_record_files.recording_sim = -1;
    g_record_files.limit = DIAG_REC_LIMIT;
    g_record_rotate = 0;
    memset(&g_record_status, 0, sizeof g_record_status);
    g_record_queue.head = g_record_queue.tail = g_record_queue.count = g_record_queue.high_water = 0;
    g_record_queue.read_offset = g_record_queue.used = 0;
    g_record_queue.accepted = g_record_queue.dropped = 0;
    g_record_stop = g_record_queue_error = 0;
    g_record_generation++;
    g_record_status.state = 1;
    size_t len = strlen(path);
    g_record_files.raw = len >= 4 && strcmp(path + len - 4, ".dlf") == 0;
    snprintf(g_record_files.path, sizeof g_record_files.path, "%s", path);
    /* The app supplies only a 32-digit session ID, never an arbitrary path. */
    const char *slash = strrchr(path, '/');
    char marker[1152];
    int marker_error = 0;
    if (slash) {
        snprintf(marker, sizeof marker, "%.*s/active.session", (int)(slash - path), path);
        int fd = open(marker, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
        if (fd >= 0) {
            char token[34];
            struct stat info;
            ssize_t count = fstat(fd, &info) == 0 && S_ISREG(info.st_mode) && info.st_size == 32
                ? read(fd, token, sizeof token) : -1;
            close(fd);
            if (count != 32) marker_error = EINVAL;
            for (int i = 0; !marker_error && i < 32; i++)
                if (!((token[i] >= '0' && token[i] <= '9') || (token[i] >= 'a' && token[i] <= 'f')))
                    marker_error = EINVAL;
            if (!marker_error) {
                memcpy(g_record_files.session_id, token, 32);
                g_record_files.segmented = 1;
                snprintf(g_record_files.path, sizeof g_record_files.path, "%.*s/sessions/%s",
                         (int)(slash - path), path, g_record_files.session_id);
                char policy[1152];
                snprintf(policy, sizeof policy, "%s/recording-policy.bin", g_record_files.path);
                int config = open(policy, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
                if (config >= 0) {
                    uint8_t bytes[16];
                    ssize_t size = read(config, bytes, sizeof bytes);
                    close(config);
                    if (size != 16) marker_error = EINVAL;
                    else {
                        uint64_t limit = 0, duration = 0;
                        for (int i = 0; i < 8; i++) { limit |= (uint64_t)bytes[i] << (8 * i); duration |= (uint64_t)bytes[8 + i] << (8 * i); }
                        /* limit is the per-part rollover threshold; duration is optional.
                           Zero disables that rollover. Neither value caps the whole session. */
                        if ((limit != 0 && (limit < 16ULL * 1024 * 1024 ||
                                limit > 1024ULL * 1024 * 1024)) || duration > 7200000) marker_error = EINVAL;
                        else { g_record_files.limit = limit; g_record_files.duration_ms = duration; }
                    }
                } else if (errno != ENOENT) marker_error = errno;
                char sim_path[1152];
                snprintf(sim_path, sizeof sim_path, "%s/recording-sim.bin", g_record_files.path);
                int sim_fd = open(sim_path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
                if (sim_fd >= 0) {
                    uint8_t sim_bytes[4];
                    ssize_t sim_size = read(sim_fd, sim_bytes, sizeof sim_bytes);
                    close(sim_fd);
                    if (sim_size != 4) marker_error = EINVAL;
                    else {
                        int32_t configured = (int32_t)((uint32_t)sim_bytes[0] |
                            ((uint32_t)sim_bytes[1] << 8) |
                            ((uint32_t)sim_bytes[2] << 16) |
                            ((uint32_t)sim_bytes[3] << 24));
                        if (configured != -1 && configured != 1 && configured != 2)
                            marker_error = EINVAL;
                        else g_record_files.recording_sim = configured;
                    }
                } else if (errno != ENOENT) marker_error = errno;
            }
        } else if (errno != ENOENT) marker_error = errno;
    }
    if (!g_record_started && !marker_error) {
        int rc = pthread_create(&g_record_thread, NULL, recording_worker, NULL);
        if (rc) marker_error = rc; else g_record_started = 1;
    }
    if (marker_error) {
        g_record_status.state = 3;
        g_record_status.error = marker_error;
    } else {
        g_record_busy = g_record_start = 1;
        atomic_store(&g_qmdl_active, 1);
        atomic_store(&g_qmdl_mask_stop, 0);
        atomic_store(&g_qmdl_mask_done, 0);
        atomic_store(&g_qmdl_mask_accepted, 0);
        atomic_store(&g_qmdl_mask_rejected, 0);
        atomic_fetch_add(&g_qmdl_mask_generation, 1);
        pthread_cond_signal(&g_record_cond);
    }
    pthread_mutex_unlock(&g_record_mu);
    if (!marker_error) qmdl_request_mask(1);
}

static void qmdl_stop(int requested) {
    (void)requested;
    pthread_mutex_lock(&g_record_mu);
    atomic_store(&g_qmdl_active, 0);
    g_record_stop = 1;
    pthread_cond_signal(&g_record_cond);
    pthread_mutex_unlock(&g_record_mu);
}

static void qmdl_shutdown(void) {
    qmdl_stop(0);
    pthread_mutex_lock(&g_record_mu);
    g_record_exit = 1;
    pthread_cond_signal(&g_record_cond);
    pthread_mutex_unlock(&g_record_mu);
    if (g_record_started) pthread_join(g_record_thread, NULL);
}

int main(int argc, char **argv) {
    const char *record_dir = argc == 2 ? argv[1] : NULL;
    setvbuf(stdout, NULL, _IOLBF, 0);
    signal(SIGPIPE, SIG_IGN);
    struct sigaction stop = { .sa_handler = on_sig };
    sigemptyset(&stop.sa_mask);
    sigaction(SIGTERM, &stop, NULL);
    sigaction(SIGINT, &stop, NULL);
    sigaction(SIGHUP, &stop, NULL);
    signal(SIGALRM, SIG_DFL);

    g_start_mono = mono_ms();
    if (geteuid() != 0) {
        emit_status_locked("denied", 0);
        return 1;
    }

    for (int i = 0; i < N_DEFAULT; i++) g_codes[i] = k_default_codes[i].code;
    emit_status_locked("authorized", 0);
    emit_ims_provider("mediatek", "unsupported", "false", "no_backend");
    diag_q_init_burst(&g_dq, &g_dq_short);
    diag_q_init_burst(&g_dq_lo, &g_sample_short);
    diag_latest_init(&g_latest);
    if (pthread_create(&g_dq_th, NULL, decode_worker, NULL) == 0) g_dq_started = 1;
    alarm(12);
    int rc = dci_start();
    alarm(0);
    pthread_mutex_lock(&g_mu);
    emit_status_locked(rc == 0 ? "running" : "error", rc);
    if (rc == 0) emit_ims_provider("qualcomm_diag", "subscribed", NULL, "");
    pthread_mutex_unlock(&g_mu);
    if (rc == 0 && !g_stop) logcat_start();
    if (rc == 0 && !g_stop) pcap_start();
    if (rc == 0 && !g_stop) dci_health_start();
    int64_t connected_at = mono_ms(), last_snapshot = connected_at;
    int64_t last_health_request = connected_at;
    int64_t last_diag_output = connected_at;
    int64_t quiet_probe_at = 0;
    unsigned long last_diag_callbacks = diag_activity();
    unsigned live_requested = LIVE_MASK_NONE;
    /* Subscribe the three NR sources individually as soon as the router is ready.
       The large live mask still requires a decoded packet. */
    if (rc == 0 && !g_stop) {
        unsigned startup = live_mask_actions(0, 0, live_requested, atomic_load(&g_dci_use_dev_node));
        if (startup && request_mask_work(0, startup)) {
            live_requested = startup;
            atomic_store(&g_live_requested, live_requested);
        }
    }
    while (!g_stop && rc == 0) {
        struct pollfd inputs[] = {
            {.fd = STDIN_FILENO, .events = POLLIN},
            {.fd = g_dci_notice_pipe[0], .events = POLLIN},
        };
        int ready = poll(inputs, 2, 250);
        if (ready > 0 && (inputs[0].revents & POLLIN)) {
            char cmd[16];
            ssize_t n = read(STDIN_FILENO, cmd, sizeof(cmd));
            if (n <= 0) break;
            for (ssize_t i = 0; i < n; i++) {
                if (cmd[i] == 'Q' || cmd[i] == 'D') {
                    char path[1024];
                    if (!record_dir || !record_dir[0]) continue;
                    int n = snprintf(path, sizeof path, "%s/active.%s", record_dir,
                                     cmd[i] == 'D' ? "dlf" : "qmdl");
                    if (n > 0 && n < (int)sizeof path) qmdl_start(path);
                } else if (cmd[i] == 'S') qmdl_stop(1);
                else if (cmd[i] == 'R') {
                    pthread_mutex_lock(&g_record_mu);
                    if (g_record_busy && !g_record_stop) g_record_rotate = 1;
                    pthread_mutex_unlock(&g_record_mu);
                }
            }
        } else if (ready > 0 && inputs[0].revents != 0) break;
        if (ready < 0 && errno != EINTR) break;
        int64_t now = mono_ms();
        if (atomic_exchange(&g_qmdl_mask_stop, 0)) qmdl_request_mask(0);
        if (((inputs[1].revents & POLLIN) || atomic_load(&g_dci_notice_overflow)) &&
            dci_drain_notifications()) last_diag_output = now;
        if (g_dci_reopen_pending && request_mask_work(0, LIVE_MASK_REOPEN)) g_dci_reopen_pending = 0;
        if (now - last_health_request >= 30000) {
            dci_health_request(DCI_HEALTH_PERIODIC);
            last_health_request = now;
        }
        if (!g_dci_reopen_pending) dci_schedule_drain(now);
        if (now - last_snapshot < 1000) continue;
        unsigned long diag_callbacks = diag_activity();
        if (diag_callbacks != last_diag_callbacks) {
            last_diag_callbacks = diag_callbacks;
            quiet_probe_at = 0;
            last_diag_output = now;
            atomic_store_explicit(&g_diag_recovery_attempts, 0, memory_order_relaxed);
        } else {
            int attempts = atomic_load_explicit(&g_diag_recovery_attempts, memory_order_relaxed);
            int64_t silent_ms = now - last_diag_output;
            if (diag_callbacks && !attempts && !quiet_probe_at && silent_ms >= DIAG_RECOVERY_PROBE_MS) {
                quiet_probe_at = now;
                dci_health_request(DCI_HEALTH_BEFORE_RECOVERY);
            }
            int healthy = 0;
            if (quiet_probe_at && silent_ms >= DIAG_RECOVERY_FIRST_MS && silent_ms < DIAG_RECOVERY_QUIET_MS) {
                pthread_mutex_lock(&g_mu);
                healthy = g_health.quiet_probe_ok && g_health.sampled_at - g_health.duration_ms >= quiet_probe_at &&
                    g_health.generation == atomic_load(&g_dci_channel_generation);
                pthread_mutex_unlock(&g_mu);
            }
            if ((diag_router_startup_due(silent_ms, attempts, diag_callbacks, atomic_load(&g_dci_use_dev_node),
                                         atomic_load(&g_qmdl_active)) ||
                 diag_recovery_after_probe(silent_ms, attempts, diag_callbacks, healthy, atomic_load(&g_qmdl_active))) &&
                diag_channel_recovery_allowed(atomic_load(&g_dci_channel), atomic_load(&g_dci_closed_at), now)) {
                atomic_store_explicit(&g_diag_recovery_silent_ms, silent_ms, memory_order_relaxed);
                atomic_store_explicit(&g_diag_recovery_callbacks, diag_callbacks, memory_order_relaxed);
                request_mask_work(0, LIVE_MASK_RECOVER);
            }
        }
        int64_t lock_started = mono_ms();
        pthread_mutex_lock(&g_mu);
        long long lock_wait = mono_ms() - lock_started;
        /* Heartbeat first: the periodic status line must never queue behind the
           QMDL file work below, or the app's watchdog sees a silent collector
           while records are still being decoded (2026-11-28 exports). The
           previous iteration's stall (if any) rides along in this line. */
        emit_status_locked("running", 0);
        dci_buffer_observe_locked(now);
        int previous_sim = g_cur_sim;
        for (g_cur_sim = 0; g_cur_sim < DIAG_SIM_STATES; g_cur_sim++) {
            emit_serving_locked(&g_lte);
            emit_serving_locked(&g_nr);
        }
        g_cur_sim = previous_sim;
        unsigned actions = live_mask_actions(now - connected_at, g_total_pkts, live_requested,
                                             atomic_load(&g_dci_use_dev_node));
        if (actions & LIVE_MASK_ADD_DETAILS) g_live_details_before_first_packet = g_total_pkts == 0;
        qmdl_status_locked();
        uc_tick(ev_ms());
        if (g_lc_start && now_ms() - g_lc_start >= 20000 && !g_lc_fmt && !g_reg.lc_imsregi) {
            emit_ims_provider("samsung_logcat", "unavailable", "false", "no_samsung_ims_tags");
            g_lc_start = 0;
        } else if (g_lc_fmt || g_reg.lc_imsregi) {
            emit_ims_provider("samsung_logcat", "available", "true", g_lc_fmt ? "sipmsg" : "imsregi");
        }
        if (g_diag_ims_pkts) emit_ims_provider("qualcomm_diag", "available", "true", "0x156E");
        pthread_mutex_unlock(&g_mu);
        /* Only report real stalls; the next status line carries them. */
        g_snap_lock_ms = lock_wait >= 500 ? lock_wait : 0;
        g_snap_qmdl_ms = 0;
        if (actions != LIVE_MASK_NONE && request_mask_work(0, actions)) {
            live_requested |= actions;
            atomic_store(&g_live_requested, live_requested);
        }
        last_snapshot = now;
    }

    // If vendor cleanup blocks, the process still exits promptly.
    g_stop = 1;
    alarm(3);
    qmdl_shutdown();
    pthread_mutex_lock(&g_dq_mu);
    pthread_cond_signal(&g_dq_cv);
    pthread_mutex_unlock(&g_dq_mu);
    if (g_dq_started) pthread_join(g_dq_th, NULL);
    logcat_stop();
    pcap_stop();
    qmdl_stop_mask_worker();
    dci_health_stop();
    dci_stop();
    if (g_lib) dlclose(g_lib);
    signal(SIGCONT, SIG_IGN);
    if (g_dci_notice_pipe[0] >= 0) close(g_dci_notice_pipe[0]);
    if (g_dci_notice_pipe[1] >= 0) close(g_dci_notice_pipe[1]);
    return rc == 0 ? 0 : 10 + rc;
}
