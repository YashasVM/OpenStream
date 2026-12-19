param(
    [ValidateSet('Reset', 'Restore')]
    [string]$Action = 'Reset',
    [string]$Backup
)

$ErrorActionPreference = 'Stop'
$config = Join-Path $env:APPDATA 'obs-studio'
$backups = Join-Path $env:LOCALAPPDATA 'OpenStream-Demo-OBS-Backups'
if (Get-Process -Name obs64, obs32 -ErrorAction SilentlyContinue) {
    throw 'Close OBS before resetting or restoring its settings.'
}
New-Item -ItemType Directory -Path $backups -Force | Out-Null

function Save-CurrentConfig {
    if (Test-Path -LiteralPath $config) {
        $destination = Join-Path $backups ("obs-studio-{0}-{1}" -f (Get-Date -Format 'yyyyMMdd-HHmmss'), [guid]::NewGuid().ToString('N').Substring(0, 8))
        Move-Item -LiteralPath $config -Destination $destination
        Write-Host "Saved OBS configuration: $destination"
    }
}

if ($Action -eq 'Reset') {
    Save-CurrentConfig
    Write-Host 'OBS will create fresh default settings on its next launch.'
} else {
    if (-not $Backup) { throw 'Supply the saved directory with -Backup to restore it.' }
    $resolved = (Resolve-Path -LiteralPath $Backup).Path
    $root = (Resolve-Path -LiteralPath $backups).Path.TrimEnd('\') + '\'
    if (-not $resolved.StartsWith($root, [StringComparison]::OrdinalIgnoreCase) -or
        -not (Test-Path -LiteralPath $resolved -PathType Container)) {
        throw 'Backup must be a directory inside the OBS demo backups folder.'
    }
    Save-CurrentConfig
    Move-Item -LiteralPath $resolved -Destination $config
    Write-Host 'Restored OBS configuration.'
}
