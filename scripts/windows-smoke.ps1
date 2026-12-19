<#
.SYNOPSIS
  The Windows smoke test (#107, #113): runs the takx-reactive example's Test page headlessly in the owner's TAKX on
  Windows and prints PASS/FAIL with the failing checks.

.DESCRIPTION
  One run = check that TAKX is closed, back up <TAKX>\plugins, install the JavaFX host and example jars (takx-reactive
  0.3: the example carries its own runtime, #298, #310; any takx-reactive runtime, host or example already there is set
  aside for the run), start TAKX on a
  fresh, throw-away ProjectData (never yours) with the example set to auto-start and its headless Test page flag
  (TAKX_REACTIVE_RESULTS_DIR, TAKX_REACTIVE_CHECKS=test-page), wait for the results JSON (with a cap), stop TAKX, put
  plugins\ back exactly, and give a verdict.

  The results folder, summary.json and the exit codes are those of scripts/takx-session.sh (scripts/README.md), so
  the same verdict rules read them. Instructions: docs/windows-smoke-test.md.

  Your ProjectData: TAKX runs on <out>\takx-data, as a Linux session does
  (#4). Your ProgramProperties.xml and LocalProgramProperties.xml
  are backed up and put back if anything changed them, and a list of every file in your ProjectData (size and time)
  is compared before and after: any change fails the run. If TAKX reports any ProjectData other than the throw-away
  one, or your ProjectData changes before TAKX has shown it uses the throw-away one, TAKX is killed at once (no save).

  plugins\ is restored in a finally block (Ctrl-C included). If this window is closed or the script is killed, the
  next run (or -Restore) restores it first from the backup named in the state folder.

  Every wait has a limit: the lock (-LockSeconds), TAKX's start (-StartSeconds), the results (-CapSeconds), the stop
  (-StopSeconds) and the restore (30 s of retries for files Windows still holds open).

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\windows-smoke.ps1 -JarDir C:\Users\me\Downloads\example-v0.1.0.zip

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\windows-smoke.ps1 -JarDir .\jars -TakxHome 'D:\Apps\TAKX' -DryRun
#>
[CmdletBinding()]
param(
    # The TAKX install folder. Default: $env:TAKX_HOME, then TAKX's uninstall entry in the registry, then a running
    # TAKX, then the usual folders.
    [string]$TakxHome,
    # A folder or a .zip (a workflow artifact) holding the JavaFX host, plugin.takx-reactive-javafx-<hv>.jar, and
    # plugin.takx-reactive-example-<v>.jar, and optionally SHA256SUMS (checked when present). A 0.1/0.2 runtime jar
    # (plugin.takx-reactive-runtime-*.jar) there is ignored: 0.3 plugins carry their own runtime.
    [string]$JarDir,
    # The jars one by one, instead of -JarDir.
    [string]$HostJar,
    [string]$ExampleJar,
    # Output folder: new or empty. Default: $env:SystemDrive\takx-reactive-smoke\<UTC time>. No spaces (it is passed to
    # TAKX's launcher as -J-Dprojectdata.dir=<out>\takx-data).
    [string]$OutDir,
    # Your TAKX's -Dprojectdata.dir (the folder that holds ProjectData). Default: from the install's .vmoptions files,
    # then its "Where is my ProjectData dir.txt".
    [string]$OwnerProjectDataDir,
    # TAKX's log file. Default: <TAKX>\takx.log.
    [string]$TakxLog,
    # The example's check set: test-page (the default) or all.
    [string]$Checks = 'test-page',
    # Seconds from TAKX's start to the results; the example's own watchdog reports a stuck check 45 s before it.
    [int]$CapSeconds = 900,
    # Seconds for TAKX to show it is running on the throw-away ProjectData.
    [int]$StartSeconds = 180,
    # Seconds for TAKX to close after its window is asked to close, before it is killed.
    [int]$StopSeconds = 20,
    # Seconds to wait for another run of this script to finish.
    [int]$LockSeconds = 10,
    # Where the lock and the restore marker live. Default: $env:LOCALAPPDATA\takx-reactive\windows-smoke.
    [string]$StateDir,
    # Only undo an interrupted earlier run (restore plugins\), then stop.
    [switch]$Restore,
    # Print what would be done (paths found, jars, checks). Changes nothing in TAKX; writes only <out>\session.log.
    [switch]$DryRun,
    # Keep the throw-away ProjectData in <out>\takx-data.
    [switch]$KeepData
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'

$EXIT_PASS = 0; $EXIT_FAIL = 1; $EXIT_NO_RESULTS = 2; $EXIT_START = 3; $EXIT_LOCK = 4; $EXIT_ENV = 5; $EXIT_USAGE = 64
$EXIT_INTERRUPTED = 130
$RESULTS_ID = 'takx-reactive-example'
$EXAMPLE_APP = 'dev.atakreactive.takx.example/takx-reactive Example'
$SESSION_ENV = @('TAKX_REACTIVE_RESULTS_DIR', 'TAKX_REACTIVE_CHECKS', 'TAKX_SESSION_DIR', 'TAKX_REACTIVE_RUN',
    'TAKX_REACTIVE_RUNS', 'TAKX_REACTIVE_ATTEMPT', 'TAKX_SESSION_DEADLINE')
$Utf8 = New-Object System.Text.UTF8Encoding $false

# ------------------------------------------------------------------------------------------------------- helpers

$script:LogFile = $null
function Log([string]$msg) {
    $line = '{0} {1}' -f ([DateTime]::UtcNow.ToString('HH:mm:ss')), $msg
    Write-Host $line
    if ($script:LogFile) { try { [IO.File]::AppendAllText($script:LogFile, $line + "`r`n", $Utf8) } catch { } }
}
function Warn([string]$msg) { Log "WARNING: $msg" }
function Write-Utf8([string]$path, [string]$text) { [IO.File]::WriteAllText($path, $text, $Utf8) }
function Now { [DateTimeOffset]::UtcNow.ToUnixTimeSeconds() }

# An expected stop: the exit code goes in $script:StopCode and the message is thrown with a marker.
$STOP_MARK = 'windows-smoke-stop: '
function Stop-Smoke([int]$code, [string]$msg) { $script:StopCode = $code; throw ($STOP_MARK + $msg) }

function Full([string]$p) { [IO.Path]::GetFullPath($p).TrimEnd('\', '/') }
function Same-Path([string]$a, [string]$b) {
    if (-not $a -or -not $b) { return $false }
    return [string]::Equals((Full $a), (Full $b), [StringComparison]::OrdinalIgnoreCase)
}
function Is-Under([string]$child, [string]$parent) {
    if (-not $child -or -not $parent) { return $false }
    $c = (Full $child) + '\'; $p = (Full $parent) + '\'
    return $c.StartsWith($p, [StringComparison]::OrdinalIgnoreCase)
}

# ------------------------------------------------------------------------------------------- results and verdict
# The same rules as evaluate_results/evaluate_file in scripts/takx-session.sh (scripts/README.md, "Verdict"): a results
# file must hold exactly one JSON object with a non-empty "checks" array; "pass", "fail" and "skip" count as such and
# any other status as a fail; an expected file that is missing counts as missing, and its <id>.json.partial, if any, is
# counted too.

function Read-ResultsFile([string]$path) {
    # Returns @{ ok; checks } with ok = $false for anything but one JSON object with a non-empty checks array.
    try { $text = [IO.File]::ReadAllText($path, $Utf8) } catch { return @{ ok = $false; why = "unreadable: $($_.Exception.Message)" } }
    # ConvertFrom-Json unwraps a one-element top-level array, so the object is checked for on the text first.
    if (-not $text.TrimStart([char]0xFEFF, ' ', "`t", "`r", "`n").StartsWith('{')) { return @{ ok = $false; why = 'not a JSON object' } }
    try { $obj = ConvertFrom-Json -InputObject $text } catch { return @{ ok = $false; why = 'not one JSON document' } }
    if ($null -eq $obj -or $obj.GetType().FullName -ne 'System.Management.Automation.PSCustomObject') {
        return @{ ok = $false; why = 'not a JSON object' }
    }
    $prop = $obj.PSObject.Properties['checks']
    if ($null -eq $prop -or $null -eq $prop.Value -or -not ($prop.Value -is [array])) { return @{ ok = $false; why = 'no checks array' } }
    $list = @($prop.Value)
    if ($list.Count -eq 0) { return @{ ok = $false; why = 'no checks' } }
    return @{ ok = $true; checks = $list }
}

function Get-Verdict([string]$resultsDir, [string[]]$expect) {
    $v = [ordered]@{ pass = 0; fail = 0; skip = 0; missing = 0; invalid = 0; partial = 0; files = 0; lines = @(); failing = @() }
    $count = {
        param($path, $label)
        $r = Read-ResultsFile $path
        if (-not $r.ok) { $v.invalid++; $v.lines += "results invalid ($($r.why)): $path"; return }
        foreach ($c in $r.checks) {
            $status = ''; $id = ''; $detail = ''
            if ($null -ne $c -and $c.GetType().FullName -eq 'System.Management.Automation.PSCustomObject') {
                if ($c.PSObject.Properties['status']) { $status = [string]$c.status }
                if ($c.PSObject.Properties['id']) { $id = [string]$c.id }
                if ($c.PSObject.Properties['detail'] -and $null -ne $c.detail) { $detail = ' - ' + [string]$c.detail }
            }
            if ($status -ceq 'pass') { $v.pass++ } elseif ($status -ceq 'skip') { $v.skip++ } else {
                $v.fail++; $v.failing += "${label}: $id$detail"
            }
            $v.lines += "  ${label}: $($status.ToUpperInvariant()) $id$detail"
        }
    }
    foreach ($e in $expect) {
        if (Test-Path -LiteralPath (Join-Path $resultsDir "$e.json") -PathType Leaf) { continue }
        $v.missing++; $v.lines += "results missing: $e.json"
        $partial = Join-Path $resultsDir "$e.json.partial"
        if (Test-Path -LiteralPath $partial -PathType Leaf) {
            $v.lines += "partial results for $e (the checks it reported before it stopped):"
            & $count $partial "$e(partial)"
            $v.partial++
        }
    }
    if (Test-Path -LiteralPath $resultsDir) {
        foreach ($f in @(Get-ChildItem -LiteralPath $resultsDir -Filter '*.json' -File | Where-Object { $_.Extension -eq '.json' } | Sort-Object Name)) {
            $v.files++
            & $count $f.FullName $f.BaseName
        }
    }
    return $v
}

# The exit code, in takx-session.sh's order: a violation or a failing check (1), a start failure (3), then missing,
# invalid or no passing check, or the cap (2).
function Get-ExitCode($v, [int]$expectCount, [bool]$capHit, [int]$abortRc, [int]$violations) {
    if ($violations -gt 0) { return $EXIT_FAIL }
    if ($v.fail -gt 0) { return $EXIT_FAIL }
    if ($abortRc -ne 0) { return $abortRc }
    if ($capHit -or $v.missing -gt 0 -or $v.invalid -gt 0 -or (($expectCount -gt 0 -or $v.files -gt 0) -and $v.pass -eq 0)) {
        return $EXIT_NO_RESULTS
    }
    return $EXIT_PASS
}

function Verdict-Name([int]$rc) {
    switch ($rc) {
        0 { 'PASS' } 1 { 'FAIL' } 2 { 'NO-RESULTS' } 3 { 'TAKX-START-FAILED' } 4 { 'LOCKED' } 5 { 'ENVIRONMENT-ERROR' }
        64 { 'USAGE' } 130 { 'INTERRUPTED' } default { 'ERROR' }
    }
}

# --------------------------------------------------------------------------------------------- finding things

function Test-TakxHome([string]$dir) {
    if (-not $dir -or -not (Test-Path -LiteralPath $dir -PathType Container)) { return $false }
    return (Test-Path -LiteralPath (Join-Path $dir 'plugins') -PathType Container) -and
        (@(Get-ChildItem -LiteralPath (Join-Path $dir 'load') -Filter 'platform-*.jar' -ErrorAction SilentlyContinue).Count -gt 0)
}

function Find-TakxHome {
    if ($TakxHome) { return @{ home = $TakxHome; source = '-TakxHome' } }
    if ($env:TAKX_HOME) { return @{ home = $env:TAKX_HOME; source = '$env:TAKX_HOME' } }
    # install4j writes an uninstall entry with the install folder.
    $keys = @('HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*',
        'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*',
        'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*')
    foreach ($k in $keys) {
        foreach ($e in @(Get-ItemProperty -Path $k -ErrorAction SilentlyContinue)) {
            $name = $null; $loc = $null
            if ($e.PSObject.Properties['DisplayName']) { $name = [string]$e.DisplayName }
            if ($e.PSObject.Properties['InstallLocation']) { $loc = [string]$e.InstallLocation }
            if ($name -match '^TAKX\b' -and (Test-TakxHome $loc)) { return @{ home = $loc; source = "registry ($name)" } }
        }
    }
    foreach ($p in @(Get-CimInstance Win32_Process -Filter "Name like 'TAKX%.exe'" -OperationTimeoutSec 15 -ErrorAction SilentlyContinue)) {
        if ($p.ExecutablePath) {
            $d = Split-Path -Parent $p.ExecutablePath
            if (Test-TakxHome $d) { return @{ home = $d; source = "running TAKX (pid $($p.ProcessId))" } }
        }
    }
    foreach ($d in @("$env:ProgramFiles\TAKX", "${env:ProgramFiles(x86)}\TAKX", "$env:LOCALAPPDATA\Programs\TAKX", "$env:SystemDrive\TAKX")) {
        if (Test-TakxHome $d) { return @{ home = $d; source = 'a usual install folder' } }
    }
    return $null
}

# -Dprojectdata.dir from the launcher's .vmoptions and the files they -include-options, last one wins (as Java reads
# them), then the install's own "Where is my ProjectData dir.txt".
function Read-VmOptions([string]$file, [hashtable]$seen) {
    $out = @()
    if (-not (Test-Path -LiteralPath $file -PathType Leaf) -or $seen.ContainsKey((Full $file))) { return $out }
    $seen[(Full $file)] = $true
    foreach ($raw in [IO.File]::ReadAllLines($file)) {
        $line = $raw.Trim()
        if ($line -match '^-include-options\s+(.+)$') {
            $inc = $Matches[1].Trim()
            if (-not [IO.Path]::IsPathRooted($inc)) { $inc = Join-Path (Split-Path -Parent $file) $inc }
            $out += Read-VmOptions $inc $seen
        } elseif ($line -and -not $line.StartsWith('#')) { $out += $line }
    }
    return $out
}
function Find-OwnerProjectDataDir([string]$takxDir, [string]$launcherPath) {
    if ($OwnerProjectDataDir) { return @{ dir = $OwnerProjectDataDir; source = '-OwnerProjectDataDir' } }
    $base = [IO.Path]::GetFileNameWithoutExtension($launcherPath)
    $opts = Read-VmOptions (Join-Path $takxDir "$base.vmoptions") @{}
    $found = $null
    foreach ($o in $opts) { if ($o -match '^-Dprojectdata\.dir=(.+)$') { $found = $Matches[1].Trim() } }
    if ($found) { return @{ dir = $found; source = "$base.vmoptions" } }
    $hint = Join-Path $takxDir 'Where is my ProjectData dir.txt'
    if (Test-Path -LiteralPath $hint -PathType Leaf) {
        $d = ([IO.File]::ReadAllText($hint)).Trim()
        if ($d) { return @{ dir = $d; source = 'Where is my ProjectData dir.txt' } }
    }
    return $null
}

function Resolve-Jars {
    $dir = $null
    if ($JarDir) {
        if (-not (Test-Path -LiteralPath $JarDir)) { Stop-Smoke $EXIT_USAGE "-JarDir $JarDir does not exist" }
        if ((Get-Item -LiteralPath $JarDir).PSIsContainer) { $dir = $JarDir } else {
            $dir = Join-Path $script:Out 'jars'
            Log "unpacking $JarDir into $dir"
            Expand-Archive -LiteralPath $JarDir -DestinationPath $dir -Force
        }
    }
    $hj = $HostJar; $ex = $ExampleJar
    if ($dir) {
        $all = @(Get-ChildItem -LiteralPath $dir -Recurse -File -Filter 'plugin.takx-reactive-*.jar')
        $hosts = @($all | Where-Object { $_.Name -match '^plugin\.takx-reactive-javafx-[0-9][^-]*\.jar$' })
        $exs = @($all | Where-Object { $_.Name -match '^plugin\.takx-reactive-example-[0-9][^-]*\.jar$' })
        foreach ($r in @($all | Where-Object { $_.Name -match '^plugin\.takx-reactive-runtime-' })) {
            Warn "ignoring $($r.Name): takx-reactive 0.3 plugins carry their own runtime and run on the JavaFX host (#298)"
        }
        if (-not $hj) {
            if ($hosts.Count -ne 1) { Stop-Smoke $EXIT_USAGE "expected one JavaFX host jar (plugin.takx-reactive-javafx-<hv>.jar) in $dir, found $($hosts.Count)" }
            $hj = $hosts[0].FullName
        }
        if (-not $ex) {
            if ($exs.Count -ne 1) { Stop-Smoke $EXIT_USAGE "expected one example jar (plugin.takx-reactive-example-<v>.jar) in $dir, found $($exs.Count)" }
            $ex = $exs[0].FullName
        }
        $sums = @(Get-ChildItem -LiteralPath $dir -Recurse -File -Filter 'SHA256SUMS')
        if ($sums.Count -ge 1) { Test-Sums $sums[0].FullName @($hj, $ex) } else { Warn "no SHA256SUMS next to the jars; not checked" }
    }
    if (-not $hj -or -not $ex) { Stop-Smoke $EXIT_USAGE 'give -JarDir, or both -HostJar and -ExampleJar' }
    foreach ($j in @($hj, $ex)) { if (-not (Test-Path -LiteralPath $j -PathType Leaf)) { Stop-Smoke $EXIT_USAGE "no such jar: $j" } }
    $api = Test-HostJar $hj
    Test-ExampleJar $ex $api
    return @{ host = (Full $hj); example = (Full $ex) }
}

function Test-Sums([string]$sumsFile, [string[]]$jars) {
    $want = @{}
    foreach ($l in [IO.File]::ReadAllLines($sumsFile)) {
        if ($l -match '^([0-9a-fA-F]{64})\s+\*?(.+)$') { $want[$Matches[2].Trim()] = $Matches[1].ToLowerInvariant() }
    }
    foreach ($j in $jars) {
        $n = Split-Path -Leaf $j
        if (-not $want.ContainsKey($n)) { Warn "SHA256SUMS does not list $n"; continue }
        $got = (Get-FileHash -LiteralPath $j -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($got -ne $want[$n]) { Stop-Smoke $EXIT_USAGE "$n does not match SHA256SUMS (corrupt or wrong download)" }
        Log "sha256 ok: $n"
    }
}

function Read-Jar([string]$jar) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $z = [IO.Compression.ZipFile]::OpenRead($jar)
    try {
        $names = @($z.Entries | ForEach-Object { $_.FullName })
        $mf = $z.GetEntry('META-INF/MANIFEST.MF')
        $manifest = ''
        if ($mf) { $r = New-Object IO.StreamReader($mf.Open()); try { $manifest = $r.ReadToEnd() } finally { $r.Dispose() } }
    } finally { $z.Dispose() }
    return @{ names = $names; manifest = $manifest }
}
function Manifest-Value([string]$manifest, [string]$key) {
    if ($manifest -match "(?m)^$([regex]::Escape($key)): *([^\r\n]*)") { return $Matches[1].Trim() }
    return ''
}

# The JavaFX host (#301): the one OpenJFX in TAKX, for Linux and Windows in one jar (#102). Without the Windows overlays
# it can't run JavaFX on Windows. Returns its API level.
function Test-HostJar([string]$jar) {
    $j = Read-Jar $jar
    $n = Split-Path -Leaf $jar
    $level = Manifest-Value $j.manifest 'TAKX-Reactive-JavaFX-Api-Level'
    if (-not (Manifest-Value $j.manifest 'TAKX-Reactive-JavaFX-Host-Version') -or $level -notmatch '^[1-9][0-9]*$') {
        Stop-Smoke $EXIT_USAGE "$n is not the takx-reactive JavaFX host (no TAKX-Reactive-JavaFX-Host-Version and API level in its manifest)"
    }
    foreach ($m in @('graphics', 'media', 'web')) {
        if (-not ($j.names | Where-Object { $_ -match "^lib/javafx-$m-[0-9.]+-win-overlay\.jar$" })) {
            Stop-Smoke $EXIT_USAGE "$n has no lib/javafx-$m-*-win-overlay.jar: not a JavaFX host that runs on Windows (#102)"
        }
    }
    Log "JavaFX host $(Manifest-Value $j.manifest 'TAKX-Reactive-JavaFX-Host-Version'), API level $level"
    return [int]$level
}

# The example as takx-reactive 0.3 builds it (#309): its own runtime bundled, a release build (the panel test hook is
# never in a release-built plugin), needing no newer JavaFX host API than the host given. A 0.1/0.2 example needs the
# old shared runtime and can't run on the host.
function Test-ExampleJar([string]$jar, [int]$hostLevel) {
    $j = Read-Jar $jar
    $n = Split-Path -Leaf $jar
    if ((Manifest-Value $j.manifest 'TAKX-Reactive-Model') -ne 'bundled') {
        Stop-Smoke $EXIT_USAGE "$n does not bundle its runtime (no TAKX-Reactive-Model: bundled): a takx-reactive 0.1/0.2 example, which needs the old shared runtime; use one built on 0.3"
    }
    $build = Manifest-Value $j.manifest 'TAKX-Reactive-Runtime-Build'
    if ($build -ne 'release') { Warn "$n bundles a $(if ($build) { $build } else { 'unstamped' }) runtime, not a release build" }
    $need = Manifest-Value $j.manifest 'TAKX-Reactive-JavaFX-Api'
    if ($need -match '^[0-9]+$' -and [int]$need -gt $hostLevel) {
        Stop-Smoke $EXIT_USAGE "$n needs JavaFX host API $need, the host given has ${hostLevel}: use the host built with it"
    }
}

# -------------------------------------------------------------------------------------------------- processes

# TAKX processes of this install: the launcher itself (install4j's Windows launcher runs the JVM in its own process),
# any other TAKX*.exe in the install folder, or a java(w).exe from its jre running TAKX's main class.
function Get-TakxProcesses([string]$takxDir, [string]$launcherPath) {
    $jre = Join-Path $takxDir 'jre'
    $procs = @(Get-CimInstance Win32_Process -OperationTimeoutSec 15)
    return @($procs | Where-Object {
            $exe = $_.ExecutablePath
            $exe -and ((Same-Path $exe $launcherPath) -or
                ((Same-Path (Split-Path -Parent $exe) $takxDir) -and ((Split-Path -Leaf $exe) -like 'TAKX*.exe')) -or
                ((Is-Under $exe $jre) -and $_.CommandLine -and $_.CommandLine -match 'Main_TAKX'))
        })
}

# A process is this run's only if it matches a recorded identity exactly: the same pid, a creation time within 1 s
# and the same command line (review round 1 on PR #132: Windows reuses pids quickly, so a pid alone could name the
# owner's own TAKX). The launcher is recorded when it starts; a process it starts is recorded while its parent still
# matches (so its parent's pid can't have been reused). Nothing else is ever stopped.
function New-Identity($proc) {
    return @{ pid = [int]$proc.ProcessId; created = $proc.CreationDate.ToUniversalTime().Ticks; cmd = [string]$proc.CommandLine }
}
function Test-Identity($proc, $known) {
    if (-not $proc.CreationDate -or -not $proc.CommandLine) { return $false }
    $created = $proc.CreationDate.ToUniversalTime().Ticks
    foreach ($k in @($known)) {
        if ([int]$k.pid -eq [int]$proc.ProcessId -and [Math]::Abs([long]$k.created - $created) -le 10000000 -and
            [string]$k.cmd -ceq [string]$proc.CommandLine) { return $true }
    }
    return $false
}

# This run's live processes, given $run = @{ dir; known = identities }; records the children of matching ones.
function Get-OwnProcesses($run) {
    $all = @(Get-CimInstance Win32_Process -OperationTimeoutSec 15 | Where-Object { $_.ExecutablePath -and (Is-Under $_.ExecutablePath $run.dir) })
    $mine = @{}
    foreach ($p in $all) { if (Test-Identity $p $run.known) { $mine[[int]$p.ProcessId] = $p } }
    $grew = $true
    while ($grew) {
        $grew = $false
        foreach ($p in $all) {
            $parent = $mine[[int]$p.ParentProcessId]
            if ($parent -and -not $mine.ContainsKey([int]$p.ProcessId) -and $p.CreationDate -and $p.CommandLine -and
                $p.CreationDate -ge $parent.CreationDate) {
                $mine[[int]$p.ProcessId] = $p; $grew = $true
                $run.known = @($run.known) + @(New-Identity $p)
                if ($script:Pending -and $script:Run -eq $run) { $script:Pending.known = $run.known; Write-Pending $script:Pending }
            }
        }
    }
    return @($mine.Values)
}

# Stops this run's TAKX: asks its window to close (unless $force), then kills what still matches. True when none is
# left.
function Stop-Own($run, [string]$why, [bool]$force) {
    $own = @(Get-OwnProcesses $run)
    if ($own.Count -eq 0) { return $true }
    Log "stopping TAKX ($why): pids $(($own | ForEach-Object { $_.ProcessId }) -join ', ')"
    if (-not $force) {
        foreach ($p in $own) { try { [void](Get-Process -Id $p.ProcessId -ErrorAction Stop).CloseMainWindow() } catch { } }
        $t0 = Now
        while ((Now) - $t0 -lt $StopSeconds) {
            if (@(Get-OwnProcesses $run).Count -eq 0) { Log 'TAKX closed'; return $true }
            Start-Sleep -Milliseconds 500
        }
        Log "TAKX did not close within ${StopSeconds}s; killing it (its ProjectData is the throw-away one)"
    }
    # Matched again right before the kill: only a process with this run's pid, creation time and command line.
    foreach ($p in @(Get-OwnProcesses $run)) { try { Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop } catch { } }
    $t0 = Now
    while ((Now) - $t0 -lt 30) {
        if (@(Get-OwnProcesses $run).Count -eq 0) { Log 'TAKX killed'; return $true }
        Start-Sleep -Milliseconds 500
    }
    Warn 'TAKX is still running 30 s after it was killed'
    return $false
}

# ------------------------------------------------------------------------------------- snapshots and restore

function Get-Manifest([string]$dir) {
    # relative path -> "length|sha256" for every file (plugins\: small, hashed).
    $m = @{}
    if (-not (Test-Path -LiteralPath $dir)) { return $m }
    $root = (Full $dir) + '\'
    foreach ($f in @(Get-ChildItem -LiteralPath $dir -Recurse -Force -File)) {
        $rel = $f.FullName.Substring($root.Length)
        $m[$rel] = '{0}|{1}' -f $f.Length, (Get-FileHash -LiteralPath $f.FullName -Algorithm SHA256).Hash
    }
    return $m
}
function Get-Stamps([string]$dir) {
    # relative path -> "length|last write ticks" for every file and folder: cheap enough to poll a large ProjectData.
    $m = @{}
    if (-not $dir -or -not (Test-Path -LiteralPath $dir)) { return $m }
    $root = (Full $dir) + '\'
    foreach ($f in @(Get-ChildItem -LiteralPath $dir -Recurse -Force -ErrorAction SilentlyContinue)) {
        $rel = $f.FullName.Substring($root.Length)
        if ($f.PSIsContainer) { $m[$rel + '\'] = 'dir' } else { $m[$rel] = '{0}|{1}' -f $f.Length, $f.LastWriteTimeUtc.Ticks }
    }
    return $m
}
function Compare-Maps([hashtable]$before, [hashtable]$after) {
    $d = @()
    foreach ($k in $before.Keys) {
        if (-not $after.ContainsKey($k)) { $d += "removed: $k" } elseif ($after[$k] -ne $before[$k]) { $d += "changed: $k" }
    }
    foreach ($k in $after.Keys) { if (-not $before.ContainsKey($k)) { $d += "added: $k" } }
    return @($d | Sort-Object)
}
function Save-Map([hashtable]$m, [string]$path) {
    Write-Utf8 $path ((@($m.Keys | Sort-Object | ForEach-Object { "$_`t$($m[$_])" }) -join "`r`n") + "`r`n")
}
function Load-Map([string]$path) {
    $m = @{}
    foreach ($l in [IO.File]::ReadAllLines($path)) { if ($l) { $i = $l.IndexOf("`t"); $m[$l.Substring(0, $i)] = $l.Substring($i + 1) } }
    return $m
}

# Undoes exactly what the run changed in plugins\ (review round 1 on PR #132): the jars it installed are removed only
# while they still hold the run's bytes, and the jars it set aside are copied back only where nothing is in their
# place. Anything else (a jar added since, an installed jar replaced since) is left and reported. Retries for 30 s
# while Windows still holds a jar open. $installed and $setAside map a file name to "length|sha256".
function File-Sig([string]$path) {
    $f = Get-Item -LiteralPath $path -Force
    return '{0}|{1}' -f $f.Length, (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
}
function Undo-RunChanges([string]$plugins, [string]$backup, $installed, $setAside) {
    $t0 = Now
    while ($true) {
        $problems = @(); $left = @()
        foreach ($n in @($installed.Keys)) {
            $f = Join-Path $plugins $n
            if (-not (Test-Path -LiteralPath $f -PathType Leaf)) { continue }
            if ((File-Sig $f) -ne $installed[$n]) { $left += "$n is not the jar this run installed (changed since); left in place"; continue }
            try { Remove-Item -LiteralPath $f -Force; Log "removed from plugins: $n (installed by this run)" } catch { $problems += "can't remove ${n}: $($_.Exception.Message)" }
        }
        foreach ($n in @($setAside.Keys)) {
            $f = Join-Path $plugins $n
            if (Test-Path -LiteralPath $f -PathType Leaf) {
                if ((File-Sig $f) -ne $setAside[$n]) { $left += "$n was set aside by this run, but another file with its name is there now; left in place (the original is in $backup)" }
                continue
            }
            try {
                Copy-Item -LiteralPath (Join-Path $backup $n) -Destination $f
                if ((File-Sig $f) -ne $setAside[$n]) { $problems += "$n put back, but it doesn't match the backup" } else { Log "put back in plugins: $n (set aside by this run)" }
            } catch { $problems += "can't put back ${n}: $($_.Exception.Message)" }
        }
        if ($problems.Count -eq 0) { return @{ ok = $true; left = $left } }
        if ((Now) - $t0 -ge 30) { foreach ($p in $problems) { Warn $p }; return @{ ok = $false; left = $left } }
        Start-Sleep -Seconds 1
    }
}
function To-Map($o) {
    # A JSON object read back from pending.json (or a hashtable) as a hashtable.
    $m = @{}
    if ($null -eq $o) { return $m }
    if ($o -is [hashtable]) { return $o }
    foreach ($pr in $o.PSObject.Properties) { $m[$pr.Name] = [string]$pr.Value }
    return $m
}

# The marker an interrupted run leaves: what to restore, from where.
function Pending-File { Join-Path $script:State 'pending.json' }
function Write-Pending([hashtable]$p) { Write-Utf8 (Pending-File) ($p | ConvertTo-Json -Depth 5) }

# Undoes an interrupted run. Refuses, killing nothing, while any TAKX of the install runs that isn't that run's own
# (matched by pid, creation time and command line); kills only that run's own TAKX; undoes only that run's changes;
# never overwrites your preference files (they may hold settings made since): a difference is reported.
function Undo-Pending {
    $pf = Pending-File
    if (-not (Test-Path -LiteralPath $pf)) { return $true }
    $p = Get-Content -LiteralPath $pf -Raw | ConvertFrom-Json
    Warn "an earlier run did not finish ($($p.out)); undoing its changes to $($p.plugins) first"
    $known = @(@($p.known) | Where-Object { $_ } | ForEach-Object { @{ pid = [int]$_.pid; created = [long]$_.created; cmd = [string]$_.cmd } })
    $run = @{ dir = $p.home; known = $known }
    $own = @(Get-OwnProcesses $run)
    $ownPids = @($own | ForEach-Object { [int]$_.ProcessId })
    $others = @(Get-TakxProcesses $p.home $p.launcher | Where-Object { $ownPids -notcontains [int]$_.ProcessId })
    if ($others.Count -gt 0) {
        Warn "a TAKX is running that this script didn't start (pids $(($others | ForEach-Object { $_.ProcessId }) -join ', ')). Nothing was stopped or changed. Close TAKX (save your work), then run this again."
        return $false
    }
    if ($own.Count) { if (-not (Stop-Own $run 'left over from the interrupted run' $true)) { return $false } }
    $installed = To-Map $p.installed; $aside = To-Map $p.setAside
    $u = Undo-RunChanges $p.plugins $p.backup $installed $aside
    foreach ($l in $u.left) { Warn $l }
    # Everything else that differs from before that run was changed since by someone else: left, and reported.
    foreach ($d in @(Compare-Maps (Load-Map $p.manifest) (Get-Manifest $p.plugins))) {
        $name = $d.Substring($d.IndexOf(': ') + 2)
        if (-not $installed.ContainsKey($name) -and -not $aside.ContainsKey($name)) { Warn "plugins\ $d since the interrupted run (not by it); left as it is" }
    }
    if (-not $u.ok) { Warn "the interrupted run's changes to plugins\ could not all be undone; the marker is kept: $pf"; return $false }
    if ($p.ownerPrefs) {
        foreach ($f in $OWNER_PREFS) {
            $b = Join-Path $p.ownerPrefs $f; $o = Join-Path $p.ownerData $f
            if ((Test-Path -LiteralPath $b -PathType Leaf) -and -not ((Test-Path -LiteralPath $o -PathType Leaf) -and (File-Sig $b) -eq (File-Sig $o))) {
                Warn "your $f differs from its copy taken before the interrupted run. It may hold settings made since, so it is left as it is; the copy is $b"
            }
        }
    }
    Remove-Item -LiteralPath $pf -Force
    Log "the interrupted run's changes to plugins\ are undone"
    return $true
}

$OWNER_PREFS = @('ProgramProperties.xml', 'LocalProgramProperties.xml')
function Backup-OwnerPrefs([string]$ownerData, [string]$to) {
    New-Item -ItemType Directory -Path $to -Force | Out-Null
    foreach ($f in $OWNER_PREFS) {
        $src = Join-Path $ownerData $f
        if (Test-Path -LiteralPath $src -PathType Leaf) { Copy-Item -LiteralPath $src -Destination (Join-Path $to $f) -Force }
    }
}
# Returns the preference files that had changed (and were put back), as a Linux session does.
function Restore-OwnerPrefs([string]$ownerData, [string]$from) {
    $changed = @()
    foreach ($f in $OWNER_PREFS) {
        $b = Join-Path $from $f; $o = Join-Path $ownerData $f
        if (-not (Test-Path -LiteralPath $b -PathType Leaf)) { continue }
        $same = (Test-Path -LiteralPath $o -PathType Leaf) -and
            ((Get-FileHash -LiteralPath $b -Algorithm SHA256).Hash -eq (Get-FileHash -LiteralPath $o -Algorithm SHA256).Hash)
        if (-not $same) {
            Warn "your $f changed during the run; restoring $o"
            Copy-Item -LiteralPath $b -Destination $o -Force
            $changed += $f
        }
    }
    return $changed
}

# ------------------------------------------------------------------------------------------------- the session

function Seed-Data([string]$takxDir, [string]$dataDir) {
    $pd = Join-Path $dataDir 'ProjectData'
    New-Item -ItemType Directory -Path $pd -Force | Out-Null
    # LocalProgramProperties.xml must exist up front: when TAKX has to create it, it deletes every ProgramProperties*
    # file first. The auto-start entry goes in ProgramProperties.xml (scripts/README.md, "Starting app plugins").
    Copy-Item -LiteralPath (Join-Path $takxDir 'conf\DefaultProgramProperties.xml') -Destination (Join-Path $pd 'LocalProgramProperties.xml')
    $key = [Security.SecurityElement]::Escape($EXAMPLE_APP)
    Write-Utf8 (Join-Path $pd 'ProgramProperties.xml') (@(
            '<?xml version="1.0" encoding="UTF-8" standalone="no"?>',
            '<!DOCTYPE preferences SYSTEM "http://java.sun.com/dtd/preferences.dtd">',
            '<preferences EXTERNAL_XML_VERSION="1.0">', '  <root type="user">', '    <map/>', '    <node name="rx">',
            '      <map/>', '      <node name="program_user_changes">', '        <map/>', '        <node name="apps">',
            '          <map/>', '          <node name="configuration">', '            <map>',
            "              <entry key=""$key"" value=""start""/>",
            '            </map>', '          </node>', '        </node>', '      </node>', '    </node>', '  </root>',
            '</preferences>', '') -join "`n")
}

function Read-LogFrom([string]$path, [long]$offset) {
    if (-not $path -or -not (Test-Path -LiteralPath $path -PathType Leaf)) { return '' }
    try {
        $fs = New-Object IO.FileStream($path, [IO.FileMode]::Open, [IO.FileAccess]::Read, ([IO.FileShare]::ReadWrite -bor [IO.FileShare]::Delete))
        try {
            if ($fs.Length -lt $offset) { $offset = 0 } # rotated
            [void]$fs.Seek($offset, [IO.SeekOrigin]::Begin)
            $r = New-Object IO.StreamReader($fs, $Utf8)
            return $r.ReadToEnd()
        } finally { $fs.Dispose() }
    } catch { return '' }
}
function Log-Length([string]$path) {
    if ($path -and (Test-Path -LiteralPath $path -PathType Leaf)) { return (Get-Item -LiteralPath $path).Length }
    return 0
}

function Invoke-Smoke {
    $script:StartTs = Now
    $script:State = $StateDir
    if (-not $script:State) { $script:State = Join-Path $env:LOCALAPPDATA 'takx-reactive\windows-smoke' }
    New-Item -ItemType Directory -Path $script:State -Force | Out-Null

    # One run at a time: the lock file is held open while this process lives; Windows releases it when it dies.
    $lockPath = Join-Path $script:State 'lock'
    $t0 = Now
    while ($true) {
        try { $script:Lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'None'); break } catch {
            if ((Now) - $t0 -ge $LockSeconds) { Stop-Smoke $EXIT_LOCK "another windows-smoke run holds $lockPath (waited ${LockSeconds}s); nothing was touched" }
            Start-Sleep -Milliseconds 500
        }
    }

    if ($Restore) {
        if (-not (Undo-Pending)) { Stop-Smoke $EXIT_ENV 'could not restore the interrupted run; see above' }
        Log 'nothing (more) to restore'
        $script:Rc = $EXIT_PASS; $script:RestoreOnly = $true
        return
    }

    # Output folder
    if (-not $OutDir) { $OutDir = Join-Path "$env:SystemDrive\takx-reactive-smoke" ([DateTime]::UtcNow.ToString("yyyyMMdd'T'HHmmss'Z'")) }
    $script:Out = Full $OutDir
    if ($script:Out -match '[\s"]') { Stop-Smoke $EXIT_USAGE "-OutDir '$($script:Out)' has a space or a quote; TAKX's launcher gets <out>\takx-data on its command line. Use a path without spaces." }
    if ((Test-Path -LiteralPath $script:Out) -and @(Get-ChildItem -LiteralPath $script:Out -Force).Count -gt 0) {
        Stop-Smoke $EXIT_USAGE "-OutDir $($script:Out) is not empty (an old results file must never count)"
    }
    New-Item -ItemType Directory -Path $script:Out -Force | Out-Null
    $script:LogFile = Join-Path $script:Out 'session.log'
    Log "windows-smoke: out=$($script:Out)"

    # The TAKX install
    $h = Find-TakxHome
    if (-not $h) { Stop-Smoke $EXIT_ENV 'no TAKX install found; pass -TakxHome <folder> (it holds TAKX.exe, plugins\ and load\)' }
    if (-not (Test-TakxHome $h.home)) { Stop-Smoke $EXIT_ENV "$($h.home) (from $($h.source)) is not a TAKX install (no plugins\ or load\platform-*.jar)" }
    $script:TakxDir = Full $h.home
    $script:LauncherPath = Join-Path $script:TakxDir 'TAKX.exe'
    if (-not (Test-Path -LiteralPath $script:LauncherPath -PathType Leaf)) { Stop-Smoke $EXIT_ENV "no launcher $($script:LauncherPath)" }
    $plugins = Join-Path $script:TakxDir 'plugins'
    $version = (@(Get-ChildItem -LiteralPath (Join-Path $script:TakxDir 'load') -Filter 'platform-*.jar') | Select-Object -First 1).BaseName -replace '^platform-', ''
    Log "TAKX: $($script:TakxDir) (from $($h.source)), version $version, launcher $($script:LauncherPath)"
    if (-not (Test-Path -LiteralPath (Join-Path $script:TakxDir 'conf\DefaultProgramProperties.xml'))) { Stop-Smoke $EXIT_ENV "no conf\DefaultProgramProperties.xml in $($script:TakxDir)" }
    $script:TakxLogPath = if ($TakxLog) { $TakxLog } else { Join-Path $script:TakxDir 'takx.log' }

    # Your ProjectData (never used; watched)
    $o = Find-OwnerProjectDataDir $script:TakxDir $script:LauncherPath
    $script:OwnerData = $null
    if ($o) {
        $script:OwnerData = Join-Path $o.dir 'ProjectData'
        Log "your ProjectData: $($script:OwnerData) (from $($o.source))$(if (-not (Test-Path -LiteralPath $script:OwnerData)) { ' (does not exist)' })"
    } else {
        Warn 'your ProjectData was not found (no -Dprojectdata.dir in the .vmoptions files, no "Where is my ProjectData dir.txt"); pass -OwnerProjectDataDir to have it watched'
    }

    $jars = Resolve-Jars
    Log "JavaFX host: $($jars.host)"
    Log "example: $($jars.example)"
    $others = @(Get-ChildItem -LiteralPath $plugins -File -Filter '*.jar' | Where-Object { $_.Name -notmatch '^plugin\.takx-reactive-(runtime|javafx|example)-' })
    Log "other plugins left in place: $(if ($others.Count) { ($others | ForEach-Object { $_.Name }) -join ', ' } else { 'none' })"

    $script:DataDir = Join-Path $script:Out 'takx-data'
    $results = Join-Path $script:Out 'results'
    if ($DryRun) {
        Log "dry run: would back up $plugins to $($script:Out)\plugins-backup, install both jars there, start $($script:LauncherPath) -J-Dprojectdata.dir=$($script:DataDir) with TAKX_REACTIVE_CHECKS=$Checks, wait up to ${CapSeconds}s for $results\$RESULTS_ID.json, then stop TAKX and restore plugins\"
        $running = @(Get-TakxProcesses $script:TakxDir $script:LauncherPath)
        if ($running.Count) { Warn "TAKX is running now (pids $(($running | ForEach-Object { $_.ProcessId }) -join ', ')); close it before the real run" }
        $script:Rc = $EXIT_PASS; $script:DryRunDone = $true
        return
    }

    # An interrupted earlier run is undone first.
    if (-not (Undo-Pending)) { Stop-Smoke $EXIT_ENV 'an interrupted earlier run could not be undone; see above' }

    $running = @(Get-TakxProcesses $script:TakxDir $script:LauncherPath)
    if ($running.Count) { Stop-Smoke $EXIT_ENV "TAKX is running (pids $(($running | ForEach-Object { $_.ProcessId }) -join ', ')). Close it (save your work), then run this again. Nothing was touched." }
    $probe = Join-Path $plugins ('.takx-reactive-write-test-' + [Guid]::NewGuid().ToString('N'))
    try { Write-Utf8 $probe ''; Remove-Item -LiteralPath $probe -Force } catch {
        Stop-Smoke $EXIT_ENV "can't write to $plugins ($($_.Exception.Message)). Run PowerShell as administrator if TAKX is under Program Files."
    }

    # Snapshots: plugins\ (copy + hashes), your preference files (copy), your ProjectData (sizes and times).
    $backup = Join-Path $script:Out 'plugins-backup'
    New-Item -ItemType Directory -Path $backup -Force | Out-Null
    $manifest = Get-Manifest $plugins
    foreach ($rel in $manifest.Keys) {
        $dst = Join-Path $backup $rel
        New-Item -ItemType Directory -Path (Split-Path -Parent $dst) -Force | Out-Null
        Copy-Item -LiteralPath (Join-Path $plugins $rel) -Destination $dst
    }
    if (@(Compare-Maps $manifest (Get-Manifest $backup)).Count -ne 0) { Stop-Smoke $EXIT_ENV "the backup of $plugins in $backup does not match it; nothing was changed" }
    $manifestFile = Join-Path $script:Out 'plugins-before.txt'
    Save-Map $manifest $manifestFile
    $script:OwnerStampsBefore = $null
    $ownerPrefsBackup = $null
    if ($script:OwnerData -and (Test-Path -LiteralPath $script:OwnerData)) {
        $ownerPrefsBackup = Join-Path $script:Out 'owner-prefs-backup'
        Backup-OwnerPrefs $script:OwnerData $ownerPrefsBackup
        $script:OwnerStampsBefore = Get-Stamps $script:OwnerData
        Save-Map $script:OwnerStampsBefore (Join-Path $script:Out 'owner-projectdata-before.txt')
        Log "your ProjectData: $($script:OwnerStampsBefore.Count) entries recorded"
    }
    $script:Pending = @{ out = $script:Out; home = $script:TakxDir; launcher = $script:LauncherPath; plugins = $plugins; backup = $backup;
        manifest = $manifestFile; data = $script:DataDir; known = @(); ownerData = $script:OwnerData; ownerPrefs = $ownerPrefsBackup
        installed = @{}; setAside = @{}
    }
    # What the run will change, recorded before it changes anything: the jars it sets aside (in the backup) and the
    # jars it installs, each with its length and sha256. Only these are ever undone.
    $setAside = @(Get-ChildItem -LiteralPath $plugins -File -Filter 'plugin.takx-reactive-*.jar' | Where-Object { $_.Name -match '^plugin\.takx-reactive-(runtime|javafx|example)-' })
    foreach ($f in $setAside) { $script:Pending.setAside[$f.Name] = $manifest[$f.Name] }
    foreach ($j in @($jars.host, $jars.example)) { $script:Pending.installed[(Split-Path -Leaf $j)] = File-Sig $j }
    Write-Pending $script:Pending
    $script:Restorable = @{ plugins = $plugins; backup = $backup; manifest = $manifest; ownerPrefs = $ownerPrefsBackup
        installed = $script:Pending.installed; setAside = $script:Pending.setAside
    }

    # Install: the host and example jars replace any takx-reactive runtime (0.1/0.2: a second JavaFX), host or example
    # there (all in the backup).
    foreach ($f in $setAside) { Remove-Item -LiteralPath $f.FullName -Force; Log "set aside (in the backup): $($f.Name)" }
    foreach ($j in @($jars.host, $jars.example)) { Copy-Item -LiteralPath $j -Destination $plugins; Log "installed $(Split-Path -Leaf $j)" }

    Seed-Data $script:TakxDir $script:DataDir
    # Which ProjectData TAKX reports is judged by this marker, not by comparing path strings (8.3 names, case, links).
    $script:Marker = '.takx-reactive-smoke-' + [Guid]::NewGuid().ToString('N')
    Write-Utf8 (Join-Path $script:DataDir "ProjectData\$($script:Marker)") 'the windows-smoke.ps1 run that owns this ProjectData'
    New-Item -ItemType Directory -Path $results -Force | Out-Null
    $script:LogOffset = Log-Length $script:TakxLogPath

    # Start TAKX with the session's environment (the results channel, scripts/README.md); this shell's own environment
    # is put back right after, so nothing leaks into later commands.
    $deadline = (Now) + $CapSeconds
    $saved = @{}
    foreach ($n in $SESSION_ENV) { $saved[$n] = [Environment]::GetEnvironmentVariable($n, 'Process') }
    $vals = @{ TAKX_REACTIVE_RESULTS_DIR = $results; TAKX_REACTIVE_CHECKS = $Checks; TAKX_SESSION_DIR = $script:Out;
        TAKX_REACTIVE_RUN = '1'; TAKX_REACTIVE_RUNS = '1'; TAKX_REACTIVE_ATTEMPT = '1'; TAKX_SESSION_DEADLINE = [string]$deadline
    }
    try {
        foreach ($n in $SESSION_ENV) { [Environment]::SetEnvironmentVariable($n, $vals[$n], 'Process') }
        $arg = "-J-Dprojectdata.dir=$($script:DataDir)"
        Log "starting $($script:LauncherPath) $arg (checks: $Checks, cap ${CapSeconds}s)"
        $p = Start-Process -FilePath $script:LauncherPath -ArgumentList @($arg) -WorkingDirectory $script:TakxDir -PassThru `
            -RedirectStandardOutput (Join-Path $script:Out 'launcher.out') -RedirectStandardError (Join-Path $script:Out 'launcher.err')
    } finally {
        foreach ($n in $SESSION_ENV) { [Environment]::SetEnvironmentVariable($n, $saved[$n], 'Process') }
    }
    $script:TakxPid = $p.Id
    $script:LauncherProc = $p  # its handle keeps the pid from being reused: $p.Kill() is safe while we hold it
    # Its identity: pid, creation time and command line, read while $p's handle keeps the pid from being reused.
    $script:Run = @{ dir = $script:TakxDir; known = @() }
    $t0 = Now
    while ((Now) - $t0 -lt 10 -and -not $p.HasExited) {
        $cim = Get-CimInstance Win32_Process -Filter "ProcessId = $($p.Id)" -OperationTimeoutSec 15 -ErrorAction SilentlyContinue
        if ($cim -and $cim.CreationDate -and $cim.CommandLine) {
            if ($cim.CommandLine.IndexOf($script:DataDir, [StringComparison]::OrdinalIgnoreCase) -ge 0) { $script:Run.known = @(New-Identity $cim) }
            break
        }
        Start-Sleep -Milliseconds 200
    }
    $script:Pending.known = $script:Run.known; Write-Pending $script:Pending
    if ($script:Run.known.Count) { Log "TAKX started (pid $($p.Id))" }
    elseif (-not $p.HasExited) { Warn "TAKX started (pid $($p.Id)), but its identity could not be read; it won't be stopped by this script: close it yourself" }

    # Wait: for TAKX to show it runs on the throw-away ProjectData, then for the results; the cap covers both.
    $ourPd = Join-Path $script:DataDir 'ProjectData'
    $confirmed = $false
    $t0 = Now
    $lastOwnerPoll = 0
    while ($true) {
        # Which ProjectData TAKX is on is checked before its results are looked at, so a quick TAKX on the wrong one
        # can't get past this by writing results first.
        $newLog = if ($confirmed) { '' } else { Read-LogFrom $script:TakxLogPath $script:LogOffset }
        foreach ($m in [regex]::Matches($newLog, 'ProjectData directory: ([^\r\n]+)')) {
            $dir = $m.Groups[1].Value.Trim()
            if ((Same-Path $dir $ourPd) -or (Test-Path -LiteralPath (Join-Path $dir $script:Marker))) { if (-not $confirmed) { Log "TAKX reports ProjectData $dir (the throw-away one)" }; $confirmed = $true }
            else {
                $script:Violations += "TAKX started on ProjectData $dir, not the throw-away $ourPd; killed at once"
                [void](Stop-Own $script:Run 'it is on another ProjectData' $true)
                $script:AbortRc = $EXIT_START; return
            }
        }
        if (-not $confirmed -and (Test-Path -LiteralPath (Join-Path $ourPd 'Projects'))) { Log 'TAKX created its project in the throw-away ProjectData'; $confirmed = $true }
        if (-not $confirmed -and $script:OwnerStampsBefore -and (Now) -gt $lastOwnerPoll) {
            $lastOwnerPoll = Now
            $diff = @(Compare-Maps $script:OwnerStampsBefore (Get-Stamps $script:OwnerData))
            if ($diff.Count) {
                $script:Violations += "your ProjectData changed while TAKX was starting ($($diff[0])); TAKX killed at once"
                [void](Stop-Own $script:Run 'your ProjectData changed' $true)
                $script:AbortRc = $EXIT_START; return
            }
        }
        # Results count only from a TAKX confirmed on the throw-away ProjectData; until then the loop goes round again.
        if ($confirmed -and (Test-Path -LiteralPath (Join-Path $results "$RESULTS_ID.json") -PathType Leaf)) { Log 'results arrived'; break }
        $alive = @(Get-OwnProcesses $script:Run).Count -gt 0 -or -not $p.HasExited
        if (-not $alive -and @(Get-TakxProcesses $script:TakxDir $script:LauncherPath).Count) {
            # The launcher is gone and a TAKX of the install runs that this script can't identify as its own (review
            # round 2 on PR #132): it isn't stopped, and Finish-Smoke leaves plugins\ and the marker for -Restore.
            Warn 'TAKX handed over to a process this script could not identify as its own; it is left running'
            $script:AbortRc = $EXIT_START; return
        }
        if (-not $alive) {
            if ($confirmed) { Log 'TAKX exited before its results' } else { Log 'TAKX exited during startup'; $script:AbortRc = $EXIT_START }
            return
        }
        if (-not $confirmed -and (Now) - $t0 -ge $StartSeconds) {
            Log "TAKX did not show within ${StartSeconds}s that it runs on the throw-away ProjectData; killing it"
            [void](Stop-Own $script:Run 'not confirmed on the throw-away ProjectData' $true)
            $script:AbortRc = $EXIT_START; return
        }
        if ((Now) -ge $deadline) { $script:CapHit = $true; Log "cap (${CapSeconds}s) hit; results missing"; return }
        Start-Sleep -Milliseconds 500
    }
}

function Finish-Smoke {
    # Stop TAKX, collect, restore, judge. Runs whatever happened above.
    $restoredOk = $null
    if ($script:Run) {
        if (-not (Stop-Own $script:Run 'the run is over' $false)) { $script:StopFailed = $true }
        # The launcher itself, if its identity couldn't be read: killed through the handle this script holds.
        if ($script:LauncherProc -and -not $script:LauncherProc.HasExited) {
            Log "killing the launcher (pid $($script:LauncherProc.Id)) through its handle"
            try { $script:LauncherProc.Kill(); [void]$script:LauncherProc.WaitForExit(30000) } catch { }
        }
        # Any TAKX of the install still running now is one this script can't identify: it isn't stopped, and plugins\
        # is left for -Restore, which refuses until it is closed.
        $left = @(Get-TakxProcesses $script:TakxDir $script:LauncherPath)
        if ($left.Count) {
            Warn "a TAKX of this install is still running (pids $(($left | ForEach-Object { $_.ProcessId }) -join ', ')) that this script can't identify as its own; it is left running. Close it, then run with -Restore."
            $script:StopFailed = $true
        }
    }
    if ($script:Out -and (Test-Path -LiteralPath $script:Out)) {
        if ($script:TakxLogPath) {
            $slice = Read-LogFrom $script:TakxLogPath $script:LogOffset
            if ($script:TakxPid -and $slice) { Write-Utf8 (Join-Path $script:Out 'takx.log') $slice }
        }
        foreach ($f in @('error.log', 'output.log')) {
            if ($script:TakxDir -and (Test-Path -LiteralPath (Join-Path $script:TakxDir $f))) { try { Copy-Item -LiteralPath (Join-Path $script:TakxDir $f) -Destination $script:Out } catch { } }
        }
        if ($script:DataDir) {
            foreach ($l in @(Get-ChildItem -Path (Join-Path $script:DataDir 'ProjectData\Projects\*\takx.log') -ErrorAction SilentlyContinue)) { Copy-Item -LiteralPath $l.FullName -Destination (Join-Path $script:Out 'project-takx.log') }
        }
    }
    if ($script:Restorable) {
        if ($script:StopFailed) {
            Warn "TAKX could not be stopped; plugins\ is NOT restored yet. Close TAKX, then run with -Restore (backup: $($script:Restorable.backup))"
            $restoredOk = $false
        } else {
            $u = Undo-RunChanges $script:Restorable.plugins $script:Restorable.backup $script:Restorable.installed $script:Restorable.setAside
            foreach ($l in $u.left) { Warn $l }
            $diff = @(Compare-Maps $script:Restorable.manifest (Get-Manifest $script:Restorable.plugins))
            $restoredOk = $u.ok -and $diff.Count -eq 0
            if ($restoredOk) {
                Log "plugins\ restored: identical to before the run ($($script:Restorable.manifest.Count) files)"
            } elseif ($u.ok) {
                Warn "this run's changes to plugins\ are undone, but plugins\ differs from before the run in files it didn't change (left as they are): $($diff -join '; ')"
            } else {
                Warn "plugins\ still differs from before the run. The backup is in $($script:Restorable.backup); run with -Restore to try again."
            }
            if ($script:Restorable.ownerPrefs) {
                foreach ($c in @(Restore-OwnerPrefs $script:OwnerData $script:Restorable.ownerPrefs)) { $script:Violations += "your $c changed during the run (put back)" }
            }
            if ($script:OwnerStampsBefore) {
                $after = Get-Stamps $script:OwnerData
                Save-Map $after (Join-Path $script:Out 'owner-projectdata-after.txt')
                $diff = @(Compare-Maps $script:OwnerStampsBefore $after | Where-Object { $_ -notmatch '(ProgramProperties|LocalProgramProperties)\.xml$' })
                if ($diff.Count) {
                    Write-Utf8 (Join-Path $script:Out 'owner-projectdata-diff.txt') (($diff -join "`r`n") + "`r`n")
                    $script:Violations += "your ProjectData changed during the run: $($diff.Count) entries (owner-projectdata-diff.txt)"
                } else { Log 'your ProjectData: unchanged' }
            }
            if ($u.ok) { Remove-Item -LiteralPath (Pending-File) -Force -ErrorAction SilentlyContinue }
        }
    }
    if ($script:DataDir -and (Test-Path -LiteralPath $script:DataDir) -and -not $KeepData -and -not $script:StopFailed) {
        try { Remove-Item -LiteralPath $script:DataDir -Recurse -Force } catch { Warn "could not delete $($script:DataDir): $($_.Exception.Message)" }
    }
    return $restoredOk
}

# --------------------------------------------------------------------------------------------------------- main

function Main {
    $script:Violations = @(); $script:AbortRc = 0; $script:CapHit = $false; $script:TakxPid = 0; $script:Restorable = $null
    $script:Out = $null; $script:TakxDir = $null; $script:DataDir = $null; $script:TakxLogPath = $null; $script:StopFailed = $false
    $script:OwnerData = $null; $script:OwnerStampsBefore = $null; $script:Rc = $null; $script:Lock = $null; $script:Run = $null
    $script:LogOffset = 0; $script:StopCode = $EXIT_ENV; $script:LauncherProc = $null
    $script:RestoreOnly = $false; $script:DryRunDone = $false
    $script:StartTs = Now
    $setupRc = $null; $interrupted = $true; $restoredOk = $null
    try {
        Invoke-Smoke
        $interrupted = $false
    } catch {
        $msg = $_.Exception.Message
        if ($msg.StartsWith($STOP_MARK)) { Log ('windows-smoke: ' + $msg.Substring($STOP_MARK.Length)); $setupRc = $script:StopCode }
        else { Log "windows-smoke: error: $msg ($($_.InvocationInfo.PositionMessage.Trim()))"; $setupRc = $EXIT_ENV }
        $interrupted = $false
    } finally {
        # Also on Ctrl-C: $interrupted stays true.
        try { $restoredOk = Finish-Smoke } catch { Warn "cleanup error: $($_.Exception.Message)"; $restoredOk = $false }
        if ($script:Lock) { $script:Lock.Dispose() }
        if ($interrupted) {
            # Ctrl-C: nothing after this finally block runs (review round 1 on PR #132), so the verdict, summary.json
            # and exit code are written here, and the process ends with 130, never 0.
            try { [void](Complete-Smoke $EXIT_INTERRUPTED $restoredOk) } catch { Write-Host "windows-smoke: INTERRUPTED (exit $EXIT_INTERRUPTED)" }
            [Environment]::Exit($EXIT_INTERRUPTED)
        }
    }
    if ($script:RestoreOnly -or $script:DryRunDone) { return $script:Rc }
    return (Complete-Smoke $setupRc $restoredOk)
}

# The verdict: evaluates the results, writes summary.json and prints the last line. Returns the exit code.
function Complete-Smoke($setupRc, $restoredOk) {
    $expect = @($RESULTS_ID)
    $v = $null
    if ($script:Out -and $script:TakxPid) {
        $v = Get-Verdict (Join-Path $script:Out 'results') $expect
        foreach ($l in $v.lines) { Log $l }
    }
    if ($null -ne $setupRc) { $rc = $setupRc }
    elseif ($null -eq $v) { $rc = $EXIT_ENV }
    else { $rc = Get-ExitCode $v $expect.Count $script:CapHit $script:AbortRc $script:Violations.Count }
    if ($restoredOk -eq $false -and $rc -eq $EXIT_PASS) { $rc = $EXIT_ENV }
    foreach ($x in $script:Violations) { Warn "VIOLATION: $x" }

    if ($script:Out -and (Test-Path -LiteralPath $script:Out)) {
        $summary = [ordered]@{
            verdict = (Verdict-Name $rc); exit = $rc; out = $script:Out; seconds = [int]((Now) - $script:StartTs)
            checks = [ordered]@{ pass = $(if ($v) { $v.pass } else { 0 }); fail = $(if ($v) { $v.fail } else { 0 }); skip = $(if ($v) { $v.skip } else { 0 }) }
            results = [ordered]@{ missing = $(if ($v) { $v.missing } else { 0 }); invalid = $(if ($v) { $v.invalid } else { 0 }); partial = $(if ($v) { $v.partial } else { 0 }) }
            capHit = $script:CapHit; cmdExit = $null; baselineRestored = $restoredOk; runs = 1; runsCompleted = $(if ($v -and $v.missing -eq 0) { 1 } else { 0 })
            threadDumps = 0; externalStop = $false; displayLost = $false; attempts = 1; displayEvidence = @(); ownerRestart = $null
            displayAtCap = $null; handover = $null
            windows = [ordered]@{
                takxHome = $script:TakxDir; ownerProjectData = $script:OwnerData; checkSet = $Checks
                failing = $(if ($v) { @($v.failing) } else { @() }); violations = @($script:Violations)
            }
        }
        Write-Utf8 (Join-Path $script:Out 'summary.json') ($summary | ConvertTo-Json -Depth 6)
    }
    if ($v -and $v.failing.Count) {
        Write-Host ''
        Write-Host "Failing checks ($($v.failing.Count)):"
        foreach ($f in $v.failing) { Write-Host "  $f" }
    }
    $line = 'windows-smoke: {0} (exit {1}) checks pass={2} fail={3} skip={4} missing={5} plugins={6} {7}s out={8}' -f (Verdict-Name $rc), $rc,
        $(if ($v) { $v.pass } else { 0 }), $(if ($v) { $v.fail } else { 0 }), $(if ($v) { $v.skip } else { 0 }), $(if ($v) { $v.missing } else { 0 }),
        $(if ($restoredOk -eq $true) { 'restored' } elseif ($restoredOk -eq $false) { 'NOT-RESTORED' } else { 'untouched' }),
        [int]((Now) - $script:StartTs), $script:Out
    if ($script:Violations.Count) { $line += " VIOLATIONS=$($script:Violations.Count)" }
    Write-Host $line
    if ($script:LogFile) { try { [IO.File]::AppendAllText($script:LogFile, $line + "`r`n", $Utf8) } catch { } }
    return $rc
}

# Dot-sourcing (the CI test) loads the functions only.
if ($MyInvocation.InvocationName -ne '.') { exit (Main) }
