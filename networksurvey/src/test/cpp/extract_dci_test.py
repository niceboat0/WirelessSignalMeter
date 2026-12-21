"""Extract production C blocks for the freestanding DCI lifecycle test."""
import pathlib
import sys

root = pathlib.Path(__file__).resolve().parents[4]
source = (root / "networksurvey/src/main/cpp/root_diag.c").read_text(encoding="utf-8")
target = pathlib.Path(sys.argv[1])
target.mkdir(parents=True, exist_ok=True)


def block(start, end):
    first = source.index(start)
    return source[first:source.index(end, first)]


blocks = {
    "util": "\n".join([
        block("#define NA_I ", "\n"), block("#define NA_F ", "\n"),
        block("struct jb {", "static atomic_int g_qmdl_active"),
    ]),
    "state": block("static int g_dci_notice_pipe", "static void emit_status_locked("),
    "notify": block("static void dci_channel_signal(", "static void dci_vote_for_realtime("),
    "health": block("static pthread_mutex_t g_health_mu", "static void dci_health_start("),
    "drain": block("static int dci_drain_notifications(", "static int recording_open("),
    "event": block("static void on_event(unsigned char *data, int len) {", "static void emit_serving_locked("),
    "reopen": block("static void dci_resubscribe_open(", "static int dci_reregister_client("),
    "recover": block("static void dci_resubscribe_base(", "static void dci_stop("),
    "buffer": block("static int (*p_dci_drain)", "/* Register the data-arrival signal") +
              block("struct dci_drain_ticket {", "static void *qmdl_mask_worker(") +
              block("static void dci_schedule_drain(", "static void qmdl_stop_mask_worker("),
}
for name, content in blocks.items():
    (target / f"diag_dci_{name}_under_test.inc").write_text(content, encoding="utf-8")
