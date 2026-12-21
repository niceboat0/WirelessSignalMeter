/* Fault-injected tests use the production recording core, without vendor code. */
#include <string.h>
#include "../../main/cpp/diag_recording.h"

#ifdef _WIN32
#define TEST_API __declspec(dllexport)
#else
#define TEST_API
#endif

static struct diag_rec_sink sink;
static struct diag_rec_queue queue;
static struct diag_rec_item item;
static uint8_t files[9][4096];
static unsigned sizes[9], closed[9], exists[9];
static int fail_open, fail_close, fail_journal, write_mode, write_calls, journal_calls;
static struct diag_rec_segment rows[20];
static int row_errors[20], row_closed[20];

static int open_file(void *context, unsigned index) {
    (void)context;
    if ((int)index == fail_open) return -28;
    if (index >= 9 || exists[index]) return -17;
    exists[index] = 1;
    return (int)index;
}
static long long write_file(void *context, int fd, const uint8_t *data, size_t size) {
    (void)context;
    write_calls++;
    if (write_mode == 1 && write_calls == 1) return -4;
    if (write_mode == 2 && write_calls == 2) return -28;
    if (write_mode && size > 4) size = 4;
    if (fd <= 0 || fd >= 9 || closed[fd] || size > sizeof files[fd] - sizes[fd]) return -5;
    for (size_t i = 0; i < size; i++) files[fd][sizes[fd]++] = data[i];
    return (long long)size;
}
static int truncate_file(void *context, int fd, uint64_t size) {
    (void)context;
    sizes[fd] = (unsigned)size;
    return 0;
}
static int close_file(void *context, int fd) {
    (void)context;
    closed[fd]++;
    return fd == fail_close ? -5 : 0;
}
static int journal_file(void *context, const struct diag_rec_segment *segment, const char *reason, int error) {
    (void)context;
    if (journal_calls < 20) {
        rows[journal_calls] = *segment;
        row_errors[journal_calls] = error;
        row_closed[journal_calls] = closed[segment->index];
    }
    journal_calls++;
    if (reason[0] != 'o' && !closed[segment->index]) return -9;
    return journal_calls == fail_journal ? -5 : 0;
}
static const struct diag_rec_ops ops = { open_file, write_file, truncate_file, close_file, journal_file, NULL };
static uint64_t index_offsets[8];
static unsigned index_segments[8], index_sims[8], index_count;
static int index_file(void *context, const struct diag_rec_item *record, unsigned segment, uint64_t offset, size_t size) {
    (void)context;
    if (index_count >= 8 || size != 12) return -5;
    index_offsets[index_count] = offset;
    index_segments[index_count] = segment;
    index_sims[index_count++] = record->sim;
    return 0;
}

static void reset(void) {
    for (unsigned i = 0; i < 9; i++) sizes[i] = closed[i] = exists[i] = 0;
    fail_open = fail_close = fail_journal = write_mode = write_calls = journal_calls = 0;
    item.len = 12;
    item.sequence = 1;
    item.wall_ms = 100;
    item.mono_ms = 10;
    for (unsigned i = 0; i < 12; i++) item.data[i] = (uint8_t)i;
    item.data[0] = 12;
    item.data[1] = 0;
}

TEST_API int test_recording_frames(void) {
    reset();
    static const uint8_t record[] = { 12, 0, 0x7d, 0x7e, 0, 1, 2, 3, 4, 5, 6, 7 };
    static const uint8_t expected[] = {
        0x10, 0, 12, 0, 12, 0, 0x7d, 0x5d, 0x7d, 0x5e, 0, 1, 2, 3, 4, 5, 6, 7, 5, 0x13, 0x7e
    };
    for (unsigned i = 0; i < 12; i++) item.data[i] = record[i];
    if (!diag_rec_begin(&sink, &ops, 0, 0, DIAG_REC_LIMIT, 100, 10)) return __LINE__;
    if (!diag_rec_append(&sink, &item) || sizes[1] || sink.bytes || sink.packets) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error || sink.bytes != sizeof expected || sink.packets != 1 || sink.fd != -1 ||
        sizes[1] != sizeof expected || closed[1] != 1 || row_closed[journal_calls - 1] != 1) return __LINE__;
    for (unsigned i = 0; i < sizeof expected; i++) if (files[1][i] != expected[i]) return __LINE__;
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 12, 100, 10)) return __LINE__;
    if (!diag_rec_append(&sink, &item)) return __LINE__;
    write_mode = 1;
    diag_rec_finish(&sink, 0);
    if (sink.error || sink.bytes != 12 || sink.packets != 1 || sizes[1] != 12 || write_calls < 4) return __LINE__;
    for (unsigned i = 0; i < 12; i++) if (files[1][i] != item.data[i]) return __LINE__;
    return 0;
}

