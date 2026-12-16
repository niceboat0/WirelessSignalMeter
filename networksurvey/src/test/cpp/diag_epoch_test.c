#include <stddef.h>
#include <stdint.h>
#include <stdarg.h>
#include "../../main/cpp/diag_queue.c"
#include "../../main/cpp/nr_csf_window.h"
#include "../../main/cpp/diag_grants.h"

int snprintf(char *, size_t, const char *, ...);
int _vsnprintf(char *, size_t, const char *, va_list);
#define vsnprintf _vsnprintf
#define CHECK(condition) do { if (!(condition)) return __LINE__; } while (0)
int _fltused;
static int g_cur_sim, g_in_rec;

static int64_t clock_ms;
static int64_t pkt_now_ms(void) { return clock_ms; }
static int emitted;
static void emit_locked(const char *line) { (void)line; emitted++; }
static void layout_seen(uint16_t code, uint32_t version, const uint8_t *data, int size) {
    (void)code; (void)version; (void)data; (void)size;
}
static void layout_variant(uint16_t code, uint32_t version, int size, int records) {
    (void)code; (void)version; (void)size; (void)records;
}
static void unknown_layout(uint16_t code, uint32_t version, const uint8_t *data, int size, const char *why) {
    (void)code; (void)version; (void)data; (void)size; (void)why;
}

#include "diag_epoch_util_under_test.inc"

static struct { int pci; long arfcn; } serving_by_sim[DIAG_SIM_STATES];
#define g_nr (serving_by_sim[g_cur_sim])
static struct { int pci; long arfcn; } lte_serving_by_sim[DIAG_SIM_STATES];
#define g_lte (lte_serving_by_sim[g_cur_sim])
static struct diag_grant_window g_grants_by_sim[DIAG_SIM_STATES][2];
#define g_grants (g_grants_by_sim[g_cur_sim])
#include "diag_epoch_pdsch_under_test.inc"

/* The worker's reset operates on these other windows only through memset/timers. */
static uint64_t g_nr_layer[12], g_dl[8], g_ul[8], g_us[8];
static int64_t g_dl_t, g_dl_last, g_ul_t, g_us_t;
static int g_dl_bad, g_dl_other_rnti, g_us_bad;
static struct nr_csf_window g_csf;
static struct diag_queue g_dq, g_dq_lo;
static struct diag_latest_set g_latest;
static int g_stop, g_mu, g_dq_mu, g_dq_cv;
static unsigned parsed;
static uint16_t parsed_codes[64];
static int parsed_pci[64];
static uint64_t parsed_time[64];

static void pthread_mutex_lock(int *lock) { (void)lock; }
static void pthread_mutex_unlock(int *lock) { (void)lock; }
static void pthread_cond_wait(int *condition, int *lock) {
    (void)condition; (void)lock; g_stop = 1;
}

static void handle_record(const uint8_t *record, int size, int sim, struct diag_record_ref recording) {
    (void)recording;
    g_cur_sim = diag_sim_state(sim);
    uint16_t code = rd16(record + 2);
    clock_ms = (int64_t)rd64(record + 4);
    if (code == 0xB823) {
        g_nr.pci = rd16(record + 12);
        g_nr.arfcn = rd32(record + 14);
    } else if (code == 0xB0C2) {
        g_lte.pci = rd16(record + 12);
        g_lte.arfcn = rd32(record + 14);
    } else if (code == 0xB888) {
        parse_nr_b888(record + 12, size - 12);
    }
    if (parsed < 64) {
        parsed_codes[parsed] = code;
        parsed_pci[parsed] = g_nr.pci;
        parsed_time[parsed] = (uint64_t)clock_ms;
    }
    parsed++;
}

#include "diag_epoch_worker_under_test.inc"

static void put_le(uint8_t *data, uint64_t value, int bytes) {
    for (int i = 0; i < bytes; i++) data[i] = (uint8_t)(value >> (8 * i));
}

