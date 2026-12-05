# Makes the PC tracker start automatically when you log in, and starts it now.
$dir = $PSScriptRoot
if (-not (Test-Path (Join-Path $dir 'config.json'))) {
    Write-Warning "config.json not found - the tracker will record locally but not sync. Copy config.example.json to config.json and fill it in."
}
$startup = [Environment]::GetFolderPath('Startup')
$lnk = Join-Path $startup 'LifeTracker.lnk'
$shell = New-Object -ComObject WScript.Shell
$sc = $shell.CreateShortcut($lnk)
$sc.TargetPath = "$env:WINDIR\System32\wscript.exe"
$sc.Arguments = '"' + (Join-Path $dir 'launch-hidden.vbs') + '"'
$sc.WorkingDirectory = $dir
$sc.Save()
Start-Process "$env:WINDIR\System32\wscript.exe" -ArgumentList ('"' + (Join-Path $dir 'launch-hidden.vbs') + '"')
Write-Host "Installed. LifeTracker will run at every login (shortcut: $lnk)."
Write-Host "Data & log: $env:LOCALAPPDATA\LifeTracker"
