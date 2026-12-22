# Registers the task "slot Save Server - Watchdog": watchdog.py every 5 minutes, as SYSTEM, at most 4 minutes a run.
# Offline. Asks before registering (-Yes skips the question). Needs an administrator PowerShell.
# Run:     powershell -NoProfile -ExecutionPolicy Bypass -File make-watchdog-task.ps1
# Remove:  Unregister-ScheduledTask -TaskName 'slot Save Server - Watchdog'
param([switch]$Yes)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$script = Join-Path $here 'watchdog.py'
$taskName = 'slot Save Server - Watchdog'

function Find-Python {
    # SYSTEM runs the task, so it needs the full path of a real python.exe (not "py", not the Store stub).
    $candidates = @()
    $cfg = Join-Path (Join-Path $here 'config') 'python-path.txt'
    if (Test-Path -LiteralPath $cfg) { $candidates += [string](Get-Content -LiteralPath $cfg -TotalCount 1) }
    $bat = Join-Path $here 'run-at-boot.bat'
    if (Test-Path -LiteralPath $bat) {
        foreach ($line in @(Get-Content -LiteralPath $bat)) {
            if ($line -match '^\s*"([^"%]+python\.exe)"\s+save_server\.py') { $candidates += $Matches[1] }
        }
    }
    foreach ($c in @(Get-Command python.exe -CommandType Application -All -ErrorAction SilentlyContinue)) {
        $candidates += $c.Source
    }
    foreach ($c in $candidates) {
        $p = ([string]$c).Trim().Trim('"')
        if ($p -and $p -notlike '*\WindowsApps\*' -and [System.IO.Path]::IsPathRooted($p) -and (Test-Path -LiteralPath $p)) {
            return $p
        }
    }
    return $null
}

if (-not (Test-Path -LiteralPath $script)) {
    Write-Host "watchdog.py not found next to this script."
    exit 1
}
$python = Find-Python
if (-not $python) {
    Write-Host "No python.exe found. Put its full path (one line) in config\python-path.txt, then run this again."
    exit 1
}

Write-Host "This will register the task '$taskName' (every 5 minutes, as SYSTEM)."
Write-Host "  It runs: $python -I `"$script`""
Write-Host "  It restarts the save server when it hangs or is gone. It never touches data or the ROM folder."
Write-Host "  'slot Server - stop' keeps it off until the next start, restart or boot."
if (-not $Yes) {
    $answer = Read-Host "Continue? (y/n)"
    if ($answer -notmatch '^(y|yes)$') {
        Write-Host "Nothing was changed."
        exit 0
    }
}

try {
    $action = New-ScheduledTaskAction -Execute $python -Argument ('-I "' + $script + '"') -WorkingDirectory $here
    $trigger = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 5)
    $settings = New-ScheduledTaskSettingsSet -StartWhenAvailable -MultipleInstances IgnoreNew `
        -ExecutionTimeLimit (New-TimeSpan -Minutes 4) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries
    $principal = New-ScheduledTaskPrincipal -UserId 'SYSTEM' -LogonType ServiceAccount -RunLevel Highest
    Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger -Settings $settings -Principal $principal `
        -Description 'Restarts the slot save server when it stops answering' -Force | Out-Null
} catch {
    Write-Host "Could not register the task: $($_.Exception.Message)"
    Write-Host "Run this from an administrator PowerShell."
    exit 1
}
Write-Host "Registered. Try it without changing anything:  `"$python`" -I `"$script`" --dry-run"
Write-Host "Log: logs\watchdog.log (only written when something is wrong)."
