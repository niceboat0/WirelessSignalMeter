param([string]$Sdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/recording-thread-native'
New-Item -ItemType Directory -Path $target -Force | Out-Null
$bin = Join-Path $Sdk 'ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin'
$source = Get-Content -LiteralPath (Join-Path $repo 'networksurvey/src/main/cpp/root_diag.c') -Raw
function Block([string]$Start, [string]$End) {
    $first = $source.IndexOf($Start, [StringComparison]::Ordinal)
    if ($first -lt 0) { throw "Missing production block: $Start" }
    $last = $source.IndexOf($End, $first, [StringComparison]::Ordinal)
    if ($last -lt 0) { throw "Missing production block end: $End" }
    $source.Substring($first, $last - $first)
}
$blocks = @(
    (Block 'static atomic_int g_qmdl_active' 'static void qmdl_status_locked('),
    (Block 'static struct diag_record_ref qmdl_submit_sim(' '/* Log a representative failure'),
    (Block 'static int recording_open(' 'int main(')
) -join "`n"
[IO.File]::WriteAllText((Join-Path $target 'recording_thread_under_test.inc'), $blocks)
$kernel = @(
    'AcquireSRWLockExclusive', 'ReleaseSRWLockExclusive', 'SleepConditionVariableSRW', 'WakeConditionVariable',
    'Sleep', 'CreateThread', 'WaitForSingleObject', 'CloseHandle', 'GetTickCount64', 'CreateFileA',
    'ReadFile', 'WriteFile', 'GetFileSizeEx', 'SetFilePointerEx', 'SetEndOfFile', 'FlushFileBuffers', 'GetLastError'
)
[IO.File]::WriteAllText((Join-Path $target 'kernel32.def'), "LIBRARY kernel32.dll`nEXPORTS`n" + ($kernel -join "`n") + "`n")
[IO.File]::WriteAllText((Join-Path $target 'msvcrt.def'), "LIBRARY msvcrt.dll`nEXPORTS`nmemcpy`nmemset`nstrlen`nstrcmp`nstrrchr`n_snprintf`n")
foreach ($name in 'kernel32', 'msvcrt') {
    & "$bin/llvm-dlltool.exe" -m i386:x86-64 -d (Join-Path $target "$name.def") -l (Join-Path $target "$name.lib")
    if ($LASTEXITCODE) { throw "Unable to generate $name imports" }
}
$obj = Join-Path $target 'recording_thread_windows_test.obj'
[IO.File]::WriteAllText((Join-Path $target 'string.h'), "#include <stddef.h>`nvoid *memcpy(void *, const void *, size_t);`n")
$dll = Join-Path $target 'recording_thread_windows_test.dll'
& "$bin/clang.exe" --target=x86_64-pc-windows-msvc -std=c11 -O2 -ffreestanding -fno-stack-protector -fno-builtin -mno-stack-arg-probe -I $target -c (Join-Path $PSScriptRoot 'recording_thread_windows_test.c') -o $obj
if ($LASTEXITCODE) { throw 'Recording worker compilation failed' }
& "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj (Join-Path $target 'kernel32.lib') (Join-Path $target 'msvcrt.lib')
if ($LASTEXITCODE) { throw 'Recording worker linking failed' }
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class RecordingThreadTest {
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl, CharSet = CharSet.Ansi)] public static extern void record_start(string path);
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern void record_emit(uint count);
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern void record_stop();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern void record_hold_sync(int hold);
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern void record_shutdown();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern long record_value(int key);
}
"@
function Wait-Value([int]$Key, [long]$Expected) {
    $deadline = [DateTime]::UtcNow.AddSeconds(5)
    while ([RecordingThreadTest]::record_value($Key) -ne $Expected) {
        if ([DateTime]::UtcNow -ge $deadline) { throw "Timed out: key=$Key expected=$Expected actual=$([RecordingThreadTest]::record_value($Key))" }
        Start-Sleep -Milliseconds 10
    }
}
$run = Join-Path $target ([Guid]::NewGuid().ToString('N'))
function Prepare-Session {
    $id = [Guid]::NewGuid().ToString('N')
    $session = Join-Path $run "sessions/$id"
    New-Item -ItemType Directory -Path $session -Force | Out-Null
    [IO.File]::WriteAllText((Join-Path $run 'active.session'), $id)
    [IO.File]::WriteAllBytes((Join-Path $session 'part-000001.dlf'), [byte[]]@())
    return $session
}
try {
    $first = Prepare-Session
    [RecordingThreadTest]::record_start((Join-Path $run 'active.dlf').Replace('\', '/'))
    Wait-Value 0 2
    if ([RecordingThreadTest]::record_value(2) -ne 0) { throw 'File-open falsely reported written bytes' }
    [RecordingThreadTest]::record_emit(7)
    Wait-Value 2 84
    if ([RecordingThreadTest]::record_value(8) -ne 1 -or [RecordingThreadTest]::record_value(4) -ne 4) {
        throw 'A normal cut ended the recording session'
    }
    [RecordingThreadTest]::record_stop()
    Wait-Value 0 3
    Wait-Value 5 0
    if ([RecordingThreadTest]::record_value(1) -ne 0) { throw 'Normal stop failed' }
    $parts = @(Get-ChildItem -LiteralPath $first -Filter '*.dlf' | Sort-Object Name)
    if ($parts.Count -ne 4 -or (($parts | Measure-Object Length -Sum).Sum -ne 84)) { throw 'Missing recording volume' }
    $expected = 1
    foreach ($part in $parts) {
        $bytes = [IO.File]::ReadAllBytes($part.FullName)
        for ($offset = 0; $offset -lt $bytes.Length; $offset += 12) {
            if ($bytes[$offset] -ne 12 -or $bytes[$offset + 11] -ne $expected) { throw 'Record order/contents changed at a cut' }
            $expected++
        }
    }
    $indexBytes = [IO.File]::ReadAllBytes((Join-Path $first 'record-index.bin'))
    if ($indexBytes.Length -ne 7 * 48) { throw 'Missing per-record source index' }
    for ($i = 0; $i -lt 7; $i++) {
        $at = $i * 48
        if ([BitConverter]::ToUInt64($indexBytes, $at) -ne $i + 1 -or
            [BitConverter]::ToUInt64($indexBytes, $at + 8) -ne ($i % 2) * 12 -or
            [BitConverter]::ToUInt32($indexBytes, $at + 32) -ne [Math]::Floor($i / 2) + 1 -or
            [BitConverter]::ToUInt32($indexBytes, $at + 36) -ne 12 -or
            [BitConverter]::ToUInt32($indexBytes, $at + 40) -ne ($i + 2) % 3) {
            throw "Incorrect source SIM / byte offset in raw record index: $i"
        }
    }
    Write-Output 'PASS production recording worker: real threads/files, four volumes, complete ordered records, one live session'

    $second = Prepare-Session
    [IO.File]::WriteAllBytes((Join-Path $second 'recording-policy.bin'), [byte[]]::new(16))
    [RecordingThreadTest]::record_start((Join-Path $run 'active.dlf').Replace('\', '/'))
    Wait-Value 0 2
    [RecordingThreadTest]::record_hold_sync(1)
    $timer = [Diagnostics.Stopwatch]::StartNew()
    [RecordingThreadTest]::record_emit(400)
    if ([RecordingThreadTest]::record_value(6) -ne 0) { throw 'Lost startup burst' }
    [RecordingThreadTest]::record_emit(3200)
    if ([RecordingThreadTest]::record_value(8) -ne 1 -or [RecordingThreadTest]::record_value(1) -ne 0) {
        throw 'A transient queue overflow stopped the recording'
    }
    [RecordingThreadTest]::record_stop()
    $timer.Stop()
    if ($timer.ElapsedMilliseconds -gt 1000) { throw 'A stalled disk blocked record admission or stop' }
    if ([RecordingThreadTest]::record_value(0) -eq 3) { throw 'Stop ACK preceded file synchronization' }
    [RecordingThreadTest]::record_hold_sync(0)
    Wait-Value 0 3
    Wait-Value 5 0
    if ([RecordingThreadTest]::record_value(1) -ne 0 -or [RecordingThreadTest]::record_value(6) -lt 1 -or
        [RecordingThreadTest]::record_value(7) -ne 2048) { throw 'Overflow was hidden or queue capacity changed' }
    $written = (Get-ChildItem -LiteralPath $second -Filter '*.dlf' | Measure-Object Length -Sum).Sum
    if ($written -ne [RecordingThreadTest]::record_value(2)) { throw 'Final byte counters differ from files' }
    Write-Output 'PASS production recording worker: stalled fsync, bounded queue, prompt stop, drain before final ACK, observable overflow'

    $null = Prepare-Session
    [RecordingThreadTest]::record_start((Join-Path $run 'active.dlf').Replace('\', '/'))
    [RecordingThreadTest]::record_stop()
    Wait-Value 0 3
    Wait-Value 5 0
    if ([RecordingThreadTest]::record_value(2) -ne 0) { throw 'Empty cancellation reused the previous session counters' }
    Write-Output 'PASS production recording worker: rapid restart and cancellation during open do not reuse the previous session'
} finally {
    [RecordingThreadTest]::record_hold_sync(0)
    [RecordingThreadTest]::record_shutdown()
}
