# Xiaomi 13 Dual SIM Measurement Review (2026-12-05)

## Evidence

- Device: Xiaomi 13 (2210132C), SM8550, Android 13.
- Inputs: `wireless-diag-20261205-214203.jsonl` and
  `wireless-20261205-214156-logs.zip`.
- Android permissions and topology are now available. The selected second slot
  maps to DCI subscription 2; the default data subscription remains slot 1.
  These DCI subscriptions must not be treated as physical slot numbers without
  the verified UIM mapping.
- Both subscriptions have RRC, NAS and paging traffic. The second subscription's
  final serving snapshot has PCI/ARFCN and no RSRP/RSRQ/SINR.
- The retained B97F/B8D8 measurement records belong to subscription 1. Existing
  aggregate native counters do not establish each subscription's raw log-code
  coverage; new per-subscription counters address that gap.
- The QMDL has 50,176 valid HDLC frames and no CRC failures. The native decode
  queue reports no drops or malformed DCI frames in the final status.
- QMDL contains three B96D v3.1 records and three B96F v2.3 records. These sparse
  acquisition/evaluation records do not establish a continuous measurement feed.
  Their field offsets have not been validated as a source of signal strength.
- Android callbacks report one registered cell for each subscription. This
  capture does not demonstrate an Android neighbor list for subscription 2.
- There is no evidence here that encryption is the cause. The legacy QMDL
  framing also omits DCI subscription envelopes, so raw record ownership cannot
  be reconstructed solely from an identical PCI/ARFCN on both cards.

## Implemented

- Require a valid, current serving RSRP to select the DIAG signal view.
  Paging/identity heartbeats no longer keep missing or expired measurements live.
  Fall back to the selected subscription's Android view in that case.
- Add native measurement age independently of serving identity age.
- Treat Android's transient `NONE` protocol as unresolved when an independently
  fresh DIAG measurement exists; do not discard that measurement solely for `NONE`.
- Enable same-subscription Android neighbor supplementation in the DIAG view
  only when the Android serving identity matches. Fresh DIAG measurements retain
  priority; expired DIAG values do not hide available Android measurements.
- Apply the shared subscription selection to the overlay as well.
- Emit bounded `sim_measurement_status` diagnostics every five seconds, separately
  from the large native status line: received/decoded/error counts per code and
  DCI subscription, measured neighbor counts and latest record age.
- Retain layout notices and probe samples separately per subscription. Include
  Android measurement values and ages in the existing bounded callback diagnostics;
  omit subscriber and cell identities.
- Add B970 as an optional probe, independent of required masks and recording.
  The supplied T-Phone `assets/logMaskList.txt` names it
  `NR5G ML1 Searcher Idle S Criteria`. Preserve samples and report versions;
  do not turn unverified bytes into signal values.

## Remaining

- Second-subscription native signal/neighbor measurement coverage still needs
  device verification. The fallback cannot create neighbors the modem and
  Android APIs did not report. Do not substitute the first card's values.
- Validate B96D/B970 layouts from tagged samples before adding a measurement
  decoder. Export diagnostics with measurement samples and a short QMDL capture
  while viewing slot 2; keep the default data card unchanged during that capture.
- B825 v3.4 remains tentative, so its carrier configuration is not promoted.
  B84D v3.0, B860 v3.6 and B868 v3.4 byte-counter layouts are unsupported.
  These affect configuration/rate completeness and are separate from SIM mapping.
- UI frame diagnostics still show 172 missed deadlines among 4,218 frames;
  the signal page has 89 hitches and a maximum frame duration of 116.26 ms.
  This change does not claim to resolve those rendering stalls.

## Verification

- 108 focused JVM/Robolectric tests passed, including Android 11/12/13
  subscription lifecycle tests and selected-subscription measurement fallback.
- Native host tests passed for per-subscription measurement counters, unknown
  sources, identity-only snapshots, optional idle probes, live masks and QMDL.
- Confirm device behavior using the dev R8 APK; host tests do not prove that a
  particular modem will emit B970 or second-subscription measurement records.

## Test APK

- Desktop: `WirelessSignalMeter-1.2.1-dev-Xiaomi13-dualSIM-v2-R8-arm64-20261205.apk`.
- Package `com.wireless.signalmeter.new.dev`, version 1.2.1 (121002),
  minSdk 30 / targetSdk 37, arm64, R8 and resource shrinking enabled.
- Same signing certificate as the preceding dev APK; not debuggable.
- Size: 24,152,957 bytes.
- SHA-256: `9A1483553367D7E7F513278D59E4F0EDA12AE8C74EDF6670E1D8A16A618DA154`.
- 53,786 methods in one DEX; largest method 5,423 code units.
- APK ZIP and all nine native libraries passed 16 KB alignment checks.
- Packaged collector matches the current stripped build.
- Mapping and build log archived locally under
  `.temp/deliveries/20261205-xiaomi13-dualsim-v2-r8/`.

## Follow-up: 22:34 Diagnostics

- Input: `wireless-diag-20261205-223442.jsonl`, current process clock
  `0346a1a8-b952-4108-9dd3-1a910c0be33d`, collector revision
  `20261205-dual-sim-measurements-v2`.
- The Android topology and verified selection remain slot 1/subscription 32 and
  slot 2/subscription 35. Default mobile data remains subscription 32.
