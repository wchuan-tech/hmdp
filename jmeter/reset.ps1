# Reset test environment for the seckill A/B comparison.
#
# Usage:
#   pwsh -File .\jmeter\reset.ps1 -Mode before
#   pwsh -File .\jmeter\reset.ps1 -Mode after
#   pwsh -File .\jmeter\reset.ps1 -Mode before -Stock 200 -VoucherId 15
#
# NOTE: this file is intentionally ASCII-only, because Windows PowerShell 5.1
# reads .ps1 without BOM as ANSI and would corrupt any Chinese text in it.

param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('before', 'after')]
    [string]$Mode,

    [long]$VoucherId = 14,
    [int]$Stock = 100,

    [string]$MysqlExe = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe',
    [string]$DbUser = 'root',
    [string]$DbPass = 'root',
    [string]$DbName = 'xiangli',

    [string]$RedisHost = '127.0.0.1',
    [int]$RedisPort = 6379
)

$ErrorActionPreference = 'Stop'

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

function Invoke-Sql {
    param([string]$Sql, [switch]$AllowFailure)
    & $MysqlExe "-u$DbUser" "-p$DbPass" $DbName -N -B -e $Sql
    if ($LASTEXITCODE -ne 0 -and -not $AllowFailure) {
        throw "SQL failed: $Sql"
    }
}

function Trim-Reply {
    param([string]$Reply)
    if ([string]::IsNullOrWhiteSpace($Reply)) { return 'n/a' }
    $last = ($Reply -split "`r`n")[-1]
    if ($last -eq '$-1') { return 'missing' }
    return $last.TrimStart('$').TrimStart(':')
}

Write-Host ("=" * 64)
Write-Host "RESET test environment   mode=$Mode  voucher=$VoucherId  stock=$Stock"
Write-Host ("=" * 64)

# ---------- 1. unique index ----------
if ($Mode -eq 'before') {
    Invoke-Sql "ALTER TABLE tb_voucher_order DROP INDEX uk_user_voucher;" -AllowFailure
    Write-Host "[1/4] unique index uk_user_voucher DROPPED (before-version allows duplicate orders)"
} else {
    Invoke-Sql "ALTER TABLE tb_voucher_order ADD UNIQUE KEY uk_user_voucher (user_id, voucher_id);" -AllowFailure
    Write-Host "[1/4] unique index uk_user_voucher ENSURED (idempotency guard)"
}

# ---------- 2. delete orders ----------
Invoke-Sql "DELETE FROM tb_voucher_order WHERE voucher_id = $VoucherId; SELECT CONCAT('  deleted_orders = ', ROW_COUNT());"
Write-Host "[2/4] old orders removed"

# ---------- 3. reset DB stock ----------
Invoke-Sql "UPDATE tb_seckill_voucher SET stock = $Stock WHERE voucher_id = $VoucherId;"
Write-Host "[3/4] db stock reset to $Stock"

# ---------- 4. redis ----------
Invoke-Redis @('DEL', "seckill:order:$VoucherId") | Out-Null
Invoke-Redis @('DEL', 'stream.orders') | Out-Null
if ($Mode -eq 'after') {
    Invoke-Redis @('SET', "seckill:stock:$VoucherId", "$Stock") | Out-Null
    Write-Host "[4/4] redis warmed: stock=$Stock, order set and stream cleared"
} else {
    Invoke-Redis @('DEL', "seckill:stock:$VoucherId") | Out-Null
    Write-Host "[4/4] redis cleared (before-version does not read redis)"
}

# ---------- verify ----------
$redisStock = Trim-Reply (Invoke-Redis @('GET', "seckill:stock:$VoucherId"))
$redisUsers = Trim-Reply (Invoke-Redis @('SCARD', "seckill:order:$VoucherId"))
$streamLen = Trim-Reply (Invoke-Redis @('XLEN', 'stream.orders'))

Write-Host ""
Write-Host ("-" * 64)
Write-Host "RESULT"
Write-Host ("-" * 64)
Invoke-Sql "SELECT CONCAT('  db_stock        = ', stock) FROM tb_seckill_voucher WHERE voucher_id = $VoucherId;"
Invoke-Sql "SELECT CONCAT('  db_orders       = ', COUNT(*)) FROM tb_voucher_order WHERE voucher_id = $VoucherId;"
Invoke-Sql "SELECT CONCAT('  unique_index    = ', IF(COUNT(*) > 0, 'yes', 'no')) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='$DbName' AND TABLE_NAME='tb_voucher_order' AND INDEX_NAME='uk_user_voucher';"
Write-Host ("  redis_stock     = $redisStock")
Write-Host ("  redis_buyers    = $redisUsers")
Write-Host ("  stream_len      = $streamLen")
Write-Host ("-" * 64)

if ($Mode -eq 'before') {
    Write-Host ""
    Write-Host "NEXT:" -ForegroundColor Cyan
    Write-Host "  1) git checkout demo/before"
    Write-Host "  2) mvn -DskipTests clean compile    (or Rebuild in IDEA)"
    Write-Host "  3) IDEA: Stop -> Run"
    Write-Host "  4) JMeter: click Clear, wait # Samples = 0, then Start"
    Write-Host "  Expect: db stock goes NEGATIVE, orders > $Stock, stream stays 0"
} else {
    Write-Host ""
    Write-Host "NEXT:" -ForegroundColor Cyan
    Write-Host "  1) git checkout feature/spring-boot-3"
    Write-Host "  2) mvn -DskipTests clean compile    (or Rebuild in IDEA)"
    Write-Host "  3) IDEA: Stop -> Run"
    Write-Host "  4) JMeter: click Clear, wait # Samples = 0, then Start"
    Write-Host "  Expect: db stock 0, orders = $Stock, redis stock 0, PEL = 0"
}
