@echo off
rem Stops the slot server and its restart loop (it starts again at the next boot, or with "start or restart").
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0server-control.ps1" stop
echo.
pause
