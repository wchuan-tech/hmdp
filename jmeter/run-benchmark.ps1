# One-command benchmark: reset data -> run JMeter -> collect business metrics -> build dashboard.
#
# Usage:
#   pwsh -File .\jmeter\run-benchmark.ps1
#   pwsh -File .\jmeter\run-benchmark.ps1 -Threads 200 -Stock 100
#   pwsh -File .\jmeter\run-benchmark.ps1 -SkipReset      # keep current data
#
# Prerequisite: the Spring Boot app must already be running on 8081.
#
# NOTE: ASCII-only on purpose (Windows PowerShell 5.1 reads UTF-8 without BOM as ANSI).

param(
    [int]$Threads = 500,
    [long]$VoucherId = 14,
    [int]$Stock = 100,

    [string]$Jmx = 'jmeter\seckill.jmx',
    [string]$Jtl = 'jmeter\report\result.jtl',
    [string]$ReportDir = 'jmeter\report\html',
    [string]$Jmeter = 'D:\apache-jmeter-5.6.3\bin\jmeter.bat',

    [string]$MysqlExe = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe',
    [string]$DbUser = 'root',
    [string]$DbPass = 'root',
    [string]$DbName = 'xiangli',

    [string]$RedisHost = '127.0.0.1',
    [int]$RedisPort = 6379,

    [switch]$SkipReset,
    [switch]$NoSqlProfile
)

$ErrorActionPreference = 'Stop'

# 统一把相对路径解析到项目根目录（本脚本所在目录的上一级），
# 不依赖「当前工作目录」，所以在任何目录调用都安全。
$RootDir = if ($PSScriptRoot) { Split-Path $PSScriptRoot -Parent } else { (Get-Location).Path }
foreach ($name in @('Jmx', 'Jtl', 'ReportDir')) {
    $v = Get-Variable -Name $name -ValueOnly
    if (-not [System.IO.Path]::IsPathRooted($v)) { Set-Variable -Name $name -Value (Join-Path $RootDir $v) }
}

function Step($n, $text) {
    Write-Host ""
    Write-Host ("[{0}] {1}" -f $n, $text) -ForegroundColor Cyan
}

function Invoke-Redis {
    param([string[]]$Command)
    $client = [System.Net.Sockets.TcpClient]::new($RedisHost, $RedisPort)
    try {
        $stream = $client.GetStream()
        $payload = "*$($Command.Count)`r`n"
        foreach ($arg in $Command) {
            $bytes = [System.Text.Encoding]::UTF8.GetBytes($arg)
            $payload += "`$$($bytes.Length)`r`n$arg`r`n"
        }
        $buffer = [System.Text.Encoding]::UTF8.GetBytes($payload)
        $stream.Write($buffer, 0, $buffer.Length)
        $stream.Flush()
        Start-Sleep -Milliseconds 120
        $read = New-Object byte[] 8192
        $size = $stream.Read($read, 0, 8192)
        return [System.Text.Encoding]::UTF8.GetString($read, 0, $size).Trim()
    } finally {
        $client.Close()
    }
}

function RedisInt([string[]]$Command) {
    $raw = Invoke-Redis $Command
    $last = ($raw -split "`r`n")[-1]
    return [int]($last.TrimStart(':'))
}

Write-Host ("=" * 64)
Write-Host ("BENCHMARK  threads=$Threads  voucher=$VoucherId  stock=$Stock")
Write-Host ("=" * 64)

$runId = (Get-Date).ToString('yyyyMMdd-HHmmss')
Write-Host "run id: $runId"

# ---------- 0. app must be up ----------
Step 0 "check application on 8081"
$up = Test-NetConnection -ComputerName 127.0.0.1 -Port 8081 -InformationLevel Quiet -WarningAction SilentlyContinue
if (-not $up) {
    Write-Host "  app is NOT listening on 8081 - start it in IDEA first." -ForegroundColor Red
    exit 1
}
Write-Host "  ok" -ForegroundColor Green

# ---------- 1. reset ----------
if (-not $SkipReset) {
    Step 1 "reset data (stock=$Stock, clear orders, warm redis)"
    & (Join-Path $RootDir 'jmeter\reset.ps1') -Mode after -VoucherId $VoucherId -Stock $Stock | Out-Null
    Write-Host "  done" -ForegroundColor Green
} else {
    Step 1 "reset skipped (-SkipReset)"
}

# ---------- 2. clean old report ----------
Step 2 "clean old report"
if (Test-Path $ReportDir) { Remove-Item $ReportDir -Recurse -Force }
if (Test-Path $Jtl) { Remove-Item $Jtl -Force }
New-Item -ItemType Directory -Force (Split-Path $Jtl -Parent) | Out-Null
Write-Host "  done" -ForegroundColor Green

