package com.example.springharness.agent;

import com.example.springharness.memory.MemoryService;
import com.example.springharness.pse.McpToolProvider;
import com.example.springharness.pse.TokenUsageTracker;
import com.example.springharness.rag.EvidenceChunk;
import com.example.springharness.rag.PaperSearchService;
import com.example.springharness.rag.RagService;
import com.example.springharness.service.MultiModelService;
import com.example.springharness.service.PromptService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Uses the real ReAct loop with a scripted ChatModel; no provider, vector DB or MCP network call. */
class UnifiedResearchLoopTest {
    private static final String ID = "a1b2c3d4";

    @Test
    void modelFailureIsRecordedOnTheActualCallPath() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("provider down"));
        MultiModelService multi = mock(MultiModelService.class);
        when(multi.getChatModel("qwen-plus")).thenReturn(model);
        ReActAgentService react = new ReActAgentService(multi, List.of(), new TokenUsageTracker(),
                mock(PromptService.class), mock(McpToolProvider.class), mock(MemoryService.class));
        String requestId = "00000000-0000-4000-8000-000000000012";
        ResearchExecution execution = new ResearchExecution(requestId);
        ResearchExecution.bind(execution);
        try {
            assertThrows(IllegalStateException.class, () -> react.runWithToolsStreaming("PPO 是什么",
                    "qwen-plus", List.of(), "system", 1, List.of(), requestId, () -> false, event -> {}));
        } finally { ResearchExecution.unbind(); }
        assertEquals(1, execution.snapshot().diagnostics().modelCallsStarted());
        assertEquals(1, execution.snapshot().diagnostics().modelCallsFailed());
        assertEquals(0, execution.snapshot().diagnostics().modelCallsSucceeded());
        assertEquals(1, execution.snapshot().diagnostics().modelFailureTypes().get("IllegalStateException"));
    }

    @Test
    void oneLoopCanChooseLocalThenMcpAndReturnAuditableEvents() {
        RagService rag = mock(RagService.class);
        when(rag.hasPaper(ID)).thenReturn(true);
        EvidenceChunk chunk = new EvidenceChunk("chunk-one", ID, "paper.pdf", 2, 2, "Local method evidence");
        when(rag.getEvidence(ID, "chunk-one")).thenReturn(chunk);
        PaperSearchService search = mock(PaperSearchService.class);
        when(search.search("local method", List.of(ID), 3)).thenReturn(List.of(
                new PaperSearchService.PaperResults(ID, "rerank", List.of(new PaperSearchService.Hit(chunk, 0.9)))));

        ToolCallback arxiv = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn("arxiv_search_papers");
        when(arxiv.getToolDefinition()).thenReturn(definition);
        when(arxiv.call(anyString())).thenReturn("{\"papers\":[{\"id\":\"2611.15945v1\","
                + "\"title\":\"External Paper\",\"authors\":[\"Author\"],\"abstract\":\"External summary\"}]}");
        McpToolProvider mcp = mock(McpToolProvider.class);
        when(mcp.isEnabled()).thenReturn(true);
        when(mcp.getTools()).thenReturn(List.of(arxiv));

        ChatModel model = mock(ChatModel.class);
        AtomicInteger calls = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            List<String> names = ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                    .map(tool -> tool.getToolDefinition().name()).toList();
            assertEquals(List.of("search_papers", "arxiv_search_papers"), names);
            int step = calls.getAndIncrement();
            if (step > 0) assertTrue(prompt.getInstructions().stream()
                    .anyMatch(message -> message instanceof ToolResponseMessage));
            return switch (step) {
                case 0 -> toolCall("local-1", "search_papers",
                        "{\"query\":\"local method\",\"topK\":3}");
                case 1 -> toolCall("external-1", "arxiv_search_papers", "{\"query\":\"related work\"}");
                default -> answer("本地论文方法有依据 [docId=" + ID
                        + ";pageNumber=2;chunkId=chunk-one]。外部论文只有摘要。");
            };
        });
        MultiModelService multi = mock(MultiModelService.class);
        when(multi.getChatModel("qwen-plus")).thenReturn(model);
        MemoryService memory = mock(MemoryService.class);
        ReActAgentService react = new ReActAgentService(multi, List.of(), new TokenUsageTracker(),
                mock(PromptService.class), mcp, memory);
        UnifiedResearchAgentService unified = new UnifiedResearchAgentService(react, search, rag, mcp, memory);
        List<String> events = new ArrayList<>();
        List<String> streamedToolCallIds = new ArrayList<>();
        List<String> streamedToolResultIds = new ArrayList<>();

        var result = unified.run(new UnifiedResearchAgentService.Request(
                "比较上传论文与相关研究", List.of(ID), "qwen-plus", List.of(), "SELECTED"),
                event -> {
                    events.add(event.type());
                    if ("tool_call".equals(event.type())) streamedToolCallIds.add(event.toolCall().callId());
                    if ("tool_result".equals(event.type())) streamedToolResultIds.add(event.toolCall().callId());
                });

        assertEquals(3, result.llmCallCount());
        assertEquals(1, result.execution().count("search_papers"));
        assertEquals(1, result.execution().count("arxiv_search_papers"));
        assertEquals(1, result.execution().localEvidenceFragments());
        assertEquals("abstract", result.externalEvidence().get(0).sourceType());
        assertTrue(result.citationSourceVerified());
        assertEquals(2, events.stream().filter("tool_call"::equals).count());
        assertEquals(2, events.stream().filter("tool_result"::equals).count());
        assertEquals(2, streamedToolCallIds.stream().distinct().count());
        assertEquals(streamedToolCallIds, streamedToolResultIds);
        assertEquals(streamedToolCallIds,
                result.execution().diagnostics().toolCalls().stream().map(ResearchExecution.ToolCallStatus::callId).toList());
        assertEquals(3, result.execution().diagnostics().modelCallsSucceeded());
        assertEquals(2, result.execution().diagnostics().toolResponsesAttached());
        assertEquals(2, result.execution().diagnostics().toolCalls().size());
        assertTrue(result.execution().diagnostics().toolCalls().stream()
                .allMatch(call -> "succeeded".equals(call.callbackStatus())
                        && "attached".equals(call.responseAttachStatus())));
        verify(search).search("local method", List.of(ID), 3);
        verify(arxiv).call(anyString());
    }

    @Test
    void mcpFailureEmitsToolErrorAndDoesNotBecomeExternalEvidence() {
        ToolCallback arxiv = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn("arxiv_search_papers");
        when(arxiv.getToolDefinition()).thenReturn(definition);
        when(arxiv.call(anyString())).thenThrow(new IllegalStateException("MCP unavailable"));
        McpToolProvider mcp = mock(McpToolProvider.class);
        when(mcp.isEnabled()).thenReturn(true);
        when(mcp.getTools()).thenReturn(List.of(arxiv));
        ChatModel model = mock(ChatModel.class);
        AtomicInteger calls = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(invocation ->
                calls.getAndIncrement() == 0
                        ? toolCall("external-1", "arxiv_search_papers", "{\"query\":\"PPO\"}")
                        : answer("已经检索到 arXiv:2611.15945v1"));
        MultiModelService multi = mock(MultiModelService.class);
        when(multi.getChatModel("qwen-plus")).thenReturn(model);
        MemoryService memory = mock(MemoryService.class);
        ReActAgentService react = new ReActAgentService(multi, List.of(), new TokenUsageTracker(),
                mock(PromptService.class), mcp, memory);
        UnifiedResearchAgentService unified = new UnifiedResearchAgentService(react,
                mock(PaperSearchService.class), mock(RagService.class), mcp, memory);
        List<String> events = new ArrayList<>();

        var result = unified.run(new UnifiedResearchAgentService.Request(
                "搜索最新 PPO 论文", List.of(), "qwen-plus", List.of(), "NONE"),
                event -> events.add(event.type()));

        assertTrue(events.contains("tool_error"));
        assertEquals(1, result.execution().tools().get("arxiv_search_papers").failed());
        assertTrue(result.externalEvidence().isEmpty());
        assertTrue(result.answer().contains("2611.15945v1"), "模型原文保留但不能标记为外部核实来源");
        assertTrue(result.sourceVerification().requestedExternalSourceMissing());
        assertEquals(List.of("2611.15945v1"), result.sourceVerification().unverifiedMentionedExternalIds());
    }

    private static ChatResponse toolCall(String id, String name, String arguments) {
        AssistantMessage message = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static ChatResponse answer(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
