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
#define EBUSY 16
#define EINVAL 22
#define ECANCELED 125
#define SIGCONT 18

static int g_mu, g_client = 7, g_cur_sim, g_in_rec;
static int64_t clock_ms = 100;
static int64_t mono_ms(void) { return clock_ms; }
static int64_t pkt_now_ms(void) { return clock_ms; }
static void emit_locked(const char *json) { (void)json; }
static void elog(const char *format, ...) { (void)format; }
static int (*p_health)(int, struct diag_dci_health *, int);
static int (*p_get_real_time_status)(int *);
static int (*p_vote_real_time)(int, int);
static int g_stop, g_dci_client_id, g_dci_client_rc, g_dci_setver_rc, g_dci_stream_rc, g_sim_tags;
static _Atomic(int) g_proc;
static _Atomic(int) g_dci_use_dev_node = 1;
static const char *diag_proc_name(int proc) { return proc ? "mdm" : "msm"; }
static void dci_vote_for_realtime(int client, int enable, const char *phase) {
    (void)client; (void)enable; (void)phase;
}
static void dci_register_signal_data(int client, const char *phase) { (void)client; (void)phase; }
static void dci_deregister_signal_data(int client, const char *phase) { (void)client; (void)phase; }
static unsigned g_dci_client_generation;
static int (*p_reg)(int *, uint16_t *, int, void *);
static int (*p_rel)(int *);
static int (*p_setver)(int, int);
static int (*p_stream)(void (*)(unsigned char *, int), void (*)(unsigned char *, int));
static int (*p_stream_proc)(int, void (*)(unsigned char *, int), void (*)(unsigned char *, int));
static void on_log(unsigned char *p, int n) { (void)p; (void)n; }
static void on_event(unsigned char *p, int n) { (void)p; (void)n; }
static pthread_mutex_t g_dci_client_mu;
static atomic_uint g_dci_channel_generation;
static int collector_depth, request_depth, client_depth, lock_errors;
static int create_calls, create_result, join_calls, timed_waits;
static void pthread_mutex_lock(int *m) {
    if (m == &g_mu) collector_depth++;
    else if (m == &g_dci_client_mu) client_depth++;
    else request_depth++;
}
static int pthread_mutex_trylock(int *m) {
    if (m != &g_dci_client_mu) { lock_errors++; return EBUSY; }
    if (client_depth) return EBUSY;
    client_depth++;
    return 0;
}
static void pthread_mutex_unlock(int *m) {
    int *depth = m == &g_mu ? &collector_depth : m == &g_dci_client_mu ? &client_depth : &request_depth;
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
#include "diag_health_reregister_under_test.inc"

static int released_calls, registered_calls, version_calls, stream_calls;
static int release_rc = DCI_OK, register_rc = DCI_OK, version_rc = DCI_OK, stream_rc = DCI_OK;
static int next_client = 8;
static int release_client(int *id) {
    released_calls++;
    if (client_depth != 1 || collector_depth || request_depth || *id < 0) lock_errors++;
    *id = -1;
    return release_rc;
}
static int register_client(int *id, uint16_t *list, int proc, void *signal) {
    registered_calls++;
    int expected_proc = registered_calls == 2 || !atomic_load(&g_dci_use_dev_node)
        ? atomic_load(&g_proc) : 1 - atomic_load(&g_proc);
    if (client_depth != 1 || collector_depth || request_depth || proc != expected_proc ||
        *list != 0xffff || *(int *)signal != SIGCONT) lock_errors++;
    *id = next_client;
    return register_rc;
}
static int set_version(int id, int version) {
    version_calls++;
    if (client_depth != 1 || collector_depth || id != next_client || version != 1) lock_errors++;
    return version_rc;
}
static int stream_client(int id, void (*log)(unsigned char *, int), void (*event)(unsigned char *, int)) {
    stream_calls++;
    if (client_depth != 1 || collector_depth || id != next_client || log != on_log || event != on_event) lock_errors++;
    return stream_rc;
}
static int stream_legacy(void (*log)(unsigned char *, int), void (*event)(unsigned char *, int)) {
    return stream_client(g_client, log, event);
}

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
    if (collector_depth || request_depth || client_depth != 1 || client != 7 || peripheral != 0 ||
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
        int before = released_calls;
        if (dci_reregister_client() != -EBUSY || released_calls != before || g_client != 7) vendor_errors++;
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
    p_rel = release_client;
    p_reg = register_client;
    p_setver = set_version;
    p_stream_proc = stream_client;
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

    /* Exercise the actual production helper, not the lifecycle test's stub. */
    g_client = g_dci_client_id = 7;
    g_health.valid = g_sim_tags = 1;
    release_rc = 1008;
    CHECK(dci_reregister_client() == 1008);
    CHECK(g_client == 7 && g_dci_client_id == 7 && !registered_calls && g_health.valid);
    CHECK(!client_depth && !g_dci_client_generation);
    release_rc = DCI_OK;
    register_rc = 1009;
    CHECK(dci_reregister_client() == 1009);
    CHECK(registered_calls == 2 && atomic_load(&g_proc) == 0);
    CHECK(g_client == -1 && g_dci_client_id == -1 && !g_health.valid && !g_sim_tags);
    CHECK(g_dci_client_generation == 1 && !version_calls && !stream_calls && !client_depth);
    register_rc = DCI_OK;
    next_client = -1;
    CHECK(dci_reregister_client() == -EINVAL && g_client == -1 && !stream_calls && !client_depth);
    next_client = 8;
    stream_rc = 1010;
    CHECK(dci_reregister_client() == 1010 && g_client == 8 && g_dci_stream_rc == 1010);
    CHECK(g_sim_tags && !client_depth && version_calls == 1 && stream_calls == 1);
    stream_rc = DCI_OK;
    p_stream_proc = NULL;
    p_stream = stream_legacy;
    p_setver = NULL;
    g_health.valid = 1;
    CHECK(dci_reregister_client() == DCI_OK && g_client == 8 && !g_health.valid);
    CHECK(!g_sim_tags && g_dci_setver_rc == -2 && !client_depth);
    p_setver = set_version;
    version_rc = 1008;
    CHECK(dci_reregister_client() == DCI_OK && !g_sim_tags && g_dci_setver_rc == 1008);
    CHECK(!client_depth && g_client == 8);
    atomic_store(&g_dci_use_dev_node, 0);
    atomic_store(&g_proc, 0);
    CHECK(dci_reregister_client() == DCI_OK && atomic_load(&g_proc) == 0 && !vendor_errors);
    int released_before = released_calls;
    g_stop = 1;
    CHECK(dci_reregister_client() == -ECANCELED && released_before == released_calls && !client_depth);
    g_stop = 0;
    p_reg = NULL;
    CHECK(dci_reregister_client() == -2 && released_before == released_calls && !client_depth);
    CHECK(!lock_errors && !collector_depth && !request_depth);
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
