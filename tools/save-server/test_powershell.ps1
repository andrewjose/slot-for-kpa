# Tests for the .ps1 files here: every one parses (and is plain ASCII, for Windows PowerShell 5.1),
# and check-server.ps1 judges the saved outputs in check-fixtures\ correctly. Changes nothing on the PC.
# Run:  pwsh -NoProfile -File tools/save-server/test_powershell.ps1     (CI runs this)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$shell = (Get-Process -Id $PID).Path
$script:failures = 0
$script:checks = 0

function Assert($Condition, [string]$What) {
    $script:checks++
    if (-not $Condition) { Write-Host "FAIL: $What"; $script:failures++ }
}

foreach ($file in @(Get-ChildItem -LiteralPath $here -Recurse -Filter *.ps1)) {
    $tokens = $null
    $errors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($file.FullName, [ref]$tokens, [ref]$errors)
    Assert ($errors.Count -eq 0) "$($file.Name) parses: $($errors -join '; ')"
    $bytes = [System.IO.File]::ReadAllBytes($file.FullName)
    Assert (@($bytes | Where-Object { $_ -gt 127 }).Count -eq 0) "$($file.Name) is ASCII"
}

function Invoke-Check([string]$Dir) {
    $out = & $shell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $here 'check-server.ps1') -FixtureDir $Dir
    return New-Object psobject -Property @{ Code = $LASTEXITCODE; Text = (@($out) -join "`n") }
}
function Count-State($Result, [string]$State) {
    return @($Result.Text -split "`n" | Where-Object { $_ -match "^$State " }).Count
}
function Assert-Counts($Result, [string]$Name, [int]$Code, [int]$Ok, [int]$Problem, [int]$Unknown) {
    $got = "exit $($Result.Code), $(Count-State $Result 'OK') OK, $(Count-State $Result 'PROBLEM') PROBLEM, $(Count-State $Result 'UNKNOWN') UNKNOWN"
    Assert ($got -eq "exit $Code, $Ok OK, $Problem PROBLEM, $Unknown UNKNOWN") "$Name gave $got`n$($Result.Text)"
    Assert ($Result.Text -notmatch 'example-tailnet') "$Name prints the server name"
}

$fixtures = Join-Path $here 'check-fixtures'

$good = Invoke-Check (Join-Path $fixtures 'good')
Assert-Counts $good 'good' 0 10 0 0

$bad = Invoke-Check (Join-Path $fixtures 'bad')
Assert-Counts $bad 'bad' 1 1 9 0
foreach ($line in @(
        "Set-ScheduledTask -TaskName 'slot Save Server'",
        'make-watchdog-task.ps1',
        'server-control.ps1" restart',
        'Set-Service -Name Tailscale -StartupType Automatic',
        'Start-Service -Name Tailscale',
        'tailscale set --unattended',
        'Disable key expiry',
        'powercfg /change standby-timeout-ac 0',
        'powercfg /change hibernate-timeout-ac 0')) {
    Assert ($bad.Text.Contains($line)) "bad shows the fix '$line'"
}

# German powercfg: the AC value is read, not the battery one.
$german = Invoke-Check (Join-Path $fixtures 'german')
Assert-Counts $german 'german' 1 9 1 0
Assert ($german.Text -match 'OK +Sleep on AC power: never') 'german: sleep never on AC'
Assert ($german.Text -match 'PROBLEM +Hibernate on AC power: after 180 minutes') 'german: hibernate on AC'
Assert ($german.Text -match 'expiry is disabled') 'german: no key expiry'

$temp = Join-Path ([System.IO.Path]::GetTempPath()) ('slot-check-' + [Guid]::NewGuid().ToString('N'))
try {
    # Nothing readable: nothing is OK.
    New-Item -ItemType Directory -Path $temp | Out-Null
    Assert-Counts (Invoke-Check $temp) 'empty' 2 0 0 10

    Copy-Item -Path (Join-Path (Join-Path $fixtures 'good') '*') -Destination $temp
    Set-Content -LiteralPath (Join-Path $temp 'serve-status.txt') -Value @('https://pc.example-tailnet.ts.net (tailnet only)', '|-- / proxy http://127.0.0.1:3000')
    $r = Invoke-Check $temp
    Assert-Counts $r 'other program on 443' 1 8 1 1
    Assert ($r.Text.Contains('tailscale serve --bg --https=8443 http://127.0.0.1:8080')) 'keeps the other entry on 443'

    Set-Content -LiteralPath (Join-Path $temp 'serve-status.txt') -Value 'No serve config'
    $r = Invoke-Check $temp
    Assert ($r.Text.Contains('tailscale serve --bg --https=443 http://127.0.0.1:8080')) 'suggests 443 when free'

    Copy-Item -Path (Join-Path (Join-Path $fixtures 'good') '*') -Destination $temp -Force
    $soon = [DateTime]::UtcNow.AddDays(20).ToString("yyyy-MM-ddTHH:mm:ssZ", [Globalization.CultureInfo]::InvariantCulture)
    Set-Content -LiteralPath (Join-Path $temp 'tailscale-status.json') -Value "{`"BackendState`":`"Running`",`"Self`":{`"KeyExpiry`":`"$soon`"}}"
    Set-Content -LiteralPath (Join-Path $temp 'local-options.txt') -Value '200'
    Set-Content -LiteralPath (Join-Path $temp 'powercfg-sleep.txt') -Value 'Power Setting GUID: 29f6c1db-86da-48c5-9fdb-f2b67b1f44da'
    $r = Invoke-Check $temp
    Assert-Counts $r 'key soon, open server, cut powercfg' 1 6 2 2
    Assert ($r.Text -match 'PROBLEM +Tailscale key expiry') 'under 30 days is a problem'
    Assert ($r.Text -match 'expected 401') 'a server without a login is a problem'

    Set-Content -LiteralPath (Join-Path $temp 'elevated.txt') -Value 'False'
    Set-Content -LiteralPath (Join-Path $temp 'boot-task.json') -Value '{"Found":false}'
    Assert ((Invoke-Check $temp).Text -match "UNKNOWN +Boot task") 'a task that may only be hidden is UNKNOWN'
} finally {
    Remove-Item -LiteralPath $temp -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "PowerShell: $($script:checks) checks, $($script:failures) failures."
if ($script:failures) { exit 1 }
exit 0
