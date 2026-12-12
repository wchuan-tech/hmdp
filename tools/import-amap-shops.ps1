# 从高德地图 POI 接口导入真实店铺数据到 tb_shop
#
# 用法：
#   pwsh -File tools\import-amap-shops.ps1 -Key <高德Key> -City 桂林
#   pwsh -File tools\import-amap-shops.ps1 -Key <高德Key> -City 桂林 -ClearOld -DownloadImages
#   pwsh -File tools\import-amap-shops.ps1 -SampleFile tools\sample-pois.json -DryRun   # 离线自测
#
# 高德 Key 申请：https://console.amap.com/dev/key/app  （个人开发者免费，选「Web服务」）
#
# 说明：
#   - 只插入 tb_shop，不碰分类（分类沿用 tb_shop_type 里已有的 1~10）
#   - area 字段统一写成「桂林·象山区」这种格式，可用 -ClearOld 清理上一次导入的数据
#   - score 存的是「评分×10」（3.7分 → 37），与前端 /10 显示保持一致

param(
    [string]$Key = '',
    [string]$City = '桂林',
    [int]$PerType = 6,

    [switch]$ClearOld,
    [switch]$DryRun,
    [switch]$DownloadImages,

    [string]$SampleFile = '',

    [string]$MysqlExe = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe',
    [string]$DbUser = 'root',
    [string]$DbPass = 'root',
    [string]$DbName = 'xiangli',

    [string]$WebRoot = 'nginx-1.18.0\html\xiangli'
)

$ErrorActionPreference = 'Stop'
$RootDir = if ($PSScriptRoot) { Split-Path $PSScriptRoot -Parent } else { (Get-Location).Path }

# 关键词 -> tb_shop_type.id
$TYPE_MAP = @(
    @{ id = 1;  kw = '美食' },
    @{ id = 2;  kw = 'KTV' },
    @{ id = 3;  kw = '美发' },
    @{ id = 10; kw = '美甲' },
    @{ id = 5;  kw = '足疗按摩' },
    @{ id = 6;  kw = '美容SPA' },
    @{ id = 7;  kw = '亲子游乐' },
    @{ id = 8;  kw = '酒吧' },
    @{ id = 9;  kw = '轰趴馆' },
    @{ id = 4;  kw = '健身' }
)

function S($v) {
    if ($null -eq $v) { return '' }
    if ($v -is [array]) { if ($v.Count -eq 0) { return '' } else { return [string]$v[0] } }
    return [string]$v
}

function SqlEsc([string]$v) {
    if ($null -eq $v) { return '' }
    return ($v -replace '\\', '\\\\') -replace "'", "''"
}

function Get-AmapPois([string]$keyword, [int]$typeId) {
    $url = 'https://restapi.amap.com/v3/place/text?key={0}&keywords={1}&city={2}&citylimit=true&offset=25&page=1&extensions=all' -f
        [uri]::EscapeDataString($Key), [uri]::EscapeDataString($keyword), [uri]::EscapeDataString($City)
    $resp = Invoke-RestMethod -Uri $url -TimeoutSec 20

    # 注意括号：S $resp.status 必须整体加括号再比较，否则 -ne '1' 会被当成 S 的参数
    $status = S $resp.status
    if ($status -ne '1') {
        throw ("高德接口返回错误：status=$status info=" + (S $resp.info) + " infocode=" + (S $resp.infocode))
    }
    return @($resp.pois)
}

# 直接用 RESP 协议跟 Redis 说话，避免依赖 redis-cli
function Invoke-Redis {
    param([string[]]$Command, [string]$RedisHost = '127.0.0.1', [int]$RedisPort = 6379)
    $client = [System.Net.Sockets.TcpClient]::new($RedisHost, $RedisPort)
    try {
        $stream = $client.GetStream()
        $payload = "*$($Command.Count)`r`n"
        foreach ($arg in $Command) {
            $bytes = [System.Text.Encoding]::UTF8.GetBytes($arg)
            $payload += "`$$($bytes.Length)`r`n$arg`r`n"
        }
        $buf = [System.Text.Encoding]::UTF8.GetBytes($payload)
        $stream.Write($buf, 0, $buf.Length)
        $stream.Flush()
        Start-Sleep -Milliseconds 80
        $read = New-Object byte[] 8192
        $n = $stream.Read($read, 0, 8192)
        return [System.Text.Encoding]::UTF8.GetString($read, 0, $n).Trim()
    } finally {
        $client.Close()
    }
}

