<#
.SYNOPSIS
  Tests scripts/windows-smoke.ps1 (#107) against a fake TAKX folder: no real TAKX anywhere.

.DESCRIPTION
  Part 1 (any OS, pwsh or Windows PowerShell): the verdict rules on made-up results folders, the same rules as
  scripts/takx-session.sh (scripts/README.md, "Verdict" and "Exit codes").

  Part 2 (Windows only): builds a fake TAKX.exe (scripts/test/fake-takx.cs) into a fake install with stock plugins,
  an old takx-reactive 0.2 shared runtime, .vmoptions pointing at a fake owner ProjectData, and runs the script end to end for
  each outcome: PASS, a failing check, the cap, a start failure, TAKX exiting before its results, partial results,
  invalid results, a launcher that ignores -J-Dprojectdata.dir, a TAKX that writes into the owner's ProjectData, TAKX
  already running, a run killed halfway and then -Restore, the lock, a dry run, and bad input. After every run:
  plugins\ is byte-identical to before, the owner's ProjectData is unchanged (or put back, where the run must say
  so), and no fake TAKX process is left.

  -JarDir runs the PASS case with real jars (the CI job passes the ones it just built).
#>
param(
    [string]$JarDir,
    [switch]$VerdictOnly
)
Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$script = Join-Path (Split-Path -Parent $here) 'windows-smoke.ps1'
$failures = New-Object System.Collections.Generic.List[string]
$Utf8 = New-Object System.Text.UTF8Encoding $false

