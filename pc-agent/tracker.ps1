# LifeTracker PC agent
# Records which app is in the foreground while you're actually using the PC
# (keyboard/mouse activity), and syncs hourly usage + active sessions to Supabase.
# Runs silently in the background; started at login by install.ps1.

param([string]$ConfigPath = (Join-Path $PSScriptRoot 'config.json'))

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

# --- single instance -----------------------------------------------------
$mutex = New-Object System.Threading.Mutex($false, 'Local\LifeTrackerPcAgent')
if (-not $mutex.WaitOne(0)) { exit }

Add-Type @"
using System;
using System.Runtime.InteropServices;
public static class LtWin32 {
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
    [StructLayout(LayoutKind.Sequential)] struct LASTINPUTINFO { public uint cbSize; public uint dwTime; }
    [DllImport("user32.dll")] static extern bool GetLastInputInfo(ref LASTINPUTINFO info);
    public static uint IdleMs() {
        LASTINPUTINFO i = new LASTINPUTINFO();
        i.cbSize = (uint)Marshal.SizeOf(i);
        GetLastInputInfo(ref i);
        return unchecked((uint)Environment.TickCount - i.dwTime);
    }
    public static uint ForegroundPid() {
        uint pid; GetWindowThreadProcessId(GetForegroundWindow(), out pid); return pid;
    }
}
"@

# --- settings --------------------------------------------------------------
$cfg = $null
if (Test-Path $ConfigPath) { $cfg = Get-Content $ConfigPath -Raw -Encoding UTF8 | ConvertFrom-Json }
function Get-Setting($name, $default) {
    if ($cfg -and ($cfg.PSObject.Properties.Name -contains $name) -and $null -ne $cfg.$name) { return $cfg.$name }
    return $default
}
$Device       = Get-Setting 'deviceName' "pc-$env:COMPUTERNAME"
$TickSec      = 5
$IdleLimitMs  = [int](Get-Setting 'idleSeconds' 120) * 1000   # no input this long => away
$IdleExempt   = @(Get-Setting 'idleExemptApps' @('vlc', 'mpc-hc64', 'PotPlayerMini64'))  # video players
$SyncEveryMin = 15
$KeepDays     = 10
$ExcludedProcs = @('LockApp', 'Idle', 'ShellExperienceHost', 'SearchHost', 'StartMenuExperienceHost')

$DataDir   = Join-Path $env:LOCALAPPDATA 'LifeTracker'
$StateFile = Join-Path $DataDir 'state.json'
$LogFile   = Join-Path $DataDir 'agent.log'
New-Item -ItemType Directory -Force $DataDir | Out-Null

function Write-Log($msg) {
    $line = "{0}  {1}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $msg
    Add-Content -Path $LogFile -Value $line -Encoding UTF8
    if ((Get-Item $LogFile).Length -gt 1MB) {
        Get-Content $LogFile -Tail 500 | Set-Content $LogFile -Encoding UTF8
    }
}

function Format-Iso([DateTimeOffset]$t) { $t.ToString("yyyy-MM-dd'T'HH:mm:sszzz") }

# --- state -----------------------------------------------------------------
# apps:     key "day|hour|proc" -> @{ day; hour; app_id; app_name; ms; launches }
# sessions: list of @{ start; end }  (ISO strings)
$apps = @{}
$sessions = New-Object System.Collections.ArrayList
$historyUploaded = $false

if (Test-Path $StateFile) {
    try {
        $s = Get-Content $StateFile -Raw -Encoding UTF8 | ConvertFrom-Json
        foreach ($a in @($s.apps)) {
            if ($null -eq $a) { continue }
            $apps["$($a.day)|$($a.hour)|$($a.app_id)"] = @{
                day = $a.day; hour = [int]$a.hour; app_id = $a.app_id; app_name = $a.app_name
                ms = [long]$a.ms; launches = [int]$a.launches
            }
        }
        foreach ($x in @($s.sessions)) { if ($x) { [void]$sessions.Add(@{ start = $x.start; end = $x.end }) } }
        $historyUploaded = [bool]$s.historyUploaded
    } catch { Write-Log "Could not read state: $_" }
}

function Save-State {
    $cutoff = (Get-Date).AddDays(-$KeepDays).ToString('yyyy-MM-dd')
    foreach ($k in @($apps.Keys)) { if ($apps[$k].day -lt $cutoff) { $apps.Remove($k) } }
    $old = @($sessions | Where-Object { $_.start.Substring(0, 10) -lt $cutoff })
    foreach ($o in $old) { $sessions.Remove($o) }
    $obj = @{ apps = @($apps.Values); sessions = @($sessions); historyUploaded = $historyUploaded }
    $tmp = "$StateFile.tmp"
    [IO.File]::WriteAllText($tmp, (ConvertTo-Json -InputObject $obj -Depth 4), [Text.Encoding]::UTF8)
    Move-Item -Force $tmp $StateFile
}

