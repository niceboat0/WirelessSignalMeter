#ifndef DIAG_CLOCK_H
#define DIAG_CLOCK_H

#include <stdint.h>

struct diag_clock {
    int valid;
    int64_t offset, wall_minus_boot, behind_since;
};

static inline int64_t diag_packet_time(struct diag_clock *clock, int64_t modem,
                                        int64_t wall, int64_t boot) {
    int64_t offset = modem - wall;
    if (!modem || offset > 86400000LL || offset < -86400000LL) return 0;
    int64_t base = wall - boot;
    int64_t step = base - clock->wall_minus_boot;
    if (!clock->valid || step > 1000 || step < -1000 || offset >= clock->offset) {
        *clock = (struct diag_clock){1, offset, base, 0};
    } else if (clock->offset - offset > 3000) {
        if (!clock->behind_since) clock->behind_since = boot;
        if (boot - clock->behind_since >= 30000)
            *clock = (struct diag_clock){1, offset, base, 0};
    } else {
        clock->behind_since = 0;
    }
    return modem - clock->offset;
}

#endif
