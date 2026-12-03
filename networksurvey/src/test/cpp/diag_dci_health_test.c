/* Execute production sampler/status code with controlled OS/vendor substitutes. */
#include <stdint.h>
#include <stddef.h>
#include <stdarg.h>
#include "../../main/cpp/diag_dci_health.h"
#include "../../main/cpp/diag_queue.h"
#include "../../main/cpp/diag_recovery.h"
#ifndef DIAG_QUEUE_HOST_DLL
#include <stdio.h>
#include <stdatomic.h>
#define HEALTH_EXPORT
#else
int snprintf(char *, size_t, const char *, ...);
int _vsnprintf(char *, size_t, const char *, va_list);
#define vsnprintf _vsnprintf
int _fltused;
typedef _Atomic(long long) atomic_llong;
typedef _Atomic(unsigned) atomic_uint;
#define ATOMIC_VAR_INIT(v) (v)
#define atomic_load(p) __c11_atomic_load(p, __ATOMIC_SEQ_CST)
#define atomic_store(p, v) __c11_atomic_store(p, v, __ATOMIC_SEQ_CST)
#define HEALTH_EXPORT __declspec(dllexport)
#endif
#define CHECK(c) do { if (!(c)) return __LINE__; } while (0)

#define pthread_mutex_t health_test_mutex_t
#define pthread_cond_t health_test_cond_t
#define pthread_t health_test_thread_t
#define timespec health_test_timespec
typedef int pthread_mutex_t;
typedef int pthread_cond_t;
typedef int pthread_t;
struct timespec { long long tv_sec, tv_nsec; };
#define PTHREAD_MUTEX_INITIALIZER 0
#define PTHREAD_COND_INITIALIZER 0
#define CLOCK_REALTIME 0
#define DCI_OK 1001

static int g_mu, g_client = 7, g_cur_sim, g_in_rec;
static int64_t clock_ms = 100;
static int64_t mono_ms(void) { return clock_ms; }
static int64_t pkt_now_ms(void) { return clock_ms; }
static void emit_locked(const char *json) { (void)json; }
static void elog(const char *format, ...) { (void)format; }
static int (*p_health)(int, struct diag_dci_health *, int);
static atomic_uint g_dci_channel_generation;
static int collector_depth, request_depth, lock_errors;
static int create_calls, create_result, join_calls, timed_waits;
static void pthread_mutex_lock(int *m) {
    if (m == &g_mu) collector_depth++;
    else request_depth++;
}
static void pthread_mutex_unlock(int *m) {
    int *depth = m == &g_mu ? &collector_depth : &request_depth;
    if (--*depth < 0) lock_errors++;
}
static void pthread_cond_signal(int *c) { (void)c; }
static void pthread_cond_wait(int *c, int *m);
static int clock_gettime(int clock, struct timespec *t) {
    (void)clock;
    t->tv_sec = clock_ms / 1000;
    t->tv_nsec = (clock_ms % 1000) * 1000000;
    return 0;
}
static void pthread_cond_timedwait(int *c, int *m, const struct timespec *until) {
    (void)c; (void)m;
    if (until->tv_nsec < 0 || until->tv_nsec >= 1000000000) lock_errors++;
    clock_ms = until->tv_sec * 1000 + until->tv_nsec / 1000000;
    timed_waits++;
}
static int pthread_create(int *thread, void *attr, void *(*entry)(void *), void *arg) {
    (void)attr; (void)entry; (void)arg;
    *thread = 1;
    create_calls++;
    return create_result;
}
static int pthread_join(int thread, void *result) {
    (void)thread; (void)result;
    join_calls++;
    return 0;
}

#include "diag_health_json_under_test.inc"
#include "diag_health_state_under_test.inc"
#include "diag_health_worker_under_test.inc"

static void pthread_cond_wait(int *c, int *m) { (void)c; (void)m; g_health_exit = 1; }
static int contains(const char *line, const char *needle) {
    for (; *line; line++) {
        size_t i = 0;
        while (needle[i] && needle[i] == line[i]) i++;
        if (!needle[i]) return 1;
    }
    return 0;
}
static void snapshot(struct jb *j) {
    pthread_mutex_lock(&g_mu);
    jb_init(j, "status");
    dci_health_status_locked(j, mono_ms());
    jb_add(j, "}");
    pthread_mutex_unlock(&g_mu);
}

static struct diag_dci_health vendor_sample = {3, 4, 100, 200, 0};
static int vendor_rc = DCI_OK, vendor_calls, vendor_errors, probe_inflight;
static int queries_left = 1;
static int64_t previous_call, shortest_interval;

