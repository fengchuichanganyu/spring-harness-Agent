package com.example.springharness.rag;

import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankRequest;
import com.example.springharness.config.FixedDimensionsEmbeddingModel;
import com.example.springharness.memory.MemoryExtractor;
import com.example.springharness.service.MultiModelService;
import com.example.springharness.util.ContextGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qdrant.client.QdrantClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端到端真实优化对照评测（Opt-in，需设置 RUN_BENCHMARK=true）：
 * 1. 两篇公开顶会论文（Attention Is All You Need + BERT）× 20 题真实 A/B 检索对照：
 *    - Baseline：overlap=0 + 原始问句 + 纯向量 TopK（无 Rerank）
 *    - Optimized-Vector：overlap=60 + QueryRewriter（口语清洗/多轮指代补全）+ 纯向量 TopK
 *    - Full-Pipeline：overlap=60 + QueryRewriter + Qdrant 范围过滤 + DashScope Rerank 精排
 * 2. ContextGuard 多轮长链路上下文压缩实测（首尾保留 vs 仅头部截断、证据指纹留存、上下文压降比）
 * 3. MemoryExtractor 信号词门控实测（20 条典型科研对话样本拦截率）
 */
@EnabledIfEnvironmentVariable(named = "RUN_BENCHMARK", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.ai.mcp.client.enabled=false", "mcp.enabled=false", "MEMORY_EXTRACT_ENABLED=false"})
class AgentOptimizationBenchmarkTest {

    private static final Path TRANSFORMER_PDF = Path.of("target", "rag-eval", "attention-is-all-you-need.pdf");
    private static final Path BERT_PDF = Path.of("target", "rag-eval", "bert.pdf");

    private record EvalCase(
            String id,
            String targetPaper,
            String rawQuery,
            List<Message> history,
            String groundTruthRegex
    ) {}

    private static final List<EvalCase> CASES = List.of(
            // --- Transformer (Attention Is All You Need) 10 cases ---
            new EvalCase("t1-ende-bleu", "transformer",
                    "请问一下，帮我查一下 Transformer 在 WMT 2014 英德翻译上的 BLEU 分数是多少，谢谢！",
                    List.of(), "(?i)28\\.4"),
            new EvalCase("t2-enfr-bleu", "transformer",
                    "麻烦告诉我该论文在 WMT 2014 英法翻译任务上达到的 BLEU 分数是多少？",
                    List.of(new UserMessage("介绍一下 Attention Is All You Need (Transformer) 论文")),
                    "(?i)41\\.8"),
            new EvalCase("t3-layers-dim", "transformer",
                    "What is the model dimension d_model and number of identical layers N in the Transformer encoder?",
                    List.of(), "(?i)512"),
            new EvalCase("t4-heads", "transformer",
                    "请问它的多头注意力机制中平行注意力头数 h 和每个头的维度 dk 是多少？",
                    List.of(new UserMessage("分析 Transformer 多头注意力结构")),
                    "(?i)h\\s*=\\s*8|8\\s+parallel"),
            new EvalCase("t5-ffn-dim", "transformer",
                    "帮我查一下 Position-wise Feed-Forward Networks 内部隐藏层的维度 d_ff 是多少？",
                    List.of(), "(?i)2048"),
            new EvalCase("t6-hardware", "transformer",
                    "它的训练用了什么 GPU 硬件以及大模型的训练时长是多少？",
                    List.of(new UserMessage("讲解 Attention Is All You Need 的 Transformer 训练细节")),
                    "(?i)P100"),
            new EvalCase("t7-optimizer", "transformer",
                    "What optimizer and beta hyperparameters were used to train the Transformer model?",
                    List.of(), "(?i)0\\.98"),
            new EvalCase("t8-warmup", "transformer",
                    "请问学习率调度中 warmup_steps 设置为多少步？",
                    List.of(new UserMessage("Transformer 论文的优化器与学习率设置")),
                    "(?i)4000|4,000"),
            new EvalCase("t9-label-smoothing", "transformer",
                    "What label smoothing value epsilon_ls was applied during Transformer training?",
                    List.of(), "(?i)0\\.1"),
            new EvalCase("t10-parsing", "transformer",
                    "请问它在英文句法分析 WSJ English constituency parsing 上取得了多少 F1 分数？",
                    List.of(new UserMessage("看看 Transformer 在其他任务上的泛化能力")),
                    "(?i)92\\.7|91\\.3"),

            // --- BERT 10 cases ---
            new EvalCase("b1-base-params", "bert",
                    "请问一下，帮我查一下 BERT-Base 的层数、隐藏层维度、注意力头数和总参数量是多少，谢谢！",
                    List.of(), "(?i)110M"),
            new EvalCase("b2-large-params", "bert",
                    "它的 Large 版本参数量、层数和隐藏维度分别是多少？",
                    List.of(new UserMessage("介绍一下 BERT 预训练语言模型的架构规模")),
                    "(?i)340M"),
            new EvalCase("b3-corpora", "bert",
                    "What pre-training corpora and word counts were used to pre-train BERT?",
                    List.of(), "(?i)BooksCorpus"),
            new EvalCase("b4-mlm-ratio", "bert",
                    "请问这篇论文的 Masked LM 任务随机遮盖了百分之多少的 WordPiece token，其中多少替换为 MASK？",
                    List.of(new UserMessage("分析 BERT 的 MLM 预训练任务设计")),
                    "(?i)15%"),
            new EvalCase("b5-nsp", "bert",
                    "How are sentence pairs constructed for Next Sentence Prediction (NSP) in BERT?",
                    List.of(), "(?i)50%"),
            new EvalCase("b6-glue", "bert",
                    "帮我查一下它的 GLUE 基准测试平均得分达到了多少？",
                    List.of(new UserMessage("查看 BERT-Large 在下游 NLP 基准上的表现")),
                    "(?i)80\\.5"),
            new EvalCase("b7-mnli", "bert",
                    "What MultiNLI accuracy did BERT-Large achieve?",
                    List.of(), "(?i)86\\.7"),
            new EvalCase("b8-squad1", "bert",
                    "请问它在 SQuAD v1.1 问答数据集上的测试集 F1 分数是多少？",
                    List.of(new UserMessage("分析 BERT 在 SQuAD 阅读理解任务上的实验结果")),
                    "(?i)93\\.2"),
            new EvalCase("b9-squad2", "bert",
                    "麻烦告诉我它在 SQuAD v2.0 数据集上的 F1 成绩是多少，谢谢！",
                    List.of(new UserMessage("继续看 BERT 在 SQuAD v2.0 上的评测结果")),
                    "(?i)83\\.1"),
            new EvalCase("b10-vocab", "bert",
                    "What WordPiece vocabulary size does BERT use?",
                    List.of(), "(?i)30,000")
    );

    @TempDir Path temp;
    @Autowired QdrantClient qdrant;
    @Autowired EmbeddingModel embedding;
    @Autowired RerankModel rerank;
    @Autowired TokenTextSplitter tokenSplitter;
    @Autowired MarkdownTextSplitter markdownSplitter;
    @Autowired MemoryExtractor memoryExtractor;

    @Test
    void runComprehensiveOptimizationBenchmark() throws Exception {
        assertThat(Files.isRegularFile(TRANSFORMER_PDF)).isTrue();
        assertThat(Files.isRegularFile(BERT_PDF)).isTrue();

        byte[] transformerBytes = Files.readAllBytes(TRANSFORMER_PDF);
        byte[] bertBytes = Files.readAllBytes(BERT_PDF);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("papers", List.of("Attention Is All You Need (arXiv:1706.03762)", "BERT (arXiv:1810.04805)"));
        report.put("totalCases", CASES.size());

        // 1. Baseline index (overlap = 0)
        EvalMetrics baseline = runRagGroup("baseline_no_overlap_raw_query", 0, false, false, transformerBytes, bertBytes);
        // 2. Optimized index (overlap = 60) + QueryRewriter (rule clean + coref) + pure vector & + Rerank
        EvalMetrics[] optResults = runOptimizedAndRerankGroup(60, transformerBytes, bertBytes);
        EvalMetrics optimizedVector = optResults[0];
        EvalMetrics fullPipeline = optResults[1];

        report.put("ragBaseline", baseline.toMap());
        report.put("ragOverlapAndQueryRewriteVector", optimizedVector.toMap());
        report.put("ragFullPipelineWithRerank", fullPipeline.toMap());

        // 3. ContextGuard benchmark
        Map<String, Object> contextMetrics = runContextGuardBenchmark();
        report.put("contextGuardBenchmark", contextMetrics);

        // 4. MemoryExtractor signal gate benchmark
        Map<String, Object> memoryGateMetrics = runMemoryGateBenchmark();
        report.put("memoryGateBenchmark", memoryGateMetrics);

        Path output = Path.of("target", "benchmark-report.json");
        Files.createDirectories(output.getParent());
        String json = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report);
        Files.writeString(output, json);
        System.out.println("\n================ BENCHMARK REPORT ================\n" + json + "\n==================================================\n");
    }

    private EvalMetrics runRagGroup(String tag, int overlapChars, boolean useRewrite, boolean useRerank,
                                    byte[] transformerBytes, byte[] bertBytes) throws Exception {
        String collection = "bench_" + tag + "_" + UUID.randomUUID().toString().substring(0, 8);
        var store = QdrantVectorStore.builder(qdrant, new FixedDimensionsEmbeddingModel(embedding, 1024))
                .collectionName(collection).initializeSchema(true).build();
        store.afterPropertiesSet();
        try {
            Path sub = temp.resolve(tag);
            Files.createDirectories(sub);
            RagService rag = buildRagService(store, sub, overlapChars);
            long t0 = System.nanoTime();
            DocumentInfo tInfo = rag.addDocument(new MockMultipartFile("file", "attention-is-all-you-need.pdf", "application/pdf", transformerBytes));
            DocumentInfo bInfo = rag.addDocument(new MockMultipartFile("file", "bert.pdf", "application/pdf", bertBytes));
            long indexMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            List<String> allIds = List.of(tInfo.docId(), bInfo.docId());
            Map<String, DocumentInfo> byKey = Map.of("transformer", tInfo, "bert", bInfo);
            QueryRewriter rewriter = new QueryRewriter((MultiModelService) null, true, false, "");

            return evaluateCases(rag, allIds, byKey, rewriter, useRewrite, useRerank,
                    tInfo.chunkCount() + bInfo.chunkCount(), indexMs);
        } finally {
            qdrant.deleteCollectionAsync(collection).get(10, TimeUnit.SECONDS);
        }
    }

    private EvalMetrics[] runOptimizedAndRerankGroup(int overlapChars, byte[] transformerBytes, byte[] bertBytes) throws Exception {
        String collection = "bench_opt_" + UUID.randomUUID().toString().substring(0, 8);
        var store = QdrantVectorStore.builder(qdrant, new FixedDimensionsEmbeddingModel(embedding, 1024))
                .collectionName(collection).initializeSchema(true).build();
        store.afterPropertiesSet();
        try {
            Path sub = temp.resolve("opt");
            Files.createDirectories(sub);
            RagService rag = buildRagService(store, sub, overlapChars);
            long t0 = System.nanoTime();
            DocumentInfo tInfo = rag.addDocument(new MockMultipartFile("file", "attention-is-all-you-need.pdf", "application/pdf", transformerBytes));
            DocumentInfo bInfo = rag.addDocument(new MockMultipartFile("file", "bert.pdf", "application/pdf", bertBytes));
            long indexMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            List<String> allIds = List.of(tInfo.docId(), bInfo.docId());
            Map<String, DocumentInfo> byKey = Map.of("transformer", tInfo, "bert", bInfo);
            QueryRewriter rewriter = new QueryRewriter((MultiModelService) null, true, false, "");
            int totalChunks = tInfo.chunkCount() + bInfo.chunkCount();

            int vecAt1 = 0, vecAt3 = 0, vecAt5 = 0;
            int rerankAt1 = 0, rerankAt3 = 0, rerankAt5 = 0, traceable = 0;
            double vecMrr = 0.0, rerankMrr = 0.0;
            List<Long> vecLatencies = new ArrayList<>();
            List<Long> rerankLatencies = new ArrayList<>();
            List<Map<String, Object>> vecRows = new ArrayList<>();
            List<Map<String, Object>> rerankRows = new ArrayList<>();

            for (EvalCase c : CASES) {
                DocumentInfo target = byKey.get(c.targetPaper());
                Set<String> relevant = findRelevantChunks(rag, target, c.groundTruthRegex());
                assertThat(relevant).as("Ground truth chunks for " + c.id()).isNotEmpty();

                String effectiveQuery = rewriter.rewriteWithHistory(c.rawQuery(), c.history(), "qwen-plus").rewrittenQuery();

                long s1 = System.nanoTime();
                List<Document> candidates = rag.searchPapers(effectiveQuery, allIds, 12);
                long vecMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - s1);
                vecLatencies.add(vecMs);

                int vecRank = firstRelevantRank(candidates.stream().map(Document::getId).toList(), relevant);
                if (vecRank == 1) vecAt1++;
                if (vecRank > 0 && vecRank <= 3) vecAt3++;
                if (vecRank > 0 && vecRank <= 5) vecAt5++;
                if (vecRank > 0) vecMrr += 1.0 / vecRank;
                vecRows.add(Map.of("id", c.id(), "query", effectiveQuery, "rank", vecRank, "ms", vecMs));

                long s2 = System.nanoTime();
                var ranked = rerank.call(new RerankRequest(effectiveQuery, candidates)).getResults();
                long rrMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - s2);
                rerankLatencies.add(rrMs);

                List<String> rankedIds = ranked.stream().map(r -> r.getOutput().getId()).toList();
                int rrRank = firstRelevantRank(rankedIds, relevant);
                if (rrRank == 1) rerankAt1++;
                if (rrRank > 0 && rrRank <= 3) rerankAt3++;
                if (rrRank > 0 && rrRank <= 5) rerankAt5++;
                if (rrRank > 0) rerankMrr += 1.0 / rrRank;

                String topId = ranked.get(0).getOutput().getId();
                String topDocId = String.valueOf(ranked.get(0).getOutput().getMetadata().get("docId"));
                EvidenceChunk ev = rag.getEvidence(topDocId, topId);
                if (ev != null && ev.pageNumber() > 0 && ev.chunkId().equals(topId)) traceable++;

                rerankRows.add(Map.of("id", c.id(), "query", effectiveQuery, "vecRank", vecRank, "rerankRank", rrRank,
                        "vecMs", vecMs, "rerankMs", rrMs));
            }

            EvalMetrics optVec = new EvalMetrics(totalChunks, indexMs, CASES.size(),
                    vecAt1, vecAt3, vecAt5, vecMrr / CASES.size(), traceable,
                    vecLatencies, List.of(), vecRows);
            EvalMetrics full = new EvalMetrics(totalChunks, indexMs, CASES.size(),
                    rerankAt1, rerankAt3, rerankAt5, rerankMrr / CASES.size(), traceable,
                    vecLatencies, rerankLatencies, rerankRows);
            return new EvalMetrics[]{optVec, full};
        } finally {
            qdrant.deleteCollectionAsync(collection).get(10, TimeUnit.SECONDS);
        }
    }

    private EvalMetrics evaluateCases(RagService rag, List<String> allIds, Map<String, DocumentInfo> byKey,
                                      QueryRewriter rewriter, boolean useRewrite, boolean useRerank,
                                      int totalChunks, long indexMs) {
        int at1 = 0, at3 = 0, at5 = 0, traceable = 0;
        double mrr = 0.0;
        List<Long> vecLatencies = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (EvalCase c : CASES) {
            DocumentInfo target = byKey.get(c.targetPaper());
            Set<String> relevant = findRelevantChunks(rag, target, c.groundTruthRegex());
            assertThat(relevant).as("Ground truth chunks for " + c.id()).isNotEmpty();

            String q = useRewrite ? rewriter.rewriteWithHistory(c.rawQuery(), c.history(), "qwen-plus").rewrittenQuery()
                    : c.rawQuery();

            long s1 = System.nanoTime();
            List<Document> candidates = rag.searchPapers(q, allIds, 12);
            long vecMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - s1);
            vecLatencies.add(vecMs);

            int rank = firstRelevantRank(candidates.stream().map(Document::getId).toList(), relevant);
            if (rank == 1) at1++;
            if (rank > 0 && rank <= 3) at3++;
            if (rank > 0 && rank <= 5) at5++;
            if (rank > 0) mrr += 1.0 / rank;

            if (!candidates.isEmpty()) {
                Document top = candidates.get(0);
                EvidenceChunk ev = rag.getEvidence(String.valueOf(top.getMetadata().get("docId")), top.getId());
                if (ev != null && ev.pageNumber() > 0) traceable++;
            }
            rows.add(Map.of("id", c.id(), "query", q, "rank", rank, "ms", vecMs));
        }
        return new EvalMetrics(totalChunks, indexMs, CASES.size(),
                at1, at3, at5, mrr / CASES.size(), traceable, vecLatencies, List.of(), rows);
    }

    private RagService buildRagService(QdrantVectorStore store, Path dir, int overlapChars) {
        RagService rag = new RagService(store, tokenSplitter, markdownSplitter,
                new ParagraphTextSplitter(800, 100, overlapChars),
                new PaperFileStore(dir.resolve("papers").toString()));
        ReflectionTestUtils.setField(rag, "vectorStoreFile", dir.resolve("vectors.json").toString());
        ReflectionTestUtils.setField(rag, "documentRegistryFile", dir.resolve("registry.json").toString());
        ReflectionTestUtils.setField(rag, "documentContentFile", dir.resolve("contents.json").toString());
        ReflectionTestUtils.setField(rag, "chunkEvidenceFile", dir.resolve("evidence.json").toString());
        rag.loadRegistry();
        return rag;
    }

    private static Set<String> findRelevantChunks(RagService rag, DocumentInfo target, String regex) {
        Pattern p = Pattern.compile(regex);
        return target.chunkIds().stream()
                .filter(id -> {
                    EvidenceChunk chunk = rag.getEvidence(target.docId(), id);
                    return chunk != null && p.matcher(chunk.content()).find();
                })
                .collect(Collectors.toSet());
    }

    private static int firstRelevantRank(List<String> ids, Set<String> relevant) {
        for (int i = 0; i < ids.size(); i++) {
            if (relevant.contains(ids.get(i))) return i + 1;
        }
        return -1;
    }

    private Map<String, Object> runContextGuardBenchmark() {
        List<Message> rawMessages = new ArrayList<>();
        rawMessages.add(new SystemMessage("科研文献助手系统提示词，执行多轮工具调用并核验引用。"));
        rawMessages.add(new UserMessage("对比 8 篇视觉目标跟踪论文的实验指标与局限性"));

        int totalToolOutputs = 8;
        int oldTailKept = 0;
        int newTailKept = 0;
        List<Message> guardedMessages = new ArrayList<>(rawMessages);
        List<String> expectedEvidenceIds = new ArrayList<>();

        for (int i = 1; i <= totalToolOutputs; i++) {
            String docId = String.format("docId=a1b2c30%d", i);
            String chunkId = String.format("chunkId=chk_000%d", i);
            expectedEvidenceIds.add(docId);
            String conclusion = "FINAL_CONCLUSION_ROUND_" + i + ": Accuracy=9" + i + ".2%";
            String bigOutput = ("Round " + i + " metadata and experimental table rows. " + docId + " " + chunkId + "\n")
                    + "verbose intermediate evaluation row metric=0.8842 latency=12.4ms\n".repeat(220)
                    + conclusion;

            var call = new AssistantMessage.ToolCall("call-" + i, "function", "search_papers", "{\"query\":\"round " + i + "\"}");
            AssistantMessage am = AssistantMessage.builder().content("第 " + i + " 轮检索").toolCalls(List.of(call)).build();

            // Raw (no guard)
            rawMessages.add(am);
            rawMessages.add(ToolResponseMessage.builder().responses(
                    List.of(new ToolResponseMessage.ToolResponse("call-" + i, "search_papers", bigOutput))).build());

            // Old head-only truncation (8000 head)
            String oldTrunc = bigOutput.substring(0, ContextGuard.MAX_TOOL_OUTPUT_CHARS);
            if (oldTrunc.contains(conclusion)) oldTailKept++;

            // New head+tail truncation
            String newTrunc = ContextGuard.truncateToolOutput(bigOutput);
            if (newTrunc.contains(conclusion)) newTailKept++;

            guardedMessages.add(am);
            guardedMessages.add(ToolResponseMessage.builder().responses(
                    List.of(new ToolResponseMessage.ToolResponse("call-" + i, "search_papers", newTrunc))).build());
            ContextGuard.trimMessages(guardedMessages, ContextGuard.MAX_HISTORY_CHARS);
        }

        int rawTotalChars = rawMessages.stream().mapToInt(ContextGuard::estimateMessageChars).sum();
        int guardedTotalChars = guardedMessages.stream().mapToInt(ContextGuard::estimateMessageChars).sum();
        double reductionPct = (1.0 - (double) guardedTotalChars / rawTotalChars) * 100.0;

        String combinedGuarded = guardedMessages.stream()
                .map(m -> m instanceof ToolResponseMessage trm
                        ? trm.getResponses().stream().map(ToolResponseMessage.ToolResponse::responseData).collect(Collectors.joining("\n"))
                        : (m.getText() == null ? "" : m.getText()))
                .collect(Collectors.joining("\n"));
        long preservedEvidenceIds = expectedEvidenceIds.stream().filter(combinedGuarded::contains).count();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rounds", totalToolOutputs);
        m.put("rawTotalChars", rawTotalChars);
        m.put("guardedTotalChars", guardedTotalChars);
        m.put("charReductionPercent", Math.round(reductionPct * 10.0) / 10.0);
        m.put("oldHeadOnlyTailConclusionRetained", oldTailKept + "/" + totalToolOutputs);
        m.put("newHeadTailConclusionRetained", newTailKept + "/" + totalToolOutputs);
        m.put("evidenceIdsRetainedAfterFolding", preservedEvidenceIds + "/" + expectedEvidenceIds.size());
        return m;
    }

    private Map<String, Object> runMemoryGateBenchmark() {
        List<String> samples = List.of(
                "你好",
                "帮我总结一下这篇论文的核心方法",
                "WMT 2014 英德翻译 BLEU 是多少？",
                "解释一下什么是 Multi-Head Attention",
                "对比一下 Transformer 和 BERT 的区别",
                "这篇论文用了几个 encoder 层？",
                "把实验结果整理成 Markdown 表格",
                "arXiv 上最近有哪些视觉目标跟踪论文？",
                "查一下 Qdrant 标量过滤的原理",
                "谢谢，讲得很清楚",
                "第 5 页的公式是什么意思？",
                "消融实验得出了什么结论？",
                "这个模型有哪些局限性？",
                "帮我写一段 Java 单例模式代码",
                "BERT 的词表大小是多少？",
                "重新分析一下第二篇论文",
                "列出文中提到的全部基准数据集",
                "SQuAD v2.0 的 F1 分数是多少？",
                "我喜欢简洁的中文总结，以后优先用中文回答我的科研问题",
                "我的研究方向是视觉目标跟踪，我计划今年投一篇顶会论文"
        );
        int triggered = 0;
        for (String s : samples) {
            if (memoryExtractor.hasSignal(s)) triggered++;
        }
        double filteredPct = (1.0 - (double) triggered / samples.size()) * 100.0;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sampleCount", samples.size());
        m.put("llmExtractionTriggered", triggered);
        m.put("filteredOutCount", samples.size() - triggered);
        m.put("filteredOutPercent", Math.round(filteredPct * 10.0) / 10.0);
        return m;
    }

    private record EvalMetrics(
            int totalChunks, long indexMs, int total,
            int recallAt1, int recallAt3, int recallAt5,
            double mrr, int citationTraceable,
            List<Long> vectorLatenciesMs, List<Long> rerankLatenciesMs,
            List<Map<String, Object>> rows
    ) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("totalChunks", totalChunks);
            m.put("indexMs", indexMs);
            m.put("recallAt1", recallAt1 + "/" + total + " (" + pct(recallAt1, total) + "%)");
            m.put("recallAt3", recallAt3 + "/" + total + " (" + pct(recallAt3, total) + "%)");
            m.put("recallAt5", recallAt5 + "/" + total + " (" + pct(recallAt5, total) + "%)");
            m.put("mrr", Math.round(mrr * 1000.0) / 1000.0);
            m.put("citationTraceable", citationTraceable + "/" + total);
            m.put("vectorLatencyMs", latencyStats(vectorLatenciesMs));
            if (!rerankLatenciesMs.isEmpty()) {
                m.put("rerankLatencyMs", latencyStats(rerankLatenciesMs));
            }
            m.put("rows", rows);
            return m;
        }

        private static double pct(int hit, int total) {
            return Math.round((hit * 1000.0) / total) / 10.0;
        }

        private static Map<String, Object> latencyStats(List<Long> values) {
            List<Long> sorted = new ArrayList<>(values);
            Collections.sort(sorted);
            double avg = sorted.stream().mapToLong(Long::longValue).average().orElse(0);
            long p50 = sorted.get((int) Math.floor((sorted.size() - 1) * 0.50));
            long p95 = sorted.get((int) Math.floor((sorted.size() - 1) * 0.95));
            return Map.of("avg", Math.round(avg * 10.0) / 10.0, "p50", p50, "p95", p95);
        }
    }
}
