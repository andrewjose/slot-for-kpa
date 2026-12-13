# Creates a "slot Save Server" shortcut on the desktop that runs start-save-server.bat. Offline, no parameters.
# Run:  powershell -ExecutionPolicy Bypass -File make-desktop-shortcut.ps1
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$bat = Join-Path $here 'start-save-server.bat'
if (-not (Test-Path -LiteralPath $bat)) {
    Write-Host "start-save-server.bat not found next to this script."
    exit 1
}
$desktop = [Environment]::GetFolderPath('Desktop')
$lnk = Join-Path $desktop 'slot Save Server.lnk'
$shell = New-Object -ComObject WScript.Shell
$sc = $shell.CreateShortcut($lnk)
$sc.TargetPath = $bat
$sc.WorkingDirectory = $here
$sc.Description = 'slot cloud saves server (WebDAV)'
$sc.Save()
Write-Host "Created $lnk"
