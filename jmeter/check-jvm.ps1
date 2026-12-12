# JVM health check for the xiangli application (ASCII-only output for console safety).
#
# Usage:
#   pwsh -File .\jmeter\check-jvm.ps1            # auto-detect the app pid
#   pwsh -File .\jmeter\check-jvm.ps1 -AppPid 1234
#   pwsh -File .\jmeter\check-jvm.ps1 -Watch     # refresh every 2s until Ctrl+C

param(
    [string]$AppPid = '',
    [switch]$Watch
)

$ErrorActionPreference = 'Continue'

$jb = Join-Path $env:JAVA_HOME 'bin'
if (-not (Test-Path (Join-Path $jb 'jps.exe'))) {
    $jb = ''
    if (-not (Get-Command jps -ErrorAction SilentlyContinue)) {
        Write-Host "jps/jstack not found. Set JAVA_HOME to a JDK." -ForegroundColor Red
        exit 1
    }
}

function Tool([string]$name) {
    if ($jb) { return (Join-Path $jb "$name.exe") }
    return $name
}

function Find-AppPid {
    $out = & (Tool 'jps') -l 2>$null
    $line = $out | Where-Object { $_ -match 'XiangliApplication' } | Select-Object -First 1
    if ($line) { return ($line.Trim() -split '\s+')[0] }
    return $null
}

function Line([string]$text, [string]$color) {
    if ($color) { Write-Host $text -ForegroundColor $color } else { Write-Host $text }
}

function Section([string]$title) {
    Write-Host ""
    Write-Host ("-" * 62) -ForegroundColor DarkGray
    Write-Host " $title" -ForegroundColor Cyan
    Write-Host ("-" * 62) -ForegroundColor DarkGray
}

