# LTE / NR Grant/s

## Definition

The physical scheduling table replaces `TB/s` with `Grant/s` for both LTE and NR.
UL and DL are shown separately for the selected component carrier.

`Grant/s = decoded DCI grants * 1000 / observation_window_ms`.

One DCI grant is counted once. Multiple transport blocks/codewords must not
multiply that count. `RB/s`, PHY rates, MCS and other existing rows retain their
own measurement sources and windows.

Pioneer 4.8.0 (`com.walktour.gui`, version 4.8.0.231221) was inspected locally.
Its map/chart definitions and LTE CA view distinguish PDCCH DL/UL grants from
DL TB0/TB1 and RB counters. Its decoder identifies LTE DCI `0xB16C` and NR MAC
DCI `0xB885`. Only protocol facts were used; no APK code or library is bundled.

## Native Decode

`diag_grants.h` implements bounded, transactional decoding:

- LTE B16C versions 48, 49, 50. Version 48 has four fixed UL and seven fixed
  DL entries with valid flags. Versions 49/50 use entry counts. Carrier ID
  is three bits; the DL entry is 63 bits in v49 and 64 bits in v50.
- NR B885 versions 3.0 through 3.15, plus capture-verified 3.20. Category
  record counts, per-record grant counts, carrier IDs and DCI formats are
  checked independently. UL formats 0/1 and dedicated DL formats 2/3 count.
  Paging, RA, SI, PDCCH orders and TPC/PS commands do not count as UE data grants.
- NR 3.20 adds eight bytes to UL entries and four bytes to DL entries.
  Its auxiliary PDCCH-order/TPC/PS layouts remain unverified and are rejected
  when present. Unobserved versions 3.16--3.19 are not inferred from 3.20.
- Truncation, inconsistent lengths and invalid timing fields do not publish
  partial counts. Unsupported layouts retain the existing diagnostic breadcrumbs.

Per-SIM, per-RAT, per-CC windows publish approximately once per second. Cell,
version or clock changes and gaps over three seconds discard the baseline.
The queue's cell epochs reject delayed pre-handover DCI records. Untagged
traffic retains its own state rather than being assigned to a selected SIM.

B16C/B885 are extended live subscriptions, separate from recording-only masks.
Starting/stopping QMDL recording cannot disable the live grant subscription.
Incremental DCI reports use the low-priority sample queue and never coalesce.

## Presentation

The collector emits `lte_grants` / `nr_grants` with the source, version, cell,
window duration and per-CC `ul_grants` / `dl_grants`.
The ViewModel stores them as scheduling samples, preserving explicit zero.
The existing SIM selection, serving identity and three-second freshness filter
apply. Cell changes clear the previous scheduling samples for that SIM/RAT.

A missing, expired or unsupported observation displays `-`; a decoded zero
displays `0.0`. Android framework collection alone does not supply DCI grants.
If the modem drops reports or the low queue overflows, counts can be incomplete;
existing DIAG queue/subscription diagnostics remain necessary when investigating.

## Validation (2026-12-06)

Local capture replay through the production C decoder:

| Capture | Log Format | Packets | Result |
| --- | --- | ---: | --- |
| `154f1ef5-e4ce-43ce-874b-916abf6988d2.qmdl` | NR 3.11 | 1,777 | All decoded |
| `bd8a0ce1-1311-4792-992a-cdbff9007f33.qmdl` | NR 3.11 | 1,038 | All decoded |
| `c7e534ad-50ab-4788-bfa9-c05a035fd2d2.qmdl` | NR 3.20 | 5,033 | All decoded |
| Same capture | LTE 50 | 174 | All decoded |

These 8,022 packets validate framing/field extraction, not agreement with a
simultaneously running Pioneer instance. Captures are not committed.

Native tests cover all supported version layouts, multiple grants/carriers,
direction separation, raw-DCI blocks, auxiliary command exclusion, truncation,
invalid fields, zero observations, windows and SIM/RAT/cell/clock isolation.
The production queue and startup harnesses check live mask separation and
handover filtering. JVM/Robolectric tests cover rate formatting, missing/invalid/
expired values and live ViewModel delivery on API 30 and 34 without recording.

The Android native helper and Kotlin compile successfully. Hardware live
comparison remains pending; no phone was connected during this implementation.
