# 秒杀并发测试脚本（不依赖 JMeter）
#
# 用法：
#   # 1) 预热库存并跑 500 并发（第一次测试必须带 -Preheat，否则 Redis 里没有库存 key，全部返回“库存不足”）
#   pwsh -File .\jmeter\seckill-test.ps1 -VoucherId 14 -Stock 89 -Preheat -Threads 500
#
#   # 2) 只发 3 个请求，验证脚本本身是否正常
#   pwsh -File .\jmeter\seckill-test.ps1 -VoucherId 14 -DryRun
#
#   # 3) 不预热，直接打已有的库存
#   pwsh -File .\jmeter\seckill-test.ps1 -VoucherId 14 -Threads 200
#
# 注意：每成功一单都会真实扣 Redis 库存并异步落库，测完请对账。

param(
    [string]$Csv = "C:\develop\Git\Reposity\hmdp\hm-dianping\target\tokens.csv",
    [long]$VoucherId = 14,
    [int]$Threads = 500,
    [string]$BaseUrl = "http://127.0.0.1:8081",
    [int]$TimeoutSec = 15,
    [string]$RedisHost = "127.0.0.1",
    [int]$RedisPort = 6379,
    [int]$Stock = 0,
    [switch]$Preheat,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'

# ---------------- Redis 最小客户端（只用于预热和回读，避免依赖 redis-cli） ----------------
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
        Start-Sleep -Milliseconds 80
        $read = New-Object byte[] 8192
        $size = $stream.Read($read, 0, 8192)
        return [System.Text.Encoding]::UTF8.GetString($read, 0, $size).Trim()
    } finally {
        $client.Close()
    }
}

function ConvertFrom-RedisReply {
    param([string]$Reply)
    if ([string]::IsNullOrWhiteSpace($Reply) -or $Reply -eq '$-1') { return '不存在' }
    $parts = $Reply -split "`r`n"
    return $parts[$parts.Count - 1]
}

# ---------------- 读取 token ----------------
if (-not (Test-Path $Csv)) {
    Write-Host "找不到 token 文件：$Csv" -ForegroundColor Red
    Write-Host "先跑一次 HmDianPingApplicationTests#prepareSeckillUsers 生成。" -ForegroundColor Yellow
    exit 1
}

$tokens = @(Get-Content $Csv | Where-Object { $_.Trim() } | ForEach-Object { $_.Trim() })
if ($tokens.Count -eq 0) {
    Write-Host "token 文件是空的：$Csv" -ForegroundColor Red
    exit 1
}

$total = if ($DryRun) { [Math]::Min(3, $tokens.Count) } else { [Math]::Min($Threads, $tokens.Count) }
if ($total -lt $Threads -and -not $DryRun) {
    Write-Host "只有 $($tokens.Count) 个 token，本次按 $total 并发执行" -ForegroundColor Yellow
}

# ---------------- 预热库存 ----------------
if ($Preheat) {
    if ($Stock -le 0) {
        Write-Host "-Preheat 需要同时指定 -Stock（例如 -Stock 89）" -ForegroundColor Red
        exit 1
    }
    $setResult = Invoke-Redis @('SET', "seckill:stock:$VoucherId", "$Stock")
    $delResult = Invoke-Redis @('DEL', "seckill:order:$VoucherId")
    Write-Host "预热完成：seckill:stock:$VoucherId = $Stock（$setResult），已清空已购用户集合（$delResult）" -ForegroundColor Green
}

$before = Invoke-Redis @('GET', "seckill:stock:$VoucherId")
if ($before -eq '$-1') {
    Write-Host ""
    Write-Host "警告：Redis 里没有 seckill:stock:$VoucherId，Lua 会按库存 0 处理，所有请求都会返回“库存不足”。" -ForegroundColor Yellow
    Write-Host "      请加 -Preheat -Stock <初始库存> 参数，或手工执行：" -ForegroundColor Yellow
    Write-Host "      C:\develop\Redis\redis-cli.exe SET seckill:stock:$VoucherId 89" -ForegroundColor Yellow
    Write-Host ""
}

