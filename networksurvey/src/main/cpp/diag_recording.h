/* Raw recording storage, independent of the live decode queue and vendor APIs. */
#ifndef DIAG_RECORDING_H
#define DIAG_RECORDING_H

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#ifndef DIAG_REC_LIMIT
/* Per-file rollover threshold. This is never a limit on the recording session. */
#define DIAG_REC_LIMIT (256LL * 1024 * 1024)
#endif
#define DIAG_REC_SLOTS 2048
#define DIAG_REC_BYTES (16u * 1024 * 1024)
#define DIAG_REC_RECORD 65535
#define DIAG_REC_BUFFER (256 * 1024)

struct diag_rec_item {
    uint16_t len;
    uint8_t sim;
    uint64_t sequence;
    int64_t wall_ms, mono_ms;
    uint8_t data[DIAG_REC_RECORD];
};

struct diag_rec_queue {
    struct diag_rec_meta {
        uint16_t len;
        uint8_t sim;
        uint64_t sequence;
        int64_t wall_ms, mono_ms;
    } items[DIAG_REC_SLOTS];
    uint8_t payload[DIAG_REC_BYTES];
    unsigned read_offset, used;
    unsigned head, tail, count, high_water;
    uint64_t accepted, dropped;
};

static int diag_rec_push(struct diag_rec_queue *q, const uint8_t *data, uint16_t len,
                         int64_t wall, int64_t mono) {
    if (!data || len < 12 || ((unsigned)data[0] | ((unsigned)data[1] << 8)) != len) return 0;
    if (q->count == DIAG_REC_SLOTS || len > DIAG_REC_BYTES - q->used) { q->dropped++; return -1; }
    struct diag_rec_meta *item = &q->items[q->tail];
    item->len = len;
    item->sim = 0;
    item->sequence = ++q->accepted;
    item->wall_ms = wall;
    item->mono_ms = mono;
    unsigned offset = (q->read_offset + q->used) % DIAG_REC_BYTES;
    unsigned first = len < DIAG_REC_BYTES - offset ? len : DIAG_REC_BYTES - offset;
    memcpy(q->payload + offset, data, first);
    if (first < len) memcpy(q->payload, data + first, len - first);
    q->used += len;
    q->tail = (q->tail + 1) % DIAG_REC_SLOTS;
    if (++q->count > q->high_water) q->high_water = q->count;
    return 1;
}

/* Session and index IDs are 1/2; callback subscriptions are 0/1.
   recording_sim -1 keeps every record. With a primary card selected, only a
   record explicitly tagged with the other card is skipped: untagged/global
   records (any sim outside 0/1, e.g. GNSS 0x1476 without a subscription
   header) are still written and indexed as sim 0. */
static int diag_rec_push_sim(struct diag_rec_queue *q, const uint8_t *data, uint16_t len,
                            int64_t wall, int64_t mono, int sim, int recording_sim) {
    if (recording_sim != -1) {
        if (recording_sim < 1 || recording_sim > 2) return 0;
        if (sim >= 0 && sim < 2 && sim != recording_sim - 1) return 0;
    }
    int result = diag_rec_push(q, data, len, wall, mono);
    if (result > 0) {
        q->items[(q->tail + DIAG_REC_SLOTS - 1) % DIAG_REC_SLOTS].sim =
            sim >= 0 && sim < 2 ? (uint8_t)(sim + 1) : 0;
    }
    return result;
}

static int diag_rec_pop(struct diag_rec_queue *q, struct diag_rec_item *out) {
    if (!q->count) return 0;
    const struct diag_rec_meta *item = &q->items[q->head];
    out->len = item->len;
    out->sim = item->sim;
    out->sequence = item->sequence;
    out->wall_ms = item->wall_ms;
    out->mono_ms = item->mono_ms;
    unsigned available = DIAG_REC_BYTES - q->read_offset;
    unsigned first = item->len < available ? item->len : available;
    memcpy(out->data, q->payload + q->read_offset, first);
    if (first < item->len) memcpy(out->data + first, q->payload, item->len - first);
    q->read_offset = (q->read_offset + item->len) % DIAG_REC_BYTES;
    q->used -= item->len;
    q->head = (q->head + 1) % DIAG_REC_SLOTS;
    q->count--;
    return 1;
}

