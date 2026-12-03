#ifndef DIAG_LOG_H
#define DIAG_LOG_H

#include "diag_queue.h"

struct diag_log_view {
    const uint8_t *record;
    uint16_t len;
    uint32_t subscription;
    int extended;
    int sim;
};

/* DCI version 1 prefixes each log with 98 01 .. .., u32 subscription, -1.
   Validate framing independently of whether we support that subscription. */
static inline int diag_log_next(
    const uint8_t *buffer, int len, int *position, struct diag_log_view *out
) {
    if (!buffer || !position || !out || len < 0 || *position < 0 || *position > len) return -1;
    int pos = *position;
    if (pos == len) return 0;
    if (len - pos < 12) return -1;
    int ext = 0;
    uint32_t subscription = 0;
    if (buffer[pos] == 0x98 && buffer[pos + 1] == 1 &&
        buffer[pos + 8] == 0xff && buffer[pos + 9] == 0xff &&
        buffer[pos + 10] == 0xff && buffer[pos + 11] == 0xff) {
        if (len - pos < 24) return -1;
        ext = 12;
        for (int i = 3; i >= 0; i--) subscription = (subscription << 8) | buffer[pos + 4 + i];
    }
    const uint8_t *record = buffer + pos + ext;
    unsigned size = (unsigned)record[0] | ((unsigned)record[1] << 8);
    if (size < 12 || size > (unsigned)(len - pos - ext)) return -1;
    out->record = record;
    out->len = (uint16_t)size;
    out->extended = ext != 0;
    out->subscription = subscription;
    out->sim = ext && subscription >= 1 && subscription <= DIAG_SIM_COUNT
        ? (int)subscription - 1 : DIAG_SIM_UNKNOWN;
    *position = pos + ext + (int)size;
    return 1;
}

#endif
