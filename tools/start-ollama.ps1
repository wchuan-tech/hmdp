<#
.SYNOPSIS
    启动本地 Ollama 并确保 bge-m3 embedding 模型就绪。

.DESCRIPTION
    本项目用 Ollama 承载 bge-m3（1024 维，OpenAI 兼容 /v1/embeddings）。
    便携版固定在 D:\ollama，模型目录 D:\ollama\models（对应 OLLAMA_MODELS）。
    本项目用 Ollama 承载 bge-m3（1024 维，OpenAI 兼容 /v1/embeddings）。
    脚本做三件事：起服务（带 keep-alive）→ 缺模型时拉取 → 预热一次（第一次调用要把模型加载进显存）。

    关于 `--insecure`：本机代理 TUN 会把模型 CDN 域名解析到 198.18.0.0/15（fake-IP），
    Ollama 0.35+ 的重定向检查会拒绝非公网地址；`--insecure` 只放宽地址检查，TLS 校验仍在。

.EXAMPLE
    pwsh -File tools/start-ollama.ps1
#>
param(
    [string]$OllamaExe = 'D:\ollama\ollama.exe',
    [string]$ModelsDir = 'D:\ollama\models',
    [string]$Model = 'bge-m3',
    [int]$Port = 11434,
    [string]$KeepAlive = '30m'
)

$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:$Port"

function Test-Ollama {
    try {
        $r = Invoke-WebRequest -Uri "$base/api/version" -TimeoutSec 3 -UseBasicParsing
        return $r.StatusCode -eq 200
    } catch {
        return $false
    }
}

$env:OLLAMA_MODELS = $ModelsDir

if (-not (Test-Path $OllamaExe)) {
    Write-Error "找不到 $OllamaExe；请先解压 ollama-windows-amd64.zip 到 D:\ollama（见 docs/ai-features.md 3.5）"
    exit 1
}

if (-not (Test-Ollama)) {
    $env:OLLAMA_HOST = "127.0.0.1:$Port"
    $env:OLLAMA_KEEP_ALIVE = $KeepAlive
    Start-Process -FilePath $OllamaExe -ArgumentList 'serve' -WorkingDirectory (Split-Path $OllamaExe -Parent) -WindowStyle Hidden
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline -and -not (Test-Ollama)) { Start-Sleep -Seconds 1 }
    if (-not (Test-Ollama)) { Write-Error "Ollama 在 $base 没有起来"; exit 1 }
    Write-Host "[ollama] 已启动：$base（keep-alive=$KeepAlive）" -ForegroundColor Green
} else {
    Write-Host "[ollama] 已在运行：$base" -ForegroundColor Green
}

$env:OLLAMA_HOST = "127.0.0.1:$Port"
$tags = Invoke-RestMethod -Uri "$base/api/tags" -TimeoutSec 10
$modelInfo = $tags.models | Where-Object { $_.name -eq $Model -or $_.name -like "$Model*" } | Select-Object -First 1
if (-not $modelInfo) {
    Write-Host "[ollama] 未找到 $Model，开始拉取（约 1.2 GB）..." -ForegroundColor Yellow
    & $OllamaExe pull --insecure $Model
    if ($LASTEXITCODE -ne 0) { Write-Error "拉取 $Model 失败"; exit 1 }
    $tags = Invoke-RestMethod -Uri "$base/api/tags" -TimeoutSec 10
    $modelInfo = $tags.models | Where-Object { $_.name -like "$Model*" } | Select-Object -First 1
}
Write-Host ("[ollama] 模型就绪：{0}（{1}，{2} 参数，{3}）" -f `
        $modelInfo.name, [math]::Round($modelInfo.size / 1MB), $modelInfo.details.parameter_size, $modelInfo.details.quantization_level) -ForegroundColor Green

# 预热：第一次 embedding 会把模型加载进显存，冷启动约十几秒
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$body = '{"model":"' + $Model + '","input":"warmup","keep_alive":"' + $KeepAlive + '"}'
$null = Invoke-RestMethod -Method Post -Uri "$base/api/embed" -ContentType 'application/json' -Body $body -TimeoutSec 120
$sw.Stop()
Write-Host "[ollama] 模型已预热（$([math]::Round($sw.Elapsed.TotalSeconds,1))s）" -ForegroundColor Green
Write-Host "[ollama] OpenAI 兼容地址：$base/v1/embeddings（模型名 $Model，维度 1024）"
