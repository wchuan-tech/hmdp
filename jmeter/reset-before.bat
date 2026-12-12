@echo off
cd /d "%~dp0.."
echo ================================================
echo  RESET for BEFORE version (unoptimized)
echo ================================================
where pwsh >nul 2>nul
if %errorlevel%==0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0reset.ps1" -Mode before
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0reset.ps1" -Mode before
)
echo.
echo --------------------------------------------------
pause
