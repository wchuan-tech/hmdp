@echo off
cd /d "%~dp0.."
echo ================================================
echo  RESET for AFTER version (optimized)
echo ================================================
where pwsh >nul 2>nul
if %errorlevel%==0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0reset.ps1" -Mode after
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0reset.ps1" -Mode after
)
echo.
echo --------------------------------------------------
pause
