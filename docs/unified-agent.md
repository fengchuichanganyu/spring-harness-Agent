# 智能科研 Agent 统一入口

首页只使用 `POST /api/assistant/agent/stream`。前端传递问题、可选的 `docIds` 和近期会话消息；模型在同一 ReAct 循环中自主选择本地 `search_papers`、只读 arXiv MCP 工具或直接回答。

- `docIds` 为空：后端在请求开始时固定为当前全部有效 PDF。普通问题不必检索。
- `docIds` 非空：后端逐一验证 ID、PDF 类型和原文件存在，工具只能使用这批 ID。
- 普通论文问题：一次带 `docId IN (...)` 过滤的 Qdrant TopK 召回，一次统一 Rerank，优先保留不同论文的证据。
- 明确要求逐篇综合分析：`search_papers` 使用 `coverAll=true` 和 `offset`，每批最多五篇；最多四次工具调用。工具返回 `retrievedDocIds`（只表示找到证据）、`insufficientEvidenceDocIds`、`failedDocIds`、`nextOffset` 和总论文数。
- 服务端根据逐篇结构化报告的四个小节及每节有效引用计算 `researchStatus`。只有每篇都满足格式与引用来源身份条件才是 `complete`；部分完成是 `partial`，没有有效逐篇结果是 `failed`。SSE `answer` 包含各类 ID，`done` 含状态；状态只证明服务端结构与引用身份检查，不证明结论在语义上正确。
- PDF 引用只接受本次工具返回的 `docId`、页码、`chunkId` 组合，并从原文证据存储回查。身份校验不等于语义蕴含验证。arXiv 元数据与长期记忆不能当作 PDF 原文引用。

旧 `/api/research/analyze` 保留兼容，已取消双篇限制；首页不调用它。MCP 默认关闭，需要时按 `docs/research-mcp.md` 启动。没有 PDF 时普通聊天和 arXiv 搜索不受影响。

默认后端 `127.0.0.1:8081`、前端 `127.0.0.1:5175`，Vite 代理使用相同的 `SERVER_PORT`。已有 `.env` 的旧 `SERVER_PORT=8080` 需要单独调整或用启动脚本的端口参数覆盖。测试：`mvn test`、`npm run build`，以及启用 `RUN_QDRANT_TESTS=true` 后运行 `QdrantRagIntegrationTest`。真实模型行为需单独验收，不能由 Mock 测试推断。
