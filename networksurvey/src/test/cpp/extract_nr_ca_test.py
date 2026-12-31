"""Extract the production B825 / B9A7 decoders for nr_ca_layout_test.c (#130).

Same production blocks as test_nr_config_host.ps1, so the Linux CI job runs the real code.
"""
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
    block("#define NA_I ", "\n"),
    block("#define NA_F ", "\n"),
    block("#define NR_CA_STATE_CODE ", "\n"),
    block("static inline uint16_t rd16", "/* MSB-first bit reader"),
    block("struct jb {", "static void jb_emit("),
    block("static void jb_emit(", "\n"),
    block("static int pos_fits(", "\n"),
    block("struct b825_l {", "/* --- 0xB887"),
])
(target / "nr_ca_under_test.inc").write_text(content, encoding="utf-8")
