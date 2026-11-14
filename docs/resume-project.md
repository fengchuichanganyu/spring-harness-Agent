# 简历与技术面试笔记

## 项目定位

**智能科研文献分析 Agent**：面向多篇公开论文的研究问题，解析 PDF、分别检索证据块，由 ReAct 工具调用生成带页码与 chunkId 的对比报告。项目从 spring-harness 二次开发，定位为可演示的 Java AI Agent 应用，不宣称企业级多租户或通用论文事实核验。

技术栈：Java 17、Spring Boot 3.5、Spring AI Alibaba 1.1.2.3、DashScope qwen-plus / Embedding / Rerank、Qdrant、SQLite、Spring AI MCP Client、Vue 3 / Vite、Docker Compose、JUnit / Mockito。

## 可写的四条技术亮点（均有代码与验收证据）

1. **ReAct 与工具轨迹**：复用 `ReActAgentService.runStreamInternal`，由模型产生 Tool Call，Java 执行工具并把结果作为 ToolResponse 回填；SSE 展示 `tool_call`、`tool_result`、`answer`。真实 calculator 与 arXiv MCP 调用均通过，不把模型恰好答对当作工具执行证据。代码：`agent/ReActAgentService.java`、`controller/AgentController.java`、`tool/ToolCallRecorder.java`。
2. **论文证据链与隔离 RAG**：`RagService.addDocument/searchPaper` 保留 PDF 原件、页码、docId/chunkId，并在 Qdrant 检索阶段按 docId 过滤；`PaperSearchService.search` 对每篇论文独立 TopK 与 Rerank；`ResearchReportValidator.validate` 回查工具返回块。长 PDF 的 Embedding 每批最多 20 块并在失败时回滚已尝试向量。公开论文 97 块、2 道固定问题：纯向量 Recall@1 为 1/2，Rerank 后 2/2，引用身份回查 2/2；样本太小，不能写成通用精度提升。代码：`rag/RagService.java`、`rag/PaperSearchService.java`、`tool/SearchPapersTool.java`、`rag/ResearchReportValidator.java`。
3. **语义长期记忆**：`MemoryStore` 用 SQLite 保存权威记录，`MemoryVectorIndex` 用独立 Qdrant collection 建索引；`MemoryService.retrieve/buildMemoryContext` 做 TopK、阈值筛选及 Prompt 长度限制，支持幂等补建和删除同步。真实同义问句召回、跨重启召回及删除后不召回已验证；阈值 0.43 未经大样本优化。代码：`memory/MemoryStore.java`、`memory/MemoryVectorIndex.java`、`memory/MemoryService.java`。
4. **最小 MCP 与工程化**：固定版本 arXiv MCP Server 通过 Docker STDIO 接入 Spring AI `ToolCallback`，过滤到只读搜索工具，真实完成 `tools/list`、`tools/call` 和 SSE 观察；容器不挂载主机目录。Qdrant Compose 持久化、Windows PowerShell 一键启动、Mock 与真实小样本评测均可复现。代码：`config/ResearchMcpToolFilterConfig.java`、`pse/McpToolProvider.java`、`start-backend.ps1`、`compose.qdrant.yml`、`src/test/java/.../rag/`。

## 必须区分的状态

| 类别 | 内容 |
| --- | --- |
| 已实现并实测 | Qdrant 写入/重启/删除、双论文隔离检索、真实 Embedding 与 Rerank、PDF 证据 ID 回查、ReAct Tool Call、SSE、语义记忆召回、arXiv MCP 工具调用、Maven/前端构建 |
| 源码存在但未做本项目真实验收 | PSE 多 Agent 高成本流程、投资工具、Docker 代码沙箱、模型接口断网后的恢复能力、在线并发负载 |
| 未来可改进 | 更大且人工标注的真实论文评测集、结论与证据的语义蕴含核验、Memory 阈值系统校准、MCP 中途断连恢复与多用户权限隔离 |

## 面试可能追问

- 为什么 docId 过滤必须进入 Qdrant 查询，而不能先全局 TopK 再 Java 过滤？
- Qdrant 与 SQLite 各自保存什么？向量写入成功/失败和删除失败如何补偿？
- PDF 页码与 chunkId 如何从解析、切分一路传到引用回查？哪些引用“已核实”仍可能语义不正确？
- Embedding 为什么按 20 块批量写入？第二批失败时如何避免孤儿向量？
- Rerank 前后如何比较？为何 1/2 到 2/2 不能写成“准确率提升 100%”？
- ReAct 如何将模型 Tool Call、Java 工具结果和下一轮模型调用连接起来？SSE 展示的是模型意图还是真实执行？
- MCP `tools/list` 与 `tools/call` 各在哪一层发生？为何只暴露搜索工具、不给容器挂载本地目录？
- 为什么 Memory 只能作为用户偏好/目标上下文，不能作为论文事实或引用？0.43 阈值如何进一步验证？
- DashScope 失败、Qdrant 不可用、MCP 初始化失败分别如何体现给用户或运维？

## Debug 时优先跟的调用链

1. **论文链**：`RagController.uploadDocument` → `RagService.addDocument` → `PagePdfDocumentReader`/`ParagraphTextSplitter` → Qdrant → `RagService.searchPaper` → `PaperSearchService.search` → `SearchPapersTool` → `ResearchAnalysisService.analyze` → `ReActAgentService.runWithTools` → `ResearchReportValidator.validate`。
2. **Agent/SSE 链**：`AgentController.reactChatStream` → `ReActAgentService.runStreamInternal` → 模型 Tool Call → `executeTool` → `ToolResponseMessage` → 下一轮模型 → SSE 事件。
3. **Memory 链**：`MemoryController.remember` → `MemoryService.saveMemory` → SQLite + `MemoryVectorIndex.ensureIndexed`；提问时 `MemoryService.retrieve` → Qdrant TopK → SQLite ID 回查 → `buildMemoryContext` → ReAct System Prompt。
4. **MCP 链**：`application.yml` STDIO → Spring AI MCP Client 初始化与 `tools/list` → `ResearchMcpToolFilterConfig` → `McpToolProvider.getTools` → `ReActAgentService.getAllTools/executeTool` → `tools/call` → SSE 工具结果。

原始指标、样本量和限制详见 [最终评测](final-evaluation.md)。
