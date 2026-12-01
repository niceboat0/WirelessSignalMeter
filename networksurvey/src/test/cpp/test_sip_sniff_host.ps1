param([string]$Sdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/sip-sniff-native'
New-Item -ItemType Directory -Path $target -Force | Out-Null
$bin = Join-Path $Sdk 'ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin'
$obj = Join-Path $target 'sip_sniff_test.obj'
$dll = Join-Path $target 'sip_sniff_test.dll'
& "$bin/clang.exe" --target=x86_64-pc-windows-msvc -DB193_HOST_WINDOWS -DSIP_SNIFF_FREESTANDING -ffreestanding -fno-stack-protector -fno-builtin `
    -c -I $target (Join-Path $PSScriptRoot 'sip_sniff_test.c') -o $obj
if ($LASTEXITCODE) { throw 'SIP sniff host compilation failed' }
& "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj
if ($LASTEXITCODE) { throw 'SIP sniff host linking failed' }
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class SipSniffHostTests {
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_sip_sniff();
}
"@
$result = [SipSniffHostTests]::test_sip_sniff()
if ($result) { throw "SIP sniff host test failed at line $result" }
Write-Output 'PASS SIP sniff helpers: IPv4/IPv6 walk, UDP extraction, TCP Content-Length reassembly, flow eviction, first-line filter'
