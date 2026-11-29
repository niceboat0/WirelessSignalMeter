#include "../../main/cpp/signal_hex.h"
#include <stdio.h>
#include <string.h>

#define CHECK(cond) do { if (!(cond)) { fprintf(stderr, "FAIL %s:%d %s\n", __FILE__, __LINE__, #cond); return 1; } } while (0)

static uint8_t big[SIGNAL_HEX_MAX_BYTES + 10];
static char big_out[2 * SIGNAL_HEX_MAX_BYTES + 64];

int main(void) {
    char out[64];
    int truncated = -1;

    /* LTE UL-CCCH rrcConnectionRequest-style bytes, contiguous lowercase hex. */
    const uint8_t pdu[] = { 0x40, 0x12, 0xab, 0xcd, 0xef, 0x00, 0x9f };
    CHECK(signal_hex_encode(out, sizeof(out), pdu, sizeof(pdu), &truncated) == 14);
    CHECK(strcmp(out, "4012abcdef009f") == 0);
    CHECK(truncated == 0);

    /* Empty input writes an empty string. */
    CHECK(signal_hex_encode(out, sizeof(out), pdu, 0, &truncated) == 0);
    CHECK(out[0] == 0 && truncated == 0);
    CHECK(signal_hex_encode(out, sizeof(out), NULL, 4, &truncated) == 0);
    CHECK(out[0] == 0);

    /* A small buffer keeps whole bytes only and stays terminated. */
    char small[6];
    CHECK(signal_hex_encode(small, sizeof(small), pdu, sizeof(pdu), &truncated) == 4);
    CHECK(strcmp(small, "4012") == 0);
    CHECK(truncated == 1);

    /* No room at all. */
    CHECK(signal_hex_encode(small, 0, pdu, sizeof(pdu), &truncated) == 0);

    /* Input beyond the byte cap is dropped and flagged. */
    for (size_t i = 0; i < sizeof(big); i++) big[i] = (uint8_t)i;
    int written = signal_hex_encode(big_out, sizeof(big_out), big, (int)sizeof(big), &truncated);
    CHECK(written == 2 * SIGNAL_HEX_MAX_BYTES);
    CHECK(truncated == 1);
    CHECK(big_out[written] == 0);
    CHECK(memcmp(big_out, "00010203", 8) == 0);

    /* A NULL truncated pointer is allowed. */
    CHECK(signal_hex_encode(out, sizeof(out), pdu, 2, NULL) == 4);

    printf("signal_hex_test passed\n");
    return 0;
}
