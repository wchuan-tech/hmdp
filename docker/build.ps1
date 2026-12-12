<#
.SYNOPSIS
    构建 jar 并启动整套 Docker 环境。

.DESCRIPTION
    1) 在宿主机执行 mvn package（跳过测试，测试需要独立库）
    2) docker compose up -d --build

    这样做的原因：容器内的 Maven 构建需要拉 JDK/Maven 基础镜像，
    国内镜像站经常限流失败；宿主机构建更稳、也更快。

.EXAMPLE
    pwsh -File docker/build.ps1
    pwsh -File docker/build.ps1 -SkipPackage    # 已有 jar 时只启动
#>
param(
    [switch]$SkipPackage,
    [switch]$NoStart
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$appDir = Join-Path $root 'xiangli'

if (-not $SkipPackage) {
    Write-Host '==> mvn package（跳过测试）' -ForegroundColor Cyan
    Push-Location $appDir
    try {
        & mvn -q -B -DskipTests package
        if ($LASTEXITCODE -ne 0) { throw "mvn package 失败（exit=$LASTEXITCODE）" }
    } finally {
        Pop-Location
    }
    $jar = Get-ChildItem (Join-Path $appDir 'target') -Filter '*.jar' | Select-Object -First 1
    Write-Host "    产出: $($jar.Name)（$([math]::Round($jar.Length/1MB,1)) MB）" -ForegroundColor Green
}

if ($NoStart) { return }

Write-Host '==> docker compose up -d --build' -ForegroundColor Cyan
& docker compose -f (Join-Path $root 'docker-compose.yml') up -d --build
if ($LASTEXITCODE -ne 0) { throw "docker compose 启动失败（exit=$LASTEXITCODE）" }

Write-Host ''
Write-Host '前端:  http://127.0.0.1:8089/' -ForegroundColor Green
Write-Host '健康检查: http://127.0.0.1:8082/actuator/health' -ForegroundColor Green
Write-Host '查看状态: docker compose ps' -ForegroundColor DarkGray
