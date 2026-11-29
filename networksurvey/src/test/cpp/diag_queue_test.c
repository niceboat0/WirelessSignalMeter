#include "../../main/cpp/diag_queue.c"
#include "../../main/cpp/diag_recovery.h"
#include "../../main/cpp/diag_event.h"
#include <string.h>
#ifndef DIAG_QUEUE_HOST_DLL
#include <stdio.h>
#endif

#define CHECK(cond) do { if (!(cond)) return __LINE__; } while (0)

static int run_queue_tests(void) {
    static struct diag_queue q;
    struct diag_q_item it;
    uint8_t a[8] = {1,2,3,4,5,6,7,8};
    uint8_t b[4] = {9,9,9,9};
    diag_q_init(&q);
    CHECK(diag_q_empty(&q));
    CHECK(diag_q_push(&q, a, 8));
    CHECK(diag_q_push(&q, b, 4));
    CHECK(diag_q_count(&q) == 2);
    CHECK(diag_q_pop(&q, &it) && it.len == 8 && it.data[0] == 1 && it.data[7] == 8);
    CHECK(diag_q_pop(&q, &it) && it.len == 4 && it.data[0] == 9);
    CHECK(diag_q_empty(&q));
    CHECK(!diag_q_pop(&q, &it));

    /* fill then drop */
    diag_q_init(&q);
    for (int i = 0; i < DIAG_Q_SLOTS; i++) CHECK(diag_q_push(&q, a, 8));
    CHECK(!diag_q_push(&q, a, 8));
    CHECK(q.stats.dropped == 1);
    CHECK(diag_q_count(&q) == DIAG_Q_SLOTS);

    /* wrap the slot ring after draining some */
    for (int i = 0; i < 4; i++) CHECK(diag_q_pop(&q, &it));
    for (int i = 0; i < 4; i++) CHECK(diag_q_push(&q, b, 4));
    CHECK(diag_q_count(&q) == DIAG_Q_SLOTS);

    diag_q_init(&q);
    CHECK(!diag_q_push(&q, a, 0));
    CHECK(diag_q_push(&q, a, 8));

    /* priority classification: counters low, signalling/measurement high */
    CHECK(diag_code_priority(0xB888) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB883) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB884) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB8A7) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB842) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB860) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB84D) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB868) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB881) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB887) == DIAG_PRIO_LOW);
    /* Cumulative counters collapse to the newest frame. Samples and signalling do not. */
    CHECK(diag_code_coalesce(0xB888) && diag_code_lane(0xB888) == DIAG_LANE_COALESCE);
    CHECK(diag_code_coalesce(0xB842) && diag_code_coalesce(0xB860));
    CHECK(diag_code_coalesce(0xB84D) && diag_code_coalesce(0xB868) && diag_code_coalesce(0xB881));
    /* 0xB193 carries several earfcn subpackets with up to 8 cells each, so a
       per-code collapse could hide a different cell set: it stays a sample. */
    CHECK(!diag_code_coalesce(0xB193) && diag_code_lane(0xB193) == DIAG_LANE_LOW);
    CHECK(diag_code_coalesce(0xB119) && diag_code_coalesce(0xB123));
    CHECK(diag_code_coalesce(0xB14D) && diag_code_coalesce(0xB13C));
    CHECK(!diag_code_coalesce(0xB887) && diag_code_lane(0xB887) == DIAG_LANE_LOW);
    CHECK(!diag_code_coalesce(0xB883) && diag_code_lane(0xB883) == DIAG_LANE_LOW);
    CHECK(!diag_code_coalesce(0xB884) && diag_code_lane(0xB884) == DIAG_LANE_LOW);
    CHECK(!diag_code_coalesce(0xB8A7) && diag_code_lane(0xB8A7) == DIAG_LANE_LOW);
    CHECK(diag_code_lane(0xB821) == DIAG_LANE_HIGH);
    CHECK(diag_code_lane(0xB97F) == DIAG_LANE_HIGH);
    CHECK(diag_code_priority(0xB14D) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB14E) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB13C) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB16F) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB16D) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB16E) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB173) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB139) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB126) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB063) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB064) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB087) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB097) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB0A4) == DIAG_PRIO_LOW);
    CHECK(diag_code_priority(0xB0B4) == DIAG_PRIO_LOW);
    /* must NOT be dropped under pressure */
    CHECK(diag_code_priority(0xB821) == DIAG_PRIO_HIGH);   /* NR RRC */
    CHECK(diag_code_priority(0xB97F) == DIAG_PRIO_HIGH);   /* NR measurement DB */
    CHECK(diag_code_priority(0xB96A) == DIAG_PRIO_HIGH);   /* NR neighbour SINR */
    CHECK(diag_code_priority(0xB8D8) == DIAG_PRIO_HIGH);   /* nr_snr source */
    CHECK(diag_code_priority(0xB80B) == DIAG_PRIO_HIGH);   /* NR NAS */
    CHECK(diag_code_priority(0xB0C0) == DIAG_PRIO_HIGH);   /* LTE RRC */
    CHECK(diag_code_lane(0xB193) == DIAG_LANE_LOW);        /* LTE serving/neighbor burst */
    CHECK(diag_code_priority(0xB179) == DIAG_PRIO_HIGH);   /* LTE neighbor */
    CHECK(diag_code_priority(0xB184) == DIAG_PRIO_HIGH);   /* LTE CA config */
    CHECK(diag_code_priority(0xB0ED) == DIAG_PRIO_HIGH);   /* LTE NAS */
    CHECK(diag_code_priority(0x156E) == DIAG_PRIO_HIGH);   /* IMS SIP */

    /* No-output recovery is bounded and backs off before its one retry. */
    CHECK(!diag_recovery_due(-1, 0));
    CHECK(!diag_recovery_due(DIAG_RECOVERY_FIRST_MS - 1, 0));
    CHECK(diag_recovery_due(DIAG_RECOVERY_FIRST_MS, 0));
    CHECK(!diag_recovery_due(DIAG_RECOVERY_FIRST_MS + DIAG_RECOVERY_RETRY_MS - 1, 1));
    CHECK(diag_recovery_due(DIAG_RECOVERY_FIRST_MS + DIAG_RECOVERY_RETRY_MS, 1));
    CHECK(!diag_recovery_due(100000, DIAG_RECOVERY_MAX_ATTEMPTS));

    /* DIAG event framing: u16 item length, shortened time/literal payload, then full time/extended length. */
    uint8_t events[] = {
        0x05, 0x00, 0x47, 0xA6, 0x34, 0x12, 0x7E,
        0x0F, 0x00, 0x75, 0x6C, 1, 2, 3, 4, 5, 6, 7, 8, 4, 0xAA, 0xBB, 0xCC, 0xDD,
    };
    int event_pos = 0;
    struct diag_event_view event;
    CHECK(diag_event_next(events, sizeof events, &event_pos, &event) == 1);
    CHECK(event.id == 1607 && event.time_bytes == 2 && event.time_raw == 0x1234);
    CHECK(event.payload_len == 1 && event.payload[0] == 0x7E);
    CHECK(strcmp(diag_event_name(event.id), "LTE_RRC_OUT_OF_SERVICE") == 0);
    CHECK(strcmp(diag_event_rat(event.id), "LTE") == 0);
    CHECK(strcmp(diag_event_name(418), "CM_SYSTEM_MODE") == 0);
    CHECK(strcmp(diag_event_rat(418), "RADIO") == 0);
    struct diag_event_view first_event = event;
    CHECK(diag_event_next(events, sizeof events, &event_pos, &event) == 1);
    CHECK(event.id == 3189 && event.time_bytes == 8 && event.payload_len == 4);
    CHECK(event.payload[0] == 0xAA && event.payload[3] == 0xDD);
    CHECK(strcmp(diag_event_rat(event.id), "NR") == 0);
    CHECK(diag_event_next(events, sizeof events, &event_pos, &event) == 0);
    CHECK(event_pos == (int)sizeof events && first_event.id != event.id);
    event_pos = (int)sizeof events - 1;
    CHECK(diag_event_next(events, sizeof events, &event_pos, &event) == -1);
    uint8_t actual_event[] = {0x0B, 0x00, 0xA1, 0x21, 0x54, 0x24, 0xE8, 0x11,
                              0xF0, 0xA9, 0x13, 0x01, 0x05};
    event_pos = 0;
    CHECK(diag_event_next(actual_event, sizeof actual_event, &event_pos, &event) == 1);
    CHECK(event.id == 417 && event.time_bytes == 8 && event.payload_len == 1);
    CHECK(event.payload[0] == 5 && event_pos == (int)sizeof actual_event);

    /* split-queue behaviour: a counter flood on the low priority queue must
       never evict a high-priority record, and the high queue drains first. */
    static struct diag_queue hi, lo;
    diag_q_init(&hi);
    diag_q_init(&lo);
    CHECK(diag_q_push(&hi, a, 8));                 /* one RRC-class record */
    for (int i = 0; i < DIAG_Q_SLOTS; i++) CHECK(diag_q_push(&lo, b, 4));  /* flood */
    CHECK(!diag_q_push(&lo, b, 4));                /* low queue drops the excess */
    CHECK(lo.stats.dropped == 1);
    CHECK(diag_q_count(&hi) == 1);                 /* high record survived */
    CHECK(diag_q_pop(&hi, &it) && it.len == 8 && it.data[0] == 1);

    struct diag_epoch_barrier barrier = {0};
    CHECK(diag_epoch_allows(&barrier, 0));
    diag_epoch_mark(&barrier, 200);
    CHECK(!diag_epoch_allows(&barrier, 0));
    CHECK(!diag_epoch_allows(&barrier, 199));
    CHECK(!diag_epoch_allows(&barrier, 200));
    CHECK(diag_epoch_allows(&barrier, 201));
    diag_epoch_mark(&barrier, 0);
    CHECK(!diag_epoch_allows(&barrier, 300));
    diag_epoch_mark(&barrier, 300);
    CHECK(diag_epoch_allows(&barrier, 301));
    diag_q_drop_epoch(&lo, 12);
    CHECK(lo.stats.dropped == 2 && lo.stats.epoch_dropped == 1);
    CHECK(lo.stats.dropped_bytes == 16);
    diag_q_init(&lo);
    CHECK(lo.stats.dropped == 0 && lo.stats.epoch_dropped == 0);

    /* A PDSCH flood keeps one latest frame and does not occupy or drop sample slots. */
    static struct diag_latest_set latest;
    uint8_t packet[16];
    diag_latest_init(&latest);
    CHECK(!diag_latest_push(&latest, 0xB8A7, a, 8));
    CHECK(!diag_latest_push(&latest, 0xB821, a, 8));
    for (int i = 0; i < 64; i++) {
        packet[0] = (uint8_t)i;
        CHECK(diag_latest_push(&latest, 0xB888, packet, sizeof packet));
    }
    CHECK(diag_latest_count(&latest) == 1);
    CHECK(latest.superseded == 63);
    CHECK(diag_latest_pop(&latest, &it) && it.len == sizeof packet && it.data[0] == 63);
    CHECK(!diag_latest_pending(&latest));
    packet[0] = 1;
    CHECK(diag_latest_push(&latest, 0xB888, packet, sizeof packet));
    packet[0] = 2;
    CHECK(diag_latest_push(&latest, 0xB842, packet, sizeof packet));
    CHECK(diag_latest_count(&latest) == 2);
    int seen_pdsch = 0, seen_pdcp = 0;
    for (int n = 0; n < 2; n++) {
        CHECK(diag_latest_pop(&latest, &it));
        if (it.data[0] == 1) seen_pdsch = 1;
        if (it.data[0] == 2) seen_pdcp = 1;
    }
    CHECK(seen_pdsch && seen_pdcp && !diag_latest_pending(&latest));
    diag_q_init(&lo);
    for (int i = 0; i < DIAG_Q_SLOTS; i++) CHECK(diag_q_push(&lo, b, 4));
    CHECK(diag_latest_push(&latest, 0xB860, a, 8));
    CHECK(diag_q_count(&lo) == DIAG_Q_SLOTS && lo.stats.dropped == 0);
    CHECK(!diag_q_push(&lo, a, 8));
    CHECK(lo.stats.dropped == 1 && diag_latest_count(&latest) == 1);
    return 0;
}

#ifdef DIAG_QUEUE_HOST_DLL
__declspec(dllexport) int test_diag_queue(void) { return run_queue_tests(); }
#else
int main(void) {
    int result = run_queue_tests();
    if (result) fprintf(stderr, "diag_queue_test failed at line %d\n", result);
    else printf("diag_queue_test ok\n");
    return result != 0;
}
#endif
