#include <stddef.h>
#include <stdint.h>
#include "../../main/cpp/diag_queue.h"
#include "../../main/cpp/diag_log.h"

/* on_log's recording dependency is mocked here; the actual writer core and
   fault paths are exercised by diag_recording_test.c. */
static unsigned trace;
static int g_mu, write_calls, g_qmdl_fd = -1, g_qmdl_error;
static long long g_qmdl_bytes, g_qmdl_packets;
static unsigned g_qmdl_pending_bytes;
static uint8_t file_bytes[64];
static size_t file_size;
static void pthread_mutex_lock(int *ignored) {}
static void pthread_mutex_unlock(int *ignored) {}
static void qmdl_start(const char *path) { g_qmdl_fd = 1; g_qmdl_packets = g_qmdl_bytes = 0; }
static void qmdl_stop(int requested) { g_qmdl_fd = -1; }
static void qmdl_submit(const uint8_t *record, uint16_t len) {
    if (g_qmdl_fd < 0 || file_size + len > sizeof file_bytes) return;
    for (unsigned i = 0; i < len; i++) file_bytes[file_size++] = record[i];
    g_qmdl_bytes += len;
    g_qmdl_packets++;
}
static struct diag_record_ref qmdl_submit_sim(const uint8_t *record, uint16_t len, int sim) {
    (void)sim;
    qmdl_submit(record, len);
    return (struct diag_record_ref){.sequence = g_qmdl_fd < 0 ? 0 : g_qmdl_packets};
}
static struct diag_queue g_dq, g_dq_lo;
static struct diag_latest_set g_latest;
static int g_dq_mu, g_dq_cv, decoded, queued, queued_high, queued_low, coalesced, g_dq_started = 1;
/* The freestanding Windows harness has no system headers for stdatomic.h. */
typedef _Atomic(unsigned long) atomic_ulong;
#define memory_order_relaxed __ATOMIC_RELAXED
#define atomic_fetch_add_explicit __c11_atomic_fetch_add
static atomic_ulong g_dci_callbacks, g_dci_bad_frames;
static _Atomic(long long) g_log_start_ms, g_log_last_gap_ms, g_log_resume_ms, g_log_max_work_ms;
static atomic_ulong g_log_gaps, g_log_inflight;
static int64_t clock_ms = 1000;
static int64_t mono_ms(void) { return clock_ms; }
static int64_t now_ms(void) { return 100000 + clock_ms; }
#define atomic_load(p) __c11_atomic_load(p,__ATOMIC_SEQ_CST)
#define atomic_store(p,v) __c11_atomic_store(p,v,__ATOMIC_SEQ_CST)
#define atomic_exchange(p,v) __c11_atomic_exchange(p,v,__ATOMIC_SEQ_CST)
#define atomic_fetch_add(p,v) __c11_atomic_fetch_add(p,v,__ATOMIC_SEQ_CST)
#define atomic_fetch_sub(p,v) __c11_atomic_fetch_sub(p,v,__ATOMIC_SEQ_CST)
#define atomic_compare_exchange_weak(p,e,v) __c11_atomic_compare_exchange_weak(p,e,v,__ATOMIC_SEQ_CST,__ATOMIC_SEQ_CST)
static atomic_ulong g_sim_tagged_logs, g_sim_untagged_logs, g_sim_unsupported_logs;
static uint16_t seen_codes[8];
static uint8_t seen_sims[8], decoded_sims[8];
static uint64_t decoded_sequence;
static struct diag_record_ref refs[3];
static uint16_t rd16(const uint8_t *buf) { return buf[0] | ((uint16_t)buf[1] << 8); }
static uint32_t rd32(const uint8_t *buf) { return rd16(buf) | ((uint32_t)rd16(buf + 2) << 16); }
static void handle_record(const uint8_t *data, int size, int sim, struct diag_record_ref recording) {
    decoded_sequence = recording.sequence;
    if (decoded < 3) refs[decoded] = recording;
    if (decoded < 8) decoded_sims[decoded] = (uint8_t)sim;
    decoded++;
}
int diag_q_push(struct diag_queue *queue, const uint8_t *data, uint16_t size, uint8_t sim) {
    if (queued < 8) {
        seen_codes[queued] = rd16(data + 2);
        seen_sims[queued] = sim;
    }
    queued++;
    if (queue == &g_dq) queued_high++;
    if (queue == &g_dq_lo) queued_low++;
    return 1;
}
int diag_q_push_sample(struct diag_queue *queue, uint16_t code, const uint8_t *data, uint16_t len, uint8_t sim) {
    (void)code;
    return diag_q_push(queue, data, len, sim);
}
int diag_latest_push(struct diag_latest_set *set, uint16_t code, const uint8_t *data, uint16_t len, uint8_t sim) {
    (void)set; (void)data; (void)len; (void)code;
    coalesced++;
    return 1;
}
static void pthread_cond_signal(int *ignored) {}