- Both DCI streams are present: 32,340 decoded packets on source 1 and 1,960 on
  source 2. DCI malformed frames, router drops and high-priority queue drops are
  zero. Five low-priority entries were dropped. Measurement B97F is routed to the
  high-priority queue; cumulative coalescing is keyed by both code and SIM.
- Source 2 did emit 33 B97F reports, all decoded with RSRP/RSRQ and no layout
  errors. Its final B97F observation was at 22:32:56.130, about 105 seconds before
  the last per-source status sample. Source 1 continued to emit current B97F
  reports. This is evidence of a missing sustained source-2 feed, rather than a
  total inability to decode source-2 B97F.
- Source-2 RRC release at 22:32:55.586 is followed by paging traffic while the
  measurement counters stop increasing. Android subscription 35 continues to
  report current registered NR powers. Its 37 callback snapshots each contain
  one registered cell and no additional neighbor rows.
- B970 version `0x20004` / 36-byte probes now arrive on both sources, including six source-2
  packets. The last source-2 B970 is also around 22:32:56; adding this decoder
  alone would not provide the missing continuous idle feed in this capture.
  Its measurement fields remain unverified.

### NAS Sessions

- At 22:32:51, after deregistration/re-registration, source 1 establishes PSI 1
  with IMS=false / 5QI 9, then PSI 2 with IMS=true / 5QI 5. Source 2 establishes
  PSI 1 with IMS=true / 5QI 5. All three remain in the exported session cache.
- The selected-card NAS filter therefore has two sessions for card 1 and only
  the observed IMS session for card 2. This capture does not show an Internet
  PDU establishment on card 2 or another SIM overwriting a cached session.
- Before the reconnect, this process did not observe those PDU establishments.
  The collector derives its NAS cache from observed signaling; it does not
  query a complete list of sessions already active when collection starts.
  A session missing its establishment may consequently be absent from the UI.
  That limitation is distinct from per-SIM session isolation.

### Next Device Evidence

- Keep the same test APK and collect a short paired diagnostic JSONL and QMDL
  recording. Disable Wi-Fi, make card 2 the system default mobile-data card,
  select card 2 in the app and transfer data for 30-60 seconds. Switch mobile
  data back to card 1 and observe for another 30-60 seconds before exporting.
- Record which shared SIM selection is active when only IMS appears in NAS.
  The paired per-source counters are necessary because legacy QMDL framing
  omits the DCI subscription envelope.
- This comparison tests whether the missing stream follows the standby/data
  role or remains tied to one card. No firmware, EFS/NV or system library dump
  is required for that comparison. No new decoder or APK is claimed by this
  log-only review.

## Follow-up: 22:48 Default-Data Comparison

- Input: `wireless-diag-20261205-224830.jsonl`. Same app process and collector
  run as the 22:34 export; final collector uptime is 1,197 seconds. Do not
  attribute earlier startup frame maxima to this later comparison.
- Around 22:47:00 the default data subscription changes from 32 to 35 while the
  physical topology stays `0:32,1:35`. The app's shared SIM selection is changed
  separately; the final selected and default-data subscription are both 35.
- Source-2 B97F increases from 46 at 22:47:00 to 311 at 22:48:30. Its final
  source status has 311 decoded blocks and no layout errors, with measurements
  about 1.6 seconds old. The retained serving snapshot reports RSRP -77.46 dBm,
  RSRQ -10.34 dB and SINR 25.56 dB; its B97F neighbor snapshot has two additional
  measured cells.
- Conversely, source 1 stops updating after its brief registration activity
  around 22:47:39. Its final serving measurement is about 52 seconds old,
  although identity/paging remains recent. Selecting card 1 consequently falls
  back to Android measurements. This comparison ties the missing sustained
  feed to the data/standby role on this device, rather than a decoder that
  categorically fails for physical card 2. It does not establish that every
  idle measurement source has been discovered.
- Final NAS cache: card 2 PSI 1 is IMS/5QI 5 and PSI 2 is data/5QI 9; card 1 PSI 1
  is IMS/5QI 5. All were observed after the later deregistration/re-registration
  at 22:47:34-35.
- Confirmed cache limitation: `refreshSubscriptions` invalidates the modem
  binding epoch on default-data changes, and `syncSimSelection` /
  `ensureSubscriptionContext` clear all NAS configuration for the new epoch.
  Around 22:47:02 only the new card-2 data session is observed; earlier retained
  IMS sessions cannot reappear until observed again. Future repair must preserve
  verified ownership across stable-topology remapping, rather than retaining
  modem-source keys blindly or borrowing another SIM's configuration.
- CA B825 v3.4 is still tentative; one decoded tentative configuration says
  20 MHz while the serving-cell record says 100 MHz. Do not promote it without
  validating its layout. B84D/B860/B868 byte-counter layouts remain unsupported,
  affecting completeness of some layer throughput rows.
- The collector remains running with no malformed DCI frames, router drops or
  high-priority queue drops. The five cumulative low-priority drops are unchanged
  from the 22:34 export. No collector restart is shown in this interval.
- Incremental frame statistics since the 22:34 export: 5,472 additional frames
  and 132 deadline misses (about 2.4%); signal-page counters add 4,932 frames
  and 47 hitches. One newly retained slow frame is 67.99 ms at the default-data
  transition. The 238.66 ms startup maximum belongs to 22:28.
- Repeated unchanged `qualcomm_diag` provider notifications account for 647
  journal entries. They reduce useful journal retention and are a separate
  diagnostic-volume optimization opportunity.
- This is a log/code review, with no additional implementation or APK change.
