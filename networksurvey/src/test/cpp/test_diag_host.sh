#!/usr/bin/env bash
# Host tests for the DIAG decode queue and Samsung IMS logcat parser.
# Does not talk to a phone.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cc="${CC:-cc}"
flags=(-std=c11 -Wall -Wextra -Werror -O2)
"$cc" "${flags[@]}" -o /tmp/diag_queue_test "$root/networksurvey/src/test/cpp/diag_queue_test.c"
/tmp/diag_queue_test
"$cc" "${flags[@]}" -o /tmp/diag_grants_test "$root/networksurvey/src/test/cpp/diag_grants_test.c"
/tmp/diag_grants_test
"$cc" "${flags[@]}" -o /tmp/diag_recording_test "$root/networksurvey/src/test/cpp/diag_recording_test.c"
/tmp/diag_recording_test
python3 "$root/networksurvey/src/test/cpp/extract_dci_health_test.py" /tmp/wsm-health-test
"$cc" "${flags[@]}" -Wno-unused-function -I /tmp/wsm-health-test -o /tmp/diag_dci_health_test "$root/networksurvey/src/test/cpp/diag_dci_health_test.c"
/tmp/diag_dci_health_test
# Extract the same production blocks as the Windows host harness.
python3 "$root/networksurvey/src/test/cpp/extract_dci_test.py" /tmp/wsm-dci-test
"$cc" "${flags[@]}" -Wno-unused-function -Wno-unused-variable -I /tmp/wsm-dci-test \
    -o /tmp/diag_dci_test "$root/networksurvey/src/test/cpp/diag_dci_test.c"
/tmp/diag_dci_test
# Recording-only mask (#108): GNSS Position Report 0x1476 only while QMDL / DLF records.
python3 "$root/networksurvey/src/test/cpp/extract_record_mask_test.py" /tmp/wsm-mask-test
"$cc" "${flags[@]}" -Wno-unused-variable -I /tmp/wsm-mask-test \
    -o /tmp/diag_record_mask_test "$root/networksurvey/src/test/cpp/diag_record_mask_test.c"
/tmp/diag_record_mask_test
"$cc" "${flags[@]}" -o /tmp/ims_logcat_test "$root/networksurvey/src/test/cpp/ims_logcat_test.c"
/tmp/ims_logcat_test
"$cc" "${flags[@]}" -o /tmp/diag_session_file_test "$root/networksurvey/src/test/cpp/diag_session_file_test.c"
/tmp/diag_session_file_test
"$cc" "${flags[@]}" -o /tmp/lte_b193_sinr_test "$root/networksurvey/src/test/cpp/lte_b193_sinr_test.c"
/tmp/lte_b193_sinr_test
"$cc" "${flags[@]}" -o /tmp/lte_b193_v66_frame_test "$root/networksurvey/src/test/cpp/lte_b193_v66_frame_test.c"
/tmp/lte_b193_v66_frame_test
"$cc" "${flags[@]}" -o /tmp/lte_b179_serving_test "$root/networksurvey/src/test/cpp/lte_b179_serving_test.c"
/tmp/lte_b179_serving_test
"$cc" "${flags[@]}" -o /tmp/nr_band_guess_test "$root/networksurvey/src/test/cpp/nr_band_guess_test.c"
/tmp/nr_band_guess_test
# #130: production B825 v3.6 / B9A7 v3.1 decoders (NR CA n41 + n41 + n28).
python3 "$root/networksurvey/src/test/cpp/extract_nr_ca_test.py" /tmp/wsm-nr-ca-test
"$cc" "${flags[@]}" -Wno-unused-function -I /tmp/wsm-nr-ca-test -o /tmp/nr_ca_layout_test "$root/networksurvey/src/test/cpp/nr_ca_layout_test.c"
/tmp/nr_ca_layout_test
"$cc" "${flags[@]}" -o /tmp/nr_csf_window_test "$root/networksurvey/src/test/cpp/nr_csf_window_test.c"
/tmp/nr_csf_window_test
"$cc" "${flags[@]}" -o /tmp/signal_hex_test "$root/networksurvey/src/test/cpp/signal_hex_test.c"
/tmp/signal_hex_test
"$cc" "${flags[@]}" -o /tmp/sip_sniff_test "$root/networksurvey/src/test/cpp/sip_sniff_test.c"
/tmp/sip_sniff_test
# Capability containers over 8 KB and length-fragmented (>16 KB) OCTET STRINGs / open types.
"$cc" "${flags[@]}" -o /tmp/sigdec_capacity_test "$root/networksurvey/src/test/cpp/sigdec_capacity_test.c"
/tmp/sigdec_capacity_test
echo "host C tests passed"
