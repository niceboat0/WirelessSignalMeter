param([string]$Sdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/recording-native'
New-Item -ItemType Directory -Path $target -Force | Out-Null
[IO.File]::WriteAllText((Join-Path $target 'string.h'),
    "#include <stddef.h>`nvoid *memset(void *, int, size_t);`nvoid *memcpy(void *, const void *, size_t);`n")
$bin = Join-Path $Sdk 'ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin'
$def = Join-Path $target 'msvcrt.def'
[IO.File]::WriteAllText($def, "LIBRARY msvcrt.dll`nEXPORTS`nmemcpy`nmemset`n")
$lib = Join-Path $target 'msvcrt.lib'
& "$bin/llvm-dlltool.exe" -m i386:x86-64 -d $def -l $lib
if ($LASTEXITCODE) { throw 'Recording CRT import generation failed' }
$obj = Join-Path $target 'diag_recording_test.obj'
$dll = Join-Path $target 'diag_recording_test.dll'
& "$bin/clang.exe" --target=x86_64-pc-windows-msvc -std=c11 -Wall -Wextra -Werror -O2 -ffreestanding -fno-stack-protector -fno-builtin -mno-stack-arg-probe -I $target -c (Join-Path $PSScriptRoot 'diag_recording_test.c') -o $obj
if ($LASTEXITCODE) { throw 'Recording core compilation failed' }
& "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj $lib
if ($LASTEXITCODE) { throw 'Recording core linking failed' }
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class RecordingNativeTest {
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_recording_frames();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_recording_segments();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_recording_faults();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_recording_queue();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_recording_time_manual_and_sim_index();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_recording_primary_sim();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_recording_primary_sim_keeps_untagged_gnss();
}
"@
foreach ($test in 'test_recording_frames', 'test_recording_segments', 'test_recording_faults', 'test_recording_queue', 'test_recording_time_manual_and_sim_index', 'test_recording_primary_sim', 'test_recording_primary_sim_keeps_untagged_gnss') {
    $result = [RecordingNativeTest]::$test()
    if ($result) { throw "$test failed at line $result" }
    Write-Output "PASS $test"
}
