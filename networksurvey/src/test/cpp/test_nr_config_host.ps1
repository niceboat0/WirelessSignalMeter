param([string]$Sdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/nr-config-native'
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
$blocks = @(
    (Block '#define NA_I ' "`n"),
    (Block '#define NA_F ' "`n"),
    (Block '#define NR_CA_STATE_CODE ' "`n"),
    (Block 'static inline uint16_t rd16' '/* MSB-first bit reader'),
    (Block 'struct serving {' '/* Decode state is selected'),
    (Block 'struct jb {' 'static void jb_emit('),
    (Block 'static void jb_emit(' "`n"),
    (Block 'struct neighbor_sim_stat {' 'static struct code_stat *stat_for'),
    (Block 'static int pos_fits(' "`n"),
    (Block 'struct b825_l {' '/* --- 0xB887')
) -join "`n"
[IO.File]::WriteAllText((Join-Path $target 'nr_config_under_test.inc'), $blocks)
[IO.File]::WriteAllText((Join-Path $target 'diag_serving_under_test.inc'),
    (Block 'static void emit_serving_locked(' 'static int64_t g_start_mono;'))
[IO.File]::WriteAllText((Join-Path $target 'sim_measurements_under_test.inc'),
    (Block 'static void emit_sim_measurements_locked(' '/* Snapshot-loop stall accounting.'))
$snr = @(
    (Block 'static inline int32_t rds32' 'static void nr_set_sinr'),
    (Block 'struct scc_sinr_stats {' '/* --- 0xB8DD')
) -join "`n"
[IO.File]::WriteAllText((Join-Path $target 'nr_snr_under_test.inc'), $snr)
$pdsch = Block 'struct pdsch_acc {' '/* LTE scheduling layouts'
[IO.File]::WriteAllText((Join-Path $target 'nr_pdsch_under_test.inc'), $pdsch)
$def = Join-Path $target 'msvcrt.def'
[IO.File]::WriteAllText($def, "LIBRARY msvcrt.dll`nEXPORTS`n_snprintf`n_vsnprintf`nstrcmp`nlog10`nmemset`nmemcpy`n")
$lib = Join-Path $target 'msvcrt.lib'
& "$bin/llvm-dlltool.exe" -m i386:x86-64 -d $def -l $lib
if ($LASTEXITCODE) { throw 'CRT import generation failed' }
$obj = Join-Path $target 'nr_config_test.obj'
$dll = Join-Path $target 'nr_config_test.dll'
& "$bin/clang.exe" --target=x86_64-pc-windows-msvc -ffreestanding -fno-stack-protector -fno-builtin -mno-stack-arg-probe -Dsnprintf=_snprintf -c -I $target (Join-Path $PSScriptRoot 'nr_config_test.c') -o $obj
if ($LASTEXITCODE) { throw 'NR config host compilation failed' }
& "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj $lib
if ($LASTEXITCODE) { throw 'NR config host linking failed' }
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class NrConfigTest {
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_first_measurement();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_neighbor_status(int sim, long now);
    public static string Neighbors(int sim, long now) {
        return Marshal.PtrToStringAnsi(nr_neighbor_status(sim, now));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_config_feed(int count, int tailDelta, int truncate, long now);
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_source_feed(int sim, int negotiated, int snapshot);
    public static string Source(int sim, int negotiated, int snapshot) {
        return Marshal.PtrToStringAnsi(nr_source_feed(sim, negotiated, snapshot));
    }
    public static string Feed(int count, int tailDelta, int truncate, long now) {
        return Marshal.PtrToStringAnsi(nr_config_feed(count, tailDelta, truncate, now));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_config_scg_feed(int mainCount, int scgCount, int truncate, long now);
    public static string ScgFeed(int mainCount, int scgCount, int truncate, long now) {
        return Marshal.PtrToStringAnsi(nr_config_scg_feed(mainCount, scgCount, truncate, now));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_ca_feed(int version, int count, int lengthDelta, int fault);
    public static string Ca(int version, int count, int lengthDelta, int fault) {
        return Marshal.PtrToStringAnsi(nr_ca_feed(version, count, lengthDelta, fault));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_pdsch_feed(int version, int count, int rows, int lengthDelta,
        int fault, int sequence, long now);
    public static string Pdsch(int version, int count, int rows, int lengthDelta, int fault) {
        nr_pdsch_feed(version, count, rows, lengthDelta, fault, 0, 1000);
        return Marshal.PtrToStringAnsi(nr_pdsch_feed(version, count, rows, lengthDelta, fault, 1, 2000));
    }
    public static string PdschAfterRejected(int version, int fault, long rejectedAt) {
        nr_pdsch_feed(0x30001, 1, 2, 0, 0, 0, 1000);
        string rejected = Marshal.PtrToStringAnsi(nr_pdsch_feed(version, 1, 2, 0, fault, 1, rejectedAt));
        if (!String.IsNullOrEmpty(rejected)) throw new InvalidOperationException("Malformed B888 frame was emitted");
        return Marshal.PtrToStringAnsi(nr_pdsch_feed(0x30001, 1, 2, 0, 0, 1, 2000));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_pdsch_raw_feed(byte[] bytes, int length, int reset, long now);
    public static string PdschRaw(byte[] bytes, int reset, long now) {
        return Marshal.PtrToStringAnsi(nr_pdsch_raw_feed(bytes, bytes.Length, reset, now));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_snr_feed(int cc, int pci, int version, int trs, int length, int sample, long now);
    public static string Snr(int cc, int pci, int version, int trs, int length, int sample, long now) {
        return Marshal.PtrToStringAnsi(nr_snr_feed(cc, pci, version, trs, length, sample, now));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int nr_snr_primary_calls();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void nr_snr_select_sim(int sim);
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_snr_stats(int sim, int cc);
    public static string SnrStats(int sim, int cc) {
        return Marshal.PtrToStringAnsi(nr_snr_stats(sim, cc));
    }
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr nr_snr_status(int padding);
    public static string SnrStatus(int padding) {
        return Marshal.PtrToStringAnsi(nr_snr_status(padding));
    }
}
"@
$result = [NrConfigTest]::test_first_measurement()
if ($result) { throw "First serving measurement test failed at line $result" }
Write-Output 'PASS first valid serving snapshot per SIM, no burst duplicates, immediate recovery after silence'
foreach ($sim in 0..2) {
    $text = [NrConfigTest]::Neighbors($sim, (1000 + $sim * 5000))
    $row = $text | ConvertFrom-Json
    $expected = if ($sim -lt 2) { $sim + 1 } else { 0 }
    if ($row.sim -ne $expected -or $text.Length -ge 8192 -or
        $row.codes.'0xB97F'.received -ne $sim + 1 -or
        $row.codes.'0xB97F'.last_length -ne 300 + $sim) {
        throw "Per-SIM measurement provenance or bounded output failed: $sim"
    }
    $decoded = if ($sim -eq 1) { 0 } else { 1 }
    if ($row.codes.'0xB97F'.decoded_blocks -ne $decoded -or
        $row.codes.'0xB97F'.rsrp -ne 2 * $decoded) {
        throw "Secondary identity-only measurements inherited primary decoding counters: $sim"
    }
}
Write-Output 'PASS per-SIM measurements: identical cells retain separate received/decoded counts, unknown sources and bounded JSON'
foreach ($negotiated in 0, 1) {
    foreach ($snapshot in 0, 1) {
        foreach ($sim in 0, 1, 2) {
            $row = [NrConfigTest]::Source($sim, $negotiated, $snapshot) | ConvertFrom-Json
            if ($snapshot -and ($row.meas_age_ms -ne -1 -or $row.PSObject.Properties.Name -contains 'rsrp')) {
                throw 'Identity-only serving snapshot invented a signal measurement'
            }
            if ($sim -lt 2) {
                if ($row.sim -ne $sim + 1 -or $row.subscription_id -ne $sim + 1 -or
                    !$row.dci_extended -or $row.dci_source -ne 'tagged') {
                    throw "Tagged source lost (sim=$sim negotiated=$negotiated snapshot=$snapshot)"
                }
            } elseif ($row.sim -ne 0 -or $row.dci_source -ne 'untagged' -or
                $row.PSObject.Properties.Name -contains 'subscription_id' -or $row.dci_extended) {
                throw "Unknown source mislabeled (negotiated=$negotiated snapshot=$snapshot)"
            }
        }
    }
}
Write-Output 'PASS DIAG provenance: per-record and serving snapshots retain known/unknown source independently of version negotiation'
foreach ($count in 4,16) {
    $config = [NrConfigTest]::Feed($count, 0, 0, 1000) | ConvertFrom-Json
    if ($config.ncells -ne $count -or $config.cells.Count -ne $count -or
        $config.cells[-1].cc -ne ($count - 1) -or $config.cells[-1].ssb_arfcn -ne (634990 + 1000 * ($count - 1))) {
        throw "Truncated or damaged $count-CC configuration"
    }
}
if ([NrConfigTest]::Feed(16, 0, 0, 1100)) { throw 'Identical configuration was not suppressed' }
$change = [NrConfigTest]::Feed(16, 1, 0, 1200) | ConvertFrom-Json
if ($change.cells[-1].pci -ne 116) { throw 'A tail-only change was not emitted' }
if ([NrConfigTest]::Feed(16, 1, 1, 1300)) { throw 'Truncated input was accepted' }
if ([NrConfigTest]::Feed(17, 0, 0, 1400)) { throw 'Invalid count was accepted' }
$retry = [NrConfigTest]::Feed(16, 1, 0, 11200) | ConvertFrom-Json
if ($retry.cells.Count -ne 16) { throw 'Identical configuration did not refresh after dedup window' }
Write-Output 'PASS B825: 4/16 CC, full-record dedup, tail changes, refresh, truncated and oversized inputs'
$scg = [NrConfigTest]::ScgFeed(2, 2, 0, 12000) | ConvertFrom-Json
if ($scg.ver -ne '3.6' -or $scg.tentative -ne 0 -or $scg.ncells -ne 4 -or
    $scg.cells.Count -ne 4 -or $scg.cells[3].cc -ne 3 -or $scg.cells[3].pci -ne 103) {
    throw 'B825 3.6 main/SCG carrier rows were not decoded'
}
if ([NrConfigTest]::ScgFeed(2, 2, 1, 13000)) { throw 'Truncated B825 3.6 SCG table was accepted' }
if ([NrConfigTest]::ScgFeed(2, 15, 0, 14000)) { throw 'Oversized B825 3.6 SCG table was accepted' }
Write-Output 'PASS B825 3.6: verified main + SCG rows, truncated and oversized SCG tables rejected'

foreach ($version in 0x20003,0x20004,0x30000,0x30001,0x30002) {
    $ca = [NrConfigTest]::Ca($version, 3, 0, 0) | ConvertFrom-Json
    if ($ca.ver -ne ('{0}.{1}' -f ($version -shr 16), ($version -band 0xffff)) -or
        $ca.src -ne 'B9A7' -or $ca.cc.Count -ne 3 -or $ca.cc[0].dl -ne 3 -or
        $ca.cc[1].ssb_arfcn -ne 636000 -or $ca.cc[1].pci -ne 101 -or
        $ca.cc[1].band -ne 78 -or $ca.cc[1].dl -ne 2 -or $ca.cc[1].ul -ne 1 -or
        $ca.cc[2].band -ne 80 -or $ca.cc[2].ul -ne 2) {
        throw "Invalid B9A7 decoding for $version"
    }
}
if (([NrConfigTest]::Ca(0x30002, 0, 0, 0) | ConvertFrom-Json).cc.Count -ne 0 -or
    ([NrConfigTest]::Ca(0x30002, 16, 0, 0) | ConvertFrom-Json).cc.Count -ne 16) {
    throw 'B9A7 boundary count failed'
}
foreach ($lengthDelta in -95,-49,-24,-1,1) {
    if ([NrConfigTest]::Ca(0x30002, 3, $lengthDelta, 0)) { throw 'Bad B9A7 length accepted' }
}
if ([NrConfigTest]::Ca(0x30003, 3, 0, 0) -or [NrConfigTest]::Ca(0x30002, 17, 0, 0) -or`n    [NrConfigTest]::Ca(0x30002, 17, -24, 0)) {`n    throw 'Unsupported B9A7 version or count accepted'
}
foreach ($fault in 1..5) {
    if ([NrConfigTest]::Ca(0x30002, 3, 0, $fault)) { throw "Malformed B9A7 carrier accepted: $fault" }
}
Write-Output 'PASS B9A7: versions 2.3/2.4/3.0/3.1/3.2, DL/UL fields, SUL placeholder, malformed record rejection'

foreach ($version in 0x20003,0x20004,0x30000,0x30001,0x30002) {
    foreach ($fault in 6,7) {
        $variant = [NrConfigTest]::Ca($version, 3, 0, $fault) | ConvertFrom-Json
        if ($variant.cc.Count -ne 3 -or $variant.cc[1].pci -ne 101 -or $variant.cc[1].dl -ne 2) {
            throw "B9A7 fixed-capacity rows lost for version $version, fault $fault"
        }
    }
}
foreach ($fault in 8,9) {
    if ([NrConfigTest]::Ca(0x30002, 3, 0, $fault)) {
        throw "Malformed B9A7 fixed-capacity row accepted: $fault"
    }
}
foreach ($active in 1,2) {
    $padded = [NrConfigTest]::Ca(0x30002, $active, (9 - $active) * 24, 0) | ConvertFrom-Json
    if ($padded.cc.Count -ne $active -or $padded.cc[0].cc -ne 0 -or $padded.cc[0].band -ne 78) {
        throw "B9A7 zero-padded 240B table failed for active count $active"
    }
}
if ([NrConfigTest]::Ca(0x30002, 1, 8 * 24, 10)) {
    throw 'B9A7 non-zero trailing slot beyond active count was not rejected'
}
$v31 = [NrConfigTest]::Ca(0x30001, 3, 48, 0) | ConvertFrom-Json
if ($v31.ver -ne '3.1' -or $v31.cc.Count -ne 3) { throw 'B9A7 3.1 fixed-capacity packet was not decoded' }
Write-Output 'PASS B9A7 variant: all five versions, zero/smaller active counts, zero-padded tables, full row validation, oversized and truncated counts rejected'

foreach ($version in 0x20002,0x30000,0x30001) {
    foreach ($count in 0,1,2) {
        $pdsch = [NrConfigTest]::Pdsch($version, $count, 2, 0, 0) | ConvertFrom-Json
        if ($pdsch.recs.Count -ne 2 -or $pdsch.dt_ms -ne 1000 -or
            $pdsch.recs[1].cc -ne 1 -or $pdsch.recs[1].crc_pass -ne 90 -or
            $pdsch.recs[1].crc_fail -ne 10 -or $pdsch.recs[1].pass_bytes -ne 1100 -or
            $pdsch.recs[1].bler_pct -ne 10) {
            throw "Invalid B888 counter deltas for version $version, count $count"
        }
    }
    if (([NrConfigTest]::Pdsch($version, 1, 8, 0, 0) | ConvertFrom-Json).recs.Count -ne 8) {
        throw "B888 eight-row boundary failed for version $version"
    }
    if ([NrConfigTest]::Pdsch($version, 3, 2, 0, 0) -or
        [NrConfigTest]::Pdsch($version, 9, 8, 0, 0) -or
        [NrConfigTest]::Pdsch($version, 9, 9, 0, 0) -or
        [NrConfigTest]::Pdsch($version, 1, 2, -1, 0) -or
        [NrConfigTest]::Pdsch($version, 1, 2, 1, 0)) {
        throw "Invalid B888 count or length accepted for version $version"
    }
}
foreach ($fault in 1..4) {
    if ([NrConfigTest]::Pdsch(0x30001, 1, 2, 0, $fault)) {
        throw "Malformed B888 fixed-capacity row accepted: $fault"
    }
}
if ([NrConfigTest]::Pdsch(0x30002, 1, 2, 0, 0)) { throw 'Unsupported B888 version accepted' }
Write-Output 'PASS B888: versions 2.2/3.0/3.1, per-carrier deltas, 2/8-row variants, zero/smaller counts, invalid count/length/carrier/counter rejection'

foreach ($case in @(
    @{ Version = 0x30000; Fault = 1; At = 1500 },
    @{ Version = 0x20002; Fault = 2; At = 1500 },
    @{ Version = 0x30001; Fault = 3; At = 900 },
    @{ Version = 0x30002; Fault = 0; At = 1500 }
)) {
    $pdsch = [NrConfigTest]::PdschAfterRejected($case.Version, $case.Fault, $case.At) | ConvertFrom-Json
    if ($pdsch.recs.Count -ne 2 -or $pdsch.dt_ms -ne 1000 -or
        $pdsch.recs[1].crc_pass -ne 90 -or $pdsch.recs[1].pass_bytes -ne 1100) {
        throw "Rejected B888 version $($case.Version) or fault $($case.Fault) reset the valid counter baseline"
    }
}
Write-Output 'PASS B888 rejection isolation: bad rows, another version and a backward timestamp preserve the last valid deltas'

# Two consecutive SM8550 v3.0 rows; timing at byte 8 changes independently of count at byte 7.
$pdschFirst = [byte[]]('00 00 03 00 00 00 00 01 a0 68 01 10 01 00 00 00 00 00 00 00 00 00 00 00 2c 6c 00 00 ff 01 00 00 f9 01 00 00 06 00 00 00 08 00 00 00 03 00 00 00 01 00 00 00 9c d1 01 00 00 00 00 00 dd 23 00 00 00 00 00 00 79 f5 01 00 00 00 00 00 d2 58 01 00 00 00 00 00 11 25 00 00 00 00 00 00'.Split(' ') | ForEach-Object { [Convert]::ToByte($_, 16) })
$pdschNext = [byte[]]$pdschFirst.Clone()
[BitConverter]::GetBytes([uint32]27702).CopyTo($pdschNext, 24)
[BitConverter]::GetBytes([uint32]513).CopyTo($pdschNext, 28)
[BitConverter]::GetBytes([uint32]507).CopyTo($pdschNext, 32)
[BitConverter]::GetBytes([uint64]119248).CopyTo($pdschNext, 52)
[BitConverter]::GetBytes([uint64]128429).CopyTo($pdschNext, 68)
foreach ($timing in 0, 0x40, 0x60, 0xa0, 0xe0) {
    $pdschNext[8] = $timing
    $null = [NrConfigTest]::PdschRaw($pdschFirst, 1, 1000)
    $decoded = [NrConfigTest]::PdschRaw($pdschNext, 0, 2000) | ConvertFrom-Json
    if ($decoded.recs.Count -ne 1 -or $decoded.recs[0].cc -ne 0 -or
        $decoded.recs[0].decodes -ne 2 -or $decoded.recs[0].crc_pass -ne 2 -or
        $decoded.recs[0].crc_fail -ne 0 -or $decoded.recs[0].pass_bytes -ne 52) {
        throw "SM8550 B888 v3.0 raw counters failed at timing $timing"
    }
}
foreach ($fault in 3, 4) {
    if ([NrConfigTest]::Pdsch(0x30000, 1, 2, 0, $fault)) {
        throw "Malformed B888 v3.0 total accepted: $fault"
    }
}
Write-Output 'PASS SM8550 B888 v3.0: captured 92-byte layout, changing timing, exact counter deltas and invalid total rejection'

$snr = [NrConfigTest]::Snr(1, 293, 0x30002, 0, 28, 10240, 12000) | ConvertFrom-Json
if ($snr.carrier -ne 1 -or $snr.pci -ne 293 -or $snr.sinr -ne 10 -or $snr.rs -ne 'SSB' -or
    $snr.PSObject.Properties.Name -contains 'arfcn') { throw 'Invalid SCC SINR record' }
if ([NrConfigTest]::Snr(1, 293, 0x30002, 0, 28, 10240, 12100)) { throw 'SCC SINR not throttled' }
if ([NrConfigTest]::Snr(1, 293, 0x30002, 1, 28, 10240, 13000)) { throw 'TRS appeared as SSB' }
if ([NrConfigTest]::Snr(1, 293, 0x30001, 0, 28, 10240, 13000)) { throw 'Unverified version accepted' }
if ([NrConfigTest]::Snr(1, 293, 0x30002, 0, 27, 10240, 13000)) { throw 'Short packet accepted' }
if ([NrConfigTest]::Snr(1, 1008, 0x30002, 0, 28, 10240, 13000)) { throw 'Invalid PCI accepted' }
if ([NrConfigTest]::Snr(1, 293, 0x30002, 0, 28, 0, 13000)) { throw 'Unavailable SINR accepted' }
if ([NrConfigTest]::nr_snr_primary_calls()) { throw 'SCC data reached the primary SINR path' }
$null = [NrConfigTest]::Snr(0, 293, 0x30002, 0, 28, 10240, 13000)
if ([NrConfigTest]::nr_snr_primary_calls() -ne 1) { throw 'PCC SINR path was not retained' }
Write-Output 'PASS B8D8: SCC SSB SINR, no fabricated ARFCN, malformed or unsupported records rejected, PCC path unchanged'

$before = @{}
foreach ($sim in 0, 1, 2) {
    $before[$sim] = [NrConfigTest]::SnrStats($sim, 1) | ConvertFrom-Json
    [NrConfigTest]::nr_snr_select_sim($sim)
    $null = [NrConfigTest]::Snr(1, 293, 0x30002, 0, 28, 10240, 20000)
}
[NrConfigTest]::nr_snr_select_sim(0)
$null = [NrConfigTest]::Snr(1, 293, 0x30002, 0, 28, 10240, 20100)
$null = [NrConfigTest]::Snr(1, 293, 0x30001, 0, 28, 10240, 21000)
$null = [NrConfigTest]::Snr(1, 293, 0x30002, 0, 28, 0, 22000)
foreach ($sim in 0, 1, 2) {
    $after = [NrConfigTest]::SnrStats($sim, 1) | ConvertFrom-Json
    $extra = if ($sim -eq 0) { 1 } else { 0 }
    if ($after.seen - $before[$sim].seen -ne 1 + 3 * $extra -or
        $after.emitted - $before[$sim].emitted -ne 1 -or
        $after.limited - $before[$sim].limited -ne $extra -or
        $after.filtered - $before[$sim].filtered -ne $extra -or
        $after.invalid - $before[$sim].invalid -ne $extra) {
        throw "SCC SINR diagnostics mixed subscription counters or lost an outcome (sim=$sim)"
    }
}
Write-Output 'PASS B8D8 diagnostics: SIM1/SIM2/unknown counters and rate limits stay isolated; filtered and invalid samples remain observable'

$full = [NrConfigTest]::SnrStatus(0) | ConvertFrom-Json
if ($full.b8d8_scc.rows.Count -ne 45) { throw 'SCC statistics lost a configured subscription/carrier row' }
foreach ($padding in 7500, 8100) {
    $text = [NrConfigTest]::SnrStatus($padding)
    $limited = $text | ConvertFrom-Json
    if ($text.Length -ge 8192 -or $limited.padding.Length -ne $padding) {
        throw 'SCC statistics damaged the existing status fields or exceeded the reader limit'
    }
    if ($padding -eq 7500 -and (!$limited.b8d8_scc.truncated -or $limited.b8d8_scc.rows.Count -lt 1)) {
        throw 'SCC statistics did not report a bounded partial table'
    }
}
Write-Output 'PASS B8D8 status: 45-row diagnostics, bounded partial tables and a nearly-full status all remain valid JSON below 8 KiB'

$live = Block 'static int feed_logs(' 'static unsigned long diag_activity('
[IO.File]::WriteAllText((Join-Path $target 'diag_live_under_test.inc'), $live)
$queueSource = Get-Content -LiteralPath (Join-Path $repo 'networksurvey/src/main/cpp/diag_queue.c') -Raw
$priorityAt = $queueSource.IndexOf('int diag_code_priority(', [StringComparison]::Ordinal)
if ($priorityAt -lt 0) { throw 'Missing production DIAG queue priority function' }
[IO.File]::WriteAllText((Join-Path $target 'diag_priority_under_test.inc'), $queueSource.Substring($priorityAt))
$liveMask = @(
    (Block 'struct code_info {' '#define MAX_CODES '),
    (Block '/* Idle NR devices' '/* Extra baseband measurements'),
    (Block 'static uint16_t k_qmdl_codes[]' '/* Optional live subscription'),
    (Block '/* LL1 neighbor tracking/CER' 'static uint16_t g_codes['),
    (Block 'struct dci_mask_result {' "`n"),
    (Block 'static struct dci_mask_result g_base_mask' 'static int g_dci_init_rc'),
    (Block 'static int dci_enable_logs(' 'static void dci_enable_events('),
    (Block 'enum live_mask_action {' 'static void dci_enable_live_details(')
) -join "`n"
[IO.File]::WriteAllText((Join-Path $target 'diag_live_mask_under_test.inc'), $liveMask)
$obj = Join-Path $target 'qmdl_stop_test.obj'
$dll = Join-Path $target 'qmdl_stop_test.dll'
& "$bin/clang.exe" --target=x86_64-pc-windows-msvc -ffreestanding -fno-stack-protector -fno-builtin -c -I $target (Join-Path $PSScriptRoot 'qmdl_stop_test.c') -o $obj
if ($LASTEXITCODE) { throw 'QMDL stop host compilation failed' }
& "$bin/ld.lld.exe" -flavor link /dll /noentry /nodefaultlib "/out:$dll" $obj $lib
if ($LASTEXITCODE) { throw 'QMDL stop host linking failed' }
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class QmdlStopTest {
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_diag_live_without_recording();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_diag_live_priority();
    [DllImport(@"$dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int test_diag_live_masks();
}
"@
$result = [QmdlStopTest]::test_diag_live_without_recording()
if ($result) { throw "Live DIAG without QMDL test failed at line $result" }
Write-Output 'PASS live DIAG: mixed tagged/untagged sources, unsupported subscription followed by valid frames, direct/queued decode and raw recording retention'
$result = [QmdlStopTest]::test_diag_live_priority()
if ($result) { throw "Live DIAG priority routing failed at line $result" }
Write-Output 'PASS live DIAG priority: counters use the low queue, RRC and measurement records use the high queue without recording'
$result = [QmdlStopTest]::test_diag_live_masks()
if ($result) { throw "Live DIAG mask test failed at line $result" }
Write-Output 'PASS DIAG startup: DiagProbe health mask, separate live/QMDL codes, packet-gated expansion and per-code fallback'
& (Join-Path $PSScriptRoot 'test_recording_host.ps1') -Sdk $Sdk