function Check([bool]$ok, [string]$what) {
    if ($ok) { Write-Host "  ok   $what" } else { Write-Host "  FAIL $what"; $failures.Add($what) }
}
function NewTemp([string]$name) {
    $d = Join-Path ([IO.Path]::GetTempPath()) ("wsmoke-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
    $d = Join-Path $d $name
    New-Item -ItemType Directory -Path $d -Force | Out-Null
    return (Resolve-Path -LiteralPath $d).ProviderPath
}

# ------------------------------------------------------------------------------------------------ part 1: verdict

Write-Host '== verdict rules'
$realJarDir = $JarDir  # the dot-sourced script binds its own (empty) parameters in this scope
. $script  # functions only

$check = '{ "id": "%ID%", "status": "%S%", "detail": "d", "ms": 1 }'
function Doc([string[]]$statuses) {
    $i = 0
    '{ "plugin": "takx-reactive-example", "checks": [' + (($statuses | ForEach-Object { $i++; $check.Replace('%ID%', "c$i").Replace('%S%', $_) }) -join ', ') + '] }'
}
function Case([string]$name, [hashtable]$files, [int]$want, [hashtable]$counts) {
    $d = NewTemp "verdict-$name"
    foreach ($k in $files.Keys) { [IO.File]::WriteAllText((Join-Path $d $k), $files[$k], $Utf8) }
    $v = Get-Verdict $d @('takx-reactive-example')
    $rc = Get-ExitCode $v 1 $false 0 0
    $got = "pass=$($v.pass) fail=$($v.fail) skip=$($v.skip) missing=$($v.missing) invalid=$($v.invalid) partial=$($v.partial)"
    $ok = $rc -eq $want
    foreach ($k in $counts.Keys) { if ($v[$k] -ne $counts[$k]) { $ok = $false } }
    Check $ok "$name -> exit $want ($got; exit $rc)"
}
$R = 'takx-reactive-example.json'
Case 'pass' @{ $R = (Doc @('pass', 'pass', 'skip')) } 0 @{ pass = 2; skip = 1 }
Case 'one-fail' @{ $R = (Doc @('pass', 'fail')) } 1 @{ fail = 1 }
Case 'unknown-status-is-a-fail' @{ $R = (Doc @('pass', 'PASS')) } 1 @{ fail = 1 }
Case 'skips-only' @{ $R = (Doc @('skip', 'skip')) } 2 @{ skip = 2 }
Case 'missing' @{ } 2 @{ missing = 1 }
Case 'missing-with-failing-partial' @{ "$R.partial" = (Doc @('pass', 'fail')) } 1 @{ missing = 1; partial = 1; fail = 1 }
Case 'missing-with-passing-partial' @{ "$R.partial" = (Doc @('pass')) } 2 @{ missing = 1; partial = 1; pass = 1 }
Case 'two-documents' @{ $R = ((Doc @('pass')) + (Doc @('pass'))) } 2 @{ invalid = 1 }
Case 'array' @{ $R = ('[' + (Doc @('pass')) + ']') } 2 @{ invalid = 1 }
Case 'no-checks' @{ $R = '{ "checks": [] }' } 2 @{ invalid = 1 }
Case 'checks-not-an-array' @{ $R = '{ "checks": { "id": "x", "status": "pass" } }' } 2 @{ invalid = 1 }
Case 'not-json' @{ $R = 'hello' } 2 @{ invalid = 1 }
Case 'one-check' @{ $R = (Doc @('pass')) } 0 @{ pass = 1 }
Case 'other-plugin-fails' @{ $R = (Doc @('pass')); 'other.json' = (Doc @('fail')) } 1 @{ fail = 1 }
$d = NewTemp 'verdict-order'
$v = Get-Verdict $d @('takx-reactive-example')
Check ((Get-ExitCode $v 1 $true 0 0) -eq 2) 'cap hit -> exit 2'
Check ((Get-ExitCode $v 1 $false 3 0) -eq 3) 'start failure -> exit 3'
Check ((Get-ExitCode $v 1 $false 3 1) -eq 1) 'a violation wins -> exit 1'

Write-Host '== process identity (review round 1 on PR #132)'
$t0 = Get-Date '2026-11-30T12:00:00Z'
$cmd = '"C:\TAKX\TAKX.exe" -J-Dprojectdata.dir=C:\takx-reactive-smoke\1\takx-data'
function Proc($id, $created, $cl) { [pscustomobject]@{ ProcessId = $id; CreationDate = $created; CommandLine = $cl } }
$known = @(New-Identity (Proc 4242 $t0 $cmd))
Check (Test-Identity (Proc 4242 $t0.AddMilliseconds(400) $cmd) $known) 'identity: same pid, creation time within 1 s and command line -> ours'
Check (-not (Test-Identity (Proc 4242 $t0.AddMinutes(5) $cmd) $known)) 'identity: a reused pid (created later) -> not ours'
Check (-not (Test-Identity (Proc 4242 $t0 '"C:\TAKX\TAKX.exe"') $known)) 'identity: same pid and time, another command line -> not ours'
Check (-not (Test-Identity (Proc 4243 $t0 $cmd) $known)) 'identity: another pid -> not ours'
Check (-not (Test-Identity (Proc 4242 $t0 $null) $known)) 'identity: command line unreadable -> not ours'
Check (-not (Test-Identity (Proc 4242 $t0 $cmd) @())) 'identity: nothing recorded -> not ours'

Write-Host '== undoing only what the run changed (review round 1 on PR #132)'
function Sig([string]$text) { $p = Join-Path (NewTemp 'sig') 'f'; [IO.File]::WriteAllText($p, $text); File-Sig $p }
function UndoCase([string]$name, [hashtable]$plugins, [hashtable]$backup, [hashtable]$installed, [hashtable]$setAside, [hashtable]$want, [int]$leftCount) {
    $pl = NewTemp "undo-$name-plugins"; $bk = NewTemp "undo-$name-backup"
    foreach ($k in $plugins.Keys) { [IO.File]::WriteAllText((Join-Path $pl $k), $plugins[$k]) }
    foreach ($k in $backup.Keys) { [IO.File]::WriteAllText((Join-Path $bk $k), $backup[$k]) }
    $u = Undo-RunChanges $pl $bk $installed $setAside
    $got = @{}; foreach ($f in @(Get-ChildItem -LiteralPath $pl -File)) { $got[$f.Name] = [IO.File]::ReadAllText($f.FullName) }
    $same = $got.Count -eq $want.Count; foreach ($k in $want.Keys) { if ($got[$k] -ne $want[$k]) { $same = $false } }
    Check ($u.ok -and $same -and @($u.left).Count -eq $leftCount) "undo $name (left: $(@($u.left) -join ' / '))"
}
$inst = @{ 'plugin.takx-reactive-javafx-1.0.0.jar' = (Sig 'RT'); 'plugin.takx-reactive-example-0.1.0.jar' = (Sig 'EX') }
$aside = @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = (Sig 'OLD') }
UndoCase 'as-left-by-the-run' @{ 'plugin.takx-reactive-javafx-1.0.0.jar' = 'RT'; 'plugin.takx-reactive-example-0.1.0.jar' = 'EX'; 'plugin.stock.jar' = 'S' } `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'OLD'; 'plugin.stock.jar' = 'S' } $inst $aside `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'OLD'; 'plugin.stock.jar' = 'S' } 0
UndoCase 'a-jar-added-since-is-kept' @{ 'plugin.takx-reactive-javafx-1.0.0.jar' = 'RT'; 'plugin.takx-reactive-example-0.1.0.jar' = 'EX'; 'plugin.new.jar' = 'N' } `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'OLD' } $inst $aside `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'OLD'; 'plugin.new.jar' = 'N' } 0
UndoCase 'an-installed-jar-replaced-since-is-kept' @{ 'plugin.takx-reactive-javafx-1.0.0.jar' = 'RT'; 'plugin.takx-reactive-example-0.1.0.jar' = 'EX v2' } `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'OLD' } $inst $aside `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'OLD'; 'plugin.takx-reactive-example-0.1.0.jar' = 'EX v2' } 1
UndoCase 'a-newer-file-in-the-set-aside-place-is-kept' @{ 'plugin.takx-reactive-javafx-1.0.0.jar' = 'RT'; 'plugin.takx-reactive-runtime-0.2.0.jar' = 'NEWER' } `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'OLD' } $inst $aside `
    @{ 'plugin.takx-reactive-runtime-0.2.0.jar' = 'NEWER' } 1

if ($VerdictOnly -or -not ($env:OS -eq 'Windows_NT')) {
    if (-not ($env:OS -eq 'Windows_NT')) { Write-Host '(not Windows: the end-to-end part needs Windows)' }
    if ($failures.Count) { Write-Host "$($failures.Count) FAILED:"; $failures | ForEach-Object { Write-Host "  $_" }; exit 1 }
    Write-Host 'verdict rules: all passed'; exit 0
}

# ---------------------------------------------------------------------------------------- part 2: end to end