struct diag_rec_segment {
    unsigned index;
    uint64_t bytes, packets, first_sequence, last_sequence;
    int64_t start_wall_ms, end_wall_ms, start_mono_ms, end_mono_ms;
};

/* Operations return a negative errno on failure. open never replaces a file;
   close must flush stable storage before reporting success. */
struct diag_rec_ops {
    int (*open)(void *, unsigned);
    long long (*write)(void *, int, const uint8_t *, size_t);
    int (*truncate)(void *, int, uint64_t);
    int (*close)(void *, int);
    int (*journal)(void *, const struct diag_rec_segment *, const char *, int);
    int (*index)(void *, const struct diag_rec_item *, unsigned, uint64_t, size_t);
};

struct diag_rec_sink {
    const struct diag_rec_ops *ops;
    void *context;
    int fd, raw, error;
    uint64_t limit, bytes, packets;
    uint64_t duration_ms;
    struct diag_rec_segment segment;
    uint8_t buffer[DIAG_REC_BUFFER];
    uint8_t frame[2 * (DIAG_REC_RECORD + 6) + 1];
    size_t pending;
    uint64_t pending_packets, pending_first, pending_last;
    int64_t pending_wall, pending_mono;
};

static void diag_rec_escape(uint8_t *out, size_t *size, uint8_t byte) {
    if (byte == 0x7d || byte == 0x7e) {
        out[(*size)++] = 0x7d;
        byte ^= 0x20;
    }
    out[(*size)++] = byte;
}

static size_t diag_rec_frame(const uint8_t *rec, uint16_t len, uint8_t *out) {
    const uint8_t header[] = { 0x10, 0, (uint8_t)len, (uint8_t)(len >> 8) };
    uint16_t crc = 0xffff;
    size_t size = 0;
    for (size_t i = 0; i < sizeof header + len; i++) {
        uint8_t byte = i < sizeof header ? header[i] : rec[i - sizeof header];
        crc ^= byte;
        for (int bit = 0; bit < 8; bit++) crc = (uint16_t)((crc >> 1) ^ ((crc & 1) ? 0x8408 : 0));
        diag_rec_escape(out, &size, byte);
    }
    crc = (uint16_t)~crc;
    diag_rec_escape(out, &size, (uint8_t)crc);
    diag_rec_escape(out, &size, (uint8_t)(crc >> 8));
    out[size++] = 0x7e;
    return size;
}

static int diag_rec_flush(struct diag_rec_sink *sink) {
    if (!sink->pending || sink->error) return !sink->error;
    for (size_t written = 0; written < sink->pending;) {
        long long count = sink->ops->write(sink->context, sink->fd,
                                          sink->buffer + written, sink->pending - written);
        if (count > 0 && (uint64_t)count <= sink->pending - written) {
            written += (size_t)count;
            continue;
        }
        if (count == -4) continue; /* EINTR */
        sink->error = count < 0 ? (int)-count : 5; /* EIO */
        /* Roll the whole batch back, including any partially written frame. */
        int rc = sink->ops->truncate(sink->context, sink->fd, sink->segment.bytes);
        if (rc < 0) sink->error = -rc;
        sink->pending = 0;
        sink->pending_packets = 0;
        return 0;
    }
    sink->segment.bytes += sink->pending;
    sink->segment.packets += sink->pending_packets;
    if (!sink->segment.first_sequence) sink->segment.first_sequence = sink->pending_first;
    sink->segment.last_sequence = sink->pending_last;
    sink->segment.end_wall_ms = sink->pending_wall;
    sink->segment.end_mono_ms = sink->pending_mono;
    sink->bytes += sink->pending;
    sink->packets += sink->pending_packets;
    sink->pending = 0;
    sink->pending_packets = 0;
    return 1;
}

static int diag_rec_begin(struct diag_rec_sink *sink, const struct diag_rec_ops *ops,
                          void *context, int raw, uint64_t limit, int64_t wall, int64_t mono) {
    sink->ops = ops;
    sink->context = context;
    sink->raw = raw;
    sink->limit = limit;
    sink->duration_ms = 0;
    sink->bytes = sink->packets = sink->pending = sink->pending_packets = 0;
    sink->error = 0;
    sink->segment = (struct diag_rec_segment){
        .index = 1, .start_wall_ms = wall, .start_mono_ms = mono,
    };
    sink->fd = ops->open(context, 1);
    if (sink->fd < 0) { sink->error = -sink->fd; return 0; }
    int rc = ops->journal(context, &sink->segment, "open", 0);
    if (rc < 0) sink->error = -rc;
    return !sink->error;
}

