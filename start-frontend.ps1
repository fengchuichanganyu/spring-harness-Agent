#Requires -Version 5.1
# Run from PowerShell: .\start-frontend.ps1
# Uses existing dependencies and an installed Node.js; never stops other processes.
param([ValidateRange(1, 65535)][int]$BackendPort)
$ErrorActionPreference = 'Stop'
$exitCode = 0
$originalPath = $env:PATH
$originalServerPort = $env:SERVER_PORT
Push-Location -LiteralPath $PSScriptRoot
try {
    Set-Location -LiteralPath (Join-Path $PSScriptRoot 'frontend')
    $node = Get-Command node.exe -CommandType Application -ErrorAction SilentlyContinue
    $nodePath = if ($node) { $node.Source } else { $null }
    if (-not $nodePath) {
        $candidates = @('D:\nvm\v24.14.0\node.exe')
        if ($env:NVM_SYMLINK) { $candidates += Join-Path $env:NVM_SYMLINK 'node.exe' }
        if ($env:ProgramFiles) { $candidates += Join-Path $env:ProgramFiles 'nodejs\node.exe' }
        $nodePath = $candidates | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
    }
    if (-not $nodePath) { throw 'No installed Node.js found. Add your existing Node.js directory to PATH.' }
    $nodeDirectory = Split-Path -Parent $nodePath
    $npm = Join-Path $nodeDirectory 'npm.cmd'
    if (-not (Test-Path -LiteralPath $npm -PathType Leaf)) { throw 'npm.cmd is missing from the selected Node.js directory.' }
    if (-not (Test-Path -LiteralPath 'node_modules/vite/bin/vite.js' -PathType Leaf)) {
        throw 'Frontend dependencies are missing. This script does not install dependencies.'
    }
    $env:PATH = $nodeDirectory + ';' + $originalPath
    if (-not $PSBoundParameters.ContainsKey('BackendPort')) {
        $BackendPort = 8081
        $envFile = Join-Path $PSScriptRoot '.env'
        if (Test-Path -LiteralPath $envFile -PathType Leaf) {
            foreach ($line in [IO.File]::ReadAllLines($envFile, [Text.Encoding]::UTF8)) {
                if ($line -match '^\s*SERVER_PORT\s*=\s*([0-9]+)\s*(?:#.*)?$') {
                    $BackendPort = [int]$Matches[1]
                }
            }
        }
    }
    if ($BackendPort -lt 1 -or $BackendPort -gt 65535) { throw 'Backend port must be 1..65535.' }
    $env:SERVER_PORT = [string]$BackendPort
    $listeners = @(Get-NetTCPConnection -State Listen -LocalPort 5175 -ErrorAction SilentlyContinue)
    if ($listeners.Count -gt 0) {
        throw "Frontend port 5175 is already occupied (PID: $(($listeners.OwningProcess | Sort-Object -Unique) -join ', ')). No process was stopped."
    }
    try { $health = Invoke-RestMethod "http://127.0.0.1:$BackendPort/actuator/health" -TimeoutSec 5 }
    catch { throw "Backend health check failed at 127.0.0.1:$BackendPort. Start the backend first." }
    if ($health.status -ne 'UP') { throw "Backend at 127.0.0.1:$BackendPort is not healthy." }
    Write-Host "Proxying API requests to http://127.0.0.1:$BackendPort"
    Write-Host 'Starting frontend at http://localhost:5175. Press Ctrl+C to stop.'
    # strictPort fails if 5175 is occupied, without switching ports or stopping its owner.
    & $npm run dev -- --port 5175 --strictPort
    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) { throw "Vite/npm exited with code $exitCode. See the error output above." }
} catch {
    if ($exitCode -eq 0) { $exitCode = 1 }
    Write-Host ('Frontend start failed: ' + $_.Exception.Message) -ForegroundColor Red
    if ([Environment]::UserInteractive) {
        try { $null = Read-Host 'Press Enter to close' } catch { }
    }
} finally {
    $env:PATH = $originalPath
    $env:SERVER_PORT = $originalServerPort
    Pop-Location
}
exit $exitCode
