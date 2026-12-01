#ifndef DIAG_DCI_HEALTH_H
#define DIAG_DCI_HEALTH_H

#include <stdint.h>
#include <stddef.h>

/* diag_get_health_stats_proc(client, stats, peripheral): the last word is an
 * INPUT reset flag. Always pass zero to leave the vendor counters intact. */
struct diag_dci_health {
    uint32_t log_dropped, event_dropped, log_received, event_received;
    uint32_t reset_status;
};
_Static_assert(sizeof(struct diag_dci_health) == 20, "DCI health ABI");
_Static_assert(offsetof(struct diag_dci_health, reset_status) == 16, "DCI health reset offset");

/* A decrease can be a modem/client reset or wraparound. Do not turn it into a
 * huge loss delta, and use the new snapshot as the next baseline. */
static inline int diag_dci_health_delta(
    const struct diag_dci_health *before, const struct diag_dci_health *after,
    struct diag_dci_health *delta
) {
    if (after->log_dropped < before->log_dropped ||
        after->event_dropped < before->event_dropped ||
        after->log_received < before->log_received ||
        after->event_received < before->event_received) return 0;
    *delta = (struct diag_dci_health) {
        after->log_dropped - before->log_dropped,
        after->event_dropped - before->event_dropped,
        after->log_received - before->log_received,
        after->event_received - before->event_received, 0
    };
    return 1;
}

#endif
