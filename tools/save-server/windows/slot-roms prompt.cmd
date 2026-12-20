@echo off
rem Opens a prompt in the slot-roms folder (the PC command-line tool for the ROM library). Try:  slot-roms list   or  slot-roms status
cd /d "%~dp0slot-roms" 2>nul || cd /d "D:\slot-roms"
echo slot-roms: type  slot-roms --help
echo Server address and user go in config.ini (copy config.example.ini); the password is asked for.
cmd /k