# --- app names -------------------------------------------------------------
$nameCache = @{}
function Get-AppName($proc, $procId) {
    if ($nameCache.ContainsKey($proc)) { return $nameCache[$proc] }
    $name = $proc
    try {
        $desc = (Get-Process -Id $procId).MainModule.FileVersionInfo.FileDescription
        if ($desc -and $desc.Trim()) { $name = $desc.Trim() }
    } catch { }
    $nameCache[$proc] = $name
    return $name
}

# --- sync --------------------------------------------------------------------
function Send-Rows($table, $onConflict, $rows) {
    if ($rows.Count -eq 0) { return }
    $headers = @{
        apikey       = $cfg.supabaseKey
        'x-sync-key' = $cfg.syncKey
        Prefer       = 'resolution=merge-duplicates,return=minimal'
    }
    $base = $cfg.supabaseUrl.Trim() -replace '(/rest/v1)?/*$', ''
    $url = "$base/rest/v1/$($table)?on_conflict=$onConflict"
    for ($i = 0; $i -lt $rows.Count; $i += 500) {
        $chunk = @($rows[$i..([Math]::Min($i + 499, $rows.Count - 1))])
        $body = [Text.Encoding]::UTF8.GetBytes((ConvertTo-Json -InputObject $chunk -Depth 3 -Compress))
        Invoke-RestMethod -Method Post -Uri $url -Headers $headers -Body $body `
            -ContentType 'application/json; charset=utf-8' -TimeoutSec 30 | Out-Null
    }
}

function Sync-Now {
    if (-not ($cfg -and $cfg.supabaseUrl -and $cfg.supabaseKey -and $cfg.syncKey)) { return }
    $days = if ($historyUploaded) { 2 } else { $KeepDays }
    $first = (Get-Date).Date.AddDays(-$days).ToString('yyyy-MM-dd')
    $appRows = New-Object System.Collections.ArrayList
    foreach ($a in $apps.Values) {
        if ($a.day -ge $first) {
            [void]$appRows.Add([ordered]@{ device = $Device; day = $a.day; hour = $a.hour; app_id = $a.app_id
                app_name = $a.app_name; ms = $a.ms; launches = $a.launches; notifications = 0 })
        }
    }
    $sessRows = New-Object System.Collections.ArrayList
    foreach ($x in $sessions) {
        if ($x.start.Substring(0, 10) -ge $first) {
            [void]$sessRows.Add([ordered]@{ device = $Device; start_at = $x.start; end_at = $x.end })
        }
    }
    Send-Rows 'app_usage' 'device,day,hour,app_id' $appRows
    Send-Rows 'screen_sessions' 'device,start_at' $sessRows
    $script:historyUploaded = $true
    Write-Log "Synced $($appRows.Count) app rows, $($sessRows.Count) sessions"
}

# --- main loop ---------------------------------------------------------------
Write-Log "Agent started as '$Device'"
$lastTick = [DateTimeOffset]::Now
$lastProc = $null
$current = $null         # current session hashtable
$lastSave = [DateTime]::MinValue
$lastSync = [DateTime]::MinValue

while ($true) {
    Start-Sleep -Seconds $TickSec
    try {
        $now = [DateTimeOffset]::Now
        $gapMs = ($now - $lastTick).TotalMilliseconds
        $elapsed = [Math]::Min($gapMs, $TickSec * 2000)
        $lastTick = $now
        # PC was asleep/hibernating: close the session at its last recorded moment.
        if ($gapMs -gt 30000) { $current = $null; $lastProc = $null }
        $idle = [LtWin32]::IdleMs()

        $fgPid = [LtWin32]::ForegroundPid()
        $proc = $null
        if ($fgPid -gt 0) { try { $proc = (Get-Process -Id $fgPid).ProcessName } catch { } }
        if ($proc -in $ExcludedProcs) { $proc = $null }

        $active = $proc -and (($idle -lt $IdleLimitMs) -or ($proc -in $IdleExempt))

        if ($active) {
            $day = $now.ToString('yyyy-MM-dd'); $hour = $now.Hour
            $key = "$day|$hour|$proc"
            if (-not $apps.ContainsKey($key)) {
                $apps[$key] = @{ day = $day; hour = $hour; app_id = $proc; app_name = (Get-AppName $proc $fgPid); ms = [long]0; launches = 0 }
            }
            $apps[$key].ms += [long]$elapsed
            if ($proc -ne $lastProc) { $apps[$key].launches++ }
            $lastProc = $proc

            if (-not $current) {
                $current = @{ start = (Format-Iso $now.AddMilliseconds(-$elapsed)); end = (Format-Iso $now) }
                [void]$sessions.Add($current)
            } else {
                $current.end = Format-Iso $now
            }
        } else {
            if ($current) {
                # The session really ended when input stopped, not when we noticed.
                $endAt = $now.AddMilliseconds(-[Math]::Min($idle, $IdleLimitMs))
                $startAt = [DateTimeOffset]::Parse($current.start)
                if ($endAt -lt $startAt) { $endAt = $startAt }
                $current.end = Format-Iso $endAt
                $current = $null
            }
            $lastProc = $null
        }

        if (((Get-Date) - $lastSave).TotalSeconds -ge 60) { Save-State; $lastSave = Get-Date }
        if (((Get-Date) - $lastSync).TotalMinutes -ge $SyncEveryMin) {
            $lastSync = Get-Date
            try { Sync-Now; Save-State } catch { Write-Log "Sync failed: $_" }
        }
    } catch {
        Write-Log "Tick error: $_"
    }
}

function Sync-Now {
    if (-not ($cfg -and $cfg.supabaseUrl -and $cfg.supabaseKey -and $cfg.syncKey)) { return }
    $days = if ($historyUploaded) { 2 } else { $KeepDays }
    $first = (Get-Date).Date.AddDays(-$days).ToString('yyyy-MM-dd')
    $appRows = New-Object System.Collections.ArrayList
    foreach ($a in $apps.Values) {
        if ($a.day -ge $first) {
            [void]$appRows.Add([ordered]@{ device = $Device; day = $a.day; hour = $a.hour; app_id = $a.app_id
                app_name = $a.app_name; ms = $a.ms; launches = $a.launches; notifications = 0 })
        }
    }
    $sessRows = New-Object System.Collections.ArrayList
    foreach ($x in $sessions) {
        if ($x.start.Substring(0, 10) -ge $first) {
            [void]$sessRows.Add([ordered]@{ device = $Device; start_at = $x.start; end_at = $x.end })
        }
    }
    Send-Rows 'app_usage' 'device,day,hour,app_id' $appRows
    Send-Rows 'screen_sessions' 'device,start_at' $sessRows
    $script:historyUploaded = $true
    Write-Log "Synced $($appRows.Count) app rows, $($sessRows.Count) sessions"
}

# --- main loop ---------------------------------------------------------------
Write-Log "Agent started as '$Device'"
$lastTick = [DateTimeOffset]::Now
$lastProc = $null
$current = $null         # current session hashtable
$lastSave = [DateTime]::MinValue
$lastSync = [DateTime]::MinValue

while ($true) {
    Start-Sleep -Seconds $TickSec
    try {
        $now = [DateTimeOffset]::Now
        $gapMs = ($now - $lastTick).TotalMilliseconds
        $elapsed = [Math]::Min($gapMs, $TickSec * 2000)
        $lastTick = $now
        # PC was asleep/hibernating: close the session at its last recorded moment.
        if ($gapMs -gt 30000) { $current = $null; $lastProc = $null }
        $idle = [LtWin32]::IdleMs()

        $fgPid = [LtWin32]::ForegroundPid()
        $proc = $null
        if ($fgPid -gt 0) { try { $proc = (Get-Process -Id $fgPid).ProcessName } catch { } }
        if ($proc -in $ExcludedProcs) { $proc = $null }

        $active = $proc -and (($idle -lt $IdleLimitMs) -or ($proc -in $IdleExempt))

        if ($active) {
            $day = $now.ToString('yyyy-MM-dd'); $hour = $now.Hour
            $key = "$day|$hour|$proc"
            if (-not $apps.ContainsKey($key)) {
                $apps[$key] = @{ day = $day; hour = $hour; app_id = $proc; app_name = (Get-AppName $proc $fgPid); ms = [long]0; launches = 0 }
            }
            $apps[$key].ms += [long]$elapsed
            if ($proc -ne $lastProc) { $apps[$key].launches++ }
            $lastProc = $proc

            if (-not $current) {
                $current = @{ start = (Format-Iso $now.AddMilliseconds(-$elapsed)); end = (Format-Iso $now) }
                [void]$sessions.Add($current)
            } else {
                $current.end = Format-Iso $now
            }
        } else {
            if ($current) {
                # The session really ended when input stopped, not when we noticed.
                $endAt = $now.AddMilliseconds(-[Math]::Min($idle, $IdleLimitMs))
                $startAt = [DateTimeOffset]::Parse($current.start)
                if ($endAt -lt $startAt) { $endAt = $startAt }
                $current.end = Format-Iso $endAt
                $current = $null
            }
            $lastProc = $null
        }

        if (((Get-Date) - $lastSave).TotalSeconds -ge 60) { Save-State; $lastSave = Get-Date }
        if (((Get-Date) - $lastSync).TotalMinutes -ge $SyncEveryMin) {
            $lastSync = Get-Date
            try { Sync-Now; Save-State } catch { Write-Log "Sync failed: $_" }
        }
    } catch {
        Write-Log "Tick error: $_"
    }
}
