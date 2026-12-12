<#
.SYNOPSIS
    重构包名后，补全「原来同包、现在不同包」的 import。

.DESCRIPTION
    包结构从扁平改为模块化后，一些类原本靠「同包」免 import 引用，现在跨包了。
    本脚本扫描所有 java 文件，对每个被引用但没导入的类补上 import。
    幂等：可以重复执行。
#>
param([switch]$WhatIf)

$ErrorActionPreference = 'Stop'
$javaRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\xiangli\src\main\java')).Path

# 类名 -> 全限定名
$fqn = @{}
foreach ($file in (Get-ChildItem $javaRoot -Recurse -Filter *.java)) {
    $line = Select-String -LiteralPath $file.FullName -Pattern '^package\s+([\w.]+);' | Select-Object -First 1
    $fqn[$file.BaseName] = "$($line.Matches.Groups[1].Value).$($file.BaseName)"
}

$fixCount = 0
foreach ($file in (Get-ChildItem $javaRoot -Recurse -Filter *.java)) {
    $content = Get-Content -LiteralPath $file.FullName -Raw
    $pkgLine = [regex]::Match($content, '^package\s+([\w.]+);')
    $pkg = $pkgLine.Groups[1].Value
    $self = $file.BaseName

    $missing = New-Object System.Collections.Generic.List[string]
    foreach ($cls in $fqn.Keys) {
        if ($cls -eq $self) { continue }
        $targetFqn = $fqn[$cls]
        # 已同包，或已经 import 过，就跳过
        if ($targetFqn -eq "$pkg.$cls") { continue }
        if ($content -match [regex]::Escape("import $targetFqn;")) { continue }
        if ($content -match [regex]::Escape("$targetFqn.")) { continue }
        # 作为独立标识符出现（排除 xxx.User 这类成员访问）
        $pattern = '(?<![\w.])' + [regex]::Escape($cls) + '(?![\w])'
        if ($content -match $pattern) {
            $missing.Add("import $targetFqn;")
        }
    }

    if ($missing.Count -eq 0) { continue }

    $insert = ($missing | Sort-Object) -join "`r`n"
    $updated = $content -replace '(?m)^(package\s+[\w.]+;)', "`$1`r`n`r`n$insert"
    if (-not $WhatIf) {
        Set-Content -LiteralPath $file.FullName -Value $updated -NoNewline -Encoding utf8
    }
    $fixCount++
}

"补全 import 的文件数: $fixCount"
