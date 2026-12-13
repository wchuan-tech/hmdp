<#
.SYNOPSIS
    找出 imgs 目录里的重复图片（只打印，不删除、不移动）。

.DESCRIPTION
    两种判定：
      1) 内容完全相同：SHA256 哈希一致（最可靠）；
      2) 疑似重复：文件名主干相同（去掉 -1/-2 这类后缀）且文件大小相同，
         但哈希不同（说明是同尺寸的不同图，需人工判断）。

    输出三部分：内容重复组、疑似重复组、汇总（当前体积 / 去重后体积）。

.EXAMPLE
    pwsh -File tools/find-duplicate-images.ps1
    pwsh -File tools/find-duplicate-images.ps1 -Root nginx-1.18.0/html/xiangli/imgs
#>
param(
    [string]$Root = 'nginx-1.18.0/html/xiangli/imgs'
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path $Root)) {
    Write-Error "目录不存在: $Root"
    exit 1
}

$files = Get-ChildItem $Root -Recurse -File |
    Where-Object { $_.Extension -match '^\.(jpg|jpeg|png|webp|gif)$' }

if ($files.Count -eq 0) {
    Write-Host '没有找到图片'
    exit 0
}

Write-Host "扫描目录: $Root"
Write-Host ("图片数量: {0}，总大小: {1:N1} MB" -f $files.Count, (($files | Measure-Object Length -Sum).Sum / 1MB))
Write-Host ''

# ---------- 1. 内容完全相同 ----------
$hashGroups = $files | Group-Object { (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash } |
    Where-Object { $_.Count -gt 1 } |
    Sort-Object { ($_.Group | Measure-Object Length -Sum).Sum } -Descending

$redundantBytes = 0L
Write-Host '=== 1) 内容完全相同（同哈希） ==='
if ($hashGroups.Count -eq 0) {
    Write-Host '  无'
} else {
    $index = 0
    foreach ($group in $hashGroups) {
        $index++
        $size = $group.Group[0].Length
        $wasted = $size * ($group.Count - 1)
        $redundantBytes += $wasted
        Write-Host ("  [{0}] hash={1}  {2} 个文件，每张 {3:N0} 字节，可省 {4:N1} MB" -f `
                $index, $group.Name.Substring(0, 12), $group.Count, $size, ($wasted / 1MB))
        foreach ($file in $group.Group) {
            Write-Host ("        {0}" -f $file.FullName.Replace((Get-Location).Path + '\', ''))
        }
    }
}
Write-Host ''

# ---------- 2. 主干同名 + 同大小 ----------
$stemGroups = $files |
    Group-Object { [System.IO.Path]::GetFileNameWithoutExtension($_.Name) -replace '-\d+$', '' } |
    Where-Object { $_.Count -gt 1 }

Write-Host '=== 2) 文件名主干相同（疑似重复，需人工确认） ==='
if ($stemGroups.Count -eq 0) {
    Write-Host '  无'
} else {
    foreach ($group in ($stemGroups | Sort-Object Count -Descending | Select-Object -First 20)) {
        $sizes = ($group.Group | Select-Object -ExpandProperty Length | Sort-Object -Unique)
        $sameSize = $sizes.Count -eq 1
        Write-Host ("  {0}  ->  {1} 个文件，同大小={2}" -f $group.Name, $group.Count, $sameSize)
        foreach ($file in $group.Group) {
            Write-Host ("        {0,-60} {1,10:N0} 字节" -f `
                    $file.FullName.Replace((Get-Location).Path + '\', ''), $file.Length)
        }
    }
    if ($stemGroups.Count -gt 20) {
        Write-Host ("  ... 还有 {0} 组未展示" -f ($stemGroups.Count - 20))
    }
}
Write-Host ''

# ---------- 3. 汇总 ----------
$totalBytes = ($files | Measure-Object Length -Sum).Sum
Write-Host '=== 3) 汇总 ==='
Write-Host ("  当前图片体积: {0:N1} MB" -f ($totalBytes / 1MB))
Write-Host ("  内容重复可省: {0:N1} MB（{1} 组）" -f ($redundantBytes / 1MB), $hashGroups.Count)
Write-Host ("  去重后体积: {0:N1} MB" -f (($totalBytes - $redundantBytes) / 1MB))
Write-Host ''
Write-Host '只打印，未删除或移动任何文件。'
