@echo off
rem Old launcher (foreground node + a persistent console window) is deprecated.
rem It simply opens the desktop app now: no console, everything exits with the app window.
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