param([string]$Sdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/grants-native'
New-Item -ItemType Directory -Path $target -Force | Out-Null
$bin = Join-Path $Sdk 'ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin'
$def = Join-Path $target 'msvcrt.def'
[IO.File]::WriteAllText($def, "LIBRARY msvcrt.dll`nEXPORTS`nmemset`nmemcpy`n")
$lib = Join-Path $target 'msvcrt.lib'
& "$bin/llvm-dlltool.exe" -m i386:x86-64 -d $def -l $lib
if ($LASTEXITCODE) { throw 'Grant CRT import generation failed' }
[IO.File]::WriteAllText((Join-Path $target 'string.h'), "#include <stddef.h>`nvoid *memset(void *, int, size_t);`n")
$obj = Join-Path $target 'diag_grants_test.obj'
$dll = Join-Path $target 'diag_grants_test.dll'
& "$bin/clang.exe" --target=x86_64-pc-windows-msvc -std=c11 -Wall -Wextra -Werror -O2 -ffreestanding -fno-stack-protector -fno-builtin -mno-stack-arg-probe -DDIAG_GRANTS_HOST_DLL -I $target -c (Join-Path $PSScriptRoot 'diag_grants_test.c') -o $obj
if ($LASTEXITCODE) { throw 'Grant parser compilation failed' }
& "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj $lib
if ($LASTEXITCODE) { throw 'Grant parser linking failed' }
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class GrantsNativeTest {
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_grants_lte();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_grants_nr();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)] public static extern int test_grants_windows();
}
"@
foreach ($test in 'test_grants_lte', 'test_grants_nr', 'test_grants_windows') {
    $result = [GrantsNativeTest]::$test()
    if ($result) { throw "$test failed at line $result" }
    Write-Output "PASS $test"
}