function Report {
    param([string]$pid_)

    if (-not $pid_) { $pid_ = Find-AppPid }
    if (-not $pid_) {
        Line "  xiangli application is NOT running (no XiangliApplication in jps)." 'Red'
        return
    }

    $proc = Get-Process -Id $pid_ -ErrorAction SilentlyContinue
    $argsLine = (& (Tool 'jps') -l -v 2>$null) | Where-Object { $_ -match "^\s*$pid_\s" } | Select-Object -First 1

    Write-Host ""
    Write-Host ("=" * 62) -ForegroundColor DarkGray
    Write-Host (" JVM HEALTH CHECK   " + (Get-Date).ToString('yyyy-MM-dd HH:mm:ss')) -ForegroundColor White
    Write-Host ("=" * 62) -ForegroundColor DarkGray
    Line ("  PID         : " + $pid_)
    if ($proc) { Line ("  Started     : " + $proc.StartTime.ToString('yyyy-MM-dd HH:mm:ss')) }
    if ($argsLine) {
        $short = $argsLine
        if ($short.Length -gt 150) { $short = $short.Substring(0, 150) + ' ...' }
        Line ("  CmdLine     : " + $short.Trim())
    }

    $jvmOpts = ''
    if ($argsLine) { $jvmOpts = $argsLine }
    if ($jvmOpts -match 'TieredStopAtLevel=1') {
        Line "  WARN: -XX:TieredStopAtLevel=1 detected (C1 only, no C2)." 'Yellow'
        Line "        This is IDEA's default for fast restart and lowers peak throughput." 'Yellow'
    }

    # ---------- heap ----------
    Section "HEAP"
    $heapText = (& (Tool 'jcmd') $pid_ GC.heap_info 2>$null) -join "`n"
    if ($heapText) {
        $heapText.TrimEnd() -split "`n" | ForEach-Object { Line ("  " + $_.Trim()) }
        $m = [regex]::Match($heapText, 'total (\d+)K, used (\d+)K')
        if ($m.Success) {
            $total = [int]$m.Groups[1].Value
            $used = [int]$m.Groups[2].Value
            $pct = [math]::Round(100.0 * $used / $total, 1)
            Line ("  used {0:N0} MB / committed {1:N0} MB  ({2}%)" -f ($used / 1024), ($total / 1024), $pct) 'Green'
        }
    } else {
        Line "  (jcmd GC.heap_info failed)" 'DarkGray'
    }

    # ---------- gc ----------
    Section "GC"
    $gcLines = (& (Tool 'jstat') -gcutil $pid_ 1 1 2>$null)
    if ($gcLines) {
        $gcLines | ForEach-Object { Line ("  " + $_) }
        $data = @($gcLines | Where-Object { $_ -match '^\s*\d' -or $_ -match '^\s+-' })
        if ($data.Count -gt 0) {
            $f = $data[-1] -split '\s+'
            $ygc = $f[7]; $ygct = $f[8]; $fgc = $f[9]; $cgc = $f[11]
            Write-Host ""
            Line ("  Young GC : {0} times, {1} s" -f $ygc, $ygct)
            Line ("  Full GC  : {0} times" -f $fgc) $(if ($fgc -eq '0') { 'Green' } else { 'Yellow' })
            Line ("  Concurrent GC : {0} times" -f $cgc)
        }
    } else {
        Line "  (jstat failed)" 'DarkGray'
    }

    # ---------- threads ----------
    Section "THREADS"
    $stack = & (Tool 'jstack') $pid_ 2>$null
    if (-not $stack) {
        Line "  (jstack failed - try running as administrator)" 'Yellow'
        return
    }
    $total = ($stack | Select-String '^"').Count
    $states = $stack | Select-String 'java.lang.Thread.State: (\w+)' |
        ForEach-Object { $_.Matches[0].Groups[1].Value } | Group-Object
    $map = @{}
    foreach ($s in $states) { $map[$s.Name] = $s.Count }

    Line ("  total    : " + $total)
    foreach ($k in @('RUNNABLE', 'WAITING', 'TIMED_WAITING', 'BLOCKED')) {
        $v = if ($map.ContainsKey($k)) { $map[$k] } else { 0 }
        $color = ''
        if ($k -eq 'BLOCKED' -and $v -gt 0) { $color = 'Yellow' }
        Line ("  {0,-14}: {1}" -f $k, $v) $color
    }

    $deadlock = ($stack | Select-String 'Found one Java-level deadlock|deadlock detected').Count
    if ($deadlock -gt 0) {
        Line "  DEADLOCK DETECTED !" 'Red'
    } else {
        Line "  deadlock : none" 'Green'
    }

    # thread groups
    Write-Host ""
    Line "  top thread groups:"
    $stack | Select-String '^"([a-zA-Z][a-zA-Z0-9\-]*)' |
        ForEach-Object { $_.Matches[0].Groups[1].Value } |
        Group-Object | Sort-Object Count -Descending | Select-Object -First 6 |
        ForEach-Object { Line ("    {0,-24}{1}" -f $_.Name, $_.Count) }

    # hot frames
    Write-Host ""
    Line "  hot application frames:"
    $hot = $stack | Select-String '^\s+at (com\.xiangli\.[^(]+)' |
        ForEach-Object { $_.Matches[0].Groups[1].Value } |
        Group-Object | Sort-Object Count -Descending | Select-Object -First 5
    if ($hot) {
        $hot | ForEach-Object { Line ("    {0,4}  {1}" -f $_.Count, $_.Name) }
    } else {
        Line "    (none - app is idle, workers are parked in Tomcat queue)"
    }

    # ---------- other jvms ----------
    Section "OTHER JVMs ON THIS MACHINE"
    $all = & (Tool 'jps') -l 2>$null
    foreach ($l in $all) {
        $color = ''
        if ($l -match 'ApacheJMeter') { $color = 'Yellow' }
        Line ("  " + $l.Trim()) $color
    }
    if (($all -join ' ') -match 'ApacheJMeter') {
        Write-Host ""
        Line "  NOTE: a JMeter JVM is still running. It competes for CPU and inflates RT." 'Yellow'
        Line "        Close the JMeter window / kill it before benchmarking." 'Yellow'
    }

    Write-Host ""
    Write-Host ("=" * 62) -ForegroundColor DarkGray
}

if ($Watch) {
    while ($true) {
        Clear-Host
        Report -pid_ $AppPid
        Write-Host "  (refreshing every 2s, press Ctrl+C to stop)" -ForegroundColor DarkGray
        Start-Sleep -Seconds 2
    }
} else {
    Report -pid_ $AppPid
}