Write-Host '== end to end against a fake TAKX'
$root = NewTemp 'e2e'
$fakeExe = Join-Path $root 'TAKX.exe'
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
& $csc /nologo /target:exe "/out:$fakeExe" (Join-Path $here 'fake-takx.cs') | Write-Host
if ($LASTEXITCODE -ne 0) { throw 'could not compile fake-takx.cs' }

Add-Type -AssemblyName System.IO.Compression.FileSystem
function New-Zip([string]$path, [hashtable]$entries) {
    if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path }
    $z = [IO.Compression.ZipFile]::Open($path, 'Create')
    try {
        foreach ($k in $entries.Keys) {
            $w = New-Object IO.StreamWriter($z.CreateEntry($k).Open())
            try { $w.Write($entries[$k]) } finally { $w.Dispose() }
        }
    } finally { $z.Dispose() }
}

$fakeJars = Join-Path $root 'jars'
New-Item -ItemType Directory -Path $fakeJars | Out-Null
# takx-reactive 0.3 (#298, #310): the JavaFX host (OpenJFX for both platforms, API level 2) and the example, which
# bundles its own runtime. An old 0.2 runtime jar beside them is ignored (never installed).
$hostEntries = @{ 'META-INF/MANIFEST.MF' = "Manifest-Version: 1.0`r`nTAKX-Reactive-JavaFX-Host-Version: 1.0.0`r`nTAKX-Reactive-JavaFX-Api-Level: 2`r`n" }
foreach ($m in 'base', 'graphics', 'controls', 'media', 'web', 'swing') { $hostEntries["lib/javafx-$m-21.0.5-linux.jar"] = 'x' }
foreach ($m in 'graphics', 'media', 'web') { $hostEntries["lib/javafx-$m-21.0.5-win-overlay.jar"] = 'x' }
New-Zip (Join-Path $fakeJars 'plugin.takx-reactive-javafx-1.0.0.jar') $hostEntries
$exManifest = "Manifest-Version: 1.0`r`nTAKX-Reactive-Model: bundled`r`nTAKX-Reactive-Runtime-Build: release`r`nTAKX-Reactive-JavaFX-Api: 2`r`n"
New-Zip (Join-Path $fakeJars 'plugin.takx-reactive-example-0.1.0.jar') @{ 'META-INF/MANIFEST.MF' = $exManifest; 'web/index.html' = '<html/>' }
New-Zip (Join-Path $fakeJars 'plugin.takx-reactive-runtime-0.2.0.jar') @{ 'META-INF/MANIFEST.MF' = "Manifest-Version: 1.0`r`nTAKX-Reactive-Build: release`r`n" }
function Write-Sums([string]$dir) {
    $lines = Get-ChildItem -LiteralPath $dir -Filter 'plugin.takx-reactive-*.jar' | ForEach-Object { "$((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant())  $($_.Name)" }
    [IO.File]::WriteAllText((Join-Path $dir 'SHA256SUMS'), (($lines -join "`n") + "`n"), $Utf8)
}
Write-Sums $fakeJars

# A fresh fake install per case. The folder name has a space, as Program Files does.
function New-FakeTakx([string]$name) {
    $base = NewTemp $name
    $h = Join-Path $base 'TAKX install'
    $owner = Join-Path $base 'owner'
    foreach ($d in 'plugins', 'load', 'conf', 'jre\bin') { New-Item -ItemType Directory -Path (Join-Path $h $d) -Force | Out-Null }
    Copy-Item -LiteralPath $fakeExe -Destination (Join-Path $h 'TAKX.exe')
    [IO.File]::WriteAllText((Join-Path $h 'load\platform-5.8.0.jar'), 'stub')
    [IO.File]::WriteAllText((Join-Path $h 'conf\DefaultProgramProperties.xml'), '<preferences/>')
    [IO.File]::WriteAllText((Join-Path $h 'TAKX.vmoptions'), "-Xmx4g`r`n-include-options common.vmoptions`r`n")
    [IO.File]::WriteAllText((Join-Path $h 'common.vmoptions'), "-ea`r`n-Dprojectdata.dir=C:\not\this\one`r`n-Dprojectdata.dir=$owner`r`n")
    $bytes = New-Object byte[] 4096; (New-Object Random 7).NextBytes($bytes)
    [IO.File]::WriteAllBytes((Join-Path $h 'plugins\plugin.stock-1.0.jar'), $bytes)
    [IO.File]::WriteAllText((Join-Path $h 'plugins\plugin.takx-reactive-runtime-0.2.0.jar'), 'an older runtime the owner had')
    New-Item -ItemType Directory -Path (Join-Path $h 'plugins\sub') | Out-Null
    [IO.File]::WriteAllText((Join-Path $h 'plugins\sub\readme.txt'), 'nested')
    New-Item -ItemType Directory -Path (Join-Path $owner 'ProjectData\Projects\mine') -Force | Out-Null
    [IO.File]::WriteAllText((Join-Path $owner 'ProjectData\ProgramProperties.xml'), '<owner-prefs/>')
    [IO.File]::WriteAllText((Join-Path $owner 'ProjectData\LocalProgramProperties.xml'), '<owner-local-prefs/>')
    [IO.File]::WriteAllText((Join-Path $owner 'ProjectData\Projects\mine\project.xml'), '<project/>')
    return @{ home = $h; owner = (Join-Path $owner 'ProjectData'); base = $base; state = (Join-Path $base 'state') }
}
function Tree([string]$dir) {
    $root = (Resolve-Path -LiteralPath $dir).ProviderPath.TrimEnd('\') + '\'
    (@(Get-ChildItem -LiteralPath $dir -Recurse -Force -File | Sort-Object FullName | ForEach-Object {
                "$($_.FullName.Substring($root.Length)) $((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash)" }) -join "`n")
}
function Fake-Procs([string]$h) {
    @(Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and $_.ExecutablePath.StartsWith($h, [StringComparison]::OrdinalIgnoreCase) })
}
$ps = (Get-Process -Id $PID).Path  # the same PowerShell this test runs in (5.1 or 7)