# ---------- 2.5 benchmark tables + SQL profile reset ----------
if (-not $NoSqlProfile) {
    Step "2.5" "ensure benchmark tables, reset SQL digest"
    $ddl = Get-Content (Join-Path $RootDir 'jmeter\sql\benchmark.sql') -Raw
    & $MysqlExe "-u$DbUser" "-p$DbPass" $DbName -e $ddl 2>$null
    # performance_schema 的统计是累计的，每轮开始前清空，才能得到「本轮」的 SQL 画像
    & $MysqlExe "-u$DbUser" "-p$DbPass" -e "TRUNCATE performance_schema.events_statements_summary_by_digest;" 2>$null
    Write-Host "  done" -ForegroundColor Green
}

# ---------- 3. run jmeter ----------
Step 3 "run JMeter (non-GUI, $Threads threads)"
# 从模板 jmx 复制一份并写入本次线程数，
# 这样即使有人在 JMeter GUI 里保存过 seckill.jmx，脚本的 -Threads 依然生效。
$runJmx = Join-Path (Split-Path $Jtl -Parent) 'seckill-run.jmx'
$text = Get-Content $Jmx -Raw
$text = $text -replace 'name="ThreadGroup\.num_threads">[^<]*<', "name=`"ThreadGroup.num_threads`">$Threads<"
$text = $text -replace 'name="groupSize">[^<]*<', "name=`"groupSize`">$Threads<"
# 关键：清掉监听器里指向 *.jtl 的 Filename。
# 否则 GUI 里填过一次之后，它会和命令行 -l 同时写同一个文件：
# jtl 被写两遍（样本翻倍）、列数不一致、HTML 报告生成失败。
$text = $text -replace '(<stringProp name="filename">)[^<]*\.jtl(</stringProp>)', '$1$2'
[System.IO.File]::WriteAllText(($runJmx), $text, (New-Object System.Text.UTF8Encoding($false)))

$sw = [System.Diagnostics.Stopwatch]::StartNew()
& $Jmeter -n -t $runJmx -l $Jtl -e -o $ReportDir
$jmeterExit = $LASTEXITCODE
$sw.Stop()
if ($jmeterExit -ne 0) {
    Write-Host "  JMeter exited with $jmeterExit" -ForegroundColor Red
    exit $jmeterExit
}
Write-Host ("  done in {0:N1} s" -f $sw.Elapsed.TotalSeconds) -ForegroundColor Green

# ---------- 4. collect business metrics ----------
Step 4 "collect business metrics (MySQL + Redis)"
Start-Sleep -Seconds 2

$dbStock = (& $MysqlExe "-u$DbUser" "-p$DbPass" $DbName -N -B -e "SELECT stock FROM tb_seckill_voucher WHERE voucher_id = $VoucherId;") -join ''
$orders = (& $MysqlExe "-u$DbUser" "-p$DbPass" $DbName -N -B -e "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id = $VoucherId;") -join ''
$dups = (& $MysqlExe "-u$DbUser" "-p$DbPass" $DbName -N -B -e "SELECT COUNT(*) FROM (SELECT user_id FROM tb_voucher_order WHERE voucher_id = $VoucherId GROUP BY user_id HAVING COUNT(*) > 1) t;") -join ''

$redisStockRaw = ((Invoke-Redis @('GET', "seckill:stock:$VoucherId")) -split "`r`n")[-1]
if ($redisStockRaw -eq '$-1') { $redisStock = -1 } else { $redisStock = [int]$redisStockRaw.TrimStart('$') }

$pendingRaw = ((Invoke-Redis @('XPENDING', 'stream.orders', 'g1')) -split "`r`n")
$pending = 0
if ($pendingRaw.Count -ge 2) { $pending = [int]($pendingRaw[1].TrimStart(':')) }

Write-Host "  db_stock=$dbStock  orders=$orders  dups=$dups  redis_stock=$redisStock  pending=$pending"

# ---------- 5. build dashboard data ----------
Step 5 "build dashboard data"
& (Join-Path $RootDir 'jmeter\gen-dashboard.ps1') -Jtl $Jtl -RunId $runId -Threads $Threads `
    -InitialStock $Stock -RedisStock $redisStock -DbStock $dbStock `
    -Orders $orders -Duplicates $dups -Pending $pending | Out-Null
Write-Host "  done" -ForegroundColor Green

