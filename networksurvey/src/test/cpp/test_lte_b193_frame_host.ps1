param([string]$Sdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/lte-b193-frame-native'
New-Item -ItemType Directory -Path $target -Force | Out-Null
$bin = Join-Path $Sdk 'ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin'
$obj = Join-Path $target 'lte_b193_frame_test.obj'
$dll = Join-Path $target 'lte_b193_frame_test.dll'
& "$bin/clang.exe" --target=x86_64-pc-windows-msvc -DB193_HOST_WINDOWS -ffreestanding -fno-stack-protector -fno-builtin `
    -c -I $target (Join-Path $PSScriptRoot 'lte_b193_v66_frame_test.c') -o $obj
if ($LASTEXITCODE) { throw 'LTE B193 v66 frame host compilation failed' }
& "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj
if ($LASTEXITCODE) { throw 'LTE B193 v66 frame host linking failed' }
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class LteB193FrameHostTests {
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_lte_b193_frame();
}
"@
$result = [LteB193FrameHostTests]::test_lte_b193_frame()
if ($result) { throw "LTE B193 v66 frame host test failed at line $result" }
Write-Output 'PASS LTE 0xB193 v66 cell layout against three real run10 QMDL frames (serving/neighbor PCI, CC, RSRP/RSRQ/RSSI, per-RX SINR)'
