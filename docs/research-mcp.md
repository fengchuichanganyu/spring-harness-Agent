# arXiv MCP integration (Windows local demo)

This stage uses one external MCP server: `ghcr.io/cyanheads/arxiv-mcp-server:1.8.0`.
It runs as a Docker STDIO child process. The container receives no host mounts
or DashScope key, has a read-only root filesystem, and only needs network access
to the public arXiv API. Spring AI filters discovery to the read-only
`arxiv_search_papers` tool. arXiv metadata is never treated as a citation from
an uploaded PDF; research comparison still uses its request-scoped
`search_papers` tool and existing citation validator.

## Start

```powershell
cd D:\java\spring-harness
docker compose -f compose.qdrant.yml up -d
docker pull ghcr.io/cyanheads/arxiv-mcp-server:1.8.0
.\start-backend.ps1 -EnableResearchMcp
```

The normal `./start-backend.ps1` keeps MCP disabled. Both modes disable automatic
memory extraction and Docker code sandbox. The script does not stop an existing
8080 process; stop the known backend first if changing modes. The MCP option
requires Docker Engine running. Node.js is not needed for this Docker setup.

At startup, `McpToolProvider` asks the Spring AI callback provider for its
tools (MCP `tools/list`) and logs the discovered name. A missing connection or
empty allowed list fails with a clear error. arXiv API outages during a tool
call appear as a failed `tool_result` in the ReAct SSE stream.

## Reproduce a tool call

```powershell
$question = 'Please use arxiv_search_papers to find Attention Is All You Need. Set max_results to 1. Give its first author and year.'
$url = 'http://localhost:8080/chat/agent/react/stream?model=qwen-plus&message=' + [uri]::EscapeDataString($question)
curl.exe -N $url
```

The SSE stream should include `tool_call`, `tool_result`, and `answer` events.
This request makes paid DashScope chat calls. Use the same request without MCP
only after restarting in the normal mode; the research PDF analysis endpoint
remains independent of this arXiv tool.