$url = "$BaseUrl/voucher-order/seckill/$VoucherId"
Write-Host "目标：POST $url"
Write-Host "并发：$total   token：$($tokens.Count) 个"
Write-Host ("-" * 60)

# ---------------- 并发发压 ----------------
$handler = [System.Net.Http.HttpClientHandler]::new()
$handler.UseProxy = $false
$handler.MaxConnectionsPerServer = 1000
$client = [System.Net.Http.HttpClient]::new($handler)
$client.Timeout = [TimeSpan]::FromSeconds($TimeoutSec)

$sw = [System.Diagnostics.Stopwatch]::StartNew()
$tasks = [System.Collections.Generic.List[System.Threading.Tasks.Task[System.Net.Http.HttpResponseMessage]]]::new()

for ($i = 0; $i -lt $total; $i++) {
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::Post, $url)
    $request.Headers.Add('authorization', $tokens[$i])
    $tasks.Add($client.SendAsync($request))
}

try {
    [System.Threading.Tasks.Task]::WaitAll($tasks.ToArray())
} catch {
    Write-Host "部分请求失败：$($_.Exception.Message)" -ForegroundColor Yellow
}
$sw.Stop()

# ---------------- 统计 ----------------
$ok = 0
$soldOut = 0
$duplicated = 0
$failed = 0
$orderIds = [System.Collections.Generic.List[string]]::new()

foreach ($task in $tasks) {
    if ($task.Status -ne [System.Threading.Tasks.TaskStatus]::RanToCompletion) {
        $failed++
        continue
    }
    $response = $task.Result
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    $status = [int]$response.StatusCode
    if ($body -match '"success":\s*true') {
        $ok++
        if ($body -match '"data":\s*(\d+)') { $orderIds.Add($Matches[1]) }
    } elseif ($body -match '库存不足') {
        $soldOut++
    } elseif ($body -match '重复下单') {
        $duplicated++
    } else {
        $failed++
        if ($failed -le 3) { Write-Host "异常响应 [$status] $body" -ForegroundColor DarkYellow }
    }
    $response.Dispose()
}
$client.Dispose()

$seconds = [Math]::Max($sw.Elapsed.TotalSeconds, 0.001)
$after = Invoke-Redis @('GET', "seckill:stock:$VoucherId")
$beforeText = ConvertFrom-RedisReply $before
$afterText = ConvertFrom-RedisReply $after

Write-Host ("-" * 60)
Write-Host ("耗时        : {0:N2} s" -f $seconds)
Write-Host ("吞吐        : {0:N0} 请求/秒" -f ($total / $seconds))
Write-Host "抢购成功    : $ok" -ForegroundColor Green
Write-Host "库存不足    : $soldOut"
Write-Host "重复下单    : $duplicated"
Write-Host "其他失败    : $failed" -ForegroundColor $(if ($failed -gt 0) { 'Red' } else { 'Gray' })
Write-Host "Redis 库存  : 前 $beforeText → 后 $afterText"
Write-Host ("-" * 60)

if ($orderIds.Count -gt 0) {
    Write-Host "订单号示例（前 5 个）:"
    $orderIds | Select-Object -First 5 | ForEach-Object { "  $_" }
}

Write-Host ""
Write-Host "注意：接口返回成功只代表「Redis 抢到了」，落库是异步的。" -ForegroundColor Cyan
Write-Host "      对账请等 2 秒后核对下面三处：" -ForegroundColor Cyan
Write-Host "  MySQL : SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id = $VoucherId;"
Write-Host "  PEL   : C:\develop\Redis\redis-cli.exe XPENDING stream.orders g1   （稳态应为 0）"
Write-Host "  对账  : 初始库存 - Redis库存 == DB 订单数，说明没有漏单、没有超卖"
