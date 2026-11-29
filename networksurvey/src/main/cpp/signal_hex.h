#ifndef SIGNAL_HEX_H
#define SIGNAL_HEX_H
/*
 * Raw signaling bytes for the signaling page's "copy raw PDU" action (#56).
 * The PDU is written as contiguous lowercase hex so it can be pasted into an
 * ASN.1 / NAS decoder or Wireshark as-is. Bytes beyond SIGNAL_HEX_MAX_BYTES are
 * dropped and reported through *truncated; the output is always terminated.
 */
#include <stdint.h>

#define SIGNAL_HEX_MAX_BYTES 16384

/* Returns the number of hex characters written, excluding the terminator. */
static int signal_hex_encode(char *out, int cap, const uint8_t *data, int len, int *truncated) {
    static const char digits[] = "0123456789abcdef";
    if (truncated) *truncated = 0;
    if (!out || cap <= 0) return 0;
    out[0] = 0;
    if (!data || len <= 0) return 0;
    int count = len;
    if (count > SIGNAL_HEX_MAX_BYTES) count = SIGNAL_HEX_MAX_BYTES;
    if (count > (cap - 1) / 2) count = (cap - 1) / 2;
    for (int i = 0; i < count; i++) {
        out[i * 2] = digits[data[i] >> 4];
        out[i * 2 + 1] = digits[data[i] & 15];
    }
    out[count * 2] = 0;
    if (truncated && count < len) *truncated = 1;
    return count * 2;
}

#endif
