# Semantic long-term memory (local single-user demo)

SQLite `memory_items` remains the authoritative record. Qdrant collection
`spring_harness_memory` holds a derived 1024-dimensional index and is separate
from `spring_harness_papers`. Both use the configured `EmbeddingModel`.

Start Qdrant with `docker compose -f compose.qdrant.yml up -d`, then restart
the backend with `./start-backend.ps1`. The script loads `.env` and disables
automatic LLM memory extraction for local development. Set `MEMORY_ENABLED=true`
to use manual memory storage and retrieval. Set `MEMORY_EXTRACT_ENABLED=true`
only when automatic extraction and its model calls are intended; the start
script overrides it to `false` for that process.

Existing memory records are **not** embedded automatically at startup. Run
`POST /api/memory/reindex` once after enabling Qdrant. It checks each SQLite ID
and embeds only missing or stale records. Repeating the request with no changes
returns `{"reindexed":0}`. This can make paid Embedding calls for old records.

Manual demo requests:

```powershell
$body = @{ category = 'preference'; content = 'I prefer Chinese research summaries.' } | ConvertTo-Json
$item = Invoke-RestMethod -Method Post http://localhost:8080/api/memory -ContentType 'application/json; charset=utf-8' -Body $body
Invoke-RestMethod 'http://localhost:8080/api/memory/search?query=Which%20language%20should%20my%20report%20use%3F&topK=3'
Invoke-RestMethod -Method Delete "http://localhost:8080/api/memory/$($item.id)"
```

`MEMORY_SIMILARITY_THRESHOLD` defaults to 0.43, calibrated on a small local
sample; `MEMORY_CONTEXT_MAX_CHARS` defaults to 800. Unrelated or failed searches
inject no memory. Qdrant failure during a write is reported, with the SQLite
record retained for reindexing. A failed vector delete leaves SQLite intact so
the operation can be retried. Research paper analysis uses its own scoped ReAct
prompt and evidence validator; memory is never a paper citation source.

The Qdrant memory payload contains plaintext content even if SQLite memory
encryption is enabled. Restrict Qdrant to localhost and protect its persistent
volume. This setup does not provide multi-user isolation.
