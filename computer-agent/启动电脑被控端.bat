@echo off
chcp 65001 >nul
cd /d "%~dp0"

where node >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Node.js not found. Please install Node.js first.
    pause
    exit /b 1
)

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

rem Launch the PC agent in a hidden window and close this launcher console.
set "AGENT_DIR=%~dp0"
powershell.exe -NoProfile -WindowStyle Hidden -Command "Start-Process -FilePath 'node.exe' -ArgumentList 'agent.js' -WorkingDirectory $env:AGENT_DIR -WindowStyle Hidden"
if errorlevel 1 (
    echo [ERROR] Failed to start the PC agent.
    pause
    exit /b 1
)
exit /b
