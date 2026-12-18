@echo off
rem Launch the desktop controller app in background; this console closes immediately.
cd /d "%~dp0desktop-controller"

where node >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Node.js not found. Please install Node.js first.
    pause
    exit /b 1
)

if not exist "node_modules\electron\dist\electron.exe" (
    echo First run: installing Electron, please wait...
    call npm install
    if not exist "node_modules\electron\dist\electron.exe" (
        echo [ERROR] Electron binary is missing.
        pause
        exit /b 1
    )
)

start "" "%~dp0desktop-controller\node_modules\electron\dist\electron.exe" "%~dp0desktop-controller"
exit /b
