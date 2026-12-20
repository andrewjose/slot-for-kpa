# Puts a desktop shortcut "slot-roms" that opens a PowerShell window in this folder and runs "slot-roms status".
# Run it yourself once:  powershell -ExecutionPolicy Bypass -File make-shortcut.ps1
$ErrorActionPreference = 'Stop'
$folder = Split-Path -Parent $MyInvocation.MyCommand.Path
$desktop = [Environment]::GetFolderPath('Desktop')
$link = Join-Path $desktop 'slot-roms.lnk'
$shell = New-Object -ComObject WScript.Shell
$sc = $shell.CreateShortcut($link)
$sc.TargetPath = (Get-Command powershell.exe).Source
$sc.Arguments = "-NoExit -Command `"Set-Location -LiteralPath '$folder'; .\slot-roms.bat status`""
$sc.WorkingDirectory = $folder
$sc.Description = 'slot-roms: ROM Sync library tool'
$sc.Save()
Write-Host "Created $link"
