@echo off
chcp 65001 >nul
title 导入高德店铺数据 - 巷里
cd /d "%~dp0"

echo ================================================
echo   从高德地图导入真实店铺数据
echo   1) 需要「Web服务」类型的 Key（免费）
echo      申请地址：https://console.amap.com/dev/key/app
echo   2) 直接回车 = 只演练，不写数据库
echo ================================================
echo.
set /p AMAP_KEY=请输入高德 Key（直接回车走演练模式）:

if "%AMAP_KEY%"=="" goto DRYRUN

set /p CITY_IN=城市名（直接回车=桂林）:
if "%CITY_IN%"=="" set CITY_IN=桂林

echo.
echo 开始导入 %CITY_IN% 的店铺数据（会先清空该城市已导入的数据）...
echo.
where pwsh >nul 2>nul
if %errorlevel%==0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0import-amap-shops.ps1" -Key %AMAP_KEY% -City %CITY_IN% -ClearOld -DownloadImages
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0import-amap-shops.ps1" -Key %AMAP_KEY% -City %CITY_IN% -ClearOld -DownloadImages
)
goto END

:DRYRUN
echo.
echo 演练模式：使用本地样例数据，只打印 SQL 不写库
echo.
where pwsh >nul 2>nul
if %errorlevel%==0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0import-amap-shops.ps1" -SampleFile "sample-pois.json" -City 桂林 -DryRun
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0import-amap-shops.ps1" -SampleFile "sample-pois.json" -City 桂林 -DryRun
)

:END
echo.
echo ---------------------------------------------------------------
pause
