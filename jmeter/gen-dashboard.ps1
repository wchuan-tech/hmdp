# Build jmeter/dashboard/data.json from a JMeter .jtl result file.
#
# One-off:
#   pwsh -File .\jmeter\gen-dashboard.ps1
#
# Real-time (rewrites data.json every second while you run JMeter):
#   pwsh -File .\jmeter\gen-dashboard.ps1 -Watch
#
# With business reconciliation values:
#   pwsh -File .\jmeter\gen-dashboard.ps1 -Watch -InitialStock 100 -RedisStock 0 -DbStock 0 -Orders 100 -Duplicates 0 -Pending 0
#
# NOTE: ASCII-only on purpose (Windows PowerShell 5.1 reads UTF-8 without BOM as ANSI).

param(
    [string]$Jtl = 'jmeter\report\result.jtl',
    [string]$Out = 'jmeter\dashboard\data.json',

    [switch]$Watch,
    [int]$IntervalMs = 1000,

    [string]$RunId = '',
    [int]$Threads = 0,

    [int]$InitialStock = -1,
    [int]$RedisStock = -1,
    [int]$DbStock = -1,
    [int]$Orders = -1,
    [int]$Duplicates = -1,
    [int]$Pending = -1
)

$ErrorActionPreference = 'Stop'

# 统一把相对路径解析到项目根目录（本脚本所在目录的上一级）。
# 不依赖「当前工作目录」，所以无论是手动调用还是被 run-benchmark 调用都不会错位。
$RootDir = if ($PSScriptRoot) { Split-Path $PSScriptRoot -Parent } else { (Get-Location).Path }
if (-not [System.IO.Path]::IsPathRooted($Jtl)) { $Jtl = Join-Path $RootDir $Jtl }
if (-not [System.IO.Path]::IsPathRooted($Out)) { $Out = Join-Path $RootDir $Out }

function ToNum($v) {
    if ($null -eq $v -or $v -eq '') { return 0 }
    return [double]$v
}

function Percentile($arr, $p) {
    if ($arr.Count -eq 0) { return 0 }
    $idx = [Math]::Ceiling($arr.Count * $p) - 1
    if ($idx -lt 0) { $idx = 0 }
    if ($idx -ge $arr.Count) { $idx = $arr.Count - 1 }
    return [Math]::Round($arr[$idx], 1)
}

