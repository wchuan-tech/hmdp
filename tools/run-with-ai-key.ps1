# 从用户级环境变量读取 AI Key 并启动应用。
#
# 为什么要这个脚本：
#   本会话所在的进程环境是在登录时就固定下来的，之后在 Windows 里新设的用户级
#   环境变量不会自动出现在子进程里。这里显式从「User 作用域」读一次再注入当前进程，
#   只把 Key 交给 JVM，不打印、不落盘。
#
# 用法：
#   pwsh -File .\tools\run-with-ai-key.ps1                 # 默认 8082
#   pwsh -File .\tools\run-with-ai-key.ps1 -Port 8081

param(
    [int]$Port = 8082,
    [string]$EnvName = 'DEEPSEEK_API_KEY'
)

$ErrorActionPreference = 'Stop'

$key = [Environment]::GetEnvironmentVariable($EnvName, 'User')
if ([string]::IsNullOrWhiteSpace($key)) {
    # 兼容老变量名
    $key = [Environment]::GetEnvironmentVariable('XIANGLI_AI_KEY', 'User')
    if ([string]::IsNullOrWhiteSpace($key)) {
        Write-Host "[run-with-ai-key] 未找到 $EnvName（User 作用域），将以演示模式启动" -ForegroundColor Yellow
    } else {
        $EnvName = 'XIANGLI_AI_KEY'
    }
}

if (-not [string]::IsNullOrWhiteSpace($key)) {
    Set-Item -Path "env:$EnvName" -Value $key
    # 只打印长度，绝不打印内容
    Write-Host "[run-with-ai-key] 已注入 $EnvName，长度 $($key.Length)，端口 $Port" -ForegroundColor Green
}

# 本地 embedding：Ollama 起来了、且 bge-m3 已拉取 → 自动打开向量检索并预热
# （本机代理 TUN 的 fake-IP 会影响 Ollama 的重定向检查，拉模型用 tools/start-ollama.ps1）
$embedBase = 'http://127.0.0.1:11434'
$embedModel = 'bge-m3'
try {
    $tags = Invoke-RestMethod -Uri "$embedBase/api/tags" -TimeoutSec 3
    $hasEmbed = $tags.models | Where-Object { $_.name -like "$embedModel*" } | Select-Object -First 1
} catch {
    $hasEmbed = $null
}
if ($hasEmbed) {
    if (-not $env:XIANGLI_AI_EMBEDDING_ENABLED) { $env:XIANGLI_AI_EMBEDDING_ENABLED = 'true' }
    if (-not $env:EMBEDDING_BASE_URL) { $env:EMBEDDING_BASE_URL = $embedBase }
    if (-not $env:EMBEDDING_API_KEY) { $env:EMBEDDING_API_KEY = 'ollama' }
    if (-not $env:EMBEDDING_MODEL) { $env:EMBEDDING_MODEL = $embedModel }
    try {
        $warmBody = '{"model":"' + $embedModel + '","input":"warmup","keep_alive":"30m"}'
        $null = Invoke-RestMethod -Method Post -Uri "$embedBase/api/embed" -ContentType 'application/json' -Body $warmBody -TimeoutSec 120
        Write-Host "[run-with-ai-key] 本地向量检索已启用：$embedModel @ $embedBase（已预热）" -ForegroundColor Green
    } catch {
        Write-Host "[run-with-ai-key] 本地向量检索已启用：$embedModel @ $embedBase（预热失败，首个查询可能超时跳过）" -ForegroundColor Yellow
    }
} else {
    Write-Host "[run-with-ai-key] 未检测到 Ollama/bge-m3，向量检索保持关闭（可先跑 tools/start-ollama.ps1）" -ForegroundColor Yellow
}

$appDir = Join-Path (Split-Path $PSScriptRoot -Parent) 'xiangli'
Set-Location $appDir
mvn spring-boot:run "-Dspring-boot.run.arguments=--server.port=$Port"