#include "diag_priority_under_test.inc"
#include "diag_live_under_test.inc"

#define DCI_OK 1001
static int g_client = 7, g_stop, cfg_calls, cfg_reject_batch;
static int cfg_reject_nr;
static int p_logcfg(int client, int enabled, uint16_t *codes, int count) {
    cfg_calls++;
    if (client != 7 || !enabled || !count) return 1008;
    return (cfg_reject_batch && (count > 1 || codes[0] == 0xB822)) ||
        (cfg_reject_nr && codes[0] == 0xB825) ? 1008 : DCI_OK;
}
static void record_subscriptions(const uint16_t *codes, int count, int result) {}
static void elog(const char *fmt, ...) {}

#include "diag_live_mask_under_test.inc"

__declspec(dllexport) int test_diag_live_without_recording(void) {
    static uint8_t packets[36] = {
        12, 0, 0xc0, 0xb0, 0, 0, 0, 0, 0, 0, 0, 0,
        12, 0, 0x0a, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0,
        12, 0, 0x93, 0xb1, 0, 0, 0, 0, 0, 0, 0, 0,
    };
    if (g_qmdl_fd != -1) return __LINE__;
    on_log(packets, sizeof(packets));
    if (queued != 3 || decoded != 0) return __LINE__;
    if (seen_codes[0] != 0xb0c0 || seen_codes[1] != 0xb80a || seen_codes[2] != 0xb193) return __LINE__;
    if (seen_sims[0] != DIAG_SIM_UNKNOWN || seen_sims[1] != DIAG_SIM_UNKNOWN ||
        seen_sims[2] != DIAG_SIM_UNKNOWN) return __LINE__;
    if (g_qmdl_fd != -1 || file_size || write_calls || g_qmdl_packets || g_qmdl_pending_bytes) return __LINE__;
    on_log(packets, 11);
    clock_ms += 2000;
    on_log(packets, 13);
    if (g_log_gaps != 1 || g_log_resume_ms != clock_ms || g_log_last_gap_ms != 2000) return __LINE__;
    if (g_dci_callbacks != 3 || g_dci_bad_frames != 2 || queued != 4) return __LINE__;
    g_dq_started = 0;
    on_log(packets, sizeof(packets));
    if (decoded != 3 || queued != 4 || g_dci_callbacks != 4 || g_dci_bad_frames != 2) return __LINE__;

    static uint8_t tagged[] = {
        0x98, 1, 0, 0, 1, 0, 0, 0, 0xff, 0xff, 0xff, 0xff,
        12, 0, 0xc0, 0xb0, 0, 0, 0, 0, 0, 0, 0, 0,
        0x98, 1, 0, 0, 2, 0, 0, 0, 0xff, 0xff, 0xff, 0xff,
        12, 0, 0xc0, 0xb0, 0, 0, 0, 0, 0, 0, 0, 0,
    };
    tagged[4] = 1;
    g_dq_started = 1;
    queued = 0;
    on_log(tagged, sizeof tagged);
    if (queued != 2 || seen_sims[0] != 0 || seen_sims[1] != 1) return __LINE__;
    tagged[4] = 3;
    on_log(tagged, sizeof tagged);
    if (queued != 3 || seen_sims[2] != 1 || g_dci_bad_frames != 2 ||
        g_sim_unsupported_logs != 1) return __LINE__;
    /* Seeing an extended record never changes a later untagged record's source. */
    on_log(packets, 12);
    if (queued != 4 || seen_sims[3] != DIAG_SIM_UNKNOWN) return __LINE__;
    g_dq_started = 0;
    decoded = 0;
    tagged[4] = 1;
    on_log(tagged, sizeof tagged);
    on_log(packets, 12);
    if (!refs[0].callback_id || refs[0].callback_id != refs[1].callback_id ||
        refs[1].callback_id + 1 != refs[2].callback_id ||
        refs[0].callback_mono_ms != refs[2].callback_mono_ms ||
        refs[0].callback_index != 1 || refs[1].callback_index != 2 || refs[2].callback_index != 1 ||
        refs[0].callback_bytes != sizeof tagged || refs[2].callback_bytes != 12) return __LINE__;
    if (decoded != 3 || decoded_sims[0] != 0 || decoded_sims[1] != 1 ||
        decoded_sims[2] != DIAG_SIM_UNKNOWN) return __LINE__;
    /* Unsupported subscriptions remain in raw recordings; subsequent valid
       records still reach live decode, without counting as malformed frames. */
    file_size = 0;
    qmdl_start("sources.dlf");
    decoded = 0;
    tagged[4] = 0;
    on_log(tagged, sizeof tagged);
    if (decoded != 1 || decoded_sims[0] != 1 || g_sim_unsupported_logs != 2 ||
        g_dci_bad_frames != 2 || g_qmdl_packets != 2) return __LINE__;
    qmdl_stop(1);
    if (decoded_sequence != 2) return __LINE__;
    on_log(packets, 12);
    if (decoded_sequence != 0) return __LINE__;
    g_dq_started = 1;
    qmdl_start("queued.dlf");
    on_log(packets, 12);
    if (g_dq.items[0].recording.sequence != 1) return __LINE__;
    qmdl_stop(1);
    on_log(packets, 12);
    if (g_dq.items[0].recording.sequence != 0) return __LINE__;
    if (file_size != 36 || g_qmdl_error) return __LINE__;
    for (size_t i = 0; i < 12; i++)
        if (file_bytes[i] != tagged[12 + i] || file_bytes[12 + i] != tagged[36 + i]) return __LINE__;
    file_size = 0;
    write_calls = 0;
    g_qmdl_packets = g_qmdl_bytes = 0;

    trace = 0;
    return 0;
}

