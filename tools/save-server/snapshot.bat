@echo off
rem slot cloud-saves server: snapshot data\ into snapshots\ (beside data\). Offline: needs only Python 3.8+.
rem Extra arguments are passed on, e.g.  snapshot.bat --dest E:\slot-snapshots    or    snapshot.bat --force
rem Used by the "slot Save Server - Snapshot" scheduled task and the "Snapshot now" desktop shortcut.
setlocal
cd /d "%~dp0"

set "PY="
where py >nul 2>nul && set "PY=py -3"
if not defined PY (
  where python >nul 2>nul && set "PY=python"
)
if not defined PY (
  echo Python 3 was not found. Install it from python.org, then run this again.
  if not defined SLOT_SNAP_QUIET pause
  exit /b 1
)

%PY% snapshot.py %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" echo Snapshot failed with exit code %RC%.
if not defined SLOT_SNAP_QUIET pause
exit /b %RC%
