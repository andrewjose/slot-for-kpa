# Registers a daily Windows Task Scheduler task that runs snapshot.bat (nightly snapshot of data\), and puts a
# "slot Save Server - Snapshot now" shortcut on the desktop. Offline, no parameters. Asks before registering.
# Run:  powershell -ExecutionPolicy Bypass -File make-snapshot-task.ps1
# Change the time or the snapshots folder later by running this again (it replaces the task).
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$bat = Join-Path $here 'snapshot.bat'
$py = Join-Path $here 'snapshot.py'
if (-not (Test-Path -LiteralPath $bat) -or -not (Test-Path -LiteralPath $py)) {
    Write-Host "snapshot.bat / snapshot.py not found next to this script."
    exit 1
}
$taskName = 'slot Save Server - Snapshot'
$time = '03:00'

Write-Host "This will:"
Write-Host "  1. Register the daily task '$taskName' at $time (runs only while you are logged on; runs at the next login if the PC was off)."
Write-Host "     It runs: $bat"
Write-Host "     It copies data\ to snapshots\ beside it, keeps the newest 14 plus one per month, and never changes data\."
Write-Host "  2. Create the desktop shortcut 'slot Save Server - Snapshot now'."
$answer = Read-Host "Continue? (y/n)"
if ($answer -notmatch '^(y|yes)$') {
    Write-Host "Nothing was changed."
    exit 0
}

# cmd /c with SLOT_SNAP_QUIET set so the scheduled run does not wait for a key press at the end.
$arg = '/c "set SLOT_SNAP_QUIET=1&& "' + $bat + '""'
$action = New-ScheduledTaskAction -Execute 'cmd.exe' -Argument $arg -WorkingDirectory $here
$trigger = New-ScheduledTaskTrigger -Daily -At $time
$settings = New-ScheduledTaskSettingsSet -StartWhenAvailable -MultipleInstances IgnoreNew -ExecutionTimeLimit (New-TimeSpan -Hours 1)
$principal = New-ScheduledTaskPrincipal -UserId ([System.Security.Principal.WindowsIdentity]::GetCurrent().Name) -LogonType Interactive -RunLevel Limited
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger -Settings $settings -Principal $principal `
    -Description 'Nightly snapshot of the slot save server data folder' -Force | Out-Null
Write-Host "Registered task '$taskName' (daily at $time). Test it: Start-ScheduledTask -TaskName '$taskName'"

$desktop = [Environment]::GetFolderPath('Desktop')
$lnk = Join-Path $desktop 'slot Save Server - Snapshot now.lnk'
$shell = New-Object -ComObject WScript.Shell
$sc = $shell.CreateShortcut($lnk)
$sc.TargetPath = $bat
$sc.WorkingDirectory = $here
$sc.Description = 'Snapshot the slot save server data folder now'
$sc.Save()
Write-Host "Created $lnk"
