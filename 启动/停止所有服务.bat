@echo off
setlocal

echo ============================================
echo   Echo 项目停止所有服务
echo   （仅结束 Echo 相关进程，不影响其他程序）
echo ============================================
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0stop-services.ps1"

echo.
echo 正在清理启动窗口 ...
taskkill /f /t /fi "WINDOWTITLE eq RocketMQ-NameServer*" >nul 2>&1
taskkill /f /t /fi "WINDOWTITLE eq RocketMQ-Broker*" >nul 2>&1
taskkill /f /t /fi "WINDOWTITLE eq Echo-Backend*" >nul 2>&1
taskkill /f /t /fi "WINDOWTITLE eq Echo-Admin*" >nul 2>&1
taskkill /f /t /fi "WINDOWTITLE eq Echo-User*" >nul 2>&1
taskkill /f /t /fi "WINDOWTITLE eq Prometheus*" >nul 2>&1
taskkill /f /t /fi "WINDOWTITLE eq Grafana*" >nul 2>&1

echo.
echo ============================================
echo   停止完成
echo ============================================
echo.
pause
