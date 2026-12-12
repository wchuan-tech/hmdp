# ============================================================
# xiangli 全表主键重编号（数据库 + Redis）
#
# 用法：
#   pwsh -File tools\renumber-all-ids.ps1
#   pwsh -File tools\renumber-all-ids.ps1 -SkipBackup
#   pwsh -File tools\renumber-all-ids.ps1 -SkipRedis
#
# 作用：
#   1. 全库备份到 temp/before_renumber_<时间戳>.sql；
#   2. 执行 tools/sql/renumber-all-ids.sql，把所有 id 改成从 1 连续递增；
#   3. 用 tmp_user_map 更新 Redis login:token:* 里的用户 id；
#   4. 调用 rebuild-business-data.ps1 -SkipDb 重建 GEO、点赞、关注、Feed、
#      签到、秒杀库存等派生数据；
#   5. 删除 tmp_* 映射表并输出校验结果。
#
# 注意：重编号会改变用户 id，已登录 token 会被同步改写；执行前建议停写。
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
    [switch]$SkipRedis
)

$ErrorActionPreference = 'Stop'
$RootDir = if ($PSScriptRoot) { Split-Path $PSScriptRoot -Parent } else { (Get-Location).Path }
$SqlFile = Join-Path $PSScriptRoot 'sql\renumber-all-ids.sql'
$ChildScript = Join-Path $PSScriptRoot 'rebuild-business-data.ps1'
$Maps = @(
    'tmp_shop_map', 'tmp_blog_map', 'tmp_comment_map', 'tmp_user_map',
    'tmp_order_map', 'tmp_bench_run_map', 'tmp_bench_sql_map'
)

if (-not (Test-Path $SqlFile)) { throw "找不到 SQL 文件：$SqlFile" }
if (-not (Test-Path $ChildScript)) { throw "找不到 Redis 重建脚本：$ChildScript" }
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

Write-Host ("=" * 64)
Write-Host "xiangli 全表主键重编号  数据库=$DbName"
Write-Host ("=" * 64)

# ---------- 1. 全库备份 ----------
if (-not $SkipBackup) {
    $timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $backup = Join-Path $RootDir "temp\before_renumber_$timestamp.sql"
    New-Item -ItemType Directory -Force (Split-Path $backup) | Out-Null
    Write-Host "[1] 全库备份 -> $backup"
    & $MysqldumpExe "-u$DbUser" "-p$DbPass" --default-character-set=utf8mb4 `
        --single-transaction --complete-insert $DbName > $backup
    if ($LASTEXITCODE -ne 0) { throw "mysqldump 全库备份失败" }
    Write-Host ("    备份文件 {0:N0} 字节" -f (Get-Item $backup).Length)
} else {
    Write-Host "[1] 跳过备份（-SkipBackup）"
}

# ---------- 2. 执行重编号 SQL，映射表留在库里 ----------
Write-Host "[2] 执行 SQL：$SqlFile"
& $MysqlExe "-u$DbUser" "-p$DbPass" --default-character-set=utf8mb4 $DbName `
    -e "source $($SqlFile -replace '\\', '/')"
if ($LASTEXITCODE -ne 0) { throw "重编号 SQL 执行失败" }

if (-not $SkipRedis) {
    # ---------- 3. 同步 login:token 里的用户 id ----------
    Write-Host "[3] 同步 Redis 登录 token 的用户 id"
    $userMap = @{}
    foreach ($line in (Invoke-Db "SELECT old_id, new_id FROM tmp_user_map ORDER BY old_id")) {
        if (-not $line) { continue }
        $parts = $line -split "`t"
        if ($parts.Count -lt 2) { continue }
        $userMap[$parts[0]] = $parts[1]
    }
    Write-Host "    用户映射 $($userMap.Count) 条"

    $tokenKeys = @(Invoke-Redis @('--scan', '--pattern', 'login:token:*'))
    $updated = 0
    $skipped = 0
    foreach ($key in $tokenKeys) {
        $old = (Invoke-Redis @('hget', $key, 'id') | Select-Object -First 1)
        if (-not $old) { $skipped++; continue }
        $old = ([string]$old).Trim()
        if (-not $userMap.ContainsKey($old)) { $skipped++; continue }
        Invoke-Redis @('hset', $key, 'id', $userMap[$old]) | Out-Null
        $updated++
    }
    Write-Host "    更新 $updated 个 token，跳过 $skipped 个"

    # ---------- 4. 按新 id 重建派生 Redis ----------
    Write-Host "[4] 按新 id 重建 Redis 派生数据"
    & pwsh -NoProfile -File $ChildScript -SkipDb -SkipBackup `
        -DbName $DbName -DbUser $DbUser -DbPass $DbPass `
        -MysqlExe $MysqlExe -MysqldumpExe $MysqldumpExe -RedisCli $RedisCli `
        -RedisHost $RedisHost -RedisPort $RedisPort -RedisDb $RedisDb
    if ($LASTEXITCODE -ne 0) { throw "Redis 派生数据重建失败，tmp_* 映射表已保留，可排查后重试" }
} else {
    Write-Host "[3] 跳过 Redis 同步（-SkipRedis）"
}

# ---------- 5. 清理映射表 ----------
Write-Host "[5] 删除 tmp_* 映射表"
$dropSql = ($Maps | ForEach-Object { "DROP TABLE IF EXISTS $_;" }) -join ' '
& $MysqlExe "-u$DbUser" "-p$DbPass" --default-character-set=utf8mb4 $DbName -e $dropSql
if ($LASTEXITCODE -ne 0) { throw "删除映射表失败" }

# ---------- 6. 校验 ----------
Write-Host "[6] 主键校验"
$checkSql = @"
SELECT 'tb_shop' AS table_name, MIN(id) AS min_id, MAX(id) AS max_id, COUNT(*) AS rows_count FROM tb_shop
UNION ALL SELECT 'tb_shop_type', MIN(id), MAX(id), COUNT(*) FROM tb_shop_type
UNION ALL SELECT 'tb_user', MIN(id), MAX(id), COUNT(*) FROM tb_user
UNION ALL SELECT 'tb_blog', MIN(id), MAX(id), COUNT(*) FROM tb_blog
UNION ALL SELECT 'tb_blog_comments', MIN(id), MAX(id), COUNT(*) FROM tb_blog_comments
UNION ALL SELECT 'tb_follow', MIN(id), MAX(id), COUNT(*) FROM tb_follow
UNION ALL SELECT 'tb_sign', MIN(id), MAX(id), COUNT(*) FROM tb_sign
UNION ALL SELECT 'tb_voucher', MIN(id), MAX(id), COUNT(*) FROM tb_voucher
UNION ALL SELECT 'tb_voucher_order', MIN(id), MAX(id), COUNT(*) FROM tb_voucher_order
UNION ALL SELECT 'benchmark_run', MIN(id), MAX(id), COUNT(*) FROM benchmark_run
UNION ALL SELECT 'benchmark_sql', MIN(id), MAX(id), COUNT(*) FROM benchmark_sql;
"@
& $MysqlExe "-u$DbUser" "-p$DbPass" --default-character-set=utf8mb4 -t $DbName -e $checkSql

Write-Host ""
Write-Host "完成。建议继续验证："
Write-Host "  Invoke-RestMethod 'http://127.0.0.1:8081/shop/1'"
Write-Host "  Invoke-RestMethod 'http://127.0.0.1:8081/blog/hot?current=1'"
Write-Host "  redis-cli zcard shop:geo:1"
Write-Host "  redis-cli zcard blog:liked:1"
