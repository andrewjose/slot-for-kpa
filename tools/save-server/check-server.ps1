# Read-only check of the slot save server PC: one line per item, OK / PROBLEM / UNKNOWN.
# Under a PROBLEM it prints the command that fixes it. It runs none of them and changes nothing.
# Offline; Windows PowerShell 5.1 and PowerShell 7. Best from an administrator PowerShell:
#   powershell -NoProfile -ExecutionPolicy Bypass -File check-server.ps1
# -FixtureDir <dir> reads saved command output instead of asking this PC (used by test_powershell.ps1).
# Exit code: 0 all OK, 1 at least one PROBLEM, 2 no PROBLEM but something UNKNOWN.
param([string]$FixtureDir = '', [int]$Port = 0)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$live = -not $FixtureDir
$bootTask = 'slot Save Server'
$watchTask = 'slot Save Server - Watchdog'
$standbyGuid = '29f6c1db-86da-48c5-9fdb-f2b67b1f44da'
$hibernateGuid = '9d7815a6-7ee4-497e-8888-515a05f02364'
$script:counts = @{ OK = 0; PROBLEM = 0; UNKNOWN = 0 }

function Report([string]$State, [string]$Item, [string]$Detail, [string[]]$Fix = @()) {
    $script:counts[$State]++
    Write-Host ('{0,-8} {1}: {2}' -f $State, $Item, $Detail)
    foreach ($f in $Fix) { Write-Host "         fix: $f" }
}

# ---- reading (every function returns $null when it cannot read) -------------------------------------

function Read-Saved([string]$Name) {
    $path = Join-Path $FixtureDir $Name
    if (-not (Test-Path -LiteralPath $path)) { return $null }
    return [string](Get-Content -LiteralPath $path -Raw)
}

function ConvertFrom-JsonText([string]$Text) {
    if (-not $Text) { return $null }
    try { return ($Text | ConvertFrom-Json) } catch { return $null }
}

function Test-Elevated {
    if (-not $live) { return ((Read-Saved 'elevated.txt') -match 'True') }
    try {
        $me = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
        return $me.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    } catch { return $false }
}

function Get-TaskFacts([string]$Name, [string]$Saved) {
    if (-not $live) { return ConvertFrom-JsonText (Read-Saved $Saved) }
    try {
        $t = Get-ScheduledTask -TaskName $Name -ErrorAction Stop
    } catch {
        if ($_.CategoryInfo.Category -eq 'ObjectNotFound') { return New-Object psobject -Property @{ Found = $false } }
        return $null
    }
    return New-Object psobject -Property @{
        Found                      = $true
        Enabled                    = ([string]$t.State -ne 'Disabled')
        ExecutionTimeLimit         = [string]$t.Settings.ExecutionTimeLimit
        DisallowStartIfOnBatteries = [bool]$t.Settings.DisallowStartIfOnBatteries
        StopIfGoingOnBatteries     = [bool]$t.Settings.StopIfGoingOnBatteries
    }
}

# Status code of an OPTIONS request without a login, or 'none' when there is no HTTP answer.
function Get-OptionsCode([string]$Url, [string]$Saved) {
    if (-not $live) {
        $text = Read-Saved $Saved
        if ($null -eq $text) { return $null }
        return $text.Trim()
    }
    try {
        if ($Url -like 'https:*') {
            [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
        }
        $request = [Net.WebRequest]::Create($Url)
        $request.Method = 'OPTIONS'
        $request.Timeout = 10000
        if ($Url -like 'http://127.*') { $request.Proxy = $null }
        $response = $request.GetResponse()
        $code = [int]$response.StatusCode
        $response.Close()
        return [string]$code
    } catch {
        $e = $_.Exception
        while ($e -and -not ($e -is [Net.WebException])) { $e = $e.InnerException }
        if ($e -and $e.Response) { return [string][int]$e.Response.StatusCode }
        return 'none'
    }
}

function Get-ServiceFacts {
    if (-not $live) { return ConvertFrom-JsonText (Read-Saved 'tailscale-service.json') }
    try {
        $s = Get-Service -Name Tailscale -ErrorAction Stop
    } catch {
        if ($_.CategoryInfo.Category -eq 'ObjectNotFound') { return New-Object psobject -Property @{ Found = $false } }
        return $null
    }
    return New-Object psobject -Property @{ Found = $true; Status = [string]$s.Status; StartType = [string]$s.StartType }
}

function Find-Tailscale {
    $c = Get-Command tailscale.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($c) { return $c.Source }
    foreach ($dir in @($env:ProgramFiles, ${env:ProgramFiles(x86)})) {
        if ($dir) {
            $p = Join-Path $dir 'Tailscale\tailscale.exe'
            if (Test-Path -LiteralPath $p) { return $p }
        }
    }
    return $null
}

# Output of a program as one string; $null when it is missing or fails. Error output is never shown.
function Get-CommandText([string]$Exe, [string[]]$Arguments, [string]$Saved) {
    if (-not $live) { return Read-Saved $Saved }
    if (-not $Exe) { return $null }
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $Exe @Arguments 2>$null
        if ($LASTEXITCODE -ne 0) { return $null }
        return (@($out) -join "`n")
    } catch { return $null }
}