function Convert-Poi($p, [int]$typeId) {
    $name = S $p.name
    if (-not $name) { return $null }

    $loc = S $p.location
    $parts = $loc -split ','
    $lng = if ($parts.Count -ge 2) { [double]$parts[0] } else { 0.0 }
    $lat = if ($parts.Count -ge 2) { [double]$parts[1] } else { 0.0 }

    $rating = S $p.biz_ext.rating
    $score = if ($rating -match '^\d+(\.\d+)?$') { [int][math]::Round([double]$rating * 10) } else { 45 }

    $cost = S $p.biz_ext.cost
    $avg = if ($cost -match '^\d+(\.\d+)?$') { [int][math]::Round([double]$cost) } else { 60 }

    $adname = S $p.adname
    $area = if ($adname) { "$City·$adname" } else { $City }

    $addr = S $p.address
    if (-not $addr) { $addr = $area }

    $open = S $p.business.opentime
    if (-not $open) { $open = '09:00-22:00' }
    if ($open.Length -gt 32) { $open = $open.Substring(0, 32) }

    $photos = @()
    if ($p.photos) { $photos = @($p.photos | ForEach-Object { S $_.url } | Where-Object { $_ }) }
    $images = ($photos | Select-Object -First 3) -join ','

    return [pscustomobject]@{
        name       = $name
        type_id    = $typeId
        images     = $images
        area       = $area
        address    = $addr
        x          = $lng
        y          = $lat
        avg_price  = $avg
        score      = $score
        open_hours = $open
    }
}

Write-Host ("=" * 64)
Write-Host ("导入店铺  城市=$City  每类=$PerType  " + $(if ($DryRun) { '[演练模式]' } else { '[写入数据库]' }))
Write-Host ("=" * 64)

$rows = @()

if ($SampleFile) {
    $path = if ([System.IO.Path]::IsPathRooted($SampleFile)) { $SampleFile } else { Join-Path $RootDir $SampleFile }
    Write-Host "[1] 读取本地样例: $path"
    $json = Get-Content $path -Raw | ConvertFrom-Json
    foreach ($p in $json.pois) {
        $tid = if ($p.type_id) { [int]$p.type_id } else { 1 }
        $r = Convert-Poi $p $tid
        if ($r) { $rows += $r }
    }
} else {
    if (-not $Key) {
        Write-Host "缺少 -Key（高德 Web 服务 Key）。也可以先用 -SampleFile 离线试用。" -ForegroundColor Red
        exit 1
    }
    $i = 0
    foreach ($t in $TYPE_MAP) {
        $i++
        Write-Host ("[1.{0}] 抓取「{1}」..." -f $i, $t.kw) -NoNewline
        try {
            $pois = Get-AmapPois $t.kw $t.id
        } catch {
            Write-Host (" 失败：" + $_.Exception.Message) -ForegroundColor Yellow
            continue
        }
        $got = 0
        foreach ($p in $pois) {
            if ($got -ge $PerType) { break }
            $r = Convert-Poi $p $t.id
            if ($r) { $rows += $r; $got++ }
        }
        Write-Host (" 拿到 {0} 条" -f $got)
        Start-Sleep -Milliseconds 300
    }
}

# 同一批里按名字去重
$seen = @{}
$unique = @()
foreach ($r in $rows) {
    if ($seen.ContainsKey($r.name)) { continue }
    $seen[$r.name] = 1
    $unique += $r
}

Write-Host ("[2] 有效店铺 {0} 条（去重后）" -f $unique.Count)
if ($unique.Count -eq 0) { Write-Host "没有可导入的数据" -ForegroundColor Yellow; exit 0 }

