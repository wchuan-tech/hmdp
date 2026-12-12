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

$appDir = Join-Path (Split-Path $PSScriptRoot -Parent) 'xiangli'
Set-Location $appDir
mvn spring-boot:run "-Dspring-boot.run.arguments=--server.port=$Port"
