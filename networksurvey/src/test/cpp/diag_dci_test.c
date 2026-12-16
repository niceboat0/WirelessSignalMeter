/* Runs production notification, health-query and event-callback functions with
 * deterministic vendor/OS substitutes. No phone, root or vendor binary needed. */
#include <stdint.h>
#include <stddef.h>
#include <stdarg.h>
#include <string.h>
#ifndef DIAG_QUEUE_HOST_DLL
#include <stdio.h>
#endif
#include "../../main/cpp/diag_event.h"
#include "../../main/cpp/diag_queue.h"
#include "../../main/cpp/diag_recovery.h"
#include "../../main/cpp/diag_dci_health.h"

#define CHECK(c) do { if (!(c)) return __LINE__; } while (0)
int snprintf(char *, size_t, const char *, ...);
int _vsnprintf(char *, size_t, const char *, va_list);
#define vsnprintf _vsnprintf
#ifdef DIAG_QUEUE_HOST_DLL
int _fltused;
typedef _Atomic(int) atomic_int;
typedef _Atomic(unsigned) atomic_uint;
typedef _Atomic(unsigned long) atomic_ulong;
typedef _Atomic(long long) atomic_llong;
#define ATOMIC_VAR_INIT(v) (v)
#define ATOMIC_INT_LOCK_FREE 2
#define memory_order_relaxed __ATOMIC_RELAXED
#define atomic_load(p) __c11_atomic_load(p, __ATOMIC_SEQ_CST)
#define atomic_store(p,v) __c11_atomic_store(p,v,__ATOMIC_SEQ_CST)
#define atomic_fetch_add(p,v) __c11_atomic_fetch_add(p,v,__ATOMIC_SEQ_CST)
#define atomic_store_explicit __c11_atomic_store
#define atomic_load_explicit __c11_atomic_load
#define atomic_fetch_add_explicit __c11_atomic_fetch_add
#define atomic_exchange_explicit __c11_atomic_exchange
#define DCI_EXPORT __declspec(dllexport)
#else
#include <stdatomic.h>
#undef vsnprintf
#define DCI_EXPORT
#endif

