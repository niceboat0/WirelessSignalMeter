#include "../../main/cpp/diag_queue.c"
#include "../../main/cpp/diag_recovery.h"
#include "../../main/cpp/diag_clock.h"
#include "../../main/cpp/diag_event.h"
#include "../../main/cpp/diag_log.h"
#include "../../main/cpp/diag_dci_health.h"
#include "../../main/cpp/lte_nas_parameters.h"
#include <string.h>
#ifndef DIAG_QUEUE_HOST_DLL
#include <stdio.h>
#endif

#define CHECK(cond) do { if (!(cond)) return __LINE__; } while (0)
#ifdef DIAG_QUEUE_HOST_DLL
int _fltused;
#endif

static int run_queue_tests(void) {
    struct diag_clock clock = {0};
    CHECK(diag_packet_time(&clock, 100500, 100000, 10000) == 100000);
    for (int i = 0; i < 9; i++)
        CHECK(diag_packet_time(&clock, 101140 + 640 * i, 109000, 19000) == 100640 + 640 * i);
    CHECK(diag_packet_time(&clock, 108820, 109000, 19000) == 108320);
    CHECK(diag_packet_time(&clock, 0, 109000, 19000) == 0);
    CHECK(diag_packet_time(&clock, 109500, 169000, 19000) == 169000);
    CHECK(diag_packet_time(&clock, 105500, 170000, 20000) == 165000);
    CHECK(diag_packet_time(&clock, 135500, 200000, 50000) == 200000);
    static struct diag_queue q;
    struct diag_q_item it;
    uint8_t a[8] = {1,2,3,4,5,6,7,8};
    uint8_t b[4] = {9,9,9,9};
    diag_q_init(&q);
    CHECK(diag_q_empty(&q));
    CHECK(diag_q_push(&q, a, 8, 0));
    CHECK(diag_q_push(&q, b, 4, 0));
    CHECK(diag_q_count(&q) == 2);
    CHECK(diag_q_pop(&q, &it) && it.len == 8 && it.data[0] == 1 && it.data[7] == 8);
    CHECK(diag_q_pop(&q, &it) && it.len == 4 && it.data[0] == 9);
    CHECK(diag_q_empty(&q));
    CHECK(!diag_q_pop(&q, &it));

    /* the SIM tag rides along with the record (DCI extended header) */
    diag_q_init(&q);
    CHECK(diag_q_push(&q, a, 8, 1));
    CHECK(diag_q_pop(&q, &it) && it.sim == 1);
    CHECK(diag_q_push(&q, a, 8, DIAG_SIM_UNKNOWN));
    CHECK(diag_q_pop(&q, &it) && it.sim == DIAG_SIM_UNKNOWN);
    CHECK(!diag_q_push(&q, a, 8, DIAG_SIM_STATES));

    /* fill then drop */
    diag_q_init(&q);
    for (int i = 0; i < DIAG_Q_SLOTS; i++) CHECK(diag_q_push(&q, a, 8, 0));
    CHECK(!diag_q_push(&q, a, 8, 0));
    CHECK(q.stats.dropped == 1);
    CHECK(diag_q_count(&q) == DIAG_Q_SLOTS);

    /* wrap the slot ring after draining some */
    for (int i = 0; i < 4; i++) CHECK(diag_q_pop(&q, &it));
    for (int i = 0; i < 4; i++) CHECK(diag_q_push(&q, b, 4, 0));
    CHECK(diag_q_count(&q) == DIAG_Q_SLOTS);

    diag_q_init(&q);
    CHECK(!diag_q_push(&q, a, 0, 0));
    CHECK(diag_q_push(&q, a, 8, 0));

    /* SM8750 cold start: 346 callbacks arrived before the worker caught up.
       Mix short and full-size records, wrapping both pools and the FIFO. */
    static struct diag_short_pool pool;
    static uint8_t burst_packet[DIAG_Q_SLOT];
    diag_q_init_burst(&q, &pool);
    for (unsigned round = 0; round < 5; round++) {
        for (unsigned i = 0; i < 346; i++) {
            uint16_t size = i % 10 ? 260 : DIAG_Q_SLOT;
            burst_packet[0] = (uint8_t)i;
            burst_packet[size - 1] = (uint8_t)(i >> 8);
            CHECK(diag_q_push(&q, burst_packet, size, i % DIAG_SIM_STATES));
        }
        for (unsigned i = 0; i < 346; i++) {
            CHECK(diag_q_pop(&q, &it));
            CHECK(it.len == (i % 10 ? 260 : DIAG_Q_SLOT) && it.sim == i % DIAG_SIM_STATES);
            CHECK(it.data[0] == (uint8_t)i && it.data[it.len - 1] == (uint8_t)(i >> 8));
        }
        CHECK(!q.short_count && !q.count && !q.stats.dropped && q.stats.high_water == 346);
    }
    for (unsigned i = 0; i < DIAG_Q_ENTRIES; i++) CHECK(diag_q_push(&q, a, 8, 0));
    CHECK(!diag_q_push(&q, a, 8, 0) && q.stats.dropped == 1);
    for (unsigned i = 0; i < DIAG_Q_SHORT_SLOTS; i++) {
        CHECK(diag_q_pop(&q, &it) && it.data[0] == 1);
        CHECK(diag_q_push(&q, b, 4, 1));
    }
    for (unsigned i = 0; i < DIAG_Q_ENTRIES; i++) {
        CHECK(diag_q_pop(&q, &it) && it.data[0] == (i < DIAG_Q_SLOTS ? 1 : 9));
    }
    CHECK(!q.short_count && !q.count);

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
    CHECK(diag_code_priority(0x1476) == DIAG_PRIO_LOW);   /* GNSS position (#108): recording-only */
    CHECK(diag_code_lane(0xB16C) == DIAG_LANE_LOW && !diag_code_coalesce(0xB16C));
    CHECK(diag_code_lane(0xB885) == DIAG_LANE_LOW && !diag_code_coalesce(0xB885));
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
    diag_q_init(&q);
    for (int index = 0; index < DIAG_Q_SLOTS - 12; index++)
        CHECK(diag_q_push_sample(&q, 0xB887, a, 8, 0));
    CHECK(!diag_q_push_sample(&q, 0xB887, a, 8, 0));
    for (int index = 0; index < 4; index++) {
        CHECK(diag_q_push_sample(&q, 0xB885, b, 4, 1));
        CHECK(diag_q_push_sample(&q, 0xB16C, b, 4, 1));
        CHECK(diag_q_push_sample(&q, 0xB193, b, 4, 1));
    }
    CHECK(!diag_q_push_sample(&q, 0xB885, b, 4, 1));
    CHECK(q.stats.shed_samples == 1 && q.stats.dropped_b885 == 1 && q.stats.dropped == 2);
    CHECK(diag_recovery_after_probe(8000, 0, 0, 1, 0));
    CHECK(diag_recovery_after_probe(8000, 0, 17, 0, 0));
    CHECK(diag_recovery_after_probe(8000, 0, 17, 1, 1));
    CHECK(!diag_recovery_after_probe(11999, 0, 17, 1, 0));
    CHECK(diag_recovery_after_probe(12000, 0, 17, 1, 0));
    CHECK(!diag_recovery_after_probe(19999, 1, 17, 1, 0));
    CHECK(diag_recovery_after_probe(20000, 1, 17, 1, 0));
    CHECK(!diag_recovery_after_probe(20000, 2, 17, 1, 0));
    CHECK(!diag_recovery_after_probe(20000, 1, 0, 1, 0));
    CHECK(!diag_router_startup_due(2999, 0, 0, 0, 0));
    CHECK(diag_router_startup_due(3000, 0, 0, 0, 0));
    CHECK(!diag_router_startup_due(3999, 0, 0, 0, 1));
    CHECK(diag_router_startup_due(4000, 0, 0, 0, 1));
    CHECK(!diag_router_startup_due(4000, 0, 0, 1, 0));
    CHECK(!diag_router_startup_due(4000, 0, 1, 0, 0));
    diag_q_init_burst(&q, &pool);
    for (unsigned i = 0; i < DIAG_Q_ENTRIES - 12; i++)
        CHECK(diag_q_push_sample(&q, 0xB887, a, 8, 0));
    CHECK(!diag_q_push_sample(&q, 0xB887, a, 8, 0));
    CHECK(diag_q_push_sample(&q, 0xB885, a, 8, 0));
    CHECK(!diag_recovery_due(-1, 0));
    CHECK(!diag_recovery_due(DIAG_RECOVERY_FIRST_MS - 1, 0));
    CHECK(diag_recovery_due(DIAG_RECOVERY_FIRST_MS, 0));
    CHECK(!diag_recovery_due(DIAG_RECOVERY_FIRST_MS + DIAG_RECOVERY_RETRY_MS - 1, 1));
    CHECK(diag_recovery_due(DIAG_RECOVERY_FIRST_MS + DIAG_RECOVERY_RETRY_MS, 1));
    CHECK(!diag_recovery_due(100000, DIAG_RECOVERY_MAX_ATTEMPTS));
    CHECK(diag_dci_notice_state(0x10002) == DIAG_CHANNEL_OPEN);
    CHECK(diag_dci_notice_state(0x20002) == DIAG_CHANNEL_CLOSED);
    CHECK(diag_dci_notice_state(0x10004) == DIAG_CHANNEL_UNKNOWN); /* LPASS */
    CHECK(diag_dci_notice_state(0x30002) == DIAG_CHANNEL_UNKNOWN); /* ambiguous */
    CHECK(diag_dci_notice_state(2) == DIAG_CHANNEL_UNKNOWN);
    CHECK(!diag_channel_recovery_allowed(DIAG_CHANNEL_CLOSED, 100, 99));
    CHECK(!diag_channel_recovery_allowed(DIAG_CHANNEL_CLOSED, 100, 30099));
    CHECK(diag_channel_recovery_allowed(DIAG_CHANNEL_CLOSED, 100, 30100));
    CHECK(diag_channel_recovery_allowed(DIAG_CHANNEL_UNKNOWN, 100, 101));
    CHECK(diag_channel_recovery_allowed(DIAG_CHANNEL_OPEN, 100, 101));
    CHECK(diag_client_rebuild_allowed(1, 0, DIAG_CHANNEL_UNKNOWN));
    CHECK(diag_client_rebuild_allowed(1, 0, DIAG_CHANNEL_OPEN));
    CHECK(!diag_client_rebuild_allowed(1, 0, DIAG_CHANNEL_CLOSED));
    CHECK(!diag_client_rebuild_allowed(2, 0, DIAG_CHANNEL_OPEN));
    CHECK(!diag_client_rebuild_allowed(1, 1137, DIAG_CHANNEL_OPEN));
    CHECK(!diag_client_rebuild_allowed(1, 1137, DIAG_CHANNEL_UNKNOWN));
    struct diag_dci_health before = {2, 3, 100, 200, 0}, after = {5, 4, 150, 250, 0}, delta;
    CHECK(diag_dci_health_delta(&before, &after, &delta));
    CHECK(delta.log_dropped == 3 && delta.event_dropped == 1 && delta.log_received == 50 &&
          delta.event_received == 50 && delta.reset_status == 0);
    after.event_received = 0;
    CHECK(!diag_dci_health_delta(&before, &after, &delta));
    before.log_received = UINT32_MAX;
    after = (struct diag_dci_health){5, 4, 10, 250, 0};
    CHECK(!diag_dci_health_delta(&before, &after, &delta));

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
    CHECK(!event.extended && !event.sim && !event.subscription);

    uint8_t ext_event[] = {0x98, 1, 0, 0, 2, 0, 0, 0, 0xfe, 0xff, 0xff, 0xff,
                          0x0b, 0, 0xa1, 0x21, 0x54, 0x24, 0xe8, 0x11, 0xf0, 0xa9, 0x13, 1, 5};
    for (int cut = 1; cut < (int)sizeof ext_event; cut++) {
        event_pos = 0;
        CHECK(diag_event_next(ext_event, cut, &event_pos, &event) == -1);
        CHECK(event_pos == 0);
    }
    event_pos = 0;
    CHECK(diag_event_next(ext_event, sizeof ext_event, &event_pos, &event) == 1);
    CHECK(event.id == 417 && event.extended && event.subscription == 2 && event.sim == 2);
    ext_event[4] = 7; /* retain event without assigning it to SIM 1 */
    event_pos = 0;
    CHECK(diag_event_next(ext_event, sizeof ext_event, &event_pos, &event) == 1);
    CHECK(event.subscription == 7 && !event.sim);
    ext_event[8] = 0xff; /* a log marker cannot be accepted as an event */
    event_pos = 0;
    CHECK(diag_event_next(ext_event, sizeof ext_event, &event_pos, &event) == -1);
    ext_event[8] = 0xfe;
    ext_event[1] = 2;
    CHECK(diag_event_next(ext_event, sizeof ext_event, &event_pos, &event) == -1);
    /* A legal standard item length of 0x98 must not be mistaken for an extended header. */
    uint8_t long_event[154] = {0x98, 0, 0x47, 0xe6, 0, 0, 147};
    event_pos = 0;
    CHECK(diag_event_next(long_event, sizeof long_event, &event_pos, &event) == 1);
    CHECK(event.payload_len == 147 && !event.extended);

    /* split-queue behaviour: a counter flood on the low priority queue must
       never evict a high-priority record, and the high queue drains first. */
    static struct diag_queue hi, lo;
    diag_q_init(&hi);
    diag_q_init(&lo);
    CHECK(diag_q_push(&hi, a, 8, 0));                 /* one RRC-class record */
    for (int i = 0; i < DIAG_Q_SLOTS; i++) CHECK(diag_q_push(&lo, b, 4, 0));  /* flood */
    CHECK(!diag_q_push(&lo, b, 4, 0));                /* low queue drops the excess */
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
    CHECK(!diag_latest_push(&latest, 0xB8A7, a, 8, 0));
    CHECK(!diag_latest_push(&latest, 0xB821, a, 8, 0));
    for (int i = 0; i < 64; i++) {
        packet[0] = (uint8_t)i;
        CHECK(diag_latest_push(&latest, 0xB888, packet, sizeof packet, 0));
    }
    CHECK(diag_latest_count(&latest) == 1);
    CHECK(latest.superseded == 63);
    CHECK(diag_latest_pop(&latest, &it) && it.len == sizeof packet && it.data[0] == 63);
    CHECK(!diag_latest_pending(&latest));
    packet[0] = 1;
    CHECK(diag_latest_push(&latest, 0xB888, packet, sizeof packet, 0));
    packet[0] = 2;
    CHECK(diag_latest_push(&latest, 0xB842, packet, sizeof packet, 0));
    CHECK(diag_latest_count(&latest) == 2);
    int seen_pdsch = 0, seen_pdcp = 0;
    for (int n = 0; n < 2; n++) {
        CHECK(diag_latest_pop(&latest, &it));
        if (it.data[0] == 1) seen_pdsch = 1;
        if (it.data[0] == 2) seen_pdcp = 1;
    }
    CHECK(seen_pdsch && seen_pdcp && !diag_latest_pending(&latest));
    /* Identical codes on different subscriptions have independent absolute counters. */
    diag_latest_init(&latest);
    CHECK(diag_latest_push(&latest, 0xB888, a, sizeof a, 0));
    CHECK(diag_latest_push(&latest, 0xB888, b, sizeof b, 1));
    CHECK(diag_latest_count(&latest) == 2 && latest.superseded == 0);
    CHECK(diag_latest_push(&latest, 0xB888, b, sizeof b, 0));
    CHECK(diag_latest_count(&latest) == 2 && latest.superseded == 1);
    unsigned seen_sims = 0;
    while (diag_latest_pop(&latest, &it)) seen_sims |= 1u << it.sim;
    CHECK(seen_sims == 3);
    CHECK(diag_latest_push(&latest, 0xB888, a, sizeof a, 0));
    CHECK(diag_latest_push(&latest, 0xB888, b, sizeof b, 1));
    CHECK(diag_latest_push(&latest, 0xB888, a, sizeof a, DIAG_SIM_UNKNOWN));
    CHECK(diag_latest_push(&latest, 0xB888, b, sizeof b, DIAG_SIM_UNKNOWN));
    CHECK(diag_latest_count(&latest) == 3 && latest.superseded == 2);
    seen_sims = 0;
    while (diag_latest_pop(&latest, &it)) seen_sims |= 1u << it.sim;
    CHECK(seen_sims == 7);
    CHECK(!diag_latest_push(&latest, 0xB888, a, sizeof a, DIAG_SIM_STATES));
    /* Every cumulative code fits for both subscriptions and the unknown lane. */
    diag_latest_init(&latest);
    unsigned cumulative_codes = 0;
    for (unsigned code = 0; code <= UINT16_MAX; code++) {
        if (!diag_code_coalesce((uint16_t)code)) continue;
        cumulative_codes++;
        for (uint8_t sim = 0; sim < DIAG_SIM_STATES; sim++)
            CHECK(diag_latest_push(&latest, (uint16_t)code, a, sizeof a, sim));
    }
    CHECK(diag_latest_count(&latest) == cumulative_codes * DIAG_SIM_STATES);
    CHECK(latest.dropped == 0 && latest.superseded == 0);
    diag_latest_init(&latest);
    diag_q_init(&lo);
    for (int i = 0; i < DIAG_Q_SLOTS; i++) CHECK(diag_q_push(&lo, b, 4, 0));
    CHECK(diag_latest_push(&latest, 0xB860, a, 8, 0));
    CHECK(diag_q_count(&lo) == DIAG_Q_SLOTS && lo.stats.dropped == 0);
    CHECK(!diag_q_push(&lo, a, 8, 0));
    CHECK(lo.stats.dropped == 1 && diag_latest_count(&latest) == 1);

    /* Mixed DCI logs: ordinary, SIM 2, unsupported, then a valid SIM 1. */
    uint8_t logs[] = {
        12, 0, 0xc2, 0xb0, 0, 0, 0, 0, 0, 0, 0, 0,
        0x98, 1, 0, 0, 2, 0, 0, 0, 0xff, 0xff, 0xff, 0xff,
        12, 0, 0xc2, 0xb0, 0, 0, 0, 0, 0, 0, 0, 0,
        0x98, 1, 0, 0, 7, 0, 0, 0, 0xff, 0xff, 0xff, 0xff,
        12, 0, 0xc2, 0xb0, 0, 0, 0, 0, 0, 0, 0, 0,
        0x98, 1, 0, 0, 1, 0, 0, 0, 0xff, 0xff, 0xff, 0xff,
        12, 0, 0xc2, 0xb0, 0, 0, 0, 0, 0, 0, 0, 0,
    };
    int log_pos = 0;
    struct diag_log_view log;
    CHECK(diag_log_next(logs, sizeof logs, &log_pos, &log) == 1);
    CHECK(log.sim == DIAG_SIM_UNKNOWN && !log.extended);
    CHECK(diag_log_next(logs, sizeof logs, &log_pos, &log) == 1);
    CHECK(log.sim == 1 && log.subscription == 2 && log.extended);
    CHECK(diag_log_next(logs, sizeof logs, &log_pos, &log) == 1);
    CHECK(log.sim == DIAG_SIM_UNKNOWN && log.subscription == 7 && log.extended);
    CHECK(diag_log_next(logs, sizeof logs, &log_pos, &log) == 1);
    CHECK(log.sim == 0 && log.subscription == 1 && log.extended);
    CHECK(diag_log_next(logs, sizeof logs, &log_pos, &log) == 0 && log_pos == (int)sizeof logs);
    for (int cut = 1; cut < 24; cut++) {
        log_pos = 0;
        CHECK(diag_log_next(logs + 12, cut, &log_pos, &log) == -1);
        CHECK(log_pos == 0);
    }
    /* A normal record whose little-endian size is 0x0198 is not extended. */
    uint8_t long_log[408] = {0x98, 1, 0xc2, 0xb0};
    log_pos = 0;
    CHECK(diag_log_next(long_log, sizeof long_log, &log_pos, &log) == 1);
    CHECK(log.len == sizeof long_log && !log.extended && log.sim == DIAG_SIM_UNKNOWN);

    uint8_t rar[12] = {24};
    rar[7] = 4;
    CHECK(lte_rach_ta(rar, sizeof rar) == 0);
    rar[10] = 2; rar[11] = 5;
    CHECK(lte_rach_ta(rar, sizeof rar) == 1282);
    rar[10] = 3;
    CHECK(lte_rach_ta(rar, sizeof rar) == -1);
    rar[10] = 0; rar[11] = 0;
    rar[4] = 1;
    CHECK(lte_rach_ta(rar, sizeof rar) == -1);
    rar[4] = 0; rar[7] = 0;
    CHECK(lte_rach_ta(rar, sizeof rar) == -1);
    CHECK(lte_rach_ta(rar, 11) == -1 && lte_rach_ta(NULL, 12) == -1);

    CHECK(ambr_eps_kbps(63, 0, 0) == 63);
    CHECK(ambr_eps_kbps(127, 0, 0) == 568);
    CHECK(ambr_eps_kbps(254, 0, 0) == 8640);
    CHECK(ambr_eps_kbps(254, 74, 0) == 16000);
    CHECK(ambr_eps_kbps(254, 186, 0) == 128000);
    CHECK(ambr_eps_kbps(254, 250, 1) == 512000);
    CHECK(ambr_eps_kbps(1, 1, 1) == 512000);
    CHECK(ambr_eps_kbps(1, 1, 255) == 65280000);
    CHECK(ambr_eps_kbps(254, 255, 0) == 256000);
    double dl, ul;
    /* Fixed TV, half-octet TV and TLV-E can all precede the AMBR IE. */
    const uint8_t apn_ambr[] = {0x32, 3, 0x58, 0, 0x81, 0x7b, 0, 2, 0, 0,
                               0x5e, 6, 254, 254, 250, 250, 1, 2};
    lte_apn_ambr(apn_ambr, sizeof apn_ambr, &dl, &ul);
    CHECK(dl == 512000 && ul == 768000);
    lte_apn_ambr(apn_ambr, sizeof apn_ambr - 1, &dl, &ul);
    CHECK(dl == 0 && ul == 0);
    const uint8_t extended_ambr[] = {0x5f, 6, 3, 0x40, 0, 7, 0, 100,
                                    0x5e, 2, 63, 63};
    lte_apn_ambr(extended_ambr, sizeof extended_ambr, &dl, &ul);
    CHECK(dl == 65536000 && ul == 100000000);
    const uint8_t low_extended[] = {0x5f, 6, 3, 0, 100, 7, 0, 2,
                                  0x5e, 2, 63, 63};
    lte_apn_ambr(low_extended, sizeof low_extended, &dl, &ul);
    CHECK(dl == 63 && ul == 63);
    const uint8_t invalid_unit[] = {0x5f, 6, 0, 0, 100, 0, 0, 100};
    lte_apn_ambr(invalid_unit, sizeof invalid_unit, &dl, &ul);
    CHECK(dl == 0 && ul == 0);
    const uint8_t reserved_unit[] = {0, 0x40, 0};
    CHECK(extended_apn_ambr_kbps(reserved_unit) == 65536000);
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
