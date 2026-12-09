"""Extract the production DIAG mask tables for diag_record_mask_test.c (#108)."""
import pathlib
import sys

root = pathlib.Path(__file__).resolve().parents[4]
source = (root / "networksurvey/src/main/cpp/root_diag.c").read_text(encoding="utf-8")
target = pathlib.Path(sys.argv[1])
target.mkdir(parents=True, exist_ok=True)


def block(start, end):
    first = source.index(start)
    return source[first:source.index(end, first)]


content = "\n".join([
    block("struct code_info {", "#define MAX_CODES "),
    block("/* Idle NR devices", "/* Extra baseband measurements"),
    block("static uint16_t k_qmdl_codes[]", "/* Optional live subscription"),
    block("/* Optional live subscription", "/* LL1 neighbor tracking/CER"),
    block("/* LL1 neighbor tracking/CER", "static uint16_t g_codes["),
])
(target / "diag_record_mask_under_test.inc").write_text(content, encoding="utf-8")
