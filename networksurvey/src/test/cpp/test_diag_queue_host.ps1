param([string]$Sdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/diag-queue-native'
New-Item -ItemType Directory -Path $target -Force | Out-Null
$bin = Join-Path $Sdk 'ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin'
$source = Get-Content -LiteralPath (Join-Path $repo 'networksurvey/src/main/cpp/root_diag.c') -Raw
function Block([string]$Start, [string]$End) {
    $first = $source.IndexOf($Start, [StringComparison]::Ordinal)
    if ($first -lt 0) { throw "Missing production block: $Start" }
    $last = $source.IndexOf($End, $first, [StringComparison]::Ordinal)
    if ($last -lt 0) { throw "Missing end of production block: $Start" }
    $source.Substring($first, $last - $first)
}
$utilities = @(
    (Block '#define NA_I ' "`n"),
    (Block '#define NA_F ' "`n"),
    (Block 'static inline uint16_t rd16' '/* MSB-first bit reader'),
    (Block 'struct jb {' 'static atomic_int g_qmdl_active')
) -join "`n"
[IO.File]::WriteAllText((Join-Path $target 'diag_epoch_util_under_test.inc'), $utilities)
[IO.File]::WriteAllText((Join-Path $target 'diag_epoch_pdsch_under_test.inc'),
    (Block 'struct pdsch_acc {' '/* LTE scheduling layouts'))
[IO.File]::WriteAllText((Join-Path $target 'diag_epoch_worker_under_test.inc'),
    (Block 'static void nr_statistics_reset(' 'static void voice_update('))
& python (Join-Path $PSScriptRoot 'extract_dci_health_test.py') $target
if ($LASTEXITCODE) { throw 'Health production extraction failed' }
@{
    'util' = ((Block '#define NA_I ' "`n") + "`n" +
        (Block '#define NA_F ' "`n") + "`n" + (Block 'struct jb {' 'static atomic_int g_qmdl_active'))
    'state' = (Block 'static int g_dci_notice_pipe' 'static void emit_status_locked(')
    'notify' = (Block 'static void dci_channel_signal(' 'static void dci_vote_for_realtime(')
    'health' = (Block 'static pthread_mutex_t g_health_mu' 'static void dci_health_start(')
    'drain' = (Block 'static int dci_drain_notifications(' 'static int recording_open(')
    'event' = (Block 'static void on_event(unsigned char *data, int len) {' 'static void emit_serving_locked(')
    'reopen' = (Block 'static void dci_resubscribe_open(' 'static int dci_reregister_client(')
    'recover' = (Block 'static void dci_resubscribe_base(' 'static void dci_stop(')
    'buffer' = ((Block 'static int (*p_dci_drain)' '/* Register the data-arrival signal') +
        (Block 'struct dci_drain_ticket {' 'static void *qmdl_mask_worker(') +
        (Block 'static void dci_schedule_drain(' 'static void qmdl_stop_mask_worker('))
}.GetEnumerator() | ForEach-Object {
    [IO.File]::WriteAllText((Join-Path $target "diag_dci_$($_.Key)_under_test.inc"), $_.Value)
}
[IO.File]::WriteAllText((Join-Path $target 'string.h'),
    "#include <stddef.h>`nvoid *memset(void *, int, size_t);`nvoid *memcpy(void *, const void *, size_t);`nint strcmp(const char *, const char *);`n")
$def = Join-Path $target 'msvcrt.def'
[IO.File]::WriteAllText($def, "LIBRARY msvcrt.dll`nEXPORTS`n_snprintf`n_vsnprintf`nmemset`nmemcpy`nstrcmp`n")
$lib = Join-Path $target 'msvcrt.lib'
& "$bin/llvm-dlltool.exe" -m i386:x86-64 -d $def -l $lib
if ($LASTEXITCODE) { throw 'CRT import generation failed' }
$stackDef = Join-Path $target 'kernelbase.def'
$stackLib = Join-Path $target 'kernelbase.lib'
# The production worker has a 64 KiB local buffer; keep Windows stack probing enabled.
[IO.File]::WriteAllText($stackDef, "LIBRARY kernelbase.dll`nEXPORTS`n__chkstk`n")
& "$bin/llvm-dlltool.exe" -m i386:x86-64 -d $stackDef -l $stackLib
if ($LASTEXITCODE) { throw 'Stack-probe import generation failed' }
foreach ($suite in 'diag_queue', 'diag_epoch', 'diag_dci_health', 'diag_dci') {
    $obj = Join-Path $target "${suite}_test.obj"
    $dll = Join-Path $target "${suite}_test.dll"
    & "$bin/clang.exe" --target=x86_64-pc-windows-msvc -ffreestanding -fno-stack-protector -fno-builtin `
        -DDIAG_QUEUE_HOST_DLL -Dsnprintf=_snprintf -c -I $target `
        (Join-Path $PSScriptRoot "${suite}_test.c") -o $obj
    if ($LASTEXITCODE) { throw "$suite host compilation failed" }
    & "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj $lib $stackLib
    if ($LASTEXITCODE) { throw "$suite host linking failed" }
}
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class DiagQueueHostTests {
    [DllImport(@"$(Join-Path $target 'diag_queue_test.dll')", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_diag_queue();
    [DllImport(@"$(Join-Path $target 'diag_epoch_test.dll')", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_diag_epoch_worker();
    [DllImport(@"$(Join-Path $target 'diag_dci_health_test.dll')", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_diag_dci_health();
    [DllImport(@"$(Join-Path $target 'diag_dci_test.dll')", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_diag_dci();
}
"@
$result = [DiagQueueHostTests]::test_diag_queue()
if ($result) { throw "DIAG queue test failed at line $result" }
Write-Output 'PASS DIAG queue: FIFO, overflow, priority/epoch isolation, three-source coalescing, mixed log/event framing and truncation guards'
$result = [DiagQueueHostTests]::test_diag_epoch_worker()
if ($result) { throw "DIAG epoch worker test failed at line $result" }
Write-Output 'PASS production DIAG worker: cross-cell filtering, wrapped backlog, worker reset, A-B-A reset and known/unknown subscription state/epoch/baseline isolation'
$result = [DiagQueueHostTests]::test_diag_dci_health()
if ($result) { throw "DCI health test failed at line $result" }
Write-Output 'PASS DCI health: ABI, optional support, cached status, lock isolation, coalescing and failure retention'
$result = [DiagQueueHostTests]::test_diag_dci()
if ($result) { throw "DCI lifecycle test failed at line $result" }
Write-Output 'PASS production DCI: signal isolation, ordered close/open, overflow fallback, mask restoration, optional health queries, counter resets and extended event callbacks'
Write-Output 'PASS DCI buffer: optional listener, quiet interval, single drain, cooldown, stale requests, timeouts and vendor rejection'