TEST_API int test_recording_segments(void) {
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 24, 100, 10)) return __LINE__;
    for (unsigned i = 1; i <= 7; i++) {
        item.sequence = i;
        item.data[11] = (uint8_t)i;
        item.wall_ms = 100 + i;
        item.mono_ms = 10 + i;
        if (!diag_rec_append(&sink, &item)) return __LINE__;
        if (sink.segment.index != (i + 1) / 2) return __LINE__;
    }
    diag_rec_finish(&sink, 0);
    if (sink.error || sink.bytes != 84 || sink.packets != 7 || sink.segment.index != 4) return __LINE__;
    for (unsigned i = 1; i <= 4; i++) {
        if (sizes[i] != (i == 4 ? 12 : 24) || closed[i] != 1) return __LINE__;
        if (files[i][11] != 2 * i - 1 || (i < 4 && files[i][23] != 2 * i)) return __LINE__;
    }
    if (journal_calls != 8 || rows[1].first_sequence != 1 || rows[1].last_sequence != 2 ||
        rows[7].first_sequence != 7 || rows[7].last_sequence != 7 ||
        rows[7].end_mono_ms != 17 || rows[7].bytes != 12) return __LINE__;
    /* QMDL cuts also happen only between complete HDLC frames. */
    reset();
    size_t frame_size = diag_rec_frame(item.data, item.len, sink.frame);
    if (!diag_rec_begin(&sink, &ops, 0, 0, frame_size, 100, 10)) return __LINE__;
    for (unsigned i = 1; i <= 3; i++) {
        item.sequence = i;
        if (!diag_rec_append(&sink, &item)) return __LINE__;
    }
    diag_rec_finish(&sink, 0);
    if (sink.error || sink.segment.index != 3 || sink.packets != 3) return __LINE__;
    for (unsigned i = 1; i <= 3; i++)
        if (sizes[i] != frame_size || files[i][sizes[i] - 1] != 0x7e) return __LINE__;
    return 0;
}

TEST_API int test_recording_faults(void) {
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 24, 100, 10)) return __LINE__;
    if (!diag_rec_append(&sink, &item) || !diag_rec_append(&sink, &item)) return __LINE__;
    fail_open = 2;
    if (diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error != 28 || sink.bytes != 24 || sizes[1] != 24 || sink.packets != 2 || closed[1] != 1) return __LINE__;
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 128, 100, 10) ||
        !diag_rec_append(&sink, &item) || !diag_rec_flush(&sink)) return __LINE__;
    if (!diag_rec_append(&sink, &item) || !diag_rec_append(&sink, &item)) return __LINE__;
    write_mode = 2;
    write_calls = 0;
    diag_rec_finish(&sink, 0);
    if (sink.error != 28 || sink.bytes != 12 || sink.packets != 1 || sizes[1] != 12 ||
        row_errors[journal_calls - 1] != 28) return __LINE__;
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 12, 100, 10) || !diag_rec_append(&sink, &item)) return __LINE__;
    fail_close = 1;
    if (diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error != 5 || sink.bytes != 12 || closed[1] != 1 || closed[2] != 1) return __LINE__;
    reset();
    fail_journal = 1;
    if (diag_rec_begin(&sink, &ops, 0, 1, 12, 100, 10)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error != 5 || sink.packets || closed[1] != 1) return __LINE__;
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 11, 100, 10)) return __LINE__;
    if (diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error != 90 || sink.bytes || sizes[1]) return __LINE__;
    reset();
    struct diag_rec_ops indexed = ops;
    indexed.index = index_file;
    index_count = 0;
    if (!diag_rec_begin(&sink, &indexed, 0, 1, 60, 100, 10)) return __LINE__;
    for (item.sequence = 1; item.sequence <= 8; item.sequence++)
        if (!diag_rec_append(&sink, &item)) return __LINE__;
    /* The ninth index entry fails while three records are buffered in part 2. */
    if (diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error != 5 || sink.packets != 8 || sizes[1] != 60 || sizes[2] != 36 ||
        sink.segment.last_sequence != 8 || row_errors[journal_calls - 1] != 5) return __LINE__;
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 12, 100, 10) || !diag_rec_append(&sink, &item)) return __LINE__;
    item.len = 13;
    if (diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error != 90 || sink.packets != 1 || sizes[1] != 12) return __LINE__;
    return 0;
}

