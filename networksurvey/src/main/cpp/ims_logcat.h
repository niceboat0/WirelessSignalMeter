/* Samsung AP logcat IMS/SIP line parser. No I/O, no process control.
   The parsed event is built from a redacted line. The optional raw SIP text
   is extracted separately and must stay in memory rather than diagnostics. */
#ifndef IMS_LOGCAT_H
#define IMS_LOGCAT_H

#include <stddef.h>
#include <stdint.h>

enum lc_kind {
    LC_NONE = 0,
    LC_SIP_SAMSUNG,
    LC_SIP_GENERIC,
    LC_RCS_SKIP,
    LC_CODEC,
    LC_CALL_STATE,
    LC_IMS_CAUSE,
    LC_BEARER_LOST_QCI2,
    LC_DEREG_CSEQ,
    LC_IMS_REASON,
    LC_KPI_SIP,
    LC_KPI_TOTAL,
    LC_KPI_PDN,
    LC_IMSREGI_REGISTERED,
    LC_IMSREGI_DEREGISTERED,
    LC_AIRPLANE,
    LC_REGISTER_AP,
    LC_DEREGISTER_AP
};

struct lc_event {
    enum lc_kind kind;
    int64_t t_ms;
    int tx;                 /* 1 = UE sent (UL), 0 = received (DL), -1 unknown */
    int code;
    long cseq;
    int err, crbt_video, dir, sip_cause, ims_reason, dereg_cseq, airplane_on, reg_reason;
    double kpi;
    char method[16];
    char reason[32];
    char cseq_m[16];
    char codec[16];
    /* Redacted SIP message text for the live detail view. Points into the line
       passed to lc_parse_line, so the caller owns its lifetime; it is never
       exported (decoded_tree_private is stripped by the app). */
    const char *raw;
    /* Call-ID hash when the line carries one (Samsung SIPMSG normally does not;
       the value is then 0 and the dedup table falls back to a wildcard). */
    uint32_t call_hash;
};

void lc_redact_line(const char *in, char *out, size_t cap);
/* Copy the original SIP message text after the log prefix/direction marker.
   This intentionally preserves identifiers for the explicit raw-copy action. */
void lc_extract_sip_text(const char *line, char *out, size_t cap);
int lc_keep_line(const char *line);
int lc_is_noisy(const char *line);
/* Parse one redacted `logcat -v epoch` line. samsung_fmt_seen is 1 after any SIPMSG.
   Returns 1 if *out is filled. Sets *samsung_fmt to 1 when a SIPMSG tag is seen. */
int lc_parse_line(const char *line, int samsung_fmt_seen, int *samsung_fmt, struct lc_event *out);

#endif
