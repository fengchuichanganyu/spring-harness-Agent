#Requires -Version 5.1
<#
Run from PowerShell: .\start-backend.ps1
Loads .env as literal values (never executes its contents).
Local development disables MCP, Docker sandbox and automatic memory extraction.
#>
param([switch]$EnableResearchMcp, [ValidateRange(1, 65535)][int]$Port)
$ErrorActionPreference = 'Stop'
$exitCode = 0
$originalEnvironment = @{}
Push-Location -LiteralPath $PSScriptRoot
try {
    $envFile = Join-Path $PSScriptRoot '.env'
    if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
        throw 'Missing .env in the project root. Create it from .env.example and configure your key first.'
    }

    $settings = @{}
    $lineNumber = 0
    foreach ($line in [IO.File]::ReadAllLines($envFile, [Text.Encoding]::UTF8)) {
        $lineNumber++
        $text = $line.Trim()
        if (-not $text -or $text.StartsWith('#')) { continue }
        if ($text -notmatch '^(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            throw "Invalid .env entry at line $lineNumber. Expected NAME=value."
        }
        $name = $Matches[1]
        $value = $Matches[2].Trim()
        if ($value.StartsWith('"') -or $value.StartsWith("'")) {
            if ($value -notmatch '^(["''])(.*?)\1\s*(?:#.*)?$') {
                throw "Invalid quoted value in .env at line $lineNumber."
            }
            $value = $Matches[2]
        } else {
            $value = ($value -replace '\s+#.*$', '').TrimEnd()
        }
        $settings[$name] = $value
    }

    $apiKey = [string]$settings['DASHSCOPE_API_KEY']
    if ([string]::IsNullOrWhiteSpace($apiKey) -or
        $apiKey -match '(?i)your[-_ ]?api[-_ ]?key|placeholder|^sk-x{3,}$|^<.*>$|^changeme$') {
        throw 'DASHSCOPE_API_KEY is missing or is a placeholder. Update .env before starting.'
    }

    # Process-only overrides: .env and model configuration are never rewritten.
    $settings['SPRING_AI_MCP_CLIENT_ENABLED'] = if ($EnableResearchMcp) { 'true' } else { 'false' }
    $settings['MCP_ENABLED'] = if ($EnableResearchMcp) { 'true' } else { 'false' }
    $settings['SANDBOX_ENABLED'] = 'false'
    $settings['MEMORY_EXTRACT_ENABLED'] = 'false'
    if ($PSBoundParameters.ContainsKey('Port')) {
        $settings['SERVER_PORT'] = [string]$Port
    } elseif (-not $settings.ContainsKey('SERVER_PORT')) {
        $settings['SERVER_PORT'] = '8081'
    }
    if (-not $settings.ContainsKey('SERVER_ADDRESS')) { $settings['SERVER_ADDRESS'] = '127.0.0.1' }
    foreach ($name in $settings.Keys) {
        $originalEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $settings[$name], 'Process')
    }

    $maven = Get-Command mvn.cmd -CommandType Application -ErrorAction SilentlyContinue
    if (-not $maven) { throw 'mvn.cmd was not found on PATH. Add your installed Maven bin directory to PATH.' }
    $port = 8081
    if ($env:SERVER_PORT -and (-not [int]::TryParse($env:SERVER_PORT, [ref]$port) -or $port -lt 1 -or $port -gt 65535)) {
        throw 'SERVER_PORT must be an integer between 1 and 65535.'
    }
    $listeners = @(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue)
    if ($listeners.Count -gt 0) {
        $ownerIds = @($listeners.OwningProcess | Sort-Object -Unique)
        $existingBackend = $false
        foreach ($ownerId in $ownerIds) {
            $process = Get-CimInstance Win32_Process -Filter "ProcessId=$ownerId" -ErrorAction SilentlyContinue
            if ($process.CommandLine -match 'com\.example\.springharness\.SpringHarnessApplication(?:\s|$)') {
                $existingBackend = $true
            }
        }
        if ($existingBackend) {
            try { $health = Invoke-RestMethod "http://localhost:$port/actuator/health" -TimeoutSec 5 }
            catch { $health = $null }
            if ($health.status -eq 'UP') {
                Write-Host "Backend is already running and healthy at http://localhost:$port (PID: $($ownerIds -join ', '))."
                Write-Host 'No second instance was started. New .env settings apply only after restarting the existing backend.'
                return
            }
        }
        throw "Port $port is already occupied (PID: $($ownerIds -join ', ')). No process was stopped. Check its owner before restarting."
    }
    if (-not $env:RAG_VECTOR_STORE -or $env:RAG_VECTOR_STORE -eq 'qdrant') {
        $qdrantHost = if ($env:QDRANT_HOST) { $env:QDRANT_HOST } else { '127.0.0.1' }
        if ($qdrantHost -eq '127.0.0.1' -or $qdrantHost -eq 'localhost') {
            try { $null = Invoke-WebRequest 'http://127.0.0.1:6333/healthz' -UseBasicParsing -TimeoutSec 3 }
            catch { throw 'Qdrant health check failed at 127.0.0.1:6333. Start compose.qdrant.yml before the backend.' }
        }
    }
    $modeMessage = if ($EnableResearchMcp) { 'Starting backend with read-only arXiv MCP. Sandbox and automatic memory extraction are disabled.' } else { 'Starting backend. MCP, sandbox and automatic memory extraction are disabled.' }
    Write-Host $modeMessage
    Write-Host "Backend target: http://$($env:SERVER_ADDRESS):$port"
    Write-Host 'Press Ctrl+C to stop.'
    & $maven.Source spring-boot:run
    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) { throw "Maven exited with code $exitCode. See the error output above." }
} catch {
    if ($exitCode -eq 0) { $exitCode = 1 }
    # Do not dump environment variables, .env lines, or invocation arguments.
    Write-Host ('Backend start failed: ' + $_.Exception.Message) -ForegroundColor Red
    if ([Environment]::UserInteractive) {
        try { $null = Read-Host 'Press Enter to close' } catch { }
    }
} finally {
    foreach ($name in $originalEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $originalEnvironment[$name], 'Process')
    }
    Pop-Location
}
exit $exitCode