# Read the jtl without fighting JMeter's write lock, and drop a half-written last line.
function Read-JtlText([string]$path) {
    $fs = [System.IO.File]::Open($path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
    try {
        $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
        $text = $sr.ReadToEnd()
        $sr.Dispose()
    } finally {
        $fs.Dispose()
    }
    if ($text.Length -eq 0) { return $text }
    if (-not $text.EndsWith("`n")) {
        $cut = $text.LastIndexOf("`n")
        if ($cut -lt 0) { return '' }
        $text = $text.Substring(0, $cut + 1)
    }
    return $text
}

function Build-And-Write {
    if (-not (Test-Path $Jtl)) { throw "result file not found: $Jtl" }

    $text = Read-JtlText $Jtl
    if ([string]::IsNullOrWhiteSpace($text)) { throw "result file is empty: $Jtl" }

    $rows = @($text | ConvertFrom-Csv)
    if ($rows.Count -eq 0) { throw "no rows parsed from: $Jtl" }

    # 没显式传 -Threads 时，从 jtl 的 grpThreads 列推断（结果记录里就能显示正确线程数）
    if ($script:Threads -le 0) {
        $th = @($rows | ForEach-Object { $_.grpThreads } | Where-Object { $_ } | ForEach-Object { [int]$_ })
        if ($th.Count -gt 0) { $script:Threads = ($th | Measure-Object -Maximum).Maximum }
    }

    $samples = @()
    foreach ($r in $rows) {
        $samples += [pscustomobject]@{
            ts      = ToNum $r.timeStamp
            elapsed = ToNum $r.elapsed
            success = ($r.success -eq 'true')
        }
    }

    $total = $samples.Count
    $okCount = @($samples | Where-Object { $_.success }).Count
    $errCount = $total - $okCount
    $elapsedArr = @($samples | ForEach-Object { $_.elapsed } | Sort-Object)

    $startTs = ($samples | ForEach-Object { $_.ts } | Measure-Object -Minimum).Minimum
    $endTs = ($samples | ForEach-Object { $_.ts + $_.elapsed } | Measure-Object -Maximum).Maximum
    $duration = [Math]::Max(($endTs - $startTs) / 1000.0, 0.001)

    $summary = [ordered]@{
        samples    = $total
        success    = $okCount
        errors     = $errCount
        errorRate  = [Math]::Round(100.0 * $errCount / $total, 2)
        min        = [Math]::Round($elapsedArr[0], 1)
        max        = [Math]::Round($elapsedArr[$total - 1], 1)
        avg        = [Math]::Round(($elapsedArr | Measure-Object -Average).Average, 1)
        p50        = Percentile $elapsedArr 0.50
        p90        = Percentile $elapsedArr 0.90
        p95        = Percentile $elapsedArr 0.95
        p99        = Percentile $elapsedArr 0.99
        throughput = [Math]::Round($total / $duration, 1)
    }

    # per-second series
    $bucketCount = [int][Math]::Ceiling($duration) + 1
    $series = New-Object System.Collections.ArrayList
    for ($i = 0; $i -lt $bucketCount; $i++) {
        $inBucket = @($samples | Where-Object { [Math]::Floor(($_.ts - $startTs) / 1000) -eq $i })
        if ($inBucket.Count -eq 0) {
            [void]$series.Add([pscustomobject]@{ sec = $i; count = 0; avg = 0; p95 = 0; errors = 0 })
            continue
        }
        $e = @($inBucket | ForEach-Object { $_.elapsed } | Sort-Object)
        [void]$series.Add([pscustomobject]@{
            sec    = $i
            count  = $inBucket.Count
            avg    = [Math]::Round((($e | Measure-Object -Average).Average), 1)
            p95    = Percentile $e 0.95
            errors = @($inBucket | Where-Object { -not $_.success }).Count
        })
    }

    # histogram
    $maxElapsed = $elapsedArr[$total - 1]
    $width = 50
    if ($maxElapsed -gt 2000) { $width = 200 } elseif ($maxElapsed -gt 1000) { $width = 100 }

    $buckets = @{}
    for ($i = 0; $i -lt $total; $i++) {
        $b = [int][Math]::Floor($elapsedArr[$i] / $width)
        if ($buckets.ContainsKey($b)) { $buckets[$b]++ } else { $buckets[$b] = 1 }
    }
    $histogram = New-Object System.Collections.ArrayList
    $maxBucket = [int][Math]::Floor($maxElapsed / $width)
    for ($i = 0; $i -le $maxBucket; $i++) {
        [void]$histogram.Add([pscustomobject]@{
            label = "$($i * $width)-$(($i + 1) * $width)"
            count = if ($buckets.ContainsKey($i)) { $buckets[$i] } else { 0 }
        })
    }

    # business reconciliation (only when provided)
    $business = [ordered]@{}
    if ($InitialStock -ge 0) { $business['initialStock'] = $InitialStock }
    if ($RedisStock -ge 0) { $business['redisStock'] = $RedisStock }
    if ($DbStock -ge 0) { $business['dbStock'] = $DbStock }
    if ($Orders -ge 0) { $business['orders'] = $Orders }
    if ($Duplicates -ge 0) { $business['duplicates'] = $Duplicates }
    if ($Pending -ge 0) { $business['pending'] = $Pending }

    $result = [ordered]@{
        meta = [ordered]@{
            startTime   = ([DateTimeOffset]::FromUnixTimeMilliseconds([long]$startTs).ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss'))
            durationSec = [Math]::Round($duration, 2)
            generatedAt = (Get-Date).ToString('yyyy-MM-dd HH:mm:ss')
            source      = (Split-Path $Jtl -Leaf)
        }
        summary   = $summary
        series    = @($series)
        histogram = @($histogram)
        business  = $business
    }

    $baseDir = Split-Path $Out -Parent
    if ($baseDir -and -not (Test-Path $baseDir)) { New-Item -ItemType Directory -Force $baseDir | Out-Null }
    $runsDir = Join-Path $baseDir 'runs'
    if (-not (Test-Path $runsDir)) { New-Item -ItemType Directory -Force $runsDir | Out-Null }

    $id = if ($RunId) { $RunId } else { (Get-Date).ToString('yyyyMMdd-HHmmss') }
    $result['meta']['runId'] = $id
    $result['meta']['threads'] = $Threads

    $json = $result | ConvertTo-Json -Depth 6
    $enc = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText((Join-Path $runsDir "$id.json"), $json, $enc)
    [System.IO.File]::WriteAllText(($Out), $json, $enc)

    # ---- run history index (one entry per benchmark, newest kept last) ----
    $histPath = Join-Path $baseDir 'history.json'
    $historyRuns = @()
    if (Test-Path $histPath) {
        try {
            $h = Get-Content $histPath -Raw | ConvertFrom-Json
            if ($h -and $h.runs) { $historyRuns = @($h.runs) }
        } catch { $historyRuns = @() }
    }
    $historyRuns = @($historyRuns | Where-Object { $_.id -ne $id })
    $historyRuns += [pscustomobject]@{
        id         = $id
        time       = $result.meta.startTime
        threads    = $Threads
        samples    = $summary.samples
        errorRate  = $summary.errorRate
        avg        = $summary.avg
        p99        = $summary.p99
        throughput = $summary.throughput
        orders     = $(if ($business.Contains('orders')) { $business['orders'] } else { $null })
        dbStock    = $(if ($business.Contains('dbStock')) { $business['dbStock'] } else { $null })
        pending    = $(if ($business.Contains('pending')) { $business['pending'] } else { $null })
    }
    $historyRuns = @($historyRuns | Select-Object -Last 20)
    [System.IO.File]::WriteAllText(($histPath), (@{ runs = $historyRuns } | ConvertTo-Json -Depth 5), $enc)

    return $summary
}

# ---------------------------------------------------------------------------

if (-not $Watch) {
    $s = Build-And-Write
    Write-Host ""
    Write-Host ("=" * 60)
    Write-Host "DASHBOARD DATA GENERATED"
    Write-Host ("=" * 60)
    Write-Host ("  source      : $Jtl")
    Write-Host ("  output      : $Out")
    Write-Host ("  samples     : $($s.samples)  (ok=$($s.success), err=$($s.errors))")
    Write-Host ("  error rate  : $($s.errorRate) %")
    Write-Host ("  avg / p99   : $($s.avg) ms / $($s.p99) ms")
    Write-Host ("  throughput  : $($s.throughput) req/s")
    Write-Host ("=" * 60)
    Write-Host "open in browser: http://localhost:8080/dashboard/"
    exit 0
}

Write-Host ("=" * 60)
Write-Host "LIVE MODE  (Ctrl+C to stop)"
Write-Host ("  watch : $Jtl")
Write-Host ("  write : $Out  every $IntervalMs ms")
Write-Host ("  page  : http://localhost:8080/dashboard/")
Write-Host ("=" * 60)

$lastCount = -1
while ($true) {
    try {
        $s = Build-And-Write
        $stamp = (Get-Date).ToString('HH:mm:ss')
        if ($s.samples -ne $lastCount) {
            Write-Host ("[$stamp] samples=$($s.samples)  err=$($s.errorRate)%  avg=$($s.avg)ms  p99=$($s.p99)ms  tps=$($s.throughput)")
            $lastCount = $s.samples
        } else {
            Write-Host ("[$stamp] samples=$($s.samples) (no new samples)") -NoNewline
            Write-Host "`r" -NoNewline
        }
    } catch {
        Write-Host ("[$(Get-Date -Format 'HH:mm:ss')] waiting for $Jtl ...") -ForegroundColor DarkGray
    }
    Start-Sleep -Milliseconds $IntervalMs
}
