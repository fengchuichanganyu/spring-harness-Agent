package com.example.springharness.rag;

import com.example.springharness.agent.ReActAgentService;
import com.example.springharness.memory.MemoryService;
import com.example.springharness.pse.McpToolProvider;
import com.example.springharness.pse.TokenUsageTracker;
import com.example.springharness.service.MultiModelService;
import com.example.springharness.service.PromptService;
import com.example.springharness.tool.SearchPapersTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ResearchAnalysisTest {
    private static final String ALPHA = "a1b2c3d4";
    private static final String BETA = "b1c2d3e4";
    private static final EvidenceChunk FIRST = new EvidenceChunk("chunk-alpha", ALPHA, "alpha.pdf", 1, 1, "Alpha trial method");
    private static final EvidenceChunk SECOND = new EvidenceChunk("chunk-beta", BETA, "beta.pdf", 2, 2, "Beta survey method");

    @Test
    void streamsOnlyToolEventsAndReturnsValidatedReport() {
        var fixture = fixture(toolCall(), answer(validDraft()));
        List<ReActAgentService.ReActStreamEvent> events = new ArrayList<>();

        var response = fixture.service.analyzeStream(new ResearchAnalysisService.AnalysisRequest(
                "这两篇文献讲了什么？", List.of(ALPHA, BETA), "qwen-plus"), events::add);

        assertThat(events).extracting(ReActAgentService.ReActStreamEvent::type)
                .containsExactly("tool_call", "tool_result");
        assertThat(response.verified()).isTrue();
        assertThat(response.markdown()).contains("chunk-alpha", "chunk-beta");
        verify(fixture.search).search(eq("methods"), eq(List.of(ALPHA, BETA)), eq(2));
    }

    @Test
    void executesOnlyScopedSearchAndKeepsVerifiedEvidence() {
        var fixture = fixture(toolCall(), answer(validDraft()));
        var response = fixture.service.analyze(new ResearchAnalysisService.AnalysisRequest(
                "Compare the methods", List.of(ALPHA, BETA), "qwen-plus"));

        assertThat(response.verified()).isTrue();
        assertThat(response.evidence()).containsExactlyInAnyOrder(FIRST, SECOND);
        assertThat(response.executedToolCalls()).hasSize(1)
                .allMatch(call -> "search_papers".equals(call.name()));
        assertThat(response.steps()).anySatisfy(step -> assertThat(step.toolCalls())
                .extracting(ReActAgentService.ToolCallInfo::name).contains("search_papers"));
        assertThat(response.llmCallCount()).isEqualTo(2);
        verify(fixture.search, times(1)).search(eq("methods"), eq(List.of(ALPHA, BETA)), eq(2));
        verify(fixture.memory, never()).extractAndStore(anyString(), anyString());
        verify(fixture.model, times(2)).call(any(Prompt.class));
    }

    @Test
    void refusesUnsearchedOrInventedCitations() {
        var noSearch = fixture(answer(validDraft()));
        var noSearchResponse = noSearch.service.analyze(new ResearchAnalysisService.AnalysisRequest(
                "Compare", List.of(ALPHA, BETA), "qwen-plus"));
        assertThat(noSearchResponse.verified()).isFalse();
        assertThat(noSearchResponse.markdown()).contains("未找到充分证据").doesNotContain("Alpha trial method");
        verifyNoInteractions(noSearch.search);

        var invented = fixture(toolCall(), answer("## 研究方法\n\n虚构结论 [docId=" + ALPHA
                + ";pageNumber=1;chunkId=not-real]\n\n## 主要贡献\n\n未找到充分证据\n\n"
                + "## 实验结果\n\n未找到充分证据\n\n## 局限性\n\n未找到充分证据"));
        var inventedResponse = invented.service.analyze(new ResearchAnalysisService.AnalysisRequest(
                "Compare", List.of(ALPHA, BETA), "qwen-plus"));
        assertThat(inventedResponse.verified()).isFalse();
        assertThat(inventedResponse.markdown()).doesNotContain("虚构结论", "not-real");
        assertThat(inventedResponse.evidence()).isEmpty();
    }

    @Test
    void rejectsPaperOutsideTheChosenSetBeforeModelCall() {
        var fixture = fixture(toolCall(), answer(validDraft()));
        assertThatThrownBy(() -> fixture.service.analyze(new ResearchAnalysisService.AnalysisRequest(
                "Compare", List.of(ALPHA, "ffffffff"), "qwen-plus")))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(fixture.model);
    }

    @Test
    void unrelatedToolCallCannotExecuteOrVerifyReport() {
        AssistantMessage otherTool = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("call-2", "function", "query_stock", "{}"))).build();
        var fixture = fixture(new ChatResponse(List.of(new Generation(otherTool))), answer(validDraft()));
        var response = fixture.service.analyze(new ResearchAnalysisService.AnalysisRequest(
                "Compare", List.of(ALPHA, BETA), "qwen-plus"));
        assertThat(response.verified()).isFalse();
        assertThat(response.executedToolCalls()).isEmpty();
        verifyNoInteractions(fixture.search);
    }

    @Test
    void wrongPageIsNotPresentedAsVerifiedEvidence() {
        RagService rag = mock(RagService.class);
        when(rag.getEvidence(ALPHA, FIRST.chunkId())).thenReturn(FIRST);
        var checked = new ResearchReportValidator(rag).validate(
                validDraft().replace("pageNumber=1", "pageNumber=9"), List.of(ALPHA, BETA),
                List.of(FIRST, SECOND), true);
        assertThat(checked.verified()).isFalse();
        assertThat(checked.markdown()).doesNotContain("pageNumber=9");
    }

    @Test
    void searchToolBoundsOutputAndCannotExpandPaperScope() {
        PaperSearchService search = mock(PaperSearchService.class);
        EvidenceChunk longChunk = new EvidenceChunk("long-chunk", ALPHA, "alpha.pdf", 1, 1,
                "Alpha   Method\n\nResult 82 percent " + "x".repeat(2000));
        EvidenceChunk foreign = new EvidenceChunk("foreign-chunk", "ffffffff", "foreign.pdf", 1, 1, "foreign");
        when(search.search(anyString(), eq(List.of(ALPHA, BETA)), anyInt())).thenReturn(List.of(
                new PaperSearchService.PaperResults(ALPHA, "rerank", List.of(
                        new PaperSearchService.Hit(longChunk, 0.9), new PaperSearchService.Hit(foreign, 0.8)))));
        SearchPapersTool tool = new SearchPapersTool(search, List.of(ALPHA, BETA));
        var result = tool.apply(new SearchPapersTool.Request("methods", 99));
        assertThat(result.papers().get(0).fragments()).hasSize(1);
        assertThat(result.papers().get(0).fragments().get(0).content().length()).isLessThanOrEqualTo(651);
        assertThat(result.papers().get(0).fragments().get(0).content())
                .startsWith("Alpha Method Result 82 percent");
        assertThat(tool.returnedEvidence()).containsExactly(longChunk);
        verify(search).search("methods", List.of(ALPHA, BETA), 4);
    }

    private record Fixture(ResearchAnalysisService service, PaperSearchService search,
                           ChatModel model, MemoryService memory) {}

    private Fixture fixture(ChatResponse... responses) {
        RagService rag = mock(RagService.class);
        when(rag.hasPaper(ALPHA)).thenReturn(true);
        when(rag.hasPaper(BETA)).thenReturn(true);
        when(rag.getEvidence(ALPHA, FIRST.chunkId())).thenReturn(FIRST);
        when(rag.getEvidence(BETA, SECOND.chunkId())).thenReturn(SECOND);
        PaperSearchService search = mock(PaperSearchService.class);
        when(search.search(anyString(), eq(List.of(ALPHA, BETA)), anyInt())).thenReturn(List.of(
                new PaperSearchService.PaperResults(ALPHA, "rerank", List.of(new PaperSearchService.Hit(FIRST, 0.9))),
                new PaperSearchService.PaperResults(BETA, "rerank", List.of(new PaperSearchService.Hit(SECOND, 0.8)))));
        ChatModel model = mock(ChatModel.class);
        AtomicInteger calls = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var tools = ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks();
            assertThat(tools).hasSize(1);
            assertThat(tools.get(0).getToolDefinition().name()).isEqualTo("search_papers");
            return responses[Math.min(calls.getAndIncrement(), responses.length - 1)];
        });
        MultiModelService multi = mock(MultiModelService.class);
        when(multi.getChatModel("qwen-plus")).thenReturn(model);
        MemoryService memory = mock(MemoryService.class);
        ReActAgentService react = new ReActAgentService(multi, List.of(), new TokenUsageTracker(),
                mock(PromptService.class), mock(McpToolProvider.class), memory);
        return new Fixture(new ResearchAnalysisService(rag, search, react), search, model, memory);
    }

    private static ChatResponse toolCall() {
        AssistantMessage message = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("call-1", "function", "search_papers",
                        "{\"query\":\"methods\",\"topK\":2}"))).build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static ChatResponse answer(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static String validDraft() {
        return "## 研究方法\n\nAlpha uses a trial [docId=" + ALPHA + ";pageNumber=1;chunkId=chunk-alpha]"
                + " and Beta uses a survey [docId=" + BETA + ";pageNumber=2;chunkId=chunk-beta].\n\n"
                + "## 主要贡献\n\n未找到充分证据\n\n## 实验结果\n\n未找到充分证据\n\n"
                + "## 局限性\n\n未找到充分证据";
    }
}
