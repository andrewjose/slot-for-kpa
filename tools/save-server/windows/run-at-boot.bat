@echo off
title slot server - DO NOT CLOSE
echo slot save + ROM server is running. Closing this window stops it.
echo Output goes to logs\server.log, so nothing else shows here.
rem Starts the slot save + ROM server and restarts it if it exits. Run by the boot task, or by server-control.ps1.
rem ROM library folder: write its path (one line, no quotes) in config\roms-root.txt. Without that file only saves are served from data\.
cd /d "%~dp0"
if not exist logs mkdir logs
if not exist data mkdir data
rem A "stop" (server-control.ps1) lasts until the next start of this file: the watchdog may act again.
if exist "config\stopped" del "config\stopped"
rem Python: write the full path of python.exe (one line, no quotes) in config\python-path.txt; without it, "python" from PATH is used.
set "PY=python"
if exist "config\python-path.txt" set /p PY=<"config\python-path.txt"
set "ROMS="
set "ROMARGS="
if exist "config\roms-root.txt" set /p ROMS=<"config\roms-root.txt"
rem A trailing \ would escape the closing quote; E:\ must not become E: (= the current folder on E:), so add a dot: E:\. and E:\ROMS\. are the same folders.
if defined ROMS if "%ROMS:~-1%"=="\" set "ROMS=%ROMS%."
if defined ROMS set ROMARGS=--roms-root "%ROMS%"
:loop
echo %date% %time% starting (roms root: "%ROMS%") >> "logs\server.log"
"%PY%" save_server.py data --htpasswd config\htpasswd --port 8080 %ROMARGS% >> "logs\server.log" 2>&1
echo %date% %time% exited, restarting in 10 s >> "logs\server.log"
ping -n 11 127.0.0.1 >nul
goto loop
