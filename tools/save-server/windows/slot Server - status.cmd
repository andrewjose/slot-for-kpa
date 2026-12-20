@echo off
rem Shows whether the slot server is running, the ROM folder it serves and the last log lines.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0server-control.ps1" status
echo.
pause
