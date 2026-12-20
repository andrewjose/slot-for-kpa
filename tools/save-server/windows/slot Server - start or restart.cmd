@echo off
rem Starts the slot save + ROM server, or restarts it (so new server files take effect). Safe to run any time.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0server-control.ps1" restart
echo.
pause
