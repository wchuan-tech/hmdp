# ============================================================
# xiangli 业务表数据重构（数据库 + Redis）
#
# 用法：
#   pwsh -File tools\rebuild-business-data.ps1
#   pwsh -File tools\rebuild-business-data.ps1 -SkipBackup
#   pwsh -File tools\rebuild-business-data.ps1 -SkipRedis
#   pwsh -File tools\rebuild-business-data.ps1 -SkipDb        # 只按当前库重建 Redis
#
# 作用：
#   1. 备份 tb_blog / tb_blog_comments / tb_follow / tb_user_info /
#      tb_sign / tb_voucher / tb_seckill_voucher / tb_voucher_order；
#   2. 执行 tools/sql/rebuild-business-data.sql，重建上述业务表；
#   3. 清理并重建 Redis：shop:geo:*、blog:liked:*、follows:*、feed:*、
#      sign:*、seckill:stock:*、seckill:order:*，并清理 cache:shop:*。
#
# 保留 tb_user、tb_shop、tb_shop_type、benchmark_*。
# ============================================================

param(
    [string]$MysqlExe = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe',
    [string]$MysqldumpExe = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqldump.exe',
    [string]$RedisCli = 'C:\develop\Redis\redis-cli.exe',
    [string]$DbUser = 'root',
    [string]$DbPass = 'root',
    [string]$DbName = 'xiangli',
    [string]$RedisHost = '127.0.0.1',
    [int]$RedisPort = 6379,
    [int]$RedisDb = 0,
    [switch]$SkipBackup,
    [switch]$SkipRedis,
    [switch]$SkipDb
)

$ErrorActionPreference = 'Stop'
$RootDir = if ($PSScriptRoot) { Split-Path $PSScriptRoot -Parent } else { (Get-Location).Path }
$SqlFile = Join-Path $PSScriptRoot 'sql\rebuild-business-data.sql'
$Tables = @(
    'tb_blog', 'tb_blog_comments', 'tb_follow', 'tb_user_info',
    'tb_sign', 'tb_voucher', 'tb_seckill_voucher', 'tb_voucher_order'
)

if (-not (Test-Path $SqlFile)) { throw "找不到 SQL 文件：$SqlFile" }
if (-not (Test-Path $MysqlExe)) { throw "找不到 mysql.exe：$MysqlExe" }
if (-not (Test-Path $RedisCli)) { throw "找不到 redis-cli.exe：$RedisCli" }

function Invoke-Db([string]$sql) {
    $output = & $MysqlExe "-u$DbUser" "-p$DbPass" --default-character-set=utf8mb4 -N -B $DbName -e $sql
    if ($LASTEXITCODE -ne 0) { throw "MySQL 执行失败：$sql" }
    return @($output)
}

function Invoke-Redis([string[]]$command) {
    $output = & $RedisCli -h $RedisHost -p $RedisPort -n $RedisDb @command
    if ($LASTEXITCODE -ne 0) { throw "Redis 命令失败：$($command -join ' ')" }
    return @($output)
}

function Clear-RedisPattern([string]$pattern) {
    $keys = @(Invoke-Redis @('--scan', '--pattern', $pattern))
    if ($keys.Count -eq 0) { return 0 }
    for ($i = 0; $i -lt $keys.Count; $i += 100) {
        $end = [Math]::Min($i + 99, $keys.Count - 1)
        $chunk = $keys[$i..$end]
        Invoke-Redis (@('del') + $chunk) | Out-Null
    }
    return $keys.Count
}

Write-Host ("=" * 64)
Write-Host "xiangli 业务表数据重构  数据库=$DbName"
Write-Host ("=" * 64)