function Run-Smoke($t, [string]$scenario, [string[]]$extra) {
    $env:FAKE_TAKX_SCENARIO = $scenario
    try {
        $out = Join-Path $t.base 'out'
        $a = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $script, '-TakxHome', $t.home, '-OutDir', $out, '-StateDir', $t.state,
            '-CapSeconds', '25', '-StartSeconds', '15', '-StopSeconds', '2') + $extra
        if (-not ($extra -contains '-JarDir') -and -not ($extra -contains '-HostJar')) { $a += @('-JarDir', $fakeJars) }
        $o = & $ps @a 2>&1 | Out-String
        $rc = $LASTEXITCODE
    } finally { Remove-Item Env:\FAKE_TAKX_SCENARIO -ErrorAction SilentlyContinue }
    $sum = $null
    if (Test-Path -LiteralPath (Join-Path $out 'summary.json')) { $sum = Get-Content -LiteralPath (Join-Path $out 'summary.json') -Raw | ConvertFrom-Json }
    return @{ rc = $rc; text = $o; out = $out; summary = $sum }
}

function E2E([string]$scenario, [int]$want, [string]$verdict, [scriptblock]$more, [string[]]$extra = @(), [bool]$ownerChanges = $false) {
    Write-Host "-- $scenario"
    $t = New-FakeTakx $scenario
    $plugins0 = Tree (Join-Path $t.home 'plugins'); $owner0 = Tree $t.owner
    $r = Run-Smoke $t $scenario $extra
    $last = ($r.text.Trim() -split "`r?`n")[-1]
    Check ($r.rc -eq $want) "$scenario`: exit $want (got $($r.rc)): $last"
    if ($r.rc -ne $want) { Write-Host $r.text }
    if ($verdict) { Check ($null -ne $r.summary -and $r.summary.verdict -eq $verdict -and $r.summary.exit -eq $want) "$scenario`: summary.json says $verdict" }
    Check ((Tree (Join-Path $t.home 'plugins')) -eq $plugins0) "$scenario`: plugins\ is byte-identical to before"
    if ($ownerChanges) { Check ((Tree $t.owner) -ne $owner0) "$scenario`: the owner's ProjectData change is left for the owner to see (the run reports it)" }
    else { Check ((Tree $t.owner) -eq $owner0) "$scenario`: the owner's ProjectData is unchanged" }
    Check (@(Fake-Procs $t.home).Count -eq 0) "$scenario`: no fake TAKX process is left"
    Check (-not (Test-Path -LiteralPath (Join-Path $t.state 'pending.json'))) "$scenario`: no restore marker is left"
    Check (-not (Test-Path -LiteralPath (Join-Path $r.out 'takx-data'))) "$scenario`: the throw-away ProjectData is deleted"
    if ($more) { & $more $t $r }
}