/* Keep substitutes separate from types exposed by a host libc's stdio.h. */
#define pthread_mutex_t dci_test_mutex_t
#define pthread_cond_t dci_test_cond_t
#define pthread_t dci_test_thread_t
#define ssize_t dci_test_ssize_t
typedef int pthread_mutex_t;
typedef int pthread_cond_t;
typedef int pthread_t;
typedef long long ssize_t;
#define PTHREAD_MUTEX_INITIALIZER 0
#define PTHREAD_COND_INITIALIZER 0
#define SI_USER 0
#define SI_TKILL -6
#define SI_QUEUE -1
#define SIGCONT 18
#define SA_SIGINFO 4
#define O_NONBLOCK 1
#define O_CLOEXEC 2
#define EINTR 4
#define CLOCK_REALTIME 0
#define DCI_OK 1001
#define EBUSY 16
#ifndef ENOENT
#define ENOENT 2
#endif
#define N_LIVE_BASE 7
#define LIVE_MASK_ADD_DETAILS 1
#define LIVE_MASK_ADD_OPTIONAL 2
#define LIVE_MASK_ADD_NR_BOOTSTRAP 16
typedef struct { int si_code, si_int; } siginfo_t;
struct sigaction { void (*sa_sigaction)(int, siginfo_t *, void *); int sa_flags, sa_mask; };
struct timespec { long long tv_sec, tv_nsec; };
static int g_mu, errno, g_stop, g_cur_sim, g_in_rec;
static atomic_int g_diag_recovery_attempts;
static atomic_int g_diag_recovery_last_rc;
static atomic_llong g_diag_recovery_last_ms, g_diag_recovery_silent_ms;
static atomic_ulong g_diag_recovery_callbacks, g_dci_callbacks;
static int lock_depth, vendor_under_lock, close_calls, pipe_failure, action_failure;
static int64_t clock_ms = 100;
static int64_t mono_ms(void) { return clock_ms; }
static int64_t pkt_now_ms(void) { return clock_ms; }
static void pthread_mutex_lock(int *m) { if (m == &g_mu) lock_depth++; }
static void pthread_mutex_unlock(int *m) { if (m == &g_mu) lock_depth--; }
static void pthread_cond_signal(int *c) { (void)c; }
static void sigemptyset(int *m) { *m = 0; }
static int pipe2(int *fds, int flags) {
    if (pipe_failure) { errno = 24; return -1; }
    if (flags != (O_NONBLOCK | O_CLOEXEC)) return -1;
    fds[0] = 3; fds[1] = 4; return 0;
}
static int close(int fd) { (void)fd; close_calls++; return 0; }
static int sigaction(int signo, struct sigaction *a, void *old) {
    (void)old;
    if (action_failure) { errno = 22; return -1; }
    return signo == SIGCONT && a->sa_flags == SA_SIGINFO ? 0 : -1;
}
static uint32_t pipe_records[64];
static unsigned pipe_count, pipe_read;
static ssize_t write(int fd, const void *data, size_t size) {
    if (fd < 0 || size != 4 || pipe_count == 64) { errno = 11; return -1; }
    pipe_records[pipe_count++] = *(const uint32_t *)data;
    return 4;
}
static ssize_t read(int fd, void *data, size_t size) {
    if (fd < 0 || pipe_read == pipe_count) { errno = 11; return -1; }
    size_t count = pipe_count - pipe_read;
    if (count > size / 4) count = size / 4;
    memcpy(data, pipe_records + pipe_read, count * 4);
    pipe_read += (unsigned)count;
    return (ssize_t)(count * 4);
}
static char emitted[8][8192];
static unsigned emitted_count;
static void emit_locked(const char *line) {
    if (emitted_count < 8) {
        size_t i = 0;
        while (line[i] && i < sizeof emitted[0] - 1) { emitted[emitted_count][i] = line[i]; i++; }
        emitted[emitted_count][i] = 0;
    }
    emitted_count++;
}
static int contains(const char *line, const char *needle) {
    for (; *line; line++) {
        size_t i = 0;
        while (needle[i] && needle[i] == line[i]) i++;
        if (!needle[i]) return 1;
    }
    return 0;
}
#include "diag_dci_util_under_test.inc"
#include "diag_dci_state_under_test.inc"
static atomic_ulong g_dci_signal_data_notifications;
#include "diag_dci_notify_under_test.inc"

static int fake_health_rc = DCI_OK, mutate_generation, health_calls;
static struct diag_dci_health fake_health = {3, 4, 100, 200, 0};
static int (*p_health)(int, struct diag_dci_health *, int);
static int (*p_get_real_time_status)(int *);
static int (*p_vote_real_time)(int, int);
static void dci_vote_for_realtime(int client, int enabled, const char *phase);
static int g_client = 7;
static int clock_gettime(int clock, struct timespec *t) { (void)clock; t->tv_sec = 1; t->tv_nsec = 0; return 0; }
static void pthread_cond_wait(int *c, int *m);
static void pthread_cond_timedwait(int *c, int *m, const struct timespec *t) {
    (void)c; (void)m; (void)t; clock_ms += 5000;
}
static atomic_int g_proc;
#include "diag_dci_health_under_test.inc"
static void pthread_cond_wait(int *c, int *m) { (void)c; (void)m; g_health_exit = 1; }
static int query_health(int client, struct diag_dci_health *s, int peripheral) {
    health_calls++;
    if (lock_depth) vendor_under_lock++;
    if (client != 7 || peripheral != 0 || s->reset_status) return 1008;
    *s = fake_health;
    if (mutate_generation) atomic_fetch_add(&g_dci_channel_generation, 1);
    g_health_exit = 1;
    clock_ms += 25;
    return fake_health_rc;
}
static void health_once(void) {
    g_health_exit = 0;
    g_health_pending = DCI_HEALTH_PERIODIC;
    dci_health_worker(NULL);
}

#include "diag_dci_drain_under_test.inc"
static atomic_ulong g_event_callbacks, g_event_packets, g_event_bad_frames;
static atomic_ulong g_event_extended, g_event_unknown_subscription;
static atomic_int g_events_enabled;
#include "diag_dci_event_under_test.inc"

