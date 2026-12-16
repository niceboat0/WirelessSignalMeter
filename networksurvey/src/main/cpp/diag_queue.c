#include "diag_queue.h"
#include <string.h>

void diag_q_init(struct diag_queue *q) { memset(q, 0, sizeof(*q)); }
void diag_q_init_burst(struct diag_queue *q, struct diag_short_pool *pool) {
    diag_q_init(q);
    q->short_pool = pool;
}
int diag_q_empty(const struct diag_queue *q) { return q->count == 0; }
unsigned diag_q_count(const struct diag_queue *q) { return q->count; }

int diag_q_push(struct diag_queue *q, const uint8_t *data, uint16_t len, uint8_t sim) {
    if (!data || !len || sim >= DIAG_SIM_STATES) return 0;
    uint8_t *slot;
    if (q->short_pool && len <= DIAG_Q_SHORT_SIZE && q->short_count < DIAG_Q_SHORT_SLOTS) {
        slot = q->short_pool->bytes[q->short_head];
        q->short_head = (q->short_head + 1) % DIAG_Q_SHORT_SLOTS;
        q->short_count++;
    } else if (q->count - q->short_count < DIAG_Q_SLOTS) {
        slot = q->bytes[q->large_head];
        q->large_head = (q->large_head + 1) % DIAG_Q_SLOTS;
    } else {
        q->stats.dropped++;
        q->stats.dropped_bytes += len;
        return 0;
    }
    memcpy(slot, data, len);
    q->items[q->head] = (struct diag_q_item){.data = slot, .len = len, .sim = sim};
    q->head = (q->head + 1) % DIAG_Q_ENTRIES;
    q->count++;
    q->stats.pushed++;
    if (q->count > q->stats.high_water) q->stats.high_water = q->count;
    return 1;
}

int diag_q_push_sample(struct diag_queue *queue, uint16_t code, const uint8_t *data, uint16_t len, uint8_t sim) {
    if (!data || !len || sim >= DIAG_SIM_STATES) return 0;
    int short_slot = queue->short_pool && len <= DIAG_Q_SHORT_SIZE && queue->short_count < DIAG_Q_SHORT_SLOTS;
    if (!short_slot && queue->count - queue->short_count >= DIAG_Q_SLOTS - 12 &&
        code != 0xB16C && code != 0xB885 && code != 0xB193) {
        queue->stats.shed_samples++;
        queue->stats.dropped++;
        queue->stats.dropped_bytes += len;
        return 0;
    }
    if (diag_q_push(queue, data, len, sim)) return 1;
    if (code == 0xB16C) queue->stats.dropped_b16c++;
    if (code == 0xB885) queue->stats.dropped_b885++;
    if (code == 0xB193) queue->stats.dropped_b193++;
    return 0;
}

int diag_q_pop(struct diag_queue *q, struct diag_q_item *item) {
    if (!q->count) return 0;
    *item = q->items[q->tail];
    if (q->short_count) {
        unsigned oldest = (q->short_head + DIAG_Q_SHORT_SLOTS - q->short_count) % DIAG_Q_SHORT_SLOTS;
        if (item->data == q->short_pool->bytes[oldest]) q->short_count--;
    }
    q->tail = (q->tail + 1) % DIAG_Q_ENTRIES;
    q->count--;
    q->stats.popped++;
    return 1;
}

void diag_epoch_mark(struct diag_epoch_barrier *barrier, uint64_t timestamp) {
    barrier->timestamp = timestamp;
    barrier->active = 1;
}

int diag_epoch_allows(const struct diag_epoch_barrier *barrier, uint64_t timestamp) {
    return !barrier->active || (barrier->timestamp && timestamp > barrier->timestamp);
}

void diag_q_drop_epoch(struct diag_queue *q, uint16_t len) {
    q->stats.dropped++;
    q->stats.dropped_bytes += len;
    q->stats.epoch_dropped++;
}

void diag_latest_init(struct diag_latest_set *s) { memset(s, 0, sizeof(*s)); }

int diag_latest_pending(const struct diag_latest_set *s) {
    for (int i = 0; i < DIAG_LATEST_SLOTS; i++) if (s->slot[i].occupied) return 1;
    return 0;
}

unsigned diag_latest_count(const struct diag_latest_set *s) {
    unsigned n = 0;
    for (int i = 0; i < DIAG_LATEST_SLOTS; i++) n += s->slot[i].occupied ? 1u : 0u;
    return n;
}

void diag_latest_drop_epoch(struct diag_latest_set *s, uint16_t len) {
    (void)len;
    s->epoch_dropped++;
}

/* One unread snapshot per subscription and cumulative code. A replacement is not a sample drop:
   the counters are absolute, so the next parsed frame still yields the delta. */