E2E 'pass' 0 'PASS' {
    param($t, $r)
    Check ($r.summary.checks.pass -eq 3 -and $r.summary.checks.skip -eq 1 -and $r.summary.baselineRestored -eq $true) 'pass: 3 pass, 1 skip, plugins restored'
    Check ((Get-Content -LiteralPath (Join-Path $r.out 'results\takx-reactive-example.json') -Raw) -match 'jars-installed') 'pass: the results file is kept in <out>\results'
    Check ((Get-Content -LiteralPath (Join-Path $r.out 'session.log') -Raw) -match 'set aside \(in the backup\): plugin\.takx-reactive-runtime-0\.2\.0\.jar') 'pass: the old runtime was set aside and put back'
    Check ($r.text -match 'ignoring plugin\.takx-reactive-runtime-0\.2\.0\.jar') 'pass: a 0.2 runtime jar among the jars is ignored, not installed'
    Check ((Get-Content -LiteralPath (Join-Path $r.out 'takx.log') -Raw) -match 'ProjectData directory: .*takx-data\\ProjectData') "pass: the session's part of takx.log is kept"
    Check (Test-Path -LiteralPath (Join-Path $r.out 'project-takx.log')) "pass: the project's takx.log is kept"
    Check ($null -eq [Environment]::GetEnvironmentVariable('TAKX_REACTIVE_RESULTS_DIR')) 'pass: no session variable leaked into the caller'
}
E2E 'fail' 1 'FAIL' { param($t, $r); Check ($r.text -match 'Failing checks \(1\):\s+takx-reactive-example: test-page:markers - made to fail') 'fail: the failing check is printed' }
E2E 'hang' 2 'NO-RESULTS' { param($t, $r); Check ($r.summary.capHit -eq $true) 'hang: capHit' }
E2E 'exit-early' 3 'TAKX-START-FAILED' $null
E2E 'exit-late' 2 'NO-RESULTS' $null
E2E 'partial-fail' 1 'FAIL' { param($t, $r); Check ($r.summary.results.partial -eq 1 -and $r.summary.results.missing -eq 1) 'partial-fail: partial counted, results missing' }
E2E 'invalid' 2 'NO-RESULTS' { param($t, $r); Check ($r.summary.results.invalid -eq 1) 'invalid: counted as invalid' }
E2E 'ignore-j' 1 'FAIL' {
    param($t, $r)
    # Whichever the script sees first: the log line, or the owner's ProjectData changing.
    Check ($r.text -match 'VIOLATION: (TAKX started on ProjectData|your ProjectData changed while TAKX was starting)') 'ignore-j: TAKX on the owner ProjectData is a violation'
    Check ($r.text -match 'VIOLATION: your ProgramProperties\.xml changed during the run \(put back\)') 'ignore-j: the owner preference file was put back'
    Check ((Get-Content -LiteralPath (Join-Path $t.owner 'ProgramProperties.xml') -Raw) -eq '<owner-prefs/>') 'ignore-j: the owner ProgramProperties.xml is the original again'
    Check ((Get-Content -LiteralPath (Join-Path $r.out 'owner-projectdata-diff.txt') -Raw) -match 'added: Projects\\2026_11_30_12_00_00') 'ignore-j: the other change is listed for the owner'
} -ownerChanges $true
E2E 'touch-owner' 1 'FAIL' { param($t, $r); Check ($r.text -match 'VIOLATION: your ProjectData changed during the run: 1 entries') 'touch-owner: the change fails the run' } -ownerChanges $true

if ($realJarDir) {
    Write-Host '-- the real jars'
    $real = NewTemp 'realjars'
    Copy-Item -Path (Join-Path $realJarDir 'plugin.takx-reactive-*.jar') -Destination $real
    Write-Sums $real
    E2E 'pass' 0 'PASS' { param($t, $r); Check ($r.text -match 'sha256 ok: plugin\.takx-reactive-javafx-') 'real jars: checked against SHA256SUMS' } @('-JarDir', $real)
}

Write-Host '-- TAKX already running'
$t = New-FakeTakx 'running'
$plugins0 = Tree (Join-Path $t.home 'plugins')
$idle = Start-Process -FilePath (Join-Path $t.home 'TAKX.exe') -ArgumentList '--idle' -PassThru -WindowStyle Hidden
try {
    $r = Run-Smoke $t 'pass' @()
    Check ($r.rc -eq 5 -and $r.text -match 'TAKX is running .*Close it') 'running: exit 5, asks to close TAKX'
    Check ((Tree (Join-Path $t.home 'plugins')) -eq $plugins0) 'running: plugins\ untouched'
    Check (-not $idle.HasExited) "running: the owner's TAKX is left alone"
} finally { Stop-Process -Id $idle.Id -Force -ErrorAction SilentlyContinue }

# Starts a run in its own console (hang: never writes results) and waits until its TAKX is up and recorded.
function Start-Background($t, [string[]]$extra = @()) {
    $env:FAKE_TAKX_SCENARIO = 'hang'
    $out = Join-Path $t.base 'out'
    $bg = Start-Process -FilePath $ps -PassThru -WindowStyle Hidden -ArgumentList (@('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$script`"",
        '-TakxHome', "`"$($t.home)`"", '-OutDir', $out, '-StateDir', "`"$($t.state)`"", '-JarDir', "`"$fakeJars`"", '-CapSeconds', '120') + $extra)
    [void]$bg.Handle  # keeps the exit code readable (Windows PowerShell)
    Remove-Item Env:\FAKE_TAKX_SCENARIO
    $pf = Join-Path $t.state 'pending.json'
    $t0 = Get-Date
    while (((Get-Date) - $t0).TotalSeconds -lt 60) {
        if ((Test-Path -LiteralPath (Join-Path $out 'takx-data\ProjectData\Projects')) -and (Test-Path -LiteralPath $pf) -and
            @((Get-Content -LiteralPath $pf -Raw | ConvertFrom-Json).known).Count -gt 0) { break }
        Start-Sleep -Milliseconds 300
    }
    Start-Sleep -Seconds 1
    return @{ proc = $bg; out = $out; pending = $pf }
}
function Restore-Run($t) {
    $o = & $ps -NoProfile -ExecutionPolicy Bypass -File $script -TakxHome $t.home -StateDir $t.state -Restore 2>&1 | Out-String
    return @{ rc = $LASTEXITCODE; text = $o }
}

Write-Host '-- a run killed halfway, then -Restore'
$t = New-FakeTakx 'killed'
$plugins0 = Tree (Join-Path $t.home 'plugins')
$b = Start-Background $t
Stop-Process -Id $b.proc.Id -Force
Start-Sleep -Seconds 1
Check ((Tree (Join-Path $t.home 'plugins')) -ne $plugins0) 'killed: plugins\ is left changed by the killed run'
Check (@(Fake-Procs $t.home).Count -gt 0) "killed: the killed run's TAKX is still running"
Check (Test-Path -LiteralPath $b.pending) 'killed: the restore marker is there'
$r = Restore-Run $t
Check ($r.rc -eq 0) "restore: exit 0 ($($r.rc))"
Check ((Tree (Join-Path $t.home 'plugins')) -eq $plugins0) 'restore: plugins\ is byte-identical to before'
Check (@(Fake-Procs $t.home).Count -eq 0) "restore: the killed run's TAKX (pid, creation time and command line match) is stopped"
Check (-not (Test-Path -LiteralPath $b.pending)) 'restore: the marker is gone'

