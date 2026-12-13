@echo off
rem slot cloud-saves server (stdlib Python fallback). Offline: needs only Python 3.8+.
rem First run: creates config\htpasswd (asks for a user name and password). Data lives in data\.
rem Put "tailscale serve --bg --https=443 http://127.0.0.1:8080" in front of it for HTTPS (see README.md).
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

if not exist config mkdir config
if not exist data mkdir data

if exist "config\htpasswd" goto run
echo No config\htpasswd yet. Creating one.
set /p SLOTUSER=User name for slot:
%PY% save_server.py --make-htpasswd "%SLOTUSER%" > "config\htpasswd"
if errorlevel 1 goto failed

:run
echo Serving data\ on http://127.0.0.1:8080/  (Ctrl+C or close this window to stop)
%PY% save_server.py "data" --htpasswd "config\htpasswd" --port 8080
echo.
echo The server stopped.
pause
exit /b 0

:failed
del "config\htpasswd" >nul 2>nul
echo Could not create the password file.
pause
exit /b 1