TEST_API int test_recording_queue(void) {
    reset();
    queue.read_offset = DIAG_REC_BYTES - 5;
    queue.used = 0;
    queue.head = queue.tail = queue.count = queue.high_water = 0;
    queue.accepted = queue.dropped = 0;
    for (unsigned i = 1; i <= DIAG_REC_SLOTS; i++) {
        item.data[11] = (uint8_t)i;
        if (diag_rec_push(&queue, item.data, item.len, 100 + i, 10 + i) != 1) return __LINE__;
    }
    if (diag_rec_push(&queue, item.data, item.len, 0, 0) != -1 || queue.dropped != 1 ||
        queue.high_water != DIAG_REC_SLOTS) return __LINE__;
    for (unsigned i = 1; i <= 32; i++) {
        if (!diag_rec_pop(&queue, &item) || item.data[11] != i || item.sequence != i) return __LINE__;
    }
    for (unsigned i = DIAG_REC_SLOTS + 1; i <= DIAG_REC_SLOTS + 32; i++) {
        item.data[11] = (uint8_t)i;
        if (diag_rec_push(&queue, item.data, item.len, i, i) != 1) return __LINE__;
    }
    for (unsigned i = 33; i <= DIAG_REC_SLOTS + 32; i++)
        if (!diag_rec_pop(&queue, &item) || item.data[11] != (uint8_t)i || item.sequence != i) return __LINE__;
    if (diag_rec_pop(&queue, &item) || queue.accepted != DIAG_REC_SLOTS + 32 || queue.count) return __LINE__;
    if (queue.used || queue.read_offset != (DIAG_REC_SLOTS + 32) * 12 - 5) return __LINE__;
    for (unsigned i = 0; i < 256; i++) {
        item.data[0] = item.data[1] = 255;
        item.data[65534] = (uint8_t)i;
        if (diag_rec_push(&queue, item.data, 65535, 0, 0) != 1) return __LINE__;
    }
    if (diag_rec_push(&queue, item.data, 65535, 0, 0) != -1) return __LINE__;
    for (unsigned i = 0; i < 256; i++)
        if (!diag_rec_pop(&queue, &item) || item.data[65534] != i || item.len != 65535) return __LINE__;
    if (queue.used || queue.count) return __LINE__;
    reset();
    item.data[0] = 13;
    if (diag_rec_push(&queue, item.data, item.len, 0, 0) || queue.accepted != DIAG_REC_SLOTS + 32 + 256) return __LINE__;
    /* A requested stop is independent of queue capacity; accepted records can drain. */
    reset();
    if (!diag_rec_begin(&sink, &ops, 0, 1, 24, 100, 10) ||
        !diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 105);
    if (sink.error != 105 || sink.bytes != 12 || sink.packets != 1 || closed[1] != 1) return __LINE__;
    return 0;
}

static void clear_queue(void) {
    queue.head = queue.tail = queue.count = queue.high_water = 0;
    queue.accepted = queue.dropped = 0;
}

/* Callback subscriptions: 0/1 are verified cards; anything else (2 is
   DIAG_SIM_UNKNOWN, -1, out-of-range extended subscriptions) is untagged. */
TEST_API int test_recording_primary_sim(void) {
    reset();
    static const int subscriptions[] = { 0, 1, 2, -1, 99 };
    for (int selected = 1; selected <= 2; selected++) {
        clear_queue();
        for (unsigned i = 0; i < sizeof subscriptions / sizeof subscriptions[0]; i++) {
            int sim = subscriptions[i];
            int other = (sim == 0 || sim == 1) && sim != selected - 1;
            int accepted = diag_rec_push_sim(&queue, item.data, item.len, 100, 10, sim, selected);
            if (accepted != !other) return __LINE__;
        }
        /* Primary card + three untagged records kept; only the other card skipped. */
        if (queue.count != 4 || queue.dropped || queue.accepted != 4) return __LINE__;
        if (!diag_rec_pop(&queue, &item) || item.sim != selected) return __LINE__;
        for (int i = 0; i < 3; i++)
            if (!diag_rec_pop(&queue, &item) || item.sim != 0) return __LINE__;
    }
    for (int sim = 0; sim <= 2; sim++) {
        if (diag_rec_push_sim(&queue, item.data, item.len, 100, 10, sim, -1) != 1) return __LINE__;
        if (!diag_rec_pop(&queue, &item) || item.sim != (sim < 2 ? sim + 1 : 0)) return __LINE__;
    }
    /* An invalid recording selection is a configuration error, not "keep all". */
    if (diag_rec_push_sim(&queue, item.data, item.len, 100, 10, 0, 0) != 0) return __LINE__;
    if (diag_rec_push_sim(&queue, item.data, item.len, 100, 10, 2, 3) != 0) return __LINE__;
    return 0;
}