int diag_latest_push(struct diag_latest_set *s, uint16_t code, const uint8_t *data, uint16_t len, uint8_t sim) {
    /* len is uint16_t and the slot is DIAG_Q_SLOT bytes, so it always fits. */
    if (!s || !data || !len || sim >= DIAG_SIM_STATES || !diag_code_coalesce(code)) return 0;
    struct diag_latest *slot = NULL;
    for (int i = 0; i < DIAG_LATEST_SLOTS; i++) {
        if (s->slot[i].occupied && s->slot[i].code == code && s->slot[i].sim == sim) {
            slot = &s->slot[i];
            break;
        }
    }
    if (!slot) {
        for (int i = 0; i < DIAG_LATEST_SLOTS; i++) if (!s->slot[i].occupied) { slot = &s->slot[i]; break; }
    }
    if (!slot) {
        s->dropped++;
        return 0;
    }
    if (slot->occupied) s->superseded++;
    memcpy(slot->bytes, data, len);
    slot->len = len;
    slot->code = code;
    slot->sim = sim;
    slot->occupied = 1;
    s->pushed++;
    return 1;
}

int diag_latest_pop(struct diag_latest_set *s, struct diag_q_item *item) {
    for (int n = 0; n < DIAG_LATEST_SLOTS; n++) {
        unsigned i = (s->cursor + (unsigned)n) % DIAG_LATEST_SLOTS;
        if (!s->slot[i].occupied) continue;
        item->data = s->slot[i].bytes;
        item->len = s->slot[i].len;
        item->sim = s->slot[i].sim;
        item->recording = (struct diag_record_ref){0};
        s->slot[i].occupied = 0;
        s->cursor = (i + 1) % DIAG_LATEST_SLOTS;
        return 1;
    }
    return 0;
}

/* See diag_queue.h. Keep this list in sync with the parser switch in
   root_diag.c: signalling and serving/measurement records must stay high. */
int diag_code_priority(uint16_t code) {
    switch (code) {
    case 0xB888:                                      /* NR MAC cumulative PDSCH counters */
    case 0xB883: case 0xB884:                          /* NR UL scheduling and power samples */
    case 0xB8A7:                                      /* NR CQI/RI reports */
    case 0xB842: case 0xB860: case 0xB84D:
    case 0xB868: case 0xB881:                          /* NR layer-2 stats */
    case 0xB887:                                       /* NR MAC PDSCH per-TB */
    case 0xB16C: case 0xB885:                          /* DCI grants: incremental, never coalesce */
    case 0xB14D: case 0xB14E:                          /* LTE CSI feedback */
    case 0xB13C: case 0xB16F:                          /* LTE PUCCH/SRS power */
    case 0xB16D: case 0xB16E:                          /* LTE GM Tx / PUSCH power */
    case 0xB173: case 0xB139:                          /* LTE PDSCH / UL scheduling */
    case 0xB126:                                       /* LTE demapper rank */
    case 0xB193:                                       /* LTE serving/neighbour burst */
    case 0xB063: case 0xB064:                          /* LTE MAC transport blocks */
    case 0xB087: case 0xB097: case 0xB0A4: case 0xB0B4:/* LTE layer-2 byte counters */
    case 0x1476:                                       /* GNSS position: recording-only, not decoded live */
        return DIAG_PRIO_LOW;
    default:
        return DIAG_PRIO_HIGH;
    }
}

/* High-rate state snapshots. An unread frame is superseded by a newer one;
   this keeps live measurements responsive without dropping the signalling
   lane. Only codes whose payload is a *cumulative counter* or an aggregate
   snapshot belong here: a replacement is then lossless because the next parsed
   frame still yields the delta.
   0xB193 does not qualify. One frame carries several earfcn subpackets with up
   to 8 cells each, so keying the slot by code alone would let a newer burst
   hide a different cell set. It stays on the sample lane instead, where a full
   queue is counted as a drop rather than a silent supersede. */
int diag_code_coalesce(uint16_t code) {
    switch (code) {
    case 0xB888:
    case 0xB842: case 0xB860: case 0xB84D:
    case 0xB868: case 0xB881:
    case 0xB119: case 0xB123:    /* optional LL1 diagnostic probes */
    case 0xB14D: case 0xB13C:    /* aggregate LTE CQI / PUCCH power snapshots */
        return 1;
    default:
        return 0;
    }
}

int diag_code_lane(uint16_t code) {
    if (diag_code_coalesce(code)) return DIAG_LANE_COALESCE;
    return diag_code_priority(code) == DIAG_PRIO_LOW ? DIAG_LANE_LOW : DIAG_LANE_HIGH;
}