static uint16_t g_codes[N_LIVE_BASE];
struct dci_mask_result { int count, batch_rc, accepted; };
static struct dci_mask_result g_base_mask, g_details_mask, g_nr_bootstrap_mask;
static int g_dci_support_rc, g_dci_support_mask, g_dci_stream_rc;
static int support_calls, stream_calls, base_calls, details_calls, optional_calls;
static int nr_bootstrap_calls;
static int support_result = DCI_OK, stream_result = DCI_OK, close_during_stream;
static int query_support(int proc, uint16_t *mask) { (void)proc; support_calls++; *mask = 2; return support_result; }
static int (*p_support)(int, uint16_t *) = query_support;
static int (*p_stream_proc)(int, void (*)(unsigned char *, int), void (*)(unsigned char *, int));
static int p_stream(void (*log)(unsigned char *, int), void (*event)(unsigned char *, int)) {
    (void)log; (void)event; stream_calls++;
    if (close_during_stream) {
        atomic_fetch_add(&g_dci_channel_generation, 1);
        atomic_store(&g_dci_channel, DIAG_CHANNEL_CLOSED);
    }
    return stream_result;
}
static void on_log(unsigned char *p, int len) { (void)p; (void)len; }
static int dci_enable_logs(uint16_t *codes, int count, struct dci_mask_result *status) {
    (void)codes;
    if (status) *status = (struct dci_mask_result){count, DCI_OK, count};
    base_calls++;
    return count;
}
static void dci_enable_live_details(void) { details_calls++; }
static void dci_enable_optional_live(void) { optional_calls++; }
static void dci_enable_nr_bootstrap(void) { nr_bootstrap_calls++; }
#include "diag_dci_reopen_under_test.inc"

static int restarting_status;
static int g_event_subscribe_rc, g_events_accepted;
static int g_dci_reregister_rc, g_dci_reregister_pending, reregister_calls, reregister_result = DCI_OK;
static int dci_reregister_client(void) { reregister_calls++; return reregister_result; }
static void elog(const char *format, ...) { (void)format; }
static void emit_status_locked(const char *state, int rc) {
    if (contains(state, "restarting") && rc == 7) restarting_status++;
}
static unsigned long diag_activity(void) { return atomic_load(&g_dci_callbacks); }
static int realtime_value, realtime_rc, realtime_votes;
static int read_realtime(int *value) {
    *value = realtime_value;
    return realtime_rc;
}
static int vote_realtime(int client, int enabled) {
    if (client == 7 && enabled) realtime_votes++;
    return DCI_OK;
}
static void dci_vote_for_realtime(int client, int enabled, const char *phase) {
    (void)phase;
    if (p_vote_real_time) p_vote_real_time(client, enabled);
}
#include "diag_dci_recover_under_test.inc"

static atomic_int g_dci_use_dev_node;
static atomic_llong g_log_start_ms, g_log_resume_ms;
static atomic_ulong g_log_inflight;
static int g_qmdl_mask_started = 1, g_qmdl_mask_exit, g_live_mask_queued;
static unsigned g_pending_live_mask;
static pthread_mutex_t g_qmdl_mask_mu;
static pthread_cond_t g_qmdl_mask_cond;
#include "diag_dci_buffer_under_test.inc"