static int diag_rec_rotate_reason(struct diag_rec_sink *sink, const struct diag_rec_item *item, const char *reason) {
    /* Verify the next file before sealing the old one. No overwrite on retry. */
    int next = sink->ops->open(sink->context, sink->segment.index + 1);
    if (next < 0) {
        (void)diag_rec_flush(sink);
        if (!sink->error) sink->error = -next;
        return 0;
    }
    if (!diag_rec_flush(sink)) {
        (void)sink->ops->close(sink->context, next);
        return 0;
    }
    int rc = sink->ops->close(sink->context, sink->fd);
    sink->fd = -1;
    if (rc >= 0) rc = sink->ops->journal(sink->context, &sink->segment, reason, 0);
    if (rc < 0) {
        sink->error = -rc;
        (void)sink->ops->close(sink->context, next);
        return 0;
    }
    sink->segment = (struct diag_rec_segment){
        .index = sink->segment.index + 1,
        .start_wall_ms = item->wall_ms, .start_mono_ms = item->mono_ms,
    };
    sink->fd = next;
    rc = sink->ops->journal(sink->context, &sink->segment, "open", 0);
    if (rc < 0) sink->error = -rc;
    return !sink->error;
}

static int diag_rec_rotate(struct diag_rec_sink *sink, const struct diag_rec_item *item) {
    return diag_rec_rotate_reason(sink, item, "size");
}

static int diag_rec_append(struct diag_rec_sink *sink, const struct diag_rec_item *item) {
    if (sink->fd < 0 || sink->error) return 0;
    size_t size = sink->raw ? item->len : diag_rec_frame(item->data, item->len, sink->frame);
    /* limit is a per-file rollover threshold, not a session total. A zero limit
       disables size rollover; non-zero values continue seamlessly in the next part. */
    if (sink->limit && size > sink->limit) {
        if (diag_rec_flush(sink)) sink->error = 90; /* EMSGSIZE */
        return 0;
    }
    if (sink->duration_ms && sink->segment.packets + sink->pending_packets > 0 &&
        item->mono_ms >= sink->segment.start_mono_ms &&
        (uint64_t)(item->mono_ms - sink->segment.start_mono_ms) >= sink->duration_ms &&
        !diag_rec_rotate_reason(sink, item, "time")) return 0;
    if (sink->limit && sink->segment.bytes + sink->pending + size > sink->limit &&
        !diag_rec_rotate(sink, item)) return 0;
    if (size > sizeof sink->buffer - sink->pending && !diag_rec_flush(sink)) return 0;
    if (sink->ops->index) {
        int rc = sink->ops->index(sink->context, item, sink->segment.index,
                                  sink->segment.bytes + sink->pending, size);
        if (rc < 0) {
            /* Earlier frames already have index entries. Commit only those frames. */
            if (diag_rec_flush(sink)) sink->error = -rc;
            return 0;
        }
    }
    const uint8_t *data = sink->raw ? item->data : sink->frame;
    for (size_t i = 0; i < size; i++) sink->buffer[sink->pending + i] = data[i];
    if (!sink->pending_packets) sink->pending_first = item->sequence;
    sink->pending += size;
    sink->pending_packets++;
    sink->pending_last = item->sequence;
    sink->pending_wall = item->wall_ms;
    sink->pending_mono = item->mono_ms;
    return 1;
}

static void diag_rec_finish(struct diag_rec_sink *sink, int error) {
    /* Overflow stops admission but drains all previously accepted records. */
    if (sink->fd >= 0) {
        (void)diag_rec_flush(sink);
        int rc = sink->ops->close(sink->context, sink->fd);
        sink->fd = -1;
        if (rc < 0 && !sink->error) sink->error = -rc;
    }
    if (error && !sink->error) sink->error = error;
    int rc = sink->ops->journal(sink->context, &sink->segment,
                              sink->error ? "error" : "stopped", sink->error);
    if (rc < 0 && !sink->error) sink->error = -rc;
}

#endif