if ($SkipDb) {
    Write-Host "[1] 跳过数据库重建（-SkipDb）"
} else {
    # ---------- 1. 备份 ----------
    if (-not $SkipBackup) {
        $timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
        $backup = Join-Path $RootDir "temp\business_before_refactor_$timestamp.sql"
        New-Item -ItemType Directory -Force (Split-Path $backup) | Out-Null
        Write-Host "[1] 备份业务表 -> $backup"
        & $MysqldumpExe "-u$DbUser" "-p$DbPass" --default-character-set=utf8mb4 `
            --no-create-info --complete-insert $DbName @Tables > $backup
        if ($LASTEXITCODE -ne 0) { throw "mysqldump 备份失败" }
        Write-Host ("    备份文件 {0:N0} 字节" -f (Get-Item $backup).Length)
    } else {
        Write-Host "[1] 跳过备份（-SkipBackup）"
    }

    # ---------- 2. 重建数据库 ----------
    Write-Host "[2] 执行 SQL：$SqlFile"
    & $MysqlExe "-u$DbUser" "-p$DbPass" --default-character-set=utf8mb4 $DbName `
        -e "source $($SqlFile -replace '\\', '/')"
    if ($LASTEXITCODE -ne 0) { throw "SQL 执行失败" }
}

if ($SkipRedis) {
    Write-Host "[3] 跳过 Redis 重建（-SkipRedis）"
    exit 0
}

# ---------- 3. 重建 Redis ----------
Write-Host "[3] 清理旧 Redis 数据"
foreach ($pattern in @('blog:liked:*', 'follows:*', 'feed:*', 'sign:*', 'cache:shop:*')) {
    $count = Clear-RedisPattern $pattern
    Write-Host ("    {0} -> 删除 {1} 个 key" -f $pattern, $count)
}

Write-Host "[4] 重建点赞 ZSet（blog:liked:*）"
$demoUsers = @()
foreach ($line in (Invoke-Db "SELECT id FROM tb_user WHERE id BETWEEN 1 AND 50 ORDER BY id")) {
    if ($line -match '^\d+$') { $demoUsers += [long]$line }
}
if ($demoUsers.Count -eq 0) { throw "没有可用于生成点赞的用户" }

$likeKeys = 0
foreach ($line in (Invoke-Db "SELECT id, liked, UNIX_TIMESTAMP(create_time) FROM tb_blog ORDER BY id")) {
    if (-not $line) { continue }
    $parts = $line -split "`t"
    if ($parts.Count -lt 3) { continue }
    $blogId = $parts[0]
    $liked = [int]$parts[1]
    if ($liked -le 0) { continue }
    $baseScore = [long]$parts[2] * 1000
    $start = [int]$blogId % $demoUsers.Count
    $cmd = @('zadd', "blog:liked:$blogId")
    for ($i = 0; $i -lt $liked; $i++) {
        $member = $demoUsers[($start + $i) % $demoUsers.Count]
        $cmd += [string]($baseScore + $i)
        $cmd += [string]$member
    }
    Invoke-Redis $cmd | Out-Null
    $likeKeys++
}
Write-Host "    已写入 $likeKeys 篇笔记的点赞"

Write-Host "[5] 重建关注集合与 Feed（follows:* / feed:*）"
$followGroups = @{}
foreach ($line in (Invoke-Db "SELECT user_id, GROUP_CONCAT(follow_user_id ORDER BY follow_user_id) FROM tb_follow GROUP BY user_id")) {
    if (-not $line) { continue }
    $parts = $line -split "`t"
    if ($parts.Count -lt 2) { continue }
    $followGroups[$parts[0]] = @($parts[1] -split ',')
}
foreach ($userId in $followGroups.Keys) {
    $cmd = @('sadd', "follows:$userId") + $followGroups[$userId]
    Invoke-Redis $cmd | Out-Null
}
Write-Host "    已写入 $($followGroups.Count) 个用户的关注集合"

$feedGroups = @{}
foreach ($line in (Invoke-Db @"
SELECT f.user_id, b.id, UNIX_TIMESTAMP(b.create_time)
FROM tb_follow f
JOIN tb_blog b ON b.user_id = f.follow_user_id
ORDER BY f.user_id, b.id
"@)) {
    if (-not $line) { continue }
    $parts = $line -split "`t"
    if ($parts.Count -lt 3) { continue }
    $follower = $parts[0]
    if (-not $feedGroups.ContainsKey($follower)) {
        $feedGroups[$follower] = New-Object System.Collections.ArrayList
    }
    [void]$feedGroups[$follower].Add([long]$parts[2] * 1000)
    [void]$feedGroups[$follower].Add($parts[1])
}
foreach ($userId in $feedGroups.Keys) {
    $cmd = @('zadd', "feed:$userId") + $feedGroups[$userId]
    Invoke-Redis $cmd | Out-Null
}
Write-Host "    已写入 $($feedGroups.Count) 个用户的 Feed"

Write-Host "[6] 重建签到位图（sign:{userId}:yyyyMM）"
$month = (Get-Date).ToString('yyyyMM')
$signUsers = 0
foreach ($line in (Invoke-Db "SELECT user_id, COUNT(*) FROM tb_sign WHERE year=YEAR(NOW()) AND month=MONTH(NOW()) GROUP BY user_id")) {
    if (-not $line) { continue }
    $parts = $line -split "`t"
    if ($parts.Count -lt 2) { continue }
    $userId = $parts[0]
    $days = [int]$parts[1]
    if ($days -le 0 -or $days -gt 31) { continue }
    $value = [long]([Math]::Pow(2, $days)) - 1
    Invoke-Redis @('bitfield', "sign:$userId`:$month", 'set', "u$days", '0', [string]$value) | Out-Null
    $signUsers++
}
Write-Host "    已写入 $signUsers 个用户的签到位图"

Write-Host "[7] 重建秒杀库存与下单集合（seckill:stock:* / seckill:order:*）"
foreach ($pattern in @('seckill:stock:*', 'seckill:order:*')) {
    $count = Clear-RedisPattern $pattern
    Write-Host ("    {0} -> 删除 {1} 个 key" -f $pattern, $count)
}

$stockKeys = 0
foreach ($line in (Invoke-Db "SELECT voucher_id, stock FROM tb_seckill_voucher")) {
    if (-not $line) { continue }
    $parts = $line -split "`t"
    if ($parts.Count -lt 2) { continue }
    Invoke-Redis @('set', "seckill:stock:$($parts[0])", $parts[1]) | Out-Null
    $stockKeys++
}
Write-Host "    已写入 $stockKeys 个秒杀券库存"

$orderKeys = 0
foreach ($line in (Invoke-Db @"
SELECT o.voucher_id, o.user_id
FROM tb_voucher_order o
JOIN tb_seckill_voucher sv ON sv.voucher_id = o.voucher_id
WHERE o.status NOT IN (4, 6)
ORDER BY o.voucher_id, o.user_id
"@)) {
    if (-not $line) { continue }
    $parts = $line -split "`t"
    if ($parts.Count -lt 2) { continue }
    Invoke-Redis @('sadd', "seckill:order:$($parts[0])", $parts[1]) | Out-Null
    $orderKeys++
}
Write-Host "    已写入 $orderKeys 条秒杀下单用户记录"

Write-Host "[8] 重建店铺 GEO 索引（shop:geo:*）"
$geoKeys = Clear-RedisPattern 'shop:geo:*'
Write-Host ("    shop:geo:* -> 删除 {0} 个 key" -f $geoKeys)
$geoCount = 0
foreach ($line in (Invoke-Db "SELECT id, type_id, x, y FROM tb_shop WHERE x > 0 AND y > 0 ORDER BY type_id, id")) {
    if (-not $line) { continue }
    $parts = $line -split "`t"
    if ($parts.Count -lt 4) { continue }
    Invoke-Redis @('geoadd', "shop:geo:$($parts[1])", $parts[2], $parts[3], $parts[0]) | Out-Null
    $geoCount++
}
Write-Host "    已写入 $geoCount 条店铺坐标"

Write-Host ""
Write-Host "完成。建议继续验证："
Write-Host "  mysql -uroot -proot -t xiangli -e `"SELECT COUNT(*) FROM tb_blog;`""
Write-Host "  redis-cli zcard blog:liked:1"
Write-Host "  redis-cli scard follows:1"
Write-Host "  redis-cli zcard feed:1"
Write-Host "  redis-cli zcard shop:geo:1"
