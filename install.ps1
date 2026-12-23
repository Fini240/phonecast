# PhoneCast for Windows, in one line (PowerShell):
#   irm https://raw.githubusercontent.com/Fini240/phonecast/main/install.ps1 | iex
# Downloads the newest release into your user folder (no admin rights), adds Start menu and desktop shortcuts
# and starts PhoneCast. Downloaded this way, Windows SmartScreen doesn't stop the app (it isn't code-signed).
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$url = 'https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast-windows-x64.zip'
$dir = if ($env:PHONECAST_DIR) { $env:PHONECAST_DIR } else { Join-Path $env:LOCALAPPDATA 'Programs\PhoneCast' }
if (-not [Environment]::Is64BitOperatingSystem) { Write-Host 'Pockdoor needs 64-bit Windows.'; return }
$zip = Join-Path $env:TEMP ("phonecast-" + [guid]::NewGuid() + ".zip")
Write-Host 'Downloading Pockdoor...'
Invoke-WebRequest $url -OutFile $zip -UseBasicParsing
if (-not $env:PHONECAST_NO_OPEN) { Get-Process PhoneCast -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep 1 }
New-Item -ItemType Directory -Force $dir | Out-Null
Expand-Archive $zip -DestinationPath $dir -Force
Remove-Item $zip
Get-ChildItem $dir -Recurse -File | Unblock-File
$exe = Join-Path $dir 'PhoneCast.exe'
$shell = New-Object -ComObject WScript.Shell
foreach ($folder in @([Environment]::GetFolderPath('Programs'), [Environment]::GetFolderPath('Desktop'))) {
    Remove-Item (Join-Path $folder 'PhoneCast.lnk') -ErrorAction SilentlyContinue   # the shortcut from before the rename
    $link = $shell.CreateShortcut((Join-Path $folder 'Pockdoor.lnk'))
    $link.TargetPath = $exe; $link.WorkingDirectory = $dir; $link.Save()
}
Write-Host "Pockdoor is installed in $dir."
if (-not $env:PHONECAST_NO_OPEN) { Write-Host 'Starting it: the setup assistant takes you through the rest.'; Start-Process $exe }
