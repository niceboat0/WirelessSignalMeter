#ifndef DIAG_RECOVERY_H
#define DIAG_RECOVERY_H

#include <stdint.h>

#define DIAG_RECOVERY_FIRST_MS 8000LL
#define DIAG_ROUTER_STARTUP_MS 4000LL
#define DIAG_STREAM_RETRY_MS 20000LL
#define DIAG_RECOVERY_PROBE_MS 3000LL
#define DIAG_RECOVERY_QUIET_MS 12000LL
#define DIAG_RECOVERY_RETRY_MS 30000LL
#define DIAG_RECOVERY_MAX_ATTEMPTS 2
#define DIAG_CHANNEL_CLOSED_GRACE_MS 30000LL
#define DIAG_DCI_STATUS_OPEN 0x10000u
#define DIAG_DCI_STATUS_CLOSED 0x20000u
#define DIAG_DCI_MODEM 0x2u

enum diag_channel_state { DIAG_CHANNEL_UNKNOWN = -1, DIAG_CHANNEL_CLOSED, DIAG_CHANNEL_OPEN };

/* An explicit libdiag transport wins over the mere presence of a device node.
 * Keep the existing compatibility path when the transport is unknown. */
static inline int diag_direct_compat(int use_dev_node) {
    return use_dev_node != 0;
}

static inline int diag_preferred_proc(int use_dev_node) {
    return diag_direct_compat(use_dev_node) ? 1 : 0;
}

static inline int diag_rebuild_proc(int use_dev_node, int current) {
    return diag_direct_compat(use_dev_node) ? 1 - current : current;
}

static inline int diag_dci_notice_state(uint32_t notice) {
    unsigned flags = notice & (DIAG_DCI_STATUS_OPEN | DIAG_DCI_STATUS_CLOSED);
    if (!(notice & DIAG_DCI_MODEM)) return DIAG_CHANNEL_UNKNOWN;
    if (flags == DIAG_DCI_STATUS_OPEN) return DIAG_CHANNEL_OPEN;
    if (flags == DIAG_DCI_STATUS_CLOSED) return DIAG_CHANNEL_CLOSED;
    return DIAG_CHANNEL_UNKNOWN;
}

static inline int diag_channel_recovery_allowed(int state, int64_t closed_at, int64_t now) {
    /* Missing/overflowed notifications fall back to the existing timeout.
     * Repeated CLOSED notices must not extend this deadline. */
    return state != DIAG_CHANNEL_CLOSED ||
        (now >= closed_at && now - closed_at >= DIAG_CHANNEL_CLOSED_GRACE_MS);
}

static inline int diag_recovery_due(int64_t silent_ms, int attempts) {
    if (silent_ms < 0 || attempts < 0 || attempts >= DIAG_RECOVERY_MAX_ATTEMPTS) return 0;
    return silent_ms >= DIAG_RECOVERY_FIRST_MS + attempts * DIAG_RECOVERY_RETRY_MS;
}

static inline int diag_recovery_after_probe(int64_t silent_ms, int attempts, unsigned long callbacks,
                                            int healthy, int recording) {
    if (callbacks && attempts == 1) return silent_ms >= DIAG_STREAM_RETRY_MS;
    if (!diag_recovery_due(silent_ms, attempts)) return 0;
    return !callbacks || attempts || recording || !healthy || silent_ms >= DIAG_RECOVERY_QUIET_MS;
}

static inline int diag_router_startup_due(int64_t silent_ms, int attempts, unsigned long callbacks,
                                          int use_dev_node, int recording) {
    return use_dev_node == 0 && !callbacks && !attempts &&
        silent_ms >= (recording ? DIAG_ROUTER_STARTUP_MS : 3000LL);
}

static inline int diag_client_rebuild_allowed(int attempt, unsigned long callbacks, int state) {
    /* A quiet live session can be a RAT/idle transition, not a broken client.
     * The rebuild stays inside this process; diag-router is never restarted
     * automatically (#113). */
    return attempt == 1 && callbacks == 0 && state != DIAG_CHANNEL_CLOSED;
}

#endif
