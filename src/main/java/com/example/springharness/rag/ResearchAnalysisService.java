package com.example.springharness.rag;

import com.example.springharness.agent.ReActAgentService;
import com.example.springharness.pse.TokenUsage;
import com.example.springharness.tool.SearchPapersTool;
import com.example.springharness.tool.ToolCallRecorder;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.Consumer;

/** A small research workflow around the existing ReAct loop and isolated paper search. */
@Service
public class ResearchAnalysisService {
    private static final String SYSTEM_PROMPT = """
            你是科研文献分析助手。只能使用 search_papers 检索本次请求固定的论文范围。
            用户可能要求分别介绍、总结背景/创新点/实验，也可能要求比较联系与区别；始终围绕用户的问题处理范围内论文，
            仅在证据支持时说明论文的联系，不要把介绍类问题强行写成优劣判断。
            在撰写报告前必须真实调用 search_papers；不要凭记忆编造方法、贡献、实验数字或局限性。
            普通问题优先一次 search_papers；明确逐篇分析时使用 coverAll=true 和 offset 分批检索，最多四次。
            输出 Markdown，严格使用四个二级标题：## 研究方法、## 主要贡献、## 实验结果、## 局限性。
            每个有事实陈述的部分都标注检索原文证据，格式严格为
            [docId=xxxxxxxx;pageNumber=1;chunkId=真实chunkId]。
            如果某部分缺乏材料，只写“未找到充分证据”。多论文比较时分别说明来源和未覆盖论文。
            不要引用工具未返回的片段，不要输出其他工具或外部数据。
            """;

    public record AnalysisRequest(String question, List<String> docIds, String model) {}
    public record AnalysisResponse(String markdown, boolean citationSourceVerified, List<EvidenceChunk> evidence,
                                   List<ReActAgentService.ReActStep> steps,
                                   List<ToolCallRecorder.ToolCallRecord> executedToolCalls,
                                   TokenUsage tokenUsage, long llmCallCount) {
        /** Compatibility for Java callers; this means source identity only. */
        @Deprecated public boolean verified() { return citationSourceVerified; }
    }

    private final RagService ragService;
    private final PaperSearchService searchService;
    private final ReActAgentService react;
    private final ResearchReportValidator validator;

    public ResearchAnalysisService(RagService ragService, PaperSearchService searchService,
                                   ReActAgentService react) {
        this.ragService = ragService;
        this.searchService = searchService;
        this.react = react;
        this.validator = new ResearchReportValidator(ragService);
    }

    public AnalysisResponse analyze(AnalysisRequest request) {
        return analyzeStream(request, event -> {});
    }

    /** Streams actual tool events; the caller publishes the report only after validation. */
    public AnalysisResponse analyzeStream(AnalysisRequest request,
                                          Consumer<ReActAgentService.ReActStreamEvent> events) {
        if (request == null || request.question() == null || request.question().isBlank()
                || request.question().length() > 1000) {
            throw new IllegalArgumentException("Enter a question of 1..1000 characters");
        }
        List<String> requested = request.docIds() == null ? List.of() : request.docIds();
        if (requested.stream().anyMatch(id -> id == null || !id.matches("[0-9a-f]{8}"))
                || requested.stream().distinct().count() != requested.size())
            throw new IllegalArgumentException("Invalid or duplicate PDF ID");
        List<String> docIds = requested.isEmpty() ? ragService.listPaperIds() : List.copyOf(requested);
        if (docIds.stream().anyMatch(id -> !ragService.hasPaper(id))) {
            throw new IllegalArgumentException("A selected PDF is missing or must be uploaded again");
        }
        SearchPapersTool scopedSearch = new SearchPapersTool(searchService, docIds);
        ToolCallback callback = FunctionToolCallback.builder("search_papers", scopedSearch)
                .description("Search only this request's PDF scope. Input query, optional topK, coverAll and offset. For comprehensive tasks use coverAll=true in batches of five. Returns source text, IDs, pages, chunks and missing coverage.")
                .inputType(SearchPapersTool.Request.class)
                .build();
        ToolCallRecorder.clear();
        try {
            String model = request.model() == null || request.model().isBlank() ? "qwen-plus" : request.model();
            var result = react.runWithToolsStreaming(request.question(), model, List.of(callback), SYSTEM_PROMPT, 5,
                    event -> {
                        if ("tool_call".equals(event.type()) || "tool_result".equals(event.type())) {
                            events.accept(event);
                        }
                    });
            var records = ToolCallRecorder.getRecords().stream()
                    .filter(record -> "search_papers".equals(record.name())).toList();
            var checked = validator.validate(result.answer(), docIds, scopedSearch.returnedEvidence(),
                    scopedSearch.callCount() > 0 && !records.isEmpty());
            return new AnalysisResponse(checked.markdown(), checked.citationSourceVerified(), checked.evidence(),
                    result.steps(), records, result.tokenUsage(), result.llmCallCount());
        } finally {
            ToolCallRecorder.clear();
        }
    }
}
