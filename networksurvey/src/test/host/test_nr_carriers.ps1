param(
    [string]$Studio = 'C:/Program Files/Android/Android Studio',
    [string]$GradleCache = "$env:USERPROFILE/.gradle/caches/modules-2/files-2.1"
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../../../..')).Path
$target = Join-Path $repo '.temp/nr-carriers-host'
New-Item -ItemType Directory -Path $target -Force | Out-Null
function Find-Jar([string]$Module, [string]$Version) {
    $file = Get-ChildItem -LiteralPath (Join-Path $GradleCache "$Module/$Version") -Recurse -File -Filter '*.jar' |
        Where-Object Name -NotMatch 'sources|javadoc' | Select-Object -First 1 -ExpandProperty FullName
    if (!$file) { throw "Missing cached JAR: $Module $Version" }
    $file
}
function Find-LatestJar([string]$Module) {
    $modulePath = Join-Path $GradleCache $Module
    $file = Get-ChildItem -LiteralPath $modulePath -Directory |
        Sort-Object { [version]$_.Name } -Descending |
        ForEach-Object {
            Get-ChildItem -LiteralPath $_.FullName -Recurse -File -Filter '*.jar' |
                Where-Object Name -NotMatch 'sources|javadoc' | Select-Object -First 1
        } | Select-Object -First 1 -ExpandProperty FullName
    if (!$file) { throw "Missing cached JAR: $Module" }
    $file
}
$versionCatalog = Get-Content -LiteralPath (Join-Path $repo 'gradle/libs.versions.toml')
$kotlinVersionMatch = $versionCatalog | Select-String '^kotlin\s*=\s*"([^"]+)"$' | Select-Object -First 1
$kotlinVersion = $kotlinVersionMatch.Matches.Groups[1].Value
if (!$kotlinVersion) { throw 'Could not resolve Kotlin version from gradle/libs.versions.toml' }
$stdlib = Find-Jar 'org.jetbrains.kotlin/kotlin-stdlib' $kotlinVersion
$annotations = Find-LatestJar 'org.jetbrains/annotations'
$compiler = @(
    (Find-Jar 'org.jetbrains.kotlin/kotlin-compiler-embeddable' $kotlinVersion), $stdlib, $annotations,
    (Find-Jar 'org.jetbrains.kotlin/kotlin-daemon-embeddable' $kotlinVersion),
    (Find-Jar 'org.jetbrains.kotlin/kotlin-reflect' '1.6.10'),
    (Find-Jar 'org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm' '1.10.2')
) -join [IO.Path]::PathSeparator
$classpath = @($target, $stdlib, $annotations, "$Studio/lib/junit4.jar",
    "$Studio/plugins/design-tools/lib/layoutlib.jar") -join [IO.Path]::PathSeparator
$source = Join-Path $repo 'networksurvey/src/main/java/com/craxiom/networksurvey'
& "$Studio/jbr/bin/javac.exe" -cp $classpath -d $target "$source/model/NrCarrier.java" "$source/model/AndroidNrCarriers.java" "$PSScriptRoot/RunHostTests.java"
if ($LASTEXITCODE) { throw 'NR Java compilation failed' }
& "$Studio/jbr/bin/java.exe" -cp $compiler org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -classpath $classpath -d $target "$source/ui/rootdiag/RootNrCarriers.kt" "$PSScriptRoot/NrCarrierTest.kt"
if ($LASTEXITCODE) { throw 'NR Kotlin compilation failed' }
& "$Studio/jbr/bin/java.exe" -cp $classpath RunHostTests com.craxiom.networksurvey.ui.rootdiag.NrCarrierTest
if ($LASTEXITCODE) { throw 'NR carrier tests failed' }
