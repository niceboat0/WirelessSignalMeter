/* Pins which DIAG log codes are requested only while a QMDL / DLF recording runs (#108).
 * The tables are extracted verbatim from root_diag.c by extract_record_mask_test.py.
 * Live-only, "不录制" and CSV tasks never start the native recording, so they only
 * ever request k_default_codes / bootstrap / probe / CA-state codes. */
#include <stdint.h>
#include <stdio.h>
#include "diag_record_mask_under_test.inc"

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "diag_record_mask_test: line %d\n", __LINE__); return 1; } } while (0)

static int count_in(const uint16_t *codes, int n, uint16_t code) {
    int found = 0;
    for (int i = 0; i < n; i++) if (codes[i] == code) found++;
    return found;
}

int main(void) {
    const uint16_t gnss_position = 0x1476;
    /* Recording mask (QMDL and DLF share qmdl_start -> qmdl_request_mask) carries it once. */
    CHECK(count_in(k_qmdl_codes, N_QMDL_CODES, gnss_position) == 1);
    /* No duplicates inside the recording-only list. */
    for (int i = 0; i < N_QMDL_CODES; i++) CHECK(count_in(k_qmdl_codes, N_QMDL_CODES, k_qmdl_codes[i]) == 1);
    /* Never part of any mask requested without a recording. */
    for (int i = 0; i < N_DEFAULT; i++) {
        CHECK(k_default_codes[i].code != gnss_position);
        CHECK(count_in(k_qmdl_codes, N_QMDL_CODES, k_default_codes[i].code) == 0);
    }
    CHECK(count_in(k_nr_bootstrap_codes, N_NR_BOOTSTRAP, gnss_position) == 0);
    CHECK(count_in(k_neighbor_probe_codes, N_NEIGHBOR_PROBES, gnss_position) == 0);
    CHECK(g_nr_ca_state_code != gnss_position);
    /* Measurement / clock reports are deliberately not requested (volume, not needed for the track). */
    CHECK(count_in(k_qmdl_codes, N_QMDL_CODES, 0x1477) == 0);
    CHECK(count_in(k_qmdl_codes, N_QMDL_CODES, 0x1478) == 0);
    puts("diag_record_mask_test passed");
    return 0;
}