# ---- helpers ----------------------------------------------------------------------------------------

function Get-BootBatPort {
    $bat = Join-Path $here 'run-at-boot.bat'
    if (Test-Path -LiteralPath $bat) {
        foreach ($line in @(Get-Content -LiteralPath $bat)) {
            if ($line -notmatch '^\s*(rem |::)' -and $line -match 'save_server\.py.*?--port[ =]+(\d+)') { return [int]$Matches[1] }
        }
    }
    return 8080
}

function Find-ServerFile([string]$Name) {
    $p = Join-Path $here $Name
    if (Test-Path -LiteralPath $p) { return $p }
    $w = Join-Path (Join-Path $here 'windows') $Name
    if (Test-Path -LiteralPath $w) { return $w }
    return $p
}

# The last two numbers of a setting's block are the current AC and DC values. Labels are translated, so only GUIDs and numbers are read.
function Get-AcSeconds([string]$Text, [string]$Guid) {
    if (-not $Text) { return $null }
    $inside = $false
    $numbers = @()
    foreach ($line in ($Text -split "`r?`n")) {
        if ($line -match '[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}') {
            $inside = ($Matches[0] -eq $Guid)
            continue
        }
        if ($inside -and $line -match '0x([0-9a-fA-F]{1,8})\b') { $numbers += [Convert]::ToInt64($Matches[1], 16) }
    }
    # minimum, maximum, increment, AC, DC
    if ($numbers.Count -lt 5) { return $null }
    return $numbers[$numbers.Count - 2]
}

# ---- the items --------------------------------------------------------------------------------------

if ($Port -le 0) { if ($live) { $Port = Get-BootBatPort } else { $Port = 8080 } }
$elevated = Test-Elevated
$local = "http://127.0.0.1:$Port"
$watchScript = Find-ServerFile 'make-watchdog-task.ps1'
$watchFix = "powershell -NoProfile -ExecutionPolicy Bypass -File `"$watchScript`""

Write-Host 'slot Save Server check (read-only: nothing is changed)'
if (-not $elevated) { Write-Host 'Not an administrator PowerShell: tasks that run as SYSTEM may show as UNKNOWN.' }

$item = "Boot task '$bootTask'"
$t = Get-TaskFacts $bootTask 'boot-task.json'
if ($null -eq $t) {
    Report 'UNKNOWN' $item 'cannot read the task'
} elseif (-not $t.Found) {
    if ($elevated) {
        Report 'PROBLEM' $item 'not registered, the server does not start with the PC' @(
            "py -3 `"$(Find-ServerFile 'setup_server.py')`" --no-snapshot --no-tailscale")
    } else {
        Report 'UNKNOWN' $item 'not visible without administrator rights'
    }
} else {
    $wrong = @()
    $fix = @()
    if (-not $t.Enabled) {
        $wrong += 'disabled'
        $fix += "Enable-ScheduledTask -TaskName '$bootTask'"
    }
    $limit = [string]$t.ExecutionTimeLimit
    $settings = $false
    if ($limit -and $limit -ne 'PT0S') { $wrong += "Windows ends it after $($limit -replace '^PT?', '')"; $settings = $true }
    if ($t.DisallowStartIfOnBatteries -or $t.StopIfGoingOnBatteries) { $wrong += 'not allowed to run on battery'; $settings = $true }
    if ($settings) {
        $fix += "`$s = (Get-ScheduledTask -TaskName '$bootTask').Settings; `$s.ExecutionTimeLimit = 'PT0S'; `$s.DisallowStartIfOnBatteries = `$false; `$s.StopIfGoingOnBatteries = `$false; Set-ScheduledTask -TaskName '$bootTask' -Settings `$s"
    }
    if ($wrong.Count) { Report 'PROBLEM' $item ($wrong -join '; ') $fix }
    else { Report 'OK' $item 'enabled, no time limit, runs on battery' }
}

