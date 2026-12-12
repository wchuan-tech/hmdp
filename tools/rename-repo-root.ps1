# 把仓库根目录 hmdp 改名为 xiangli，并同步仓库内的绝对路径引用。
#
# 用法（先关掉 IDEA、nginx、正在跑的后端，并退出占用该目录的终端/会话）：
#     pwsh -NoProfile -File "C:\develop\Git\Reposity\xiangli\tools\rename-repo-root.ps1"            # 只检查，不改
#     pwsh -NoProfile -File "C:\develop\Git\Reposity\xiangli\tools\rename-repo-root.ps1" -Execute   # 真正执行
#
# 说明：Windows 不允许改名“被任何进程当作工作目录或打开了文件”的文件夹，
# 所以必须在仓库外面执行；执行完请在新目录重新打开 IDE / 会话。

param([switch]$Execute)

$ErrorActionPreference = 'Stop'

$repoOld = Split-Path $PSScriptRoot -Parent
$leaf = Split-Path $repoOld -Leaf
if ($leaf -ne 'hmdp') {
    throw "当前仓库根目录是 '$leaf'，不是 'hmdp'（是不是已经改过名了？）"
}
$parent = Split-Path $repoOld -Parent
$repoNew = Join-Path $parent 'xiangli'
if (Test-Path $repoNew) {
    throw "目标目录已存在：$repoNew"
}

# 需要同步绝对路径的文本文件（跳过构建产物、日志、临时备份和 .git）
$patterns = '\.(yaml|yml|xml|ps1|md|jmx|conf|txt|html|js|css|json|iml|properties)$'
$candidates = Get-ChildItem $repoOld -Recurse -File | Where-Object {
    $_.FullName -notmatch '\\(\.git|target|temp|logs|node_modules|jmeter\\report)\\' -and
    $_.Name -match $patterns
}
$plan = @()
foreach ($f in $candidates) {
    $text = [System.IO.File]::ReadAllText($f.FullName)
    if ($text -match 'Reposity[/\\]hmdp') { $plan += $f.FullName }
}

Write-Host "将改名：$repoOld" -ForegroundColor Cyan
Write-Host "        -> $repoNew" -ForegroundColor Cyan
Write-Host "将同步绝对路径的文件（$($plan.Count) 个）："
$plan | ForEach-Object { Write-Host "  " + $_.Replace("$repoOld\", '') }

if (-not $Execute) {
    Write-Host "`n这只是检查。确认无误后加 -Execute 执行。" -ForegroundColor Yellow
    return
}

try {
    Rename-Item $repoOld 'xiangli'
} catch {
    Write-Host "改名失败：目录正被占用。" -ForegroundColor Red
    Write-Host "  1) 关掉 IntelliJ IDEA（以及打开该项目的资源管理器窗口）" -ForegroundColor Yellow
    Write-Host "  2) 关掉正在运行的 nginx / 后端进程" -ForegroundColor Yellow
    Write-Host "  3) 在仓库外的 PowerShell 里重跑本脚本" -ForegroundColor Yellow
    throw
}

foreach ($oldPath in $plan) {
    $newPath = $oldPath.Replace($repoOld, $repoNew)
    $bytes = [System.IO.File]::ReadAllBytes($newPath)
    $hasBom = ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
    $off = if ($hasBom) { 3 } else { 0 }
    $enc = [System.Text.UTF8Encoding]::new($false, $true)
    $text = $enc.GetString($bytes, $off, $bytes.Length - $off)
    $text = $text.Replace('Reposity/xiangli', 'Reposity/xiangli').Replace('Reposity\xiangli', 'Reposity\xiangli')
    [System.IO.File]::WriteAllText($newPath, $text, [System.Text.UTF8Encoding]::new($hasBom))
    Write-Host "  updated " + $newPath.Replace("$repoNew\", '') -ForegroundColor DarkGray
}

Write-Host "`n完成。接下来：" -ForegroundColor Green
Write-Host "  - 用 IDE 重新打开 $repoNew"
Write-Host "  - nginx 配置里的 alias 已指向新目录，重载生效：nginx -s reload"
Write-Host "  - 后端：cd `"$repoNew\xiangli`"; mvn spring-boot:run"
