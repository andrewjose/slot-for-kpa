@echo off
rem One-shot setup: login, start at boot, nightly snapshot, HTTPS. Asks for administrator rights itself.
rem Add --dry-run to only print what would happen.
setlocal
cd /d "%~dp0"
set "PY="
where py >nul 2>nul && set "PY=py -3"
if not defined PY (
  where python >nul 2>nul && set "PY=python"
)
if not defined PY (
  echo Python 3 was not found. Install it from python.org, then run this again.
  pause
  exit /b 1
)
%PY% setup_server.py %*
if errorlevel 1 pause
