@echo off
chcp 65001 >nul
title JVM Health Check - hmdp
cd /d "%~dp0"

where pwsh >nul 2>nul
if %errorlevel%==0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0check-jvm.ps1"
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0check-jvm.ps1"
)

echo.
echo ---------------------------------------------------------------
pause
