/* Bounded record queue for DIAG decode off the libdiag callback path.
   Fixed-size slots avoid wrap-around overlap bugs and keep the hot path short. */
#ifndef DIAG_QUEUE_H
#define DIAG_QUEUE_H

#include <stddef.h>
#include <stdint.h>

#define DIAG_Q_SLOTS 128
#define DIAG_Q_SLOT 65535
#define DIAG_Q_SHORT_SLOTS 512
#define DIAG_Q_SHORT_SIZE 2048
#define DIAG_Q_ENTRIES (DIAG_Q_SLOTS + DIAG_Q_SHORT_SLOTS)
#define DIAG_SIM_COUNT 2
/* Unknown is a separate decode/cache lane, never the primary subscription. */
#define DIAG_SIM_UNKNOWN DIAG_SIM_COUNT
#define DIAG_SIM_STATES (DIAG_SIM_COUNT + 1)

static inline int diag_sim_state(int sim) {
    return sim >= 0 && sim < DIAG_SIM_COUNT ? sim : DIAG_SIM_UNKNOWN;
}

struct diag_q_stats {
    unsigned long pushed;
    unsigned long popped;
    unsigned long dropped;
    unsigned long dropped_bytes;
    unsigned long dropped_b16c, dropped_b885, dropped_b193, shed_samples;
    unsigned long oversized;
    unsigned long epoch_dropped;
    unsigned int high_water;
};

struct diag_record_ref {
    uint64_t sequence;
    char session[33];
    int64_t callback_ms;
    int64_t callback_mono_ms;
    unsigned long callback_id;
    uint32_t callback_index, callback_bytes;
};

struct diag_q_item {
    const uint8_t *data;
    uint16_t len;
    uint8_t sim;   /* 0/1 = verified modem subscription; DIAG_SIM_UNKNOWN = untagged */
    struct diag_record_ref recording;
};

struct diag_short_pool {
    uint8_t bytes[DIAG_Q_SHORT_SLOTS][DIAG_Q_SHORT_SIZE];
};

struct diag_queue {
    uint8_t bytes[DIAG_Q_SLOTS][DIAG_Q_SLOT];
    struct diag_short_pool *short_pool;
    unsigned short_head, short_count, large_head;
    struct diag_q_item items[DIAG_Q_ENTRIES];
    unsigned head, tail, count;
    struct diag_q_stats stats;
};

void diag_q_init(struct diag_queue *q);
void diag_q_init_burst(struct diag_queue *q, struct diag_short_pool *pool);
int diag_q_push(struct diag_queue *q, const uint8_t *data, uint16_t len, uint8_t sim);
int diag_q_push_sample(struct diag_queue *queue, uint16_t code, const uint8_t *data, uint16_t len, uint8_t sim);
int diag_q_pop(struct diag_queue *q, struct diag_q_item *item);
int diag_q_empty(const struct diag_queue *q);
unsigned diag_q_count(const struct diag_queue *q);

/* Raw modem timestamps keep old, identity-less statistics from being parsed
   against a newer serving cell after high-priority records overtake them. */
struct diag_epoch_barrier {
    uint64_t timestamp;
    int active;
};
void diag_epoch_mark(struct diag_epoch_barrier *barrier, uint64_t timestamp);
int diag_epoch_allows(const struct diag_epoch_barrier *barrier, uint64_t timestamp);
void diag_q_drop_epoch(struct diag_queue *q, uint16_t len);

/* Periodic statistics use a separate queue to protect signalling/measurement
   records from their bursts. Per-TB, power and CQI samples are not replayed,
   so a full sample queue still means missing coverage. Cumulative PDSCH and
   layer counters are absolute: a newer unread snapshot replaces the previous
   one, and the next parsed delta covers the gap. */
#define DIAG_PRIO_HIGH 0
#define DIAG_PRIO_LOW 1
#define DIAG_LANE_HIGH 0
#define DIAG_LANE_LOW 1
#define DIAG_LANE_COALESCE 2
#define DIAG_LATEST_SLOTS (16 * DIAG_SIM_STATES)

struct diag_latest {
    uint16_t code;
    uint16_t len;
    uint8_t sim;
    int occupied;
    uint8_t bytes[DIAG_Q_SLOT];
};

struct diag_latest_set {
    struct diag_latest slot[DIAG_LATEST_SLOTS];
    unsigned cursor;
    unsigned long pushed;
    unsigned long superseded;
    unsigned long dropped;
    unsigned long epoch_dropped;
};

int diag_code_priority(uint16_t code);
int diag_code_coalesce(uint16_t code);
int diag_code_lane(uint16_t code);
void diag_latest_init(struct diag_latest_set *s);
int diag_latest_push(struct diag_latest_set *s, uint16_t code, const uint8_t *data, uint16_t len, uint8_t sim);
int diag_latest_pop(struct diag_latest_set *s, struct diag_q_item *item);
int diag_latest_pending(const struct diag_latest_set *s);
unsigned diag_latest_count(const struct diag_latest_set *s);
void diag_latest_drop_epoch(struct diag_latest_set *s, uint16_t len);

#endif
