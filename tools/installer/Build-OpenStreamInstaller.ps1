[CmdletBinding()]
param(
    [string]$PluginDll = (Join-Path $PSScriptRoot "..\..\obs-plugin\build\openstream-obs.dll"),
    [string]$OutputDir = (Join-Path $PSScriptRoot "..\..\artifacts"),
    [string]$OutputBaseFilename = "openstream-obs-plugin-installer-windows-x64",
    [string]$OpenStreamVersion = $(if ($env:OPENSTREAM_VERSION) { $env:OPENSTREAM_VERSION } else { "1.0.2" })
)

$ErrorActionPreference = "Stop"

$resolvedDll = (Resolve-Path -LiteralPath $PluginDll).Path
if (-not (Test-Path -LiteralPath $resolvedDll)) {
    throw "Plugin DLL not found at $PluginDll"
}

$manifestPath = Join-Path $PSScriptRoot "windows\Cargo.toml"
if (-not (Test-Path -LiteralPath $manifestPath)) {
    throw "Installer Cargo.toml not found at $manifestPath"
}

$env:OPENSTREAM_PLUGIN_DLL = $resolvedDll
$env:OPENSTREAM_VERSION = $OpenStreamVersion.TrimStart('v')

Write-Host "Building OpenStream Windows installer v$($env:OPENSTREAM_VERSION)..."
& cargo build --release --manifest-path $manifestPath
if ($LASTEXITCODE -ne 0) {
    throw "cargo build failed with exit code $LASTEXITCODE"
}

$builtExe = Join-Path $PSScriptRoot "windows\target\release\openstream-installer.exe"
if (-not (Test-Path -LiteralPath $builtExe)) {
    throw "Expected built installer not found at $builtExe"
}

New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$destExe = Join-Path (Resolve-Path -LiteralPath $OutputDir).Path "$OutputBaseFilename.exe"
Copy-Item -LiteralPath $builtExe -Destination $destExe -Force

$sizeKb = [Math]::Round((Get-Item -LiteralPath $destExe).Length / 1KB, 1)
Write-Host "Built installer: $destExe ($sizeKb KB)"
