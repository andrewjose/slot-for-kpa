@echo off
rem Starts the slot save + ROM server and restarts it if it exits. Run by the boot task, or by server-control.ps1.
rem ROM library folder: write its path (one line, no quotes) in config\roms-root.txt. Without that file only saves are served from data\.
cd /d "%~dp0"
if not exist logs mkdir logs
if not exist data mkdir data
rem Python: write the full path of python.exe (one line, no quotes) in config\python-path.txt; without it, "python" from PATH is used.
set "PY=python"
if exist "config\python-path.txt" set /p PY=<"config\python-path.txt"
set "ROMS="
set "ROMARGS="
if exist "config\roms-root.txt" set /p ROMS=<"config\roms-root.txt"
if defined ROMS if "%ROMS:~-1%"=="\" set "ROMS=%ROMS:~0,-1%"
if defined ROMS set ROMARGS=--roms-root "%ROMS%"
:loop
echo %date% %time% starting (roms root: "%ROMS%") >> "logs\server.log"
"%PY%" save_server.py data --htpasswd config\htpasswd --port 8080 %ROMARGS% >> "logs\server.log" 2>&1
echo %date% %time% exited, restarting in 10 s >> "logs\server.log"
ping -n 11 127.0.0.1 >nul
goto loop