/* #108: a GNSS Position Report 0x1476 without a subscription header must
   reach the file while a primary card is selected. */
TEST_API int test_recording_primary_sim_keeps_untagged_gnss(void) {
    reset();
    static struct diag_rec_item gnss;
    memset(&gnss, 0, sizeof gnss);
    gnss.len = 12;
    gnss.data[0] = 12; gnss.data[1] = 0;
    gnss.data[2] = 0x76; gnss.data[3] = 0x14;
    for (int selected = 1; selected <= 2; selected++) {
        clear_queue();
        if (diag_rec_push_sim(&queue, gnss.data, gnss.len, 100, 10, 2 /* DIAG_SIM_UNKNOWN */, selected) != 1)
            return __LINE__;
        /* The same record tagged with the other card is skipped; the primary card's is kept. */
        if (diag_rec_push_sim(&queue, gnss.data, gnss.len, 100, 10, 2 - selected, selected) != 0) return __LINE__;
        if (diag_rec_push_sim(&queue, gnss.data, gnss.len, 100, 10, selected - 1, selected) != 1) return __LINE__;
        if (queue.count != 2 || queue.dropped) return __LINE__;
        if (!diag_rec_pop(&queue, &item) || item.sim != 0 || item.len != 12 ||
            (item.data[2] | (item.data[3] << 8)) != 0x1476) return __LINE__;
        if (!diag_rec_pop(&queue, &item) || item.sim != selected ||
            (item.data[2] | (item.data[3] << 8)) != 0x1476) return __LINE__;
    }
    /* Written untagged GNSS reaches the file and the index as sim 0. */
    reset();
    index_count = 0;
    struct diag_rec_ops indexed = ops;
    indexed.index = index_file;
    clear_queue();
    if (diag_rec_push_sim(&queue, gnss.data, gnss.len, 100, 10, 2, 2) != 1 ||
        !diag_rec_pop(&queue, &item)) return __LINE__;
    if (!diag_rec_begin(&sink, &indexed, 0, 1, 128, 100, 10) || !diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error || sink.packets != 1 || index_count != 1 || index_sims[0] != 0) return __LINE__;
    return 0;
}

TEST_API int test_recording_time_manual_and_sim_index(void) {
    reset();
    index_count = 0;
    struct diag_rec_ops indexed = ops;
    indexed.index = index_file;
    if (!diag_rec_begin(&sink, &indexed, 0, 1, 128, 100, 10)) return __LINE__;
    sink.duration_ms = 10;
    item.sim = 2;
    if (!diag_rec_append(&sink, &item)) return __LINE__;
    item.sequence++; item.mono_ms = 20; item.sim = 1;
    if (!diag_rec_append(&sink, &item) || sink.segment.index != 2) return __LINE__;
    item.sequence++; item.mono_ms = 21; item.sim = 0;
    if (!diag_rec_rotate_reason(&sink, &item, "manual") || !diag_rec_append(&sink, &item)) return __LINE__;
    diag_rec_finish(&sink, 0);
    if (sink.error || sink.segment.index != 3 || sink.packets != 3 || index_count != 3) return __LINE__;
    for (unsigned i = 0; i < 3; i++)
        if (index_segments[i] != i + 1 || index_offsets[i] != 0 || index_sims[i] != (i == 0 ? 2 : i == 1 ? 1 : 0)) return __LINE__;
    return 0;
}

#ifndef _WIN32
int main(void) {
    int rc;
    if ((rc = test_recording_frames())) return rc;
    if ((rc = test_recording_segments())) return rc;
    if ((rc = test_recording_faults())) return rc;
    if ((rc = test_recording_time_manual_and_sim_index())) return rc;
    if ((rc = test_recording_primary_sim())) return rc;
    if ((rc = test_recording_primary_sim_keeps_untagged_gnss())) return rc;
    return test_recording_queue();
}
#endif