Write-Host '-- -Restore after the owner changed things since the interrupted run'
$t = New-FakeTakx 'killed-then-changed'
$b = Start-Background $t
Stop-Process -Id $b.proc.Id -Force
Start-Sleep -Seconds 1
foreach ($p in @(Fake-Procs $t.home)) { Stop-Process -Id $p.ProcessId -Force }  # the owner closes the leftover TAKX
Start-Sleep -Seconds 1
$pl = Join-Path $t.home 'plugins'
[IO.File]::WriteAllText((Join-Path $pl 'plugin.owner-added-1.0.jar'), 'added by the owner since')
[IO.File]::WriteAllText((Join-Path $pl 'plugin.takx-reactive-example-0.1.0.jar'), 'an example jar the owner put there since')
[IO.File]::WriteAllText((Join-Path $t.owner 'ProgramProperties.xml'), '<owner-prefs changed="since"/>')
$r = Restore-Run $t
Check ($r.rc -eq 0) "changed: -Restore exit 0 ($($r.rc))"
Check ((Get-Content -LiteralPath (Join-Path $pl 'plugin.owner-added-1.0.jar') -Raw) -eq 'added by the owner since') 'changed: a jar added since the run is kept'
Check ((Get-Content -LiteralPath (Join-Path $pl 'plugin.takx-reactive-example-0.1.0.jar') -Raw) -eq 'an example jar the owner put there since') 'changed: an installed jar replaced since is kept'
Check ($r.text -match 'plugin\.takx-reactive-example-0\.1\.0\.jar is not the jar this run installed') 'changed: ... and reported'
Check ($r.text -match 'plugins\\ added: plugin\.owner-added-1\.0\.jar since the interrupted run \(not by it\); left as it is') 'changed: the jar added since is reported'
Check (-not (Test-Path -LiteralPath (Join-Path $pl 'plugin.takx-reactive-javafx-1.0.0.jar'))) "changed: the run's own unchanged host jar is removed"
Check ((Get-Content -LiteralPath (Join-Path $pl 'plugin.takx-reactive-runtime-0.2.0.jar') -Raw) -eq 'an older runtime the owner had') 'changed: the jar the run set aside is back'
Check ((Get-Content -LiteralPath (Join-Path $t.owner 'ProgramProperties.xml') -Raw) -eq '<owner-prefs changed="since"/>') 'changed: the newer ProgramProperties.xml is not overwritten'
Check ($r.text -match 'your ProgramProperties\.xml differs from its copy .* left as it is') 'changed: ... and reported'

