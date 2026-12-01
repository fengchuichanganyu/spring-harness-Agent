# 智能科研文献分析 Agent：最终评测记录

本记录对应 2026-10-28 的本机 Windows 11 / Java 17 / Spring AI Alibaba 1.1.2.3 / Qdrant 1.14.1 / DashScope qwen3.7 Embedding 与 Rerank。指标来自固定问题、真实 Qdrant 与模型调用；样本很小，不代表通用准确率。原始逐题结果由测试写入 `target/rag-evaluation.json` 和 `target/rag-evaluation-public.json`（`target/` 不提交）。

## 固定数据与标注

1. `src/test/resources/rag-eval/synthetic-trial.pdf`、`synthetic-survey.pdf`：本项目自生成、无私人信息的单页合成文献样本，每篇只有一个预标注证据块。四道固定问题分别询问试验问题数（100）、基线准确率（70%）、调查摘要数（80）、需纠正引用比例（25%）。正确块由论文名及页 1 标注，上传时映射到新生成的 docId/chunkId。
2. 公开论文：[Attention Is All You Need](https://arxiv.org/abs/1706.03762)，从 `https://arxiv.org/pdf/1706.03762` 下载到忽略的 `target/rag-eval/attention-is-all-you-need.pdf`，不随仓库再分发。固定 PDF SHA-256：`BDFAA68D8984F0DC02BEACA527B76F207D99B666D31D1DA728EE0728182DF697`。两道固定问题询问 WMT 2014 英德与英法翻译的 BLEU 分数；预标注正确证据为原文包含 `28.4`、`41.8` 的块。上传后产生 97 个块。

所有评测在随机命名的临时 Qdrant 集合与临时文件目录中完成，结束后删除这些临时集合；用户已有论文集合未清理。`Recall@K` 的分母是固定问题数，分子是前 K 个结果包含预标注正确块的问题数。引用可回查率只核对返回块的 docId、pageNumber、chunkId 和原文，不等于事实蕴含性验证。

## 实测结果

| 数据 / 指标 | 纯向量 | 向量候选 + Rerank | 说明 |
| --- | ---: | ---: | --- |
| 合成样本 Recall@1（4 题） | 4/4 | 4/4 | 每篇只有一个块，不能证明精排收益 |
| 合成样本引用可回查 | — | 4/4 | 4 个返回块均回查成功 |
| 合成样本平均调用耗时 | 检索 139.5 ms | Rerank 172.8 ms | 各 4 次，分别计时；不含上传 |
| 公开论文 Recall@1（2 题） | 1/2 | 2/2 | 仅 2 题，不能外推提升比例 |
| 公开论文 Recall@3（2 题） | 2/2 | — | 精排输入使用向量 Top10 候选 |
| 公开论文引用可回查 | — | 2/2 | 两个首位结果均指向页 1 |
| 公开论文单次上传 | — | 5,088 ms | 97 块；按每批最多 20 块写入 |

公开论文逐题耗时：英德题向量检索 195 ms、Rerank 276 ms；英法题向量检索 111 ms、Rerank 188 ms。这里的 Rerank 时间是获得候选后的单独调用时间；没有并发压测、分位数或成本收益推断。

## 无证据、Agent、Memory、MCP

- 确定性 Mock：没有真实工具检索记录或返回证据时，`ResearchReportValidator` 输出四节“未找到充分证据”，`verified=false`；不存在的引用会被剔除。
- 真实无证据问题（询问两份合成论文参与者出生日期）做了两次诊断请求：第一次返回 `verified=true`、2 个可回查引用、0 节明确回退；第一次报告正文未留存，不能判断其中是否有事实编造。第二次返回 `verified=false`、0 个证据、4 节明确回退。**明确模板拒答为 1/2 次**，尚不稳定；不能宣称无证据问题总能拒答。Java 引用校验只验证身份与原文块一致，不验证每个结论的语义蕴含。
- ReAct：此前真实 calculator 测试确认模型产生 Tool Call、Java 工具执行并回填结果；普通 Agent 的长期记忆测试中，1 次 qwen-plus 调用回答出仅保存在 SQLite/Qdrant 的合成目标，访问计数由 1 增至 2，测试记忆已删除。
- Memory：确定性 Embedding 集成测试验证同义表达命中而 SQL LIKE 未命中、重启后仍可召回、删除后不可召回；真实样例的相关 / 不相关相似度约为 0.461 / 0.198。当前阈值 0.43 是小样本经验值，**不是最优阈值**。
- MCP：一次真实 SSE 请求发现并调用 `arxiv_search_papers`，工具调用约 4.8 秒，整次 SSE 约 7.8 秒；返回 arXiv ID `1706.03762`，Agent 给出标题、首位作者与年份。禁用命令模拟外部服务不可用时，隔离的 18081 后端启动以非零码失败且没有监听端口；错误链指向 MCP 客户端初始化。未对在线中途断连做真实压力测试。
- 失败路径：Mock 测试覆盖 Qdrant 检索/删除失败、记忆索引失败及补建、MCP 工具发现失败。模型接口 Connection reset 的恢复属于外部网络条件，当前没有做高频重试或故障注入压测。

## 复现

先启动 Qdrant，并从 `.env.example` 准备本地 `.env`。合成样本评测执行 `./scripts/evaluate-rag.ps1`。公开论文可用以下 PowerShell 命令下载到忽略的 `target/rag-eval/` 路径并核对 SHA-256；下载来自 arXiv，不触发模型调用：

```powershell
New-Item -ItemType Directory -Force target/rag-eval | Out-Null
curl.exe -L -C - --max-time 180 -o target/rag-eval/attention-is-all-you-need.pdf https://arxiv.org/pdf/1706.03762
Get-FileHash target/rag-eval/attention-is-all-you-need.pdf -Algorithm SHA256
```

哈希匹配上文记录后，执行 `./scripts/evaluate-rag.ps1 -IncludePublicPaper`。两种评测都**会产生少量付费 Embedding/Rerank 调用**，脚本不会自动高频重试。常规 `mvn test` 跳过付费评测类；其余测试使用 Mock 或本地 Qdrant。

---

## V1.1 端到端优化对照评测（2026-12-01）

在同机环境（Windows 11 / Java 17 / Qdrant 1.14.1 / DashScope `qwen3.7-text-embedding` & `qwen3.7-text-rerank`）下，基于两篇公开顶会论文 **Attention Is All You Need**（`arXiv:1706.03762`）与 **BERT**（`arXiv:1810.04805`），共切分 **176 个块**，构造 **20 道固定基准问题**（各 10 题，覆盖口语化表达与多轮模糊指代），由 `AgentOptimizationBenchmarkTest`（`RUN_BENCHMARK=true`）输出原始逐题报告至 `target/benchmark-report.json`。

### 1. RAG 检索 A/B 对照（2 篇论文 / 176 块 / 20 题）

| 实验组 | 配置 | Recall@1 | Recall@3 | MRR | 向量检索 P50 / P95 | Rerank P50 / avg | 引用可回查 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Baseline（优化前） | `overlap=0` + 原始问句 + 纯向量 | 13/20 (65.0%) | 16/20 (80.0%) | 0.767 | 92 ms / 119 ms | — | 20/20 |
| + Overlap & Query Rewrite | `overlap=60` + 规则清洗/指代补全 + 纯向量 | 15/20 (75.0%) | 20/20 (100.0%) | 0.858 | 95 ms / 127 ms | — | 20/20 |
| Full Pipeline（+ Rerank） | `overlap=60` + Query Rewrite + DashScope Rerank | **19/20 (95.0%)** | **20/20 (100.0%)** | **0.975** | 95 ms / 127 ms | 188 ms / 246 ms | **20/20** |

> 说明：Recall@1 较 Baseline 提升 **+30.0 个百分点**（65% → 95%），Recall@3 提升 **+20.0 个百分点**（80% → 100%），MRR 从 **0.767 提升至 0.975**。样本规模为 2 篇论文 20 题，用于验证本系统优化方向的有效性，不外推为任意语料库的通用准确率。

### 2. ContextGuard 8 轮长链路上下文压缩实测

- **上下文体积压降**：8 轮超长工具输出累计 `115,705` 字符 → 压缩至 `32,427` 字符（**压降 72.0%**，稳定控制在 40,000 字符安全预算内）。
- **末尾结论保留率**：旧版仅保留头部截断为 **0/8（0%）** → 新版首尾 70%/30% 换行对齐截断为 **8/8（100%）**。

### 3. MemoryExtractor 信号词门控实测

- 20 条混合科研对话样本（18 条普通文献问答/闲聊 + 2 条个人偏好/研究目标）：仅 2 条触发 LLM 抽取，**实测过滤 90.0% 无意义抽取开销**。

此项目的简历可写内容见 [简历与面试笔记](resume-project.md)。