static int enqueue(uint16_t code, uint64_t time, int pci, long arfcn) {
    uint8_t record[18] = {0};
    put_le(record, sizeof(record), 2);
    put_le(record + 2, code, 2);
    put_le(record + 4, time, 8);
    put_le(record + 12, (uint64_t)pci, 2);
    put_le(record + 14, (uint64_t)arfcn, 4);
    return diag_q_push(diag_code_priority(code) == DIAG_PRIO_HIGH ? &g_dq : &g_dq_lo,
                       record, sizeof(record), 0);
}

static int enqueue_pdsch(uint64_t time, int scale) {
    uint8_t record[12 + 20 + 72] = {0};
    put_le(record, sizeof(record), 2);
    put_le(record + 2, 0xB888, 2);
    put_le(record + 4, time, 8);
    uint8_t *body = record + 12;
    put_le(body, 0x30001, 4);
    body[7] = 1;
    uint8_t *row = body + 20;
    put_le(row, 0x10000, 4);
    put_le(row + 4, (uint64_t)(1000 * scale), 4);
    put_le(row + 8, (uint64_t)(100 * scale), 4);
    put_le(row + 12, (uint64_t)(90 * scale), 4);
    put_le(row + 16, (uint64_t)(10 * scale), 4);
    put_le(row + 20, (uint64_t)(5 * scale), 4);
    put_le(row + 32, (uint64_t)(1000 * scale), 8);
    put_le(row + 40, (uint64_t)(200 * scale), 8);
    put_le(row + 48, (uint64_t)(1200 * scale), 8);
    return diag_q_push(&g_dq_lo, record, sizeof(record), 0);
}

static void reset(void) {
    diag_q_init(&g_dq);
    diag_q_init(&g_dq_lo);
    diag_latest_init(&g_latest);
    for (g_cur_sim = 0; g_cur_sim < DIAG_SIM_STATES; g_cur_sim++) {
        g_nr.pci = 10;
        g_nr.arfcn = 627264;
        g_lte.pci = 10;
        g_lte.arfcn = 100;
        diag_grant_reset(&g_grants[0]);
        nr_statistics_reset();
    }
    g_cur_sim = 0;
    g_stop = 1;
    emitted = 0;
    parsed = 0;
}

