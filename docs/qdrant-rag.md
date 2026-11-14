# Qdrant RAG (Windows local development)

This project uses Spring AI 1.1.2 and its Qdrant Java client 1.13.0. The Compose
file pins Qdrant 1.14.1 to avoid a client/server compatibility warning. Qdrant
exposes REST on 127.0.0.1:6333 and gRPC on 127.0.0.1:6334. A Docker named
volume persists points across container restarts.

```powershell
cd D:\java\spring-harness
docker compose -f compose.qdrant.yml up -d
docker compose -f compose.qdrant.yml ps
```

If Docker Hub authentication is unavailable, the same official image can be
obtained from Google's Docker Hub cache, then tagged locally before Compose:

```powershell
docker pull mirror.gcr.io/qdrant/qdrant:v1.14.1
docker tag mirror.gcr.io/qdrant/qdrant:v1.14.1 qdrant/qdrant:v1.14.1
docker compose -f compose.qdrant.yml up -d
```

The old `data/vector-store.json`, document registry, evidence JSON, and original
PDFs must be kept. Before starting the backend in Qdrant mode, validate and
import the historical points once:

```powershell
.\scripts\migrate-qdrant.ps1 -ValidateOnly
.\scripts\migrate-qdrant.ps1
```

The migration checks every vector ID against the registry, verifies PDF page
and source text against evidence, enforces 1024 dimensions, and imports the
stored vectors without any Embedding API call. Re-running it checks existing
points and adds only missing points. It never edits or removes JSON/PDF files.
The source Embedding model must remain compatible with these stored vectors;
changing the model requires a separately reviewed new collection/reindex.

Start the backend with `start-backend.ps1` and verify
`http://localhost:8080/actuator/health`. The script loads `.env`, which is
ignored by Git. Qdrant is the default `VectorStore`; set
`RAG_VECTOR_STORE=simple` only to use the legacy JSON store for rollback.
The collection name and 1024-dimension setting are in `.env.example`.

Run no-cost tests with a deterministic mock Embedding model against the real
Qdrant container:

```powershell
$env:RUN_QDRANT_TESTS = 'true'
mvn test
Remove-Item Env:RUN_QDRANT_TESTS
```

The integration test uses its own temporary collection and PDF files. It
verifies filtered TopK, restart by recreating service objects, evidence page,
and one-paper deletion. A separate test checks the error when Qdrant is
unavailable. Real `/rag/papers/search` requests call DashScope Embedding and
Rerank and may incur charges.

Do not run `docker compose down -v`: that would remove the named Qdrant volume.
