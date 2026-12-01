# DCI health statistics

The optional `diag_get_health_stats_proc` entry point has the client ABI:

```c
int query(int client, struct diag_dci_health *stats, int peripheral);
```

Use the registered client ID, a 20-byte buffer (four counters followed by the
32-bit input reset flag), and peripheral zero for local MPSS. Processor IDs,
peripheral indices and SIM IDs are different dimensions. The third argument is
not a buffer length. Keep the reset flag zero for every call.

Verified against the supplied ARM64 vendor `libdiag.so` implementation at
`0x2e540`, system implementation at `0x33a20`, and JNI wrapper at `0x6178`.
The JNI wrapper allocates 20 bytes. Both implementations read the reset word at
offset 16; their internal 28-byte transport structure is not the client buffer.
The vendor library SHA-256 is
`7BAAA7F6862CA244F26E37229C0D6D6B6D7409B475B9D51A0568573FF311EAE9`.

The vendor wait at `0x209f0` uses `pthread_cond_wait` without a timeout. Query
only on a dedicated worker, with no collector or subscription mutex held.
Startup, a 30-second interval, and recovery enqueue requests; reasons coalesce,
and query starts are at least five seconds apart. A stuck query cannot create
more worker threads or hold up status, file writes, or QMDL stop commands.
Recovery reason flags identify queued requests; asynchronous sampling does not
guarantee a query immediately before and after each recovery operation.

Status reads cached results only. `dci_health` records availability, latest
return code, completed/failed query counts, query duration, sample age and the
age of any in-flight query. Failures retain the last successful sample with its
original timestamp. The flat `dci_router_log_drops` and
`dci_router_event_drops` fields remain available after a successful query.
Counter deltas are emitted only within the same channel generation while all
counters remain monotonic. A reset, wrap, or generation change invalidates the
delta instead of reporting a large unsigned loss. See
[DCI-CHANNEL-HEALTH.md](DCI-CHANNEL-HEALTH.md) for channel and event handling.

Stop signals the worker and joins it before releasing the DCI client or
unloading libdiag. The existing process-wide three-second shutdown alarm also
bounds cleanup when the vendor query does not return.

Host tests extract the actual production functions. They cover the ABI,
unsupported libraries/invalid clients, worker creation failure, zero reset
input, cached status during an in-flight call, absence of locks around vendor
calls, request coalescing, rate limiting and failed-query sample retention.
Device testing is still needed across different vendor libdiag versions.