__declspec(dllexport) int test_diag_epoch_worker(void) {
    reset();
    g_grants_by_sim[0][0].valid = g_grants_by_sim[1][0].valid = 1;
    CHECK(enqueue(0xB16C, 100, 0, 0));
    CHECK(enqueue(0xB0C2, 200, 20, 200));
    CHECK(enqueue(0xB16C, 201, 0, 0));
    uint8_t sim2_grant[12] = {12, 0, 0x6C, 0xB1};
    put_le(sim2_grant + 4, 100, 8);
    CHECK(diag_q_push(&g_dq_lo, sim2_grant, sizeof sim2_grant, 1));
    decode_worker(NULL);
    CHECK(parsed == 3 && parsed_codes[0] == 0xB0C2 && parsed_time[1] == 201 && parsed_time[2] == 100);
    CHECK(g_dq_lo.stats.epoch_dropped == 1);
    CHECK(!g_grants_by_sim[0][0].valid && g_grants_by_sim[1][0].valid);

    reset();
    g_grants_by_sim[0][1].valid = g_grants_by_sim[1][1].valid = 1;
    CHECK(enqueue(0xB885, 100, 0, 0));
    CHECK(enqueue(0xB823, 200, 20, 635000));
    CHECK(enqueue(0xB885, 201, 0, 0));
    decode_worker(NULL);
    CHECK(parsed == 2 && parsed_codes[1] == 0xB885 && parsed_time[1] == 201);
    CHECK(!g_grants_by_sim[0][1].valid && g_grants_by_sim[1][1].valid);

    reset();
    CHECK(enqueue(0xB884, 100, 0, 0));
    CHECK(enqueue(0xB823, 200, 20, 635000));
    CHECK(enqueue(0xB884, 201, 0, 0));
    decode_worker(NULL);
    CHECK(parsed == 2 && parsed_codes[0] == 0xB823 && parsed_codes[1] == 0xB884);
    CHECK(parsed_pci[1] == 20 && parsed_time[1] == 201);
    CHECK(g_dq_lo.stats.epoch_dropped == 1 && g_dq_lo.stats.dropped == 1);

    reset();
    CHECK(enqueue(0xB884, 100, 0, 0));
    CHECK(enqueue(0xB823, 200, 10, 627264));
    decode_worker(NULL);
    CHECK(parsed == 2 && parsed_time[1] == 100 && g_dq_lo.stats.epoch_dropped == 0);

    reset();
    CHECK(enqueue(0xB884, 0, 0, 0));
    CHECK(enqueue(0xB884, 200, 0, 0));
    CHECK(enqueue(0xB823, 200, 20, 635000));
    CHECK(enqueue(0xB884, 201, 0, 0));
    decode_worker(NULL);
    CHECK(parsed == 2 && parsed_time[1] == 201 && g_dq_lo.stats.epoch_dropped == 2);

    reset();
    CHECK(enqueue(0xB823, 0, 20, 635000));
    CHECK(enqueue(0xB884, 300, 0, 0));
    decode_worker(NULL);
    CHECK(parsed == 1 && g_dq_lo.stats.epoch_dropped == 1);
    reset();
    CHECK(enqueue(0xB823, 0, 20, 635000));
    CHECK(enqueue(0xB823, 400, 20, 635000));
    CHECK(enqueue(0xB884, 399, 0, 0));
    CHECK(enqueue(0xB884, 401, 0, 0));
    decode_worker(NULL);
    CHECK(parsed == 3 && parsed_time[2] == 401 && g_dq_lo.stats.epoch_dropped == 1);
    /* A new collector worker must not inherit the preceding timestamp boundary. */
    CHECK(enqueue(0xB884, 1, 0, 0));
    decode_worker(NULL);
    CHECK(parsed == 4 && parsed_time[3] == 1);

    reset();
    for (int i = 0; i < DIAG_Q_SLOTS; i++) CHECK(enqueue(0xB884, (uint64_t)(10 + i), 0, 0));
    CHECK(!enqueue(0xB884, 199, 0, 0));
    struct diag_q_item item;
    const int kept = 16;
    const int stale = DIAG_Q_SLOTS - kept;
    for (int i = 0; i < kept; i++) CHECK(diag_q_pop(&g_dq_lo, &item));
    for (int i = 0; i < kept; i++) CHECK(enqueue(0xB884, (uint64_t)(201 + i), 0, 0));
    CHECK(enqueue(0xB823, 200, 20, 635000));
    decode_worker(NULL);
    CHECK(parsed == (unsigned)(1 + kept) && parsed_codes[0] == 0xB823 && parsed_time[1] == 201 && parsed_time[kept] == (uint64_t)(200 + kept));
    CHECK(g_dq_lo.stats.epoch_dropped == (unsigned long)stale && g_dq_lo.stats.dropped == (unsigned long)(stale + 1));
    CHECK(g_dq_lo.stats.dropped_bytes == (unsigned long)(stale + 1) * 18 && diag_q_empty(&g_dq_lo));

    /* A -> B -> A must not reuse A's pre-handover cumulative baseline. */
    reset();
    CHECK(enqueue_pdsch(1000, 1));
    decode_worker(NULL);
    CHECK(g_pd_t == 1000 && g_pd_base[0].pbytes == 1000 && emitted == 0);
    CHECK(enqueue(0xB823, 1100, 20, 635000));
    CHECK(enqueue(0xB823, 1200, 10, 627264));
    CHECK(enqueue_pdsch(2000, 3));
    decode_worker(NULL);
    CHECK(g_pd_t == 2000 && g_pd_base[0].pbytes == 3000 && emitted == 0);
    CHECK(enqueue_pdsch(3000, 4));
    decode_worker(NULL);
    CHECK(emitted == 1 && g_pd_base[0].pbytes == 4000);
    /* A transition on SIM 1 must not discard an older SIM 2 measurement. */
    reset();
    uint8_t sim2_sample[12] = {12, 0, 0x84, 0xB8};
    put_le(sim2_sample + 4, 100, 8);
    CHECK(diag_q_push(&g_dq_lo, sim2_sample, sizeof sim2_sample, 1));
    CHECK(enqueue(0xB823, 200, 20, 635000));
    decode_worker(NULL);
    CHECK(parsed == 2 && parsed_time[1] == 100 && g_dq_lo.stats.epoch_dropped == 0);
    /* Interleaved identical cell identities still keep separate PDSCH baselines. */
    reset();
    CHECK(enqueue_pdsch(1000, 1));
    decode_worker(NULL);
    g_cur_sim = 1;
    CHECK(g_pd_t == 0 && g_pd_base[0].pbytes == 0);
    uint8_t pdsch[12 + 20 + 72] = {0};
    CHECK(enqueue_pdsch(1500, 10));
    struct diag_q_item queued;
    CHECK(diag_q_pop(&g_dq_lo, &queued));
    memcpy(pdsch, queued.data, queued.len);
    CHECK(diag_q_push(&g_dq_lo, pdsch, queued.len, 1));
    decode_worker(NULL);
    CHECK(g_pd_t == 1500 && g_pd_base[0].pbytes == 10000 && emitted == 0);
    g_cur_sim = 0;
    CHECK(g_pd_t == 1000 && g_pd_base[0].pbytes == 1000);
    CHECK(enqueue_pdsch(2000, 2));
    decode_worker(NULL);
    CHECK(emitted == 1 && g_pd_base[0].pbytes == 2000);
    g_cur_sim = 1;
    CHECK(g_pd_t == 1500 && g_pd_base[0].pbytes == 10000);
    /* Untagged records have their own serving identity, epoch and counters. */
    reset();
    uint8_t unknown_cell[18] = {18, 0, 0x23, 0xB8};
    put_le(unknown_cell + 4, 200, 8);
    put_le(unknown_cell + 12, 99, 2);
    put_le(unknown_cell + 14, 640000, 4);
    CHECK(diag_q_push(&g_dq, unknown_cell, sizeof unknown_cell, DIAG_SIM_UNKNOWN));
    CHECK(enqueue(0xB884, 100, 0, 0));
    decode_worker(NULL);
    CHECK(parsed == 2 && parsed_pci[0] == 99 && parsed_pci[1] == 10);
    CHECK(g_dq_lo.stats.epoch_dropped == 0);
    CHECK(serving_by_sim[0].pci == 10 && serving_by_sim[1].pci == 10);
    CHECK(serving_by_sim[DIAG_SIM_UNKNOWN].pci == 99);
    reset();
    sim2_sample[0] = sizeof sim2_sample;
    CHECK(diag_q_push(&g_dq_lo, sim2_sample, sizeof sim2_sample, DIAG_SIM_UNKNOWN));
    CHECK(enqueue(0xB823, 200, 20, 635000));
    decode_worker(NULL);
    CHECK(parsed == 2 && parsed_time[1] == 100 && g_dq_lo.stats.epoch_dropped == 0);

    reset();
    CHECK(enqueue_pdsch(1000, 1));
    decode_worker(NULL);
    CHECK(enqueue_pdsch(1500, 10));
    CHECK(diag_q_pop(&g_dq_lo, &queued));
    memcpy(pdsch, queued.data, queued.len);
    CHECK(diag_q_push(&g_dq_lo, pdsch, queued.len, DIAG_SIM_UNKNOWN));
    decode_worker(NULL);
    CHECK(g_cur_sim == DIAG_SIM_UNKNOWN && g_pd_t == 1500 && g_pd_base[0].pbytes == 10000);
    g_cur_sim = 0;
    CHECK(g_pd_t == 1000 && g_pd_base[0].pbytes == 1000);
    CHECK(enqueue_pdsch(2000, 2));
    decode_worker(NULL);
    CHECK(g_cur_sim == 0 && g_pd_base[0].pbytes == 2000 && emitted == 1);
    return 0;
}
