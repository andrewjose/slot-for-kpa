# slot server control: start | restart | stop | status
# Run through the .cmd files on the desktop, or: powershell -NoProfile -ExecutionPolicy Bypass -File server-control.ps1 restart
param([string]$Action = 'status')
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$port = 8080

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
function Show-Status {
    $procs = @(Get-ServerProcs)
    $loops = @(Get-LoopProcs)
    if (Test-Listening) { Write-Host "Server: RUNNING on 127.0.0.1:$port ($($procs.Count) process)" -ForegroundColor Green }
    else { Write-Host "Server: NOT answering on 127.0.0.1:$port" -ForegroundColor Yellow }
    Write-Host "Restart loop: $(if ($loops.Count) { 'running' } else { 'not running' })"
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
    'stop'    { Stop-All; Start-Sleep -Seconds 1; Write-Host 'Stopped.'; Show-Status }
    'start'   {
        if (Test-Listening) { Write-Host 'Already running.' } else { Start-Loop; Start-Sleep -Seconds 4 }
        Show-Status
    }
    'restart' {
        Stop-All
        Start-Sleep -Seconds 2
        Start-Loop
        Start-Sleep -Seconds 5
        Show-Status
    }
    default   { Write-Host "Unknown action '$Action'. Use start, restart, stop or status."; exit 2 }
}
