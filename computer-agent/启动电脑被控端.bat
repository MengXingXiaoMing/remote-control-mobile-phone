@echo off
chcp 65001 >nul
title Remote PC Agent
cd /d "%~dp0"

if not exist "node_modules" (
    echo [SETUP] Installing dependencies, please wait...
    call npm install
    if errorlevel 1 (
        echo.
        echo [ERROR] npm install failed. Check Node.js installation and network.
        pause
        exit /b 1
    )
)

node agent.js
echo.
echo Agent stopped.
pause