Write-Host '-- TAKX hands over to a process the script cannot identify'
$t = New-FakeTakx 'handoff'
$plugins0 = Tree (Join-Path $t.home 'plugins')
# Output to files, not this shell's pipe: the TAKX left running inherits the run's handles, and a pipe would wait for it.
$env:FAKE_TAKX_SCENARIO = 'handoff'
$so = Join-Path $t.base 'handoff.out'; $se = Join-Path $t.base 'handoff.err'
$hp = Start-Process -FilePath $ps -PassThru -WindowStyle Hidden -RedirectStandardOutput $so -RedirectStandardError $se -ArgumentList @(
    '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$script`"", '-TakxHome', "`"$($t.home)`"", '-OutDir', (Join-Path $t.base 'out'),
    '-StateDir', "`"$($t.state)`"", '-JarDir', "`"$fakeJars`"", '-CapSeconds', '25', '-StartSeconds', '15', '-StopSeconds', '2')
[void]$hp.Handle
Remove-Item Env:\FAKE_TAKX_SCENARIO
$done = $hp.WaitForExit(120000)
$text = (Get-Content -LiteralPath $so -Raw) + (Get-Content -LiteralPath $se -Raw)
Check ($done -and $hp.ExitCode -eq 3 -and $text -match "can't identify as its own; it is left running") "handoff: exit 3, and says a TAKX it can't identify is left running ($(if ($done) { $hp.ExitCode } else { 'still running' }))"
Check (@(Fake-Procs $t.home).Count -gt 0) 'handoff: that TAKX is not killed'
Check (Test-Path -LiteralPath (Join-Path $t.state 'pending.json')) 'handoff: the marker is kept for -Restore'
$r2 = Restore-Run $t
Check ($r2.rc -eq 5) "handoff: -Restore refuses while it runs ($($r2.rc))"
foreach ($p in @(Fake-Procs $t.home)) { Stop-Process -Id $p.ProcessId -Force }
Start-Sleep -Seconds 1
$r2 = Restore-Run $t
Check ($r2.rc -eq 0 -and (Tree (Join-Path $t.home 'plugins')) -eq $plugins0) "handoff: once it is closed, -Restore puts plugins\ back ($($r2.rc))"

Write-Host '-- -Restore when the pid is reused by the owner''s own TAKX'
$t = New-FakeTakx 'reused-pid'
$b = Start-Background $t
Stop-Process -Id $b.proc.Id -Force
Start-Sleep -Seconds 1
foreach ($p in @(Fake-Procs $t.home)) { Stop-Process -Id $p.ProcessId -Force }  # the owner closes the leftover TAKX
Start-Sleep -Seconds 1
$pluginsHalf = Tree (Join-Path $t.home 'plugins')
$owners = Start-Process -FilePath (Join-Path $t.home 'TAKX.exe') -ArgumentList '--idle' -PassThru -WindowStyle Hidden
Start-Sleep -Seconds 1
$ownerCim = Get-CimInstance Win32_Process -Filter "ProcessId = $($owners.Id)"
try {
    # Windows can hand the interrupted run's pid to the owner's TAKX; the test makes it so by editing the marker.
    $pj = Get-Content -LiteralPath $b.pending -Raw | ConvertFrom-Json
    $pj.known[0].pid = $owners.Id
    [IO.File]::WriteAllText($b.pending, ($pj | ConvertTo-Json -Depth 5), $Utf8)
    $r = Restore-Run $t
    Check ($r.rc -eq 5 -and $r.text -match "a TAKX is running that this script didn't start .*Nothing was stopped or changed") "reused pid: -Restore refuses, exit 5 ($($r.rc))"
    Check (-not $owners.HasExited) "reused pid: the owner's TAKX is not killed"
    # Same pid and the same creation time too: the command line still differs.
    $pj.known[0].created = $ownerCim.CreationDate.ToUniversalTime().Ticks
    [IO.File]::WriteAllText($b.pending, ($pj | ConvertTo-Json -Depth 5), $Utf8)
    $r = Restore-Run $t
    Check ($r.rc -eq 5 -and -not $owners.HasExited) "reused pid and creation time, other command line: refused, owner's TAKX alive ($($r.rc))"
    $o = & $ps -NoProfile -ExecutionPolicy Bypass -File $script -TakxHome $t.home -StateDir $t.state -JarDir $fakeJars -OutDir (Join-Path $t.base 'out2') 2>&1 | Out-String
    Check ($LASTEXITCODE -eq 5 -and -not $owners.HasExited) "reused pid: a new run refuses too and kills nothing ($LASTEXITCODE)"
    Check ((Tree (Join-Path $t.home 'plugins')) -eq $pluginsHalf -and (Test-Path -LiteralPath $b.pending)) 'reused pid: plugins\ and the marker are left for later'
} finally { Stop-Process -Id $owners.Id -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 1
$r = Restore-Run $t
Check ($r.rc -eq 0 -and -not (Test-Path -LiteralPath $b.pending)) "reused pid: once the owner closes TAKX, -Restore undoes the run ($($r.rc))"

Write-Host '-- Ctrl-C'
$sendCtrlC = Join-Path $root 'send-ctrl-c.exe'
& $csc /nologo /target:exe "/out:$sendCtrlC" (Join-Path $here 'send-ctrl-c.cs') | Write-Host
$t = New-FakeTakx 'ctrl-c'
$plugins0 = Tree (Join-Path $t.home 'plugins')
$b = Start-Background $t @('-StopSeconds', '2')
& $sendCtrlC $b.proc.Id
Check ($LASTEXITCODE -eq 0) "ctrl-c: sent to the run's console ($LASTEXITCODE)"
Check ($b.proc.WaitForExit(90000)) 'ctrl-c: the run ends within 90 s'
Check ($b.proc.ExitCode -eq 130) "ctrl-c: exit 130, not 0 ($($b.proc.ExitCode))"
$sum = $null
if (Test-Path -LiteralPath (Join-Path $b.out 'summary.json')) { $sum = Get-Content -LiteralPath (Join-Path $b.out 'summary.json') -Raw | ConvertFrom-Json }
Check ($null -ne $sum -and $sum.verdict -eq 'INTERRUPTED' -and $sum.exit -eq 130) 'ctrl-c: summary.json says INTERRUPTED, exit 130'
Check ((Get-Content -LiteralPath (Join-Path $b.out 'session.log') -Raw) -match 'windows-smoke: INTERRUPTED \(exit 130\)') 'ctrl-c: the verdict line is printed'
Check ((Tree (Join-Path $t.home 'plugins')) -eq $plugins0) 'ctrl-c: plugins\ is byte-identical to before'
Check (@(Fake-Procs $t.home).Count -eq 0) "ctrl-c: the run's TAKX is stopped"
Check (-not (Test-Path -LiteralPath $b.pending)) 'ctrl-c: no restore marker is left'

Write-Host '-- the lock'
$t = New-FakeTakx 'lock'
New-Item -ItemType Directory -Path $t.state -Force | Out-Null
$held = [IO.File]::Open((Join-Path $t.state 'lock'), 'OpenOrCreate', 'ReadWrite', 'None')
try {
    $r = Run-Smoke $t 'pass' @('-LockSeconds', '2')
    Check ($r.rc -eq 4) "lock: exit 4 while another run holds it ($($r.rc))"
    Check (-not (Test-Path -LiteralPath (Join-Path $t.base 'out'))) 'lock: nothing was written'
} finally { $held.Dispose() }

Write-Host '-- dry run'
$t = New-FakeTakx 'dryrun'
$plugins0 = Tree (Join-Path $t.home 'plugins')
$r = Run-Smoke $t 'pass' @('-DryRun')
Check ($r.rc -eq 0 -and $r.text -match 'dry run: would back up') "dry run: exit 0 and says what it would do ($($r.rc))"
Check ($r.text -match [regex]::Escape("your ProjectData: $($t.owner) (from TAKX.vmoptions)")) 'dry run: the owner ProjectData comes from the .vmoptions files (last -Dprojectdata.dir, through -include-options)'
Check ((Tree (Join-Path $t.home 'plugins')) -eq $plugins0 -and @(Fake-Procs $t.home).Count -eq 0) 'dry run: nothing changed, nothing started'

Write-Host '-- bad input'
$t = New-FakeTakx 'badinput'
$plugins0 = Tree (Join-Path $t.home 'plugins')
$bad = NewTemp 'badjars'
$noWin = @{}; foreach ($k in $hostEntries.Keys) { if ($k -notmatch 'win-overlay') { $noWin[$k] = $hostEntries[$k] } }
New-Zip (Join-Path $bad 'plugin.takx-reactive-javafx-1.0.0.jar') $noWin
Copy-Item (Join-Path $fakeJars 'plugin.takx-reactive-example-0.1.0.jar') $bad
$r = Run-Smoke $t 'pass' @('-JarDir', $bad)
Check ($r.rc -eq 64 -and $r.text -match 'not a JavaFX host that runs on Windows') "bad input: a host without the Windows overlays is refused ($($r.rc))"
Remove-Item -LiteralPath (Join-Path $t.base 'out') -Recurse -Force
# Only a JavaFX host and a 0.3 example: no host (a 0.2 kit's runtime jar alone), a 0.2 example, a host too old for it.
$kit = NewTemp 'kit02'
Copy-Item (Join-Path $fakeJars 'plugin.takx-reactive-runtime-0.2.0.jar'), (Join-Path $fakeJars 'plugin.takx-reactive-example-0.1.0.jar') $kit
$r = Run-Smoke $t 'pass' @('-JarDir', $kit)
Check ($r.rc -eq 64 -and $r.text -match 'expected one JavaFX host jar') "bad input: a 0.2 kit (a runtime jar, no host) is refused ($($r.rc))"
Remove-Item -LiteralPath (Join-Path $t.base 'out') -Recurse -Force
$old = NewTemp 'example02'
Copy-Item (Join-Path $fakeJars 'plugin.takx-reactive-javafx-1.0.0.jar') $old
New-Zip (Join-Path $old 'plugin.takx-reactive-example-0.2.0.jar') @{ 'META-INF/MANIFEST.MF' = "Manifest-Version: 1.0`r`n"; 'web/index.html' = '<html/>' }
$r = Run-Smoke $t 'pass' @('-JarDir', $old)
Check ($r.rc -eq 64 -and $r.text -match 'does not bundle its runtime') "bad input: a 0.2 example (no runtime of its own) is refused ($($r.rc))"
Remove-Item -LiteralPath (Join-Path $t.base 'out') -Recurse -Force
$newer = NewTemp 'api3'
Copy-Item (Join-Path $fakeJars 'plugin.takx-reactive-javafx-1.0.0.jar') $newer
New-Zip (Join-Path $newer 'plugin.takx-reactive-example-0.1.0.jar') @{ 'META-INF/MANIFEST.MF' = $exManifest.Replace('JavaFX-Api: 2', 'JavaFX-Api: 3'); 'web/index.html' = '<html/>' }
$r = Run-Smoke $t 'pass' @('-JarDir', $newer)
Check ($r.rc -eq 64 -and $r.text -match 'needs JavaFX host API 3, the host given has 2') "bad input: an example needing a newer host API is refused ($($r.rc))"
Remove-Item -LiteralPath (Join-Path $t.base 'out') -Recurse -Force
Write-Sums $bad
[IO.File]::AppendAllText((Join-Path $bad 'plugin.takx-reactive-example-0.1.0.jar'), 'corrupt')
$r = Run-Smoke $t 'pass' @('-JarDir', $bad)
Check ($r.rc -eq 64 -and $r.text -match 'does not match SHA256SUMS') "bad input: a jar that doesn't match SHA256SUMS is refused ($($r.rc))"
$r = Run-Smoke $t 'pass' @()
Check ($r.rc -eq 64 -and $r.text -match 'is not empty') "bad input: a non-empty -OutDir is refused ($($r.rc))"
Check ((Tree (Join-Path $t.home 'plugins')) -eq $plugins0) 'bad input: plugins\ untouched'

Write-Host '-- a zip from a workflow run'
$t = New-FakeTakx 'zip'
$zip = Join-Path $t.base 'example-v0.1.0.zip'
[IO.Compression.ZipFile]::CreateFromDirectory($fakeJars, $zip)
$r = Run-Smoke $t 'pass' @('-JarDir', $zip)
Check ($r.rc -eq 0) "zip: -JarDir takes the artifact's zip as downloaded ($($r.rc))"

if ($failures.Count) { Write-Host "`n$($failures.Count) FAILED:"; $failures | ForEach-Object { Write-Host "  $_" }; exit 1 }
Write-Host "`nwindows-smoke tests: all passed"
exit 0
