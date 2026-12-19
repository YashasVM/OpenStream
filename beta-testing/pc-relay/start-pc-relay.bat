@echo off
setlocal
cd /d "%~dp0"
if not exist "web\vendor\hls.min.js" (
    echo Installing dependencies and bundling hls.js for OBS Browser Source...
    call npm ci || call npm install
    if errorlevel 1 (
        echo ERROR: npm install failed. Cannot start PC Relay without hls.js.
        pause
        exit /b 1
    )
    call npm run vendor
    if errorlevel 1 (
        echo ERROR: Failed to bundle web\vendor\hls.min.js.
        pause
        exit /b 1
    )
)
if not exist "web\vendor\hls.min.js" (
    echo ERROR: web\vendor\hls.min.js is missing. Run "npm ci && npm run vendor" first.
    pause
    exit /b 1
)

set "KEY_DIR=%USERPROFILE%\.openstream-irl-beta"
set "KEY_FILE=%KEY_DIR%\access-key.txt"
if not exist "%KEY_DIR%" mkdir "%KEY_DIR%"
if not exist "%KEY_FILE%" (
    powershell -NoProfile -Command "[Guid]::NewGuid().ToString('N')" > "%KEY_FILE%"
)
set /p CREATE_SESSION_TOKEN=<"%KEY_FILE%"

set "HOST=127.0.0.1"
set "PORT=8790"
set "CLOUDFLARE_ACCOUNT_ID=bb13c5aed893f0140aacff72cab0747b"

echo ============================================================
echo  OpenStream IRL - Personal PC Relay
echo ============================================================
echo  Open in browser: https://irl.yash0.in/
echo  Access key file: %KEY_FILE%
echo ============================================================
start "OpenStream Cloudflare Tunnel" /min cmd /k "cf tunnels run openstream-irl-beta"
node self-hosted/server.mjs
pause