__declspec(dllexport) int test_diag_live_masks(void) {
    uint16_t base[] = {
        0xB0C0, 0xB0EC, 0xB0ED, 0xB193, 0xB821, 0xB822, 0xB8D8
    };
    if (N_LIVE_BASE != sizeof(base) / sizeof(base[0]) || N_DEFAULT <= N_LIVE_BASE) return __LINE__;
    int live_grants = 0;
    for (int i = 0; i < N_DEFAULT; i++) {
        if (i < N_LIVE_BASE && k_default_codes[i].code != base[i]) return __LINE__;
        for (int j = 0; j < i; j++) if (k_default_codes[i].code == k_default_codes[j].code) return __LINE__;
        for (int j = 0; j < N_QMDL_CODES; j++) if (k_default_codes[i].code == k_qmdl_codes[j]) return __LINE__;
        if (k_default_codes[i].code == 0xB970) return __LINE__;
        if (k_default_codes[i].code == 0xB16C || k_default_codes[i].code == 0xB885) {
            if (i < N_LIVE_BASE) return __LINE__;
            live_grants++;
        }
    }
    if (live_grants != 2) return __LINE__;
    int idle_probe = 0;
    for (int i = 0; i < N_NEIGHBOR_PROBES; i++) if (k_neighbor_probe_codes[i] == 0xB970) idle_probe++;
    if (idle_probe != 1) return __LINE__;
    const unsigned all = LIVE_MASK_ADD_DETAILS | LIVE_MASK_ADD_OPTIONAL;
    if (live_mask_actions(0, 0, 0, 0) != LIVE_MASK_ADD_NR_BOOTSTRAP ||
        live_mask_actions(0, 0, LIVE_MASK_ADD_NR_BOOTSTRAP, 0) != LIVE_MASK_NONE ||
        live_mask_actions(2999, 0, 0, 1) != LIVE_MASK_NONE ||
        live_mask_actions(2999, 0, 0, -1) != LIVE_MASK_NONE ||
        live_mask_actions(3000, 0, 0, 1) != LIVE_MASK_ADD_NR_BOOTSTRAP ||
        live_mask_actions(10000, 0, LIVE_MASK_ADD_NR_BOOTSTRAP, 1) != LIVE_MASK_NONE ||
        live_mask_actions(15000, 0, LIVE_MASK_ADD_DETAILS | LIVE_MASK_ADD_NR_BOOTSTRAP, 0) != LIVE_MASK_NONE ||
        live_mask_actions(200, 1, LIVE_MASK_ADD_NR_BOOTSTRAP, 0) != all ||
        live_mask_actions(200, 1, 0, 1) != all ||
        live_mask_actions(15000, 1, LIVE_MASK_ADD_DETAILS, 0) != LIVE_MASK_ADD_OPTIONAL ||
        live_mask_actions(15000, 1, all, 1) != LIVE_MASK_NONE) return __LINE__;

    struct dci_mask_result status;
    if (dci_enable_logs(base, N_LIVE_BASE, &status) != N_LIVE_BASE ||
        status.count != N_LIVE_BASE || status.batch_rc != DCI_OK || status.accepted != N_LIVE_BASE ||
        cfg_calls != 1) return __LINE__;
    cfg_reject_batch = 1;
    if (dci_enable_logs(base, N_LIVE_BASE, &status) != N_LIVE_BASE - 1 ||
        status.count != N_LIVE_BASE || status.batch_rc != 1008 || status.accepted != N_LIVE_BASE - 1 ||
        cfg_calls != N_LIVE_BASE + 2) return __LINE__;
    /* The small NR fallback covers verified serving sources, never recording-only codes. */
    for (int i = 0; i < N_NR_BOOTSTRAP; i++) {
        int found = 0;
        for (int j = N_LIVE_BASE; j < N_DEFAULT; j++)
            if (k_nr_bootstrap_codes[i] == k_default_codes[j].code) found++;
        if (found != 1) return __LINE__;
        for (int j = 0; j < N_QMDL_CODES; j++)
            if (k_nr_bootstrap_codes[i] == k_qmdl_codes[j]) return __LINE__;
    }
    int previous_cfg = cfg_calls;
    cfg_reject_batch = 0;
    cfg_reject_nr = 1;
    dci_enable_nr_bootstrap();
    if (g_nr_bootstrap_mask.count != N_NR_BOOTSTRAP ||
        g_nr_bootstrap_mask.accepted != N_NR_BOOTSTRAP - 1 ||
        cfg_calls != previous_cfg + N_NR_BOOTSTRAP) return __LINE__;
    cfg_reject_nr = 0;
    dci_enable_nr_bootstrap();
    if (g_nr_bootstrap_mask.accepted != N_NR_BOOTSTRAP) return __LINE__;
    g_stop = 1;
    previous_cfg = cfg_calls;
    dci_enable_nr_bootstrap();
    if (cfg_calls != previous_cfg) return __LINE__;
    g_stop = 0;
    trace = 0;
    return 0;
}

__declspec(dllexport) int test_diag_live_priority(void) {
    static uint8_t packets[36] = {
        12, 0, 0x88, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0,
        12, 0, 0x0a, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0,
        12, 0, 0x7f, 0xb9, 0, 0, 0, 0, 0, 0, 0, 0,
    };
    int previous_high = queued_high, previous_low = queued_low, previous_decoded = decoded;
    int previous_coalesced = coalesced;
    g_dq_started = 1;
    on_log(packets, sizeof(packets));
    /* B888 is cumulative and must not take a sample-queue slot. NAS and measurement stay high. */
    if (queued_high != previous_high + 2 || queued_low != previous_low ||
        coalesced != previous_coalesced + 1 || decoded != previous_decoded) return __LINE__;
    if (g_qmdl_fd != -1 || file_size || write_calls || g_qmdl_packets || g_qmdl_pending_bytes) return __LINE__;
    g_dq_started = 0;
    trace = 0;
    return 0;
}