# ---------- 5.5 record into MySQL (enterprise-style artifact) ----------
Step "5.5" "record run into MySQL (benchmark_run / benchmark_sql)"

function Esc([string]$v) {
    if ([string]::IsNullOrEmpty($v)) { return '' }
    return (($v -replace '\\', '\\') -replace "'", "''")
}

$dash = Get-Content (Join-Path $RootDir 'jmeter\dashboard\data.json') -Raw | ConvertFrom-Json
$branch = (@(& git rev-parse --abbrev-ref HEAD) -join '').Trim()
$commit = (@(& git rev-parse --short HEAD) -join '').Trim()

$insRun = "INSERT INTO benchmark_run(run_id,git_branch,git_commit,scenario,threads,stock,samples,errors,error_rate,avg_ms,p99_ms,qps,db_stock,db_orders,duplicates,pending,jtl_path) " +
    "VALUES ('$runId','$(Esc $branch)','$(Esc $commit)','$Threads threads',$Threads,$Stock," +
    "$($dash.summary.samples),$($dash.summary.errors),$($dash.summary.errorRate),$($dash.summary.avg),$($dash.summary.p99),$($dash.summary.throughput)," +
    "$dbStock,$orders,$dups,$pending,'$(Esc $Jtl)') " +
    "ON DUPLICATE KEY UPDATE samples=VALUES(samples), avg_ms=VALUES(avg_ms), p99_ms=VALUES(p99_ms), qps=VALUES(qps);"
& $MysqlExe "-u$DbUser" "-p$DbPass" $DbName -e $insRun 2>$null
Write-Host "  benchmark_run: $runId" -ForegroundColor Green

if (-not $NoSqlProfile) {
    $rows = & $MysqlExe "-u$DbUser" "-p$DbPass" -N -B -e "SELECT LEFT(REPLACE(DIGEST_TEXT,CHAR(10),' '),400), COUNT_STAR, ROUND(AVG_TIMER_WAIT/1e9,3), ROUND(SUM_TIMER_WAIT/1e9,3) FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME='$DbName' AND DIGEST_TEXT IS NOT NULL AND COUNT_STAR>0 ORDER BY COUNT_STAR DESC LIMIT 10;" 2>$null

    $vals = @()
    $show = @()
    foreach ($r in $rows) {
        $p = $r -split "`t"
        if ($p.Count -lt 4) { continue }
        $vals += "('$runId','$(Esc $p[0])',$($p[1]),$($p[2]),$($p[3]))"
        $show += [pscustomobject]@{ sql = $p[0]; cnt = [int]$p[1]; avg = [double]$p[2] }
    }
    if ($vals.Count -gt 0) {
        & $MysqlExe "-u$DbUser" "-p$DbPass" $DbName -e "INSERT INTO benchmark_sql(run_id,digest_text,exec_count,avg_ms,total_ms) VALUES $($vals -join ',');" 2>$null
    }

    Write-Host "  本轮 SQL 画像（Top $($show.Count)）:"
    foreach ($x in ($show | Select-Object -First 6)) {
        $t = if ($x.sql.Length -gt 58) { $x.sql.Substring(0, 58) } else { $x.sql }
        Write-Host ("    {0,-60} {1,6} 次  {2,8:N1} ms" -f $t, $x.cnt, $x.avg)
    }
}

# ---------- summary ----------
Write-Host ""
Write-Host ("=" * 64)
Write-Host "SUMMARY"
Write-Host ("=" * 64)
Write-Host ("  threads     : $Threads")
Write-Host ("  db_stock    : $dbStock      (expect 0)")
Write-Host ("  orders      : $orders      (expect $Stock)")
Write-Host ("  duplicates  : $dups      (expect 0)")
Write-Host ("  redis_stock : $redisStock      (expect 0)")
Write-Host ("  pending     : $pending      (expect 0)")
Write-Host ("  wall time   : {0:N1} s" -f $sw.Elapsed.TotalSeconds)
Write-Host ""
Write-Host "  dashboard : http://localhost:8080/dashboard/"
Write-Host "  jmeter    : http://localhost:8080/jmeter/"
Write-Host ("=" * 64)

$expectOrders = [Math]::Min($Threads, $Stock)
$consistent = ($orders -eq $expectOrders) -and ($dups -eq 0) -and ($pending -eq 0) -and ($dbStock -eq ($Stock - $expectOrders))
if ($consistent) {
    Write-Host "  RESULT: PASS - no oversell, no duplicate, no lost order" -ForegroundColor Green
} else {
    Write-Host "  RESULT: CHECK - data is NOT consistent, investigate above" -ForegroundColor Yellow
}
