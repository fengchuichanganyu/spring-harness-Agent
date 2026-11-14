#Requires -Version 5.1
param([switch]$IncludePublicPaper)

$ErrorActionPreference = 'Stop'
$previous = @{}
Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    $envFile = Join-Path (Get-Location) '.env'
    if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
        throw 'Missing .env; prepare it from .env.example first.'
    }
    foreach ($line in [IO.File]::ReadAllLines($envFile, [Text.Encoding]::UTF8)) {
        $entry = $line.Trim()
        if (-not $entry -or $entry.StartsWith('#')) { continue }
        if ($entry -notmatch '^(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            throw 'Invalid .env entry; expected NAME=value.'
        }
        $name = $Matches[1]
        $value = $Matches[2].Trim()
        if ($value -match '^(["''])(.*?)\1\s*(?:#.*)?$') { $value = $Matches[2] }
        else { $value = ($value -replace '\s+#.*$', '').TrimEnd() }
        $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    }
    if ([string]::IsNullOrWhiteSpace($env:DASHSCOPE_API_KEY) -or
        $env:DASHSCOPE_API_KEY -match '(?i)your[-_ ]?api[-_ ]?key|placeholder|^changeme$') {
        throw 'DashScope key is missing or a placeholder.'
    }
    foreach ($pair in @(
        @('RUN_RAG_EVAL', 'true'),
        @('RUN_PUBLIC_PAPER_EVAL', $(if ($IncludePublicPaper) { 'true' } else { 'false' })),
        @('SPRING_AI_MCP_CLIENT_ENABLED', 'false'),
        @('MCP_ENABLED', 'false'),
        @('MEMORY_EXTRACT_ENABLED', 'false')
    )) {
        $name = $pair[0]
        if (-not $previous.ContainsKey($name)) {
            $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        }
        [Environment]::SetEnvironmentVariable($name, $pair[1], 'Process')
    }
    $maven = Get-Command mvn.cmd -CommandType Application -ErrorAction Stop
    $tests = if ($IncludePublicPaper) { 'RagEvaluationTest,PublicPaperEvaluationTest' } else { 'RagEvaluationTest' }
    Write-Host 'Running the fixed RAG evaluation. This makes paid Embedding/Rerank calls once per case.'
    & $maven.Source "-Dtest=$tests" test
    if ($LASTEXITCODE -ne 0) { throw "RAG evaluation failed with Maven exit code $LASTEXITCODE." }
    Write-Host 'Results: target/rag-evaluation.json and, when selected, target/rag-evaluation-public.json'
} finally {
    foreach ($name in $previous.Keys) {
        [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
    }
    Pop-Location
}
