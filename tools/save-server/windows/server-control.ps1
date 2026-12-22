# slot server control: start | restart | stop | status
# Run through the .cmd files on the desktop, or: powershell -NoProfile -ExecutionPolicy Bypass -File server-control.ps1 restart
param([string]$Action = 'status')
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$port = 8080
# While this file is there the server is stopped on purpose and the watchdog leaves it off.
$stoppedFlag = Join-Path $here 'config\stopped'

function Get-ServerProcs {
    Get-CimInstance Win32_Process | Where-Object {
        $_.CommandLine -and $_.CommandLine -like '*save_server.py*' -and $_.Name -like 'python*'
    }
}
function Get-LoopProcs {
    Get-CimInstance Win32_Process | Where-Object {
        $_.CommandLine -and $_.CommandLine -like '*run-at-boot.bat*' -and $_.Name -eq 'cmd.exe'
    }
}
function Test-Listening {
    try {
        $c = New-Object System.Net.Sockets.TcpClient
        $iar = $c.BeginConnect('127.0.0.1', $port, $null, $null)
        $ok = $iar.AsyncWaitHandle.WaitOne(1500) -and $c.Connected
        $c.Close()
        return $ok
    } catch { return $false }
}
function Set-StoppedFlag {
    try {
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $stoppedFlag) | Out-Null
        Set-Content -LiteralPath $stoppedFlag -Value 'stopped with server-control.ps1'
    } catch {
        Write-Host "Could not write config\stopped: the watchdog, if installed, will start the server again." -ForegroundColor Yellow
    }
}
function Clear-StoppedFlag {
    if (Test-Path -LiteralPath $stoppedFlag) {
        try { Remove-Item -LiteralPath $stoppedFlag -Force }
        catch { Write-Host 'Could not remove config\stopped: the watchdog stays off until it is deleted.' -ForegroundColor Yellow }
    }
}
function Show-Status {
    $procs = @(Get-ServerProcs)
    $loops = @(Get-LoopProcs)
    if (Test-Listening) { Write-Host "Server: RUNNING on 127.0.0.1:$port ($($procs.Count) process)" -ForegroundColor Green }
    else { Write-Host "Server: NOT answering on 127.0.0.1:$port" -ForegroundColor Yellow }
    Write-Host "Restart loop: $(if ($loops.Count) { 'running' } else { 'not running' })"
    if (Test-Path -LiteralPath $stoppedFlag) { Write-Host 'Stopped on purpose (config\stopped): the watchdog leaves it off.' }
    $rr = Join-Path $here 'config\roms-root.txt'
    if (Test-Path -LiteralPath $rr) { Write-Host ("ROM folder: " + (Get-Content -LiteralPath $rr -TotalCount 1)) }
    else { Write-Host 'ROM folder: not set (saves only). Put the path in config\roms-root.txt' }
    $log = Join-Path $here 'logs\server.log'
    if (Test-Path -LiteralPath $log) {
        Write-Host '--- last log lines ---'
        Get-Content -LiteralPath $log -Tail 12
    }
}
function Stop-All {
    foreach ($p in @(Get-LoopProcs)) { try { Stop-Process -Id $p.ProcessId -Force } catch {} }
    foreach ($p in @(Get-ServerProcs)) { try { Stop-Process -Id $p.ProcessId -Force } catch {} }
}
function Start-Loop {
    if (@(Get-LoopProcs).Count -eq 0) {
        Start-Process -FilePath 'conhost.exe' -ArgumentList '--headless', 'cmd.exe', '/c', ('"' + (Join-Path $here 'run-at-boot.bat') + '"') -WorkingDirectory $here -WindowStyle Hidden
    }
}

switch ($Action.ToLower()) {
    'status'  { Show-Status }
    'stop'    {
        # Written first, so the watchdog cannot act between the kill and the flag.
        Set-StoppedFlag
        Stop-All
        Start-Sleep -Seconds 1
        if (Test-Listening) {
            Clear-StoppedFlag
            Write-Host 'NOT stopped: something still answers on the port. Run this as administrator.' -ForegroundColor Yellow
        } else { Write-Host 'Stopped.' }
        Show-Status
    }
    'start'   {
        Clear-StoppedFlag
        if (Test-Listening) { Write-Host 'Already running.' } else { Start-Loop; Start-Sleep -Seconds 4 }
        Show-Status
    }
    'restart' {
        Clear-StoppedFlag
        Stop-All
        Start-Sleep -Seconds 2
        Start-Loop
        Start-Sleep -Seconds 5
        Show-Status
    }
    default   { Write-Host "Unknown action '$Action'. Use start, restart, stop or status."; exit 2 }
}