static void (*mode_callback)(int);
static int watch_buffer(int proc, void (*notify)(int)) {
    if (proc || lock_depth) return 1008;
    mode_callback = notify;
    return DCI_OK;
}
static int drain_calls, drain_result = DCI_OK;
static int drain_buffer(int proc, int peripheral) {
    if (proc || peripheral || lock_depth) return 1008;
    drain_calls++;
    return drain_result;
}
static int test_buffer_delivery(void) {
    emitted_count = 0;
    g_stop = 0;
    g_client = 0; /* ID zero is valid on the reference phone. */
    atomic_store(&g_dci_channel_generation, 0);
    atomic_store(&g_dci_channel, DIAG_CHANNEL_UNKNOWN);
    atomic_store(&g_diag_recovery_attempts, 0);
    atomic_store(&g_proc, 0);
    atomic_store(&g_dci_callbacks, 0);
    g_dci_support_rc = g_dci_stream_rc = DCI_OK;
    g_dci_support_mask = 3;
    atomic_store(&g_dci_use_dev_node, 0);
    dci_buffer_watch();
    CHECK(!atomic_load(&g_buffer_watched) && !emitted_count);
    g_buffer_target = 1;
    dci_buffer_watch();
    CHECK(!atomic_load(&g_buffer_watched) && contains(emitted[0], "\"skip\":\"missing_api\""));
    p_dci_watch = watch_buffer;
    p_dci_drain = drain_buffer;
    atomic_store(&g_dci_use_dev_node, 1);
    dci_buffer_watch();
    CHECK(!mode_callback);
    atomic_store(&g_dci_use_dev_node, 0);
    atomic_store(&g_proc, 1);
    dci_buffer_watch();
    CHECK(!mode_callback);
    atomic_store(&g_proc, 0);
    g_dci_support_mask = 1;
    dci_buffer_watch();
    CHECK(!mode_callback && contains(emitted[3], "\"skip\":\"no_mpss\""));
    emitted_count = 0;
    g_dci_support_mask = 3;
    dci_buffer_watch();
    CHECK(mode_callback && atomic_load(&g_buffer_watched) && atomic_load(&g_buffer_mode) == -1);
    mode_callback(2);
    dci_buffer_observe_locked(100);
    CHECK(emitted_count == 2 && contains(emitted[1], "\"buffer_mode\":2"));
    dci_schedule_drain(10000);
    CHECK(!g_pending_drain.callbacks);
    atomic_store(&g_dci_callbacks, 129214);
    atomic_store(&g_log_start_ms, 10000);
    dci_schedule_drain(11999);
    CHECK(!g_pending_drain.callbacks);
    g_pending_live_mask = LIVE_MASK_ADD_DETAILS;
    dci_schedule_drain(12000);
    CHECK(!g_pending_drain.callbacks);
    g_pending_live_mask = 0;
    atomic_store(&g_health_query_at, 11999);
    dci_schedule_drain(12000);
    CHECK(!g_pending_drain.callbacks);
    atomic_store(&g_health_query_at, 0);
    dci_schedule_drain(12000);
    CHECK(g_pending_drain.callbacks == 129214 && !g_live_mask_queued);
    struct dci_drain_ticket ticket = g_pending_drain;
    g_pending_drain.callbacks = 0;
    clock_ms = 12000;
    atomic_store(&g_log_inflight, 1);
    dci_send_drain(ticket);
    atomic_store(&g_log_inflight, 0);
    atomic_store(&g_diag_recovery_attempts, 1);
    dci_send_drain(ticket);
    atomic_store(&g_diag_recovery_attempts, 0);
    atomic_store(&g_dci_channel, DIAG_CHANNEL_CLOSED);
    dci_send_drain(ticket);
    atomic_store(&g_dci_channel, DIAG_CHANNEL_OPEN);
    CHECK(!drain_calls);
    dci_send_drain(ticket);
    CHECK(drain_calls == 1 && emitted_count == 3 && contains(emitted[2], "\"phase\":\"request\""));
    dci_schedule_drain(17001);
    CHECK(!g_pending_drain.callbacks);
    dci_buffer_observe_locked(12001);
    CHECK(emitted_count == 3);
    atomic_store(&g_log_resume_ms, 12026);
    atomic_store(&g_log_start_ms, 12026);
    atomic_store(&g_dci_callbacks, 129215);
    dci_buffer_observe_locked(13000);
    CHECK(emitted_count == 4 && contains(emitted[3], "\"resume_after_ms\":26"));
    dci_schedule_drain(15000);
    CHECK(!g_pending_drain.callbacks);
    dci_schedule_drain(17000);
    CHECK(g_pending_drain.callbacks == 129215);
    clock_ms = 17001;
    atomic_store(&g_dci_callbacks, 129216);
    dci_send_drain(g_pending_drain);
    CHECK(drain_calls == 1);
    g_pending_drain.callbacks = 0;
    atomic_store(&g_log_start_ms, 20000);
    dci_schedule_drain(22000);
    clock_ms = 22000;
    atomic_fetch_add(&g_dci_channel_generation, 1);
    dci_send_drain(g_pending_drain);
    CHECK(drain_calls == 1);
    g_pending_drain.callbacks = 0;
    dci_schedule_drain(22001);
    atomic_store(&g_dci_callbacks, 129217);
    atomic_store(&g_log_start_ms, 25000);
    dci_schedule_drain(27000);
    clock_ms = 27000;
    dci_send_drain(g_pending_drain);
    CHECK(drain_calls == 2);
    atomic_store(&g_log_resume_ms, 32001);
    atomic_store(&g_dci_callbacks, 129218);
    dci_buffer_observe_locked(32500);
    CHECK(emitted_count == 6 && contains(emitted[5], "\"phase\":\"timeout\""));
    g_pending_drain.callbacks = 0;
    atomic_store(&g_log_start_ms, 32001);
    clock_ms = 34001;
    dci_schedule_drain(clock_ms);
    drain_result = 1008;
    dci_send_drain(g_pending_drain);
    CHECK(drain_calls == 3 && !g_drain_sent_at && atomic_load(&g_drain_rejected));
    CHECK(!dci_drain_due(g_pending_drain, 34002));
    return 0;
}