# 图片下载
if ($DownloadImages -and -not $DryRun) {
    $imgDir = Join-Path $RootDir (Join-Path $WebRoot 'imgs\shops')
    New-Item -ItemType Directory -Force $imgDir | Out-Null
    $n = 0
    foreach ($r in $unique) {
        if (-not $r.images) { continue }
        $local = @()
        $idx = 0
        foreach ($u in ($r.images -split ',')) {
            if (-not $u) { continue }
            $idx++
            $fn = ('{0}-{1}.jpg' -f ([guid]::NewGuid().ToString('N').Substring(0, 12)), $idx)
            try {
                Invoke-WebRequest $u -OutFile (Join-Path $imgDir $fn) -TimeoutSec 20
                $local += ('/imgs/shops/' + $fn)
                $n++
            } catch { }
        }
        if ($local.Count -gt 0) { $r.images = ($local -join ',') }
    }
    Write-Host ("[3] 下载图片 {0} 张 -> {1}" -f $n, $imgDir)
}

# 生成 SQL
$sql = New-Object System.Text.StringBuilder
if ($ClearOld) {
    [void]$sql.AppendLine("DELETE FROM tb_shop WHERE area LIKE '$City%';")
}

foreach ($r in $unique) {
    $vals = "'{0}',{1},'{2}','{3}','{4}',{5},{6},{7},0,0,{8},'{9}'" -f
        (SqlEsc $r.name), $r.type_id, (SqlEsc $r.images), (SqlEsc $r.area), (SqlEsc $r.address),
        $r.x, $r.y, $r.avg_price, $r.score, (SqlEsc $r.open_hours)
    [void]$sql.AppendLine("INSERT INTO tb_shop(name,type_id,images,area,address,x,y,avg_price,sold,comments,score,open_hours) VALUES ($vals);")
}

Write-Host ""
if ($DryRun) {
    Write-Host "[4] 演练模式，生成的 SQL：" -ForegroundColor Cyan
    Write-Host $sql.ToString()
    exit 0
}

Write-Host "[4] 写入 MySQL ..."
$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ('import-shop-{0}.sql' -f ([guid]::NewGuid().ToString('N')))
[System.IO.File]::WriteAllText($tmp, $sql.ToString(), (New-Object System.Text.UTF8Encoding($false)))
& $MysqlExe "-u$DbUser" "-p$DbPass" "--default-character-set=utf8mb4" $DbName -e "source $($tmp -replace '\\','/')"
$code = $LASTEXITCODE
Remove-Item $tmp -Force -ErrorAction SilentlyContinue

if ($code -ne 0) { Write-Host "导入失败" -ForegroundColor Red; exit $code }

$count = (& $MysqlExe "-u$DbUser" "-p$DbPass" "--default-character-set=utf8mb4" -N -B $DbName -e "SELECT COUNT(*) FROM tb_shop WHERE area LIKE '$City%';") -join ''
Write-Host ("[5] 完成：库中「$City」店铺共 {0} 条" -f $count) -ForegroundColor Green

# ---------- 6. 写入 Redis GEO 索引 ----------
# 带坐标查询店铺时后端走的是 shop:geo:{typeId}，
# 新导入的店铺不索引进去，带坐标查询就看不到它们。
Write-Host "[6] 写入 Redis GEO 索引 ..."
$lines = & $MysqlExe "-u$DbUser" "-p$DbPass" "--default-character-set=utf8mb4" -N -B $DbName -e "SELECT id,type_id,x,y FROM tb_shop WHERE area LIKE '$City%';"
$geo = 0
foreach ($line in $lines) {
    $p = $line -split "`t"
    if ($p.Count -lt 4) { continue }
    $sid = $p[0]; $tid = $p[1]; $gx = $p[2]; $gy = $p[3]
    if (-not $gx -or -not $gy -or $gx -eq '0' -or $gy -eq '0') { continue }
    Invoke-Redis @('GEOADD', "shop:geo:$tid", $gx, $gy, $sid) | Out-Null
    $geo++
}
Write-Host ("    已索引 {0} 条到 shop:geo:*" -f $geo) -ForegroundColor Green

Write-Host "    打开 http://localhost:8080/ 查看"