$item = "Watchdog task"
$t = Get-TaskFacts $watchTask 'watchdog-task.json'
if ($null -eq $t) {
    Report 'UNKNOWN' $item 'cannot read the task'
} elseif (-not $t.Found) {
    if ($elevated) { Report 'PROBLEM' $item 'not installed, a hung server stays hung' @($watchFix) }
    else { Report 'UNKNOWN' $item 'not visible without administrator rights' }
} elseif (-not $t.Enabled) {
    Report 'PROBLEM' $item 'disabled' @("Enable-ScheduledTask -TaskName '$watchTask'")
} elseif ($t.DisallowStartIfOnBatteries -or $t.StopIfGoingOnBatteries) {
    Report 'PROBLEM' $item 'not allowed to run on battery' @($watchFix)
} else {
    Report 'OK' $item 'installed and enabled'
}

$item = 'Server answering'
$code = Get-OptionsCode "$local/" 'local-options.txt'
$restart = "powershell -NoProfile -ExecutionPolicy Bypass -File `"$(Find-ServerFile 'server-control.ps1')`" restart"
$stopped = ''
if ($live -and (Test-Path -LiteralPath (Join-Path (Join-Path $here 'config') 'stopped'))) {
    $stopped = ' (config\stopped is there: stopped on purpose, the watchdog leaves it off)'
}
if ($null -eq $code) { Report 'UNKNOWN' $item 'could not ask' }
elseif ($code -eq '401') { Report 'OK' $item "port $Port asks for a login" }
elseif ($code -eq 'none') { Report 'PROBLEM' $item "no answer on 127.0.0.1:$Port$stopped" @($restart) }
else { Report 'PROBLEM' $item "port $Port answers HTTP $code, expected 401$stopped" @($restart) }

$item = 'Tailscale service'
$s = Get-ServiceFacts
$serviceFix = @('Set-Service -Name Tailscale -StartupType Automatic', 'Start-Service -Name Tailscale')
if ($null -eq $s) { Report 'UNKNOWN' $item 'cannot read the service' }
elseif (-not $s.Found) { Report 'PROBLEM' $item 'not installed' @('winget install tailscale.tailscale') }
elseif ($s.Status -eq 'Running' -and $s.StartType -eq 'Automatic') { Report 'OK' $item 'running, starts with Windows' }
else { Report 'PROBLEM' $item "status $($s.Status), start type $($s.StartType)" $serviceFix }

$ts = $null
if ($live) { $ts = Find-Tailscale }
$status = ConvertFrom-JsonText (Get-CommandText $ts @('status', '--json', '--peers=false') 'tailscale-status.json')

# The URL is used for the HTTPS check but never printed: the output can be pasted elsewhere.
$item = 'Tailscale serve'
$serve = Get-CommandText $ts @('serve', 'status') 'serve-status.txt'
$url = $null
$usedPorts = @()
if ($null -eq $serve) {
    Report 'UNKNOWN' $item "cannot read 'tailscale serve status'"
} else {
    $current = $null
    foreach ($line in ($serve -split "`r?`n")) {
        if ($line -match '^\s*(https://[^\s]+)') {
            $current = $Matches[1].TrimEnd('/')
            if ($current -match ':(\d+)$') { $usedPorts += [int]$Matches[1] } else { $usedPorts += 443 }
        } elseif ($current -and $line -match "^\|--\s+/\s+proxy\s+http://(127\.0\.0\.1|localhost):$Port/?\s*$") {
            $url = $current
        } elseif ($line -notmatch '^\|--') {
            $current = $null
        }
    }
    if ($url) {
        Report 'OK' $item "HTTPS is forwarded to port $Port"
    } else {
        $https = 443
        if ($usedPorts -contains 443) { $https = 8443 }
        Report 'PROBLEM' $item "no HTTPS entry for port $Port" @("tailscale serve --bg --https=$https $local")
    }
}

$item = 'HTTPS through the ts.net name'
if (-not $url) {
    Report 'UNKNOWN' $item 'no serve entry to try; fix Tailscale serve above first'
} else {
    $code = Get-OptionsCode "$url/" 'https-options.txt'
    $after = 'fix the PROBLEM above (server, Tailscale service or serve), then run this again'
    if ($null -eq $code) { Report 'UNKNOWN' $item 'could not ask' }
    elseif ($code -eq '401') { Report 'OK' $item 'asks for a login' }
    elseif ($code -eq 'none') { Report 'PROBLEM' $item 'no answer' @($after, 'if everything else is OK: enable HTTPS certificates in the Tailscale admin console (DNS page)') }
    else { Report 'PROBLEM' $item "answers HTTP $code, expected 401" @($after) }
}

$item = 'Tailscale unattended mode'
$prefs = ConvertFrom-JsonText (Get-CommandText $ts @('debug', 'prefs') 'tailscale-prefs.json')
# Tailscale leaves ForceDaemon out of the JSON when it is false.
if ($null -eq $prefs -or ($null -eq $prefs.PSObject.Properties['WantRunning'] -and $null -eq $prefs.PSObject.Properties['ForceDaemon'])) {
    Report 'UNKNOWN' $item "cannot read 'tailscale debug prefs'"
} elseif ($prefs.ForceDaemon -eq $true) {
    Report 'OK' $item 'on: connected also when nobody is logged in'
} else {
    Report 'PROBLEM' $item 'off: after a restart the PC is unreachable until someone logs in' @(
        'tailscale set --unattended     (check the option with: tailscale set --help)')
}

$item = 'Tailscale key expiry'
$keyFix = @('Tailscale admin console > Machines > this PC > Disable key expiry')
if ($null -eq $status -or $null -eq $status.Self) {
    Report 'UNKNOWN' $item "cannot read 'tailscale status'"
} else {
    $expiry = $null
    $unreadable = $false
    $raw = $status.Self.KeyExpiry
    if ($raw -is [datetime]) {
        $expiry = $raw.ToUniversalTime()
    } elseif ($raw) {
        try { $expiry = [DateTimeOffset]::Parse([string]$raw, [Globalization.CultureInfo]::InvariantCulture).UtcDateTime }
        catch { $unreadable = $true }
    }
    if ($status.Self.Expired -eq $true) {
        Report 'PROBLEM' $item 'the key has expired' (@('tailscale up     (signs in again)') + $keyFix)
    } elseif ($unreadable) {
        Report 'UNKNOWN' $item 'cannot read the date'
    } elseif ($expiry -and $expiry.Year -gt 1) {
        $days = [int][Math]::Floor(($expiry - [DateTime]::UtcNow).TotalDays)
        $date = $expiry.ToString('yyyy-MM-dd', [Globalization.CultureInfo]::InvariantCulture)
        if ($days -lt 30) { Report 'PROBLEM' $item "expires $date ($days days)" $keyFix }
        else { Report 'OK' $item "expires $date ($days days)" }
    } elseif ($status.BackendState -eq 'Running') {
        Report 'OK' $item 'no expiry date (expiry is disabled)'
    } else {
        Report 'UNKNOWN' $item 'Tailscale is not connected'
    }
}

$power = Get-CommandText 'powercfg.exe' @('/query', 'SCHEME_CURRENT', 'SUB_SLEEP') 'powercfg-sleep.txt'
foreach ($pair in @(@('Sleep on AC power', $standbyGuid, 'standby-timeout-ac'), @('Hibernate on AC power', $hibernateGuid, 'hibernate-timeout-ac'))) {
    $seconds = Get-AcSeconds $power $pair[1]
    if ($null -eq $seconds) { Report 'UNKNOWN' $pair[0] 'cannot read the power setting' }
    elseif ($seconds -eq 0) { Report 'OK' $pair[0] 'never' }
    else { Report 'PROBLEM' $pair[0] "after $([Math]::Round($seconds / 60)) minutes" @("powercfg /change $($pair[2]) 0") }
}

Write-Host "Summary: $($script:counts.OK) OK, $($script:counts.PROBLEM) PROBLEM, $($script:counts.UNKNOWN) UNKNOWN."
if ($script:counts.PROBLEM) {
    Write-Host 'Nothing was changed. Run the fix commands yourself, in an administrator PowerShell.'
    exit 1
}
if ($script:counts.UNKNOWN) { exit 2 }
exit 0
