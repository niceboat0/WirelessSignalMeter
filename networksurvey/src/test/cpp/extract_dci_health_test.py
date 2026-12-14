"""Extract production health-query functions for deterministic host tests."""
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
    "json": "\n".join([
        block("#define NA_I ", "\n"), block("#define NA_F ", "\n"),
        block("struct jb {", "static atomic_int g_qmdl_active"),
    ]),
    "state": block("enum dci_health_reason {", "static void emit_status_locked("),
    "worker": block("static pthread_mutex_t g_health_mu", "static void record_subscriptions("),
    "reregister": block("static int dci_register_attempt(", "static int dci_start(") +
                  block("static int dci_reregister_client(", "static void dci_resubscribe_base("),
}
for name, content in blocks.items():
    (target / f"diag_health_{name}_under_test.inc").write_text(content, encoding="utf-8")