DCI_EXPORT int test_diag_dci(void) {
    CHECK(!diag_direct_compat(0) && diag_preferred_proc(0) == 0);
    CHECK(diag_rebuild_proc(0, 0) == 0 && diag_rebuild_proc(0, 1) == 1);
    CHECK(diag_direct_compat(1) && diag_preferred_proc(1) == 1);
    CHECK(diag_rebuild_proc(1, 1) == 0 && diag_rebuild_proc(1, 0) == 1);
    CHECK(diag_direct_compat(-1) && diag_preferred_proc(-1) == 1);
    pipe_failure = 1;
    dci_start_notifications();
    CHECK(g_dci_notice_rc == -24 && g_dci_notice_pipe[0] == -1);
    pipe_failure = 0; action_failure = 1;
    dci_start_notifications();
    CHECK(g_dci_notice_rc == -22 && close_calls == 2 && g_dci_notice_pipe[1] == -1);
    action_failure = 0;
    dci_start_notifications();
    CHECK(!g_dci_notice_rc);
    siginfo_t info = {SI_USER, 0x20002};
    errno = 123;
    dci_channel_signal(SIGCONT, &info, NULL);
    CHECK(errno == 123 && !pipe_count);
    info.si_code = SI_QUEUE; info.si_int = 0x20004; /* LPASS does not close MPSS */
    dci_channel_signal(SIGCONT, &info, NULL);
    CHECK(!dci_drain_notifications() && atomic_load(&g_dci_channel) == DIAG_CHANNEL_UNKNOWN);
    info.si_int = 0x20002;
    dci_channel_signal(SIGCONT, &info, NULL);
    CHECK(dci_drain_notifications() && atomic_load(&g_dci_channel) == DIAG_CHANNEL_CLOSED);
    CHECK(g_dci_closes == 1 && atomic_load(&g_dci_closed_at) == 100);
    clock_ms = 200;
    dci_channel_signal(SIGCONT, &info, NULL);
    CHECK(!dci_drain_notifications() && atomic_load(&g_dci_closed_at) == 100);
    info.si_int = 0x10002;
    dci_channel_signal(SIGCONT, &info, NULL);
    CHECK(dci_drain_notifications() && atomic_load(&g_dci_channel) == DIAG_CHANNEL_OPEN && g_dci_reopen_pending);
    info.si_int = 0x20002;
    dci_channel_signal(SIGCONT, &info, NULL);
    info.si_int = 0x10002;
    dci_channel_signal(SIGCONT, &info, NULL);
    CHECK(dci_drain_notifications() && g_dci_opens == 2 && g_dci_closes == 2);
    for (unsigned i = 0; i < 65; i++) dci_channel_signal(SIGCONT, &info, NULL);
    CHECK(atomic_load(&g_dci_notice_overflow));
    dci_drain_notifications();
    CHECK(atomic_load(&g_dci_channel) == DIAG_CHANNEL_UNKNOWN && !g_dci_reopen_pending);
    CHECK(g_dci_notice_overflows == 1 && !lock_depth);
    dci_health_request(DCI_HEALTH_CHANNEL);
    CHECK(!g_health_pending); /* unsupported/unavailable worker is optional */

    atomic_store(&g_dci_channel, DIAG_CHANNEL_CLOSED);
    dci_resubscribe_open();
    CHECK(!support_calls && !stream_calls && !base_calls);
    atomic_store(&g_dci_channel, DIAG_CHANNEL_OPEN);
    support_result = 1008; /* optional support query failure does not block masks */
    atomic_store(&g_live_requested, LIVE_MASK_ADD_DETAILS | LIVE_MASK_ADD_OPTIONAL);
    dci_resubscribe_open();
    CHECK(support_calls == 1 && stream_calls == 1 && base_calls == 1 && details_calls == 1 && optional_calls == 1);
    stream_result = 1008;
    dci_resubscribe_open();
    CHECK(base_calls == 1 && details_calls == 1);
    stream_result = DCI_OK; close_during_stream = 1;
    dci_resubscribe_open();
    CHECK(details_calls == 1 && optional_calls == 1); /* superseded open */
    atomic_store(&g_dci_channel, DIAG_CHANNEL_OPEN);
    int previous_support_calls = support_calls;
    g_stop = 1;
    dci_resubscribe_open();
    CHECK(stream_calls == 3 && support_calls == previous_support_calls);
    g_stop = 0;
    close_during_stream = 0;
    atomic_store(&g_dci_channel, DIAG_CHANNEL_OPEN);
    atomic_store(&g_live_requested, LIVE_MASK_ADD_NR_BOOTSTRAP);
    dci_resubscribe_open();
    CHECK(nr_bootstrap_calls == 1);
    atomic_store(&g_live_requested, LIVE_MASK_ADD_DETAILS | LIVE_MASK_ADD_OPTIONAL);

    p_health = query_health;
    emitted_count = 0;
    health_once();
    CHECK(g_health.valid && g_health.queries == 1 && !g_health.failures);
    CHECK(g_health.counters.log_received == 100 && g_health.duration_ms == 25 && !vendor_under_lock);
    CHECK(contains(emitted[0], "\"delta_valid\":false") && contains(emitted[0], "\"reset_requested\":false"));
    struct jb health_status;
    for (int i = 0; i < 100; i++) {
        jb_init(&health_status, "status");
        dci_health_status_locked(&health_status, mono_ms());
        jb_add(&health_status, "}");
    }
    CHECK(health_calls == 1 && contains(health_status.b, "\"reason_flags\":2"));
    CHECK(contains(health_status.b, "\"dci_router_log_drops\":3"));
    CHECK(contains(health_status.b, "\"dci_router_event_drops\":4"));
    fake_health.log_dropped += 2; fake_health.log_received += 20;
    emitted_count = 0;
    health_once();
    CHECK(contains(emitted[0], "\"log_drop_delta\":2") && contains(emitted[0], "\"log_receive_delta\":20"));
    fake_health_rc = 1008;
    health_once();
    CHECK(g_health.failures == 1 && g_health.counters.log_received == 120 && g_health.rc == 1008);
    fake_health_rc = DCI_OK; fake_health.log_received = 1;
    emitted_count = 0;
    health_once();
    CHECK(contains(emitted[0], "\"delta_valid\":false") && g_health.counters.log_received == 1);
    atomic_fetch_add(&g_dci_channel_generation, 1);
    fake_health.log_received = 2;
    emitted_count = 0;
    health_once();
    CHECK(contains(emitted[0], "\"delta_valid\":false"));
    mutate_generation = 1;
    emitted_count = 0;
    health_once();
    CHECK(contains(emitted[0], "\"delta_valid\":false") && !atomic_load(&g_health_query_at));

    /* #113: recovery never restarts diag-router by itself. A confirmed closed
     * modem is not rebuilt either, even after the CLOSED grace period. */
    g_health_started = 1;
    g_health_pending = 0;
    int previous_base_calls = base_calls;
    int previous_register = reregister_calls;
    int previous_restarting = restarting_status;
    atomic_store(&g_dci_channel, DIAG_CHANNEL_CLOSED);
    emitted_count = 0;
    dci_resubscribe_base(1);
    CHECK(reregister_calls == previous_register && base_calls == previous_base_calls + 1 && !g_stop);
    CHECK(contains(emitted[0], "\"channel\":\"closed\""));
    CHECK(g_health_pending == (DCI_HEALTH_BEFORE_RECOVERY | DCI_HEALTH_AFTER_RECOVERY));
    /* A silent open channel rebuilds the DCI client in place: the collector
     * keeps running and the masks are restored, with no router restart. */
    atomic_store(&g_dci_channel, DIAG_CHANNEL_OPEN);
    emitted_count = 0;
    dci_resubscribe_base(1);
    CHECK(reregister_calls == previous_register + 1 && g_dci_reregister_rc == DCI_OK && !g_stop);
    CHECK(base_calls == previous_base_calls + 2 && restarting_status == previous_restarting);
    CHECK(contains(emitted[0], "\"action\":\"reregister\""));
    /* A completed rebuild is not repeated at attempt 2. */
    emitted_count = 0;
    dci_resubscribe_base(2);
    CHECK(reregister_calls == previous_register + 1 && base_calls == previous_base_calls + 3);
    CHECK(contains(emitted[0], "\"action\":\"resubscribe\""));
    /* An unknown channel state is treated like an open one. */
    atomic_store(&g_dci_channel, DIAG_CHANNEL_UNKNOWN);
    dci_resubscribe_base(1);
    CHECK(reregister_calls == previous_register + 2 && !g_stop && base_calls == previous_base_calls + 4);
    /* Replay the OnePlus log: received LTE traffic, then eight quiet seconds
     * during NR registration. Keep this client alive and restore every live scope. */
    atomic_store(&g_dci_callbacks, 1581);
    atomic_store(&g_diag_recovery_callbacks, 1581);
    int previous_details = details_calls, previous_optional = optional_calls;
    previous_base_calls = base_calls;
    previous_register = reregister_calls;
    emitted_count = 0;
    atomic_store(&g_dci_channel, DIAG_CHANNEL_OPEN);
    dci_resubscribe_base(1);
    CHECK(reregister_calls == previous_register && !g_stop && base_calls == previous_base_calls + 1);
    CHECK(details_calls == previous_details + 1 && optional_calls == previous_optional + 1);
    CHECK(contains(emitted[0], "\"action\":\"resubscribe\"") &&
          contains(emitted[0], "\"callbacks\":1581"));
    atomic_store(&g_dci_channel, DIAG_CHANNEL_UNKNOWN);
    int previous_stream = stream_calls;
    dci_resubscribe_base(2);
    CHECK(stream_calls == previous_stream + 1);
    CHECK(reregister_calls == previous_register && !g_stop && base_calls == previous_base_calls + 2);
    /* A failed re-registration hands over to a fresh collector process
     * (status "restarting" rc 7); the modem and the router are left alone. */
    atomic_store(&g_dci_callbacks, 0);
    atomic_store(&g_diag_recovery_callbacks, 0);
    atomic_store(&g_dci_channel, DIAG_CHANNEL_OPEN);
    reregister_result = 1001 + 1;
    previous_base_calls = base_calls;
    previous_restarting = restarting_status;
    dci_resubscribe_base(1);
    CHECK(reregister_calls == previous_register + 1 && g_stop && restarting_status == previous_restarting + 1);
    CHECK(base_calls == previous_base_calls);
    g_stop = 0;
    /* An in-flight health query defers rebuilding without stopping or waiting. */
    reregister_result = -EBUSY;
    previous_base_calls = base_calls;
    previous_register = reregister_calls;
    dci_resubscribe_base(1);
    CHECK(!g_stop && g_dci_reregister_pending && reregister_calls == previous_register + 1);
    CHECK(base_calls == previous_base_calls + 1);
    /* The second attempt finishes that deferred rebuild. */
    reregister_result = DCI_OK;
    dci_resubscribe_base(2);
    CHECK(!g_stop && !g_dci_reregister_pending && reregister_calls == previous_register + 2);
    CHECK(base_calls == previous_base_calls + 2);
    atomic_store(&g_dci_callbacks, 1581);
    atomic_store(&g_diag_recovery_callbacks, 1581);
    int previous_nr_bootstrap = nr_bootstrap_calls;
    previous_details = details_calls;
    atomic_store(&g_live_requested, LIVE_MASK_ADD_NR_BOOTSTRAP);
    dci_resubscribe_base(1);
    CHECK(nr_bootstrap_calls == previous_nr_bootstrap + 1 && details_calls == previous_details && !g_stop);
    g_health_started = 0;

    uint8_t events[] = {0x0b, 0, 0xa1, 0x21, 0x54, 0x24, 0xe8, 0x11, 0xf0, 0xa9, 0x13, 1, 5,
        0x98, 1, 0, 0, 2, 0, 0, 0, 0xfe, 0xff, 0xff, 0xff,
        0x0b, 0, 0xa1, 0x21, 0x54, 0x24, 0xe8, 0x11, 0xf0, 0xa9, 0x13, 1, 5};
    emitted_count = 0;
    on_event(events, sizeof events);
    CHECK(!emitted_count && !atomic_load(&g_event_packets)); /* disabled */
    atomic_store(&g_events_enabled, 1);
    on_event(events, sizeof events);
    CHECK(emitted_count == 2 && atomic_load(&g_event_packets) == 2);
    CHECK(contains(emitted[0], "\"sim\":0") && contains(emitted[0], "\"dci_source\":\"untagged\""));
    CHECK(contains(emitted[1], "\"sim\":2") && contains(emitted[1], "\"dci_source\":\"tagged\""));
    events[17] = 7;
    emitted_count = 0;
    on_event(events, sizeof events);
    CHECK(emitted_count == 2 && contains(emitted[1], "\"sim\":0") && contains(emitted[1], "\"subscription_id\":7"));
    CHECK(contains(emitted[1], "\"dci_source\":\"unsupported\""));
    CHECK(atomic_load(&g_event_unknown_subscription) == 1);
    on_event(events, sizeof events - 1);
    CHECK(atomic_load(&g_event_packets) == 5 && atomic_load(&g_event_bad_frames) == 1);
    /* Bad inner length, intact outer length. Both neighbours must survive. */
    uint8_t mixed[] = {4, 0, 0x47, 0x86, 1, 0,
                       4, 0, 0x47, 0xa6, 2, 0,
                       4, 0, 0x47, 0x86, 3, 0};
    emitted_count = 0;
    on_event(mixed, sizeof mixed);
    CHECK(atomic_load(&g_event_packets) == 7 && atomic_load(&g_event_bad_frames) == 2);
    CHECK(emitted_count == 3 && contains(emitted[0], "\"time_raw\":1") &&
          contains(emitted[1], "\"offset\":6") && contains(emitted[2], "\"time_raw\":3"));
    mixed[6] = 99; /* Lost boundary: never scan the remaining payload. */
    on_event(mixed, sizeof mixed);
    CHECK(atomic_load(&g_event_packets) == 8 && atomic_load(&g_event_bad_frames) == 3);
    g_client = 7;
    p_health = query_health;
    fake_health_rc = DCI_OK;
    mutate_generation = 0;
    p_get_real_time_status = read_realtime;
    p_vote_real_time = vote_realtime;
    for (int i = 0; i < 3; i++) {
        realtime_value = i == 0;
        realtime_rc = i == 1 ? 1008 : DCI_OK;
        g_health_exit = 0;
        g_health_pending = DCI_HEALTH_BEFORE_RECOVERY;
        dci_health_worker(NULL);
        CHECK(realtime_votes == (i == 2));
    }
    CHECK(!lock_depth);
    return test_buffer_delivery();
}

#ifndef DIAG_QUEUE_HOST_DLL
int main(void) {
    int result = test_diag_dci();
    if (result) fprintf(stderr, "diag_dci_test failed at line %d\n", result);
    else puts("diag_dci_test ok");
    return result != 0;
}
#endif