static int vendor_query(int client, struct diag_dci_health *sample, int peripheral) {
    vendor_calls++;
    if (collector_depth || request_depth || client != 7 || peripheral != 0 ||
        sample->reset_status || sample->log_dropped || sample->event_dropped ||
        sample->log_received || sample->event_received) vendor_errors++;
    if (previous_call) {
        int64_t interval = clock_ms - previous_call;
        if (!shortest_interval || interval < shortest_interval) shortest_interval = interval;
    }
    previous_call = clock_ms;
    clock_ms += 25;
    if (probe_inflight) {
        /* The control path can publish status and enqueue more work while the
         * vendor call is in progress. Neither operation makes a vendor call. */
        struct jb j;
        snapshot(&j);
        if (!contains(j.b, "\"inflight_ms\":25")) vendor_errors++;
        dci_health_request(DCI_HEALTH_BEFORE_RECOVERY);
        dci_health_request(DCI_HEALTH_AFTER_RECOVERY);
    }
    *sample = vendor_sample;
    if (--queries_left == 0) g_health_exit = 1;
    return vendor_rc;
}

static void run_queries(int count) {
    queries_left = count;
    previous_call = shortest_interval = 0;
    g_health_exit = 0;
    g_health_pending = DCI_HEALTH_PERIODIC;
    dci_health_worker(NULL);
}

HEALTH_EXPORT int test_diag_dci_health(void) {
    struct jb j;
    CHECK(sizeof(struct diag_dci_health) == 20);
    CHECK(offsetof(struct diag_dci_health, reset_status) == 16);
    snapshot(&j);
    CHECK(contains(j.b, "\"available\":false") && !contains(j.b, "\"dci_router_log_drops\""));
    dci_health_start();
    dci_health_request(DCI_HEALTH_PERIODIC);
    dci_health_stop();
    CHECK(!create_calls && !g_health_pending && !join_calls);

    p_health = vendor_query;
    g_health.available = 1;
    g_client = -1;
    dci_health_start();
    CHECK(!create_calls);
    g_client = 7;
    create_result = 11;
    dci_health_start();
    CHECK(create_calls == 1 && !g_health_started && !g_health_pending);
    create_result = 0;
    dci_health_start();
    dci_health_start();
    CHECK(create_calls == 2 && g_health_started && g_health_pending == DCI_HEALTH_START);

    vendor_rc = 1008;
    run_queries(1);
    snapshot(&j);
    CHECK(!g_health.valid && g_health.failures == 1 && !contains(j.b, "\"dci_router_log_drops\""));
    CHECK(contains(j.b, "\"rc\":1008"));
    g_health.queries = g_health.failures = 0;
    vendor_calls = 0;
    vendor_rc = DCI_OK;
    probe_inflight = 1;
    run_queries(2);
    CHECK(vendor_calls == 2 && !vendor_errors && !lock_errors);
    CHECK(timed_waits > 0 && shortest_interval >= 5000);
    CHECK(g_health.valid && g_health.queries == 2 && !g_health.failures && g_health.duration_ms == 25);
    CHECK(g_health.reason_flags == (DCI_HEALTH_BEFORE_RECOVERY | DCI_HEALTH_AFTER_RECOVERY));
    CHECK(!atomic_load(&g_health_query_at) && !collector_depth && !request_depth);
    probe_inflight = 0;
    int before = vendor_calls;
    for (int i = 0; i < 100; i++) snapshot(&j);
    CHECK(vendor_calls == before && contains(j.b, "\"dci_router_log_drops\":3"));
    CHECK(contains(j.b, "\"dci_router_event_drops\":4") && contains(j.b, "\"log_received\":100"));

    int64_t sampled = g_health.sampled_at;
    vendor_rc = 1008;
    vendor_sample.log_received = 999;
    run_queries(1);
    snapshot(&j);
    CHECK(g_health.failures == 1 && g_health.counters.log_received == 100 && g_health.sampled_at == sampled);
    CHECK(contains(j.b, "\"rc\":1008") && contains(j.b, "\"log_received\":100"));
    vendor_rc = DCI_OK;
    vendor_sample = (struct diag_dci_health){0};
    run_queries(1);
    snapshot(&j);
    CHECK(g_health.counters.log_received == 0 && contains(j.b, "\"dci_router_log_drops\":0"));
    dci_health_stop();
    dci_health_stop();
    CHECK(join_calls == 1 && !g_health_started && !vendor_errors && !lock_errors);
    return 0;
}

#ifndef DIAG_QUEUE_HOST_DLL
int main(void) {
    int result = test_diag_dci_health();
    if (result) fprintf(stderr, "DCI health test failed at line %d\n", result);
    else puts("PASS DCI health: ABI, optional support, cached status, lock isolation, coalescing and failure retention");
    return result ? 1 : 0;
}
#endif
