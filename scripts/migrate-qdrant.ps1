#Requires -Version 5.1
param(
    [string]$QdrantUrl = 'http://127.0.0.1:6333',
    [string]$Collection = 'spring_harness_papers',
    [int]$Dimensions = 1024,
    [string]$PaperDir = [IO.Path]::Combine([Environment]::GetFolderPath('UserProfile'), '.spring-harness', 'papers'),
    [switch]$ValidateOnly
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$vectorPath = Join-Path $root 'data/vector-store.json'
$registryPath = Join-Path $root 'data/document-registry.json'
$evidencePath = Join-Path $root 'data/chunk-evidence.json'
foreach ($path in @($vectorPath, $registryPath, $evidencePath)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing historical RAG file: $path" }
}
$vectors = Get-Content -LiteralPath $vectorPath -Raw -Encoding UTF8 | ConvertFrom-Json
$registry = Get-Content -LiteralPath $registryPath -Raw -Encoding UTF8 | ConvertFrom-Json
$evidence = Get-Content -LiteralPath $evidencePath -Raw -Encoding UTF8 | ConvertFrom-Json
$records = @($vectors.PSObject.Properties)
$registeredIds = @{}
foreach ($document in $registry) {
    foreach ($id in $document.chunkIds) {
        if ($registeredIds.ContainsKey($id)) { throw "Duplicate registered chunk ID: $id" }
        $registeredIds[$id] = $document.docId
    }
    if ($document.fileName.ToLowerInvariant().EndsWith('.pdf')) {
        $pdf = Join-Path $PaperDir ($document.docId + '.pdf')
        if (-not (Test-Path -LiteralPath $pdf -PathType Leaf)) { throw "Original PDF missing for docId $($document.docId)" }
    }
}
if ($records.Count -ne $registeredIds.Count) { throw 'Vector count differs from registered chunk count' }
$points = @()
foreach ($record in $records) {
    $item = $record.Value
    $id = $record.Name
    if ($id -ne $item.id -or $id -notmatch '^[0-9a-f-]{36}$') { throw "Vector ID mismatch: $id" }
    if (-not $registeredIds.ContainsKey($id) -or $registeredIds[$id] -ne $item.metadata.docId) {
        throw "docId/chunkId mismatch: $id"
    }
    if (@($item.embedding).Count -ne $Dimensions) { throw "Unexpected vector dimension for $id" }
    if ($item.metadata.paperId) {
        $proof = $evidence.PSObject.Properties[$id].Value
        if ($null -eq $proof -or $proof.chunkId -ne $id -or
            $proof.docId -ne $item.metadata.docId -or
            [int]$proof.pageNumber -ne [int]$item.metadata.page_number -or
            $proof.content -ne $item.text) { throw "PDF evidence mismatch: $id" }
    }
    $payload = @{ doc_content = $item.text }
    foreach ($property in $item.metadata.PSObject.Properties) { $payload[$property.Name] = $property.Value }
    $points += @{ id = $id; vector = @($item.embedding); payload = $payload }
}
if (@($evidence.PSObject.Properties).Count -ne @($points | Where-Object { $_.payload.paperId }).Count) {
    throw 'PDF evidence count differs from indexed PDF chunks'
}
Write-Host "Validated $($points.Count) historical vectors ($Dimensions dimensions), $($registry.Count) documents and PDF evidence links."
if ($ValidateOnly) { return }
if ($QdrantUrl -notmatch '^http://(127\.0\.0\.1|localhost):[0-9]+/?$') {
    throw 'Migration is restricted to a local Qdrant REST endpoint'
}
if ($Collection -notmatch '^[A-Za-z0-9_-]+$') { throw 'Invalid Qdrant collection name' }
$base = $QdrantUrl.TrimEnd('/')
function Invoke-Qdrant($method, $uri, $body) {
    $args = @{ Method = $method; Uri = $uri; TimeoutSec = 15 }
    if ($null -ne $body) {
        $args.ContentType = 'application/json'
        $args.Body = [Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Depth 20 -Compress))
    }
    # Windows PowerShell 5.1 can decode JSON without a charset as Latin-1.
    # Decode Qdrant's UTF-8 bytes explicitly so Chinese source text compares correctly.
    $response = Invoke-WebRequest @args -UseBasicParsing
    return [Text.Encoding]::UTF8.GetString($response.RawContentStream.ToArray()) | ConvertFrom-Json
}
$collections = Invoke-Qdrant 'Get' "$base/collections" $null
$exists = @($collections.result.collections | Where-Object { $_.name -eq $Collection }).Count -gt 0
if (-not $exists) {
    $null = Invoke-Qdrant 'Put' "$base/collections/$Collection" @{ vectors = @{ size = $Dimensions; distance = 'Cosine' } }
}
$info = Invoke-Qdrant 'Get' "$base/collections/$Collection" $null
if ([int]$info.result.config.params.vectors.size -ne $Dimensions) {
    throw "Qdrant collection dimension is not $Dimensions; no vectors were changed"
}
$missing = @()
foreach ($point in $points) {
    $found = Invoke-Qdrant 'Post' "$base/collections/$Collection/points" @{
        ids = @($point.id); with_payload = $true; with_vector = $true
    }
    $existing = @($found.result | Where-Object { $null -ne $_ })
    if ($existing.Count -eq 0) { $missing += $point; continue }
    if ($existing.Count -ne 1 -or $existing[0].payload.docId -ne $point.payload.docId -or
        $existing[0].payload.doc_content -ne $point.payload.doc_content -or
        @($existing[0].vector).Count -ne $Dimensions) {
        throw "Existing Qdrant point differs from historical source: $($point.id)"
    }
    $storedPayload = $existing[0].payload
    if (@($storedPayload.PSObject.Properties).Count -ne $point.payload.Count) {
        throw "Existing Qdrant metadata differs: $($point.id)"
    }
    foreach ($name in $point.payload.Keys) {
        $stored = $storedPayload.PSObject.Properties[$name]
        if ($null -eq $stored -or [string]$stored.Value -cne [string]$point.payload[$name]) {
            throw "Existing Qdrant metadata differs at $name for $($point.id)"
        }
    }
    for ($i = 0; $i -lt $Dimensions; $i++) {
        if ([math]::Abs([double]$existing[0].vector[$i] - [double]$point.vector[$i]) -gt 0.00001) {
            throw "Existing Qdrant embedding differs: $($point.id)"
        }
    }
}
if ($missing.Count -gt 0) {
    $null = Invoke-Qdrant 'Put' "$base/collections/$Collection/points?wait=true" @{ points = $missing }
}
foreach ($point in $points) {
    $found = Invoke-Qdrant 'Post' "$base/collections/$Collection/points" @{
        ids = @($point.id); with_payload = $true; with_vector = $false
    }
    if (@($found.result | Where-Object { $null -ne $_ }).Count -ne 1 -or
        $found.result[0].payload.docId -ne $point.payload.docId) {
        throw "Qdrant post-write verification failed for $($point.id)"
    }
}
Write-Host "Qdrant migration complete: $($missing.Count) new points, $($points.Count - $missing.Count) existing points. Historical files were not modified."
