package com.example.springharness.agent;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.example.springharness.memory.MemoryItem;
import com.example.springharness.memory.MemoryService;
import com.example.springharness.memory.MemoryStore;
import com.example.springharness.pse.McpToolProvider;
import com.example.springharness.pse.TokenUsageTracker;
import com.example.springharness.rag.PaperSearchService;
import com.example.springharness.rag.RagService;
import com.example.springharness.service.MultiModelService;
import com.example.springharness.service.PromptService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Proves the research path never injects long-term memory automatically, while the model can still
 * invoke the registered memory_search tool and the legacy overload keeps its previous behaviour.
 */
class MemoryToolCallingTest {
    private static final String MEMORY_SENTINEL = "【MEMORY_SENTINEL】";
    private static final String REQUEST_ID = "00000000-0000-4000-8000-0000000000aa";

    @Test
    void researchPathSkipsAutomaticMemoryButPassesSystemHistoryUserInOrder() {
        MemoryService memory = mock(MemoryService.class);
        when(memory.buildMemoryContext(anyString())).thenReturn(MEMORY_SENTINEL);
        ChatModel model = mock(ChatModel.class);
        List<Prompt> prompts = new ArrayList<>();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            return answer("final answer");
        });
        ReActAgentService react = react(model, memory);
        List<String> events = new ArrayList<>();
        ResearchExecution execution = new ResearchExecution(REQUEST_ID);
        ResearchExecution.bind(execution);
        try {
            react.runWithToolsStreaming("current question", "qwen-plus", List.of(), "BASE_PROMPT", 1,
                    List.of(new UserMessage("HISTORY_SENTINEL user"),
                            new AssistantMessage("HISTORY_SENTINEL assistant")),
                    REQUEST_ID, () -> false, event -> events.add(event.type()));
        } finally {
            ResearchExecution.unbind();
        }

        verify(memory, never()).buildMemoryContext(anyString());
        assertEquals(1, prompts.size());
        List<Message> instructions = prompts.get(0).getInstructions();
        assertEquals(4, instructions.size(), "system + two history messages + current user message");
        assertEquals("BASE_PROMPT", instructions.get(0).getText());
        assertFalse(instructions.get(0).getText().contains(MEMORY_SENTINEL));
        assertEquals("HISTORY_SENTINEL user", instructions.get(1).getText());
        assertEquals("HISTORY_SENTINEL assistant", instructions.get(2).getText());
        assertTrue(instructions.get(3) instanceof UserMessage);
        assertEquals("current question", instructions.get(3).getText());
        assertTrue(events.contains("answer"));
        assertEquals(1, execution.snapshot().diagnostics().modelCallsSucceeded());
    }

    @Test
    void legacyOverloadStillInjectsAutomaticMemory() {
        MemoryService memory = mock(MemoryService.class);
        when(memory.buildMemoryContext("legacy question")).thenReturn(MEMORY_SENTINEL);
        ChatModel model = mock(ChatModel.class);
        List<Prompt> prompts = new ArrayList<>();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            return answer("legacy answer");
        });
        ReActAgentService react = react(model, memory);

        react.runWithToolsStreaming("legacy question", "qwen-plus", List.of(), "BASE_PROMPT", 1,
                List.of(), () -> false, event -> {});

        verify(memory).buildMemoryContext("legacy question");
        assertTrue(systemText(prompts.get(0)).contains(MEMORY_SENTINEL));
    }

    @Test
    void researchPathStillHonoursCancellationWithoutRecallingMemory() {
        MemoryService memory = mock(MemoryService.class);
        ChatModel model = mock(ChatModel.class);
        ReActAgentService react = react(model, memory);
        List<String> events = new ArrayList<>();
        ResearchExecution execution = new ResearchExecution(REQUEST_ID);
        ResearchExecution.bind(execution);
        try {
            var result = react.runWithToolsStreaming("current question", "qwen-plus", List.of(),
                    "BASE_PROMPT", 3, List.of(), REQUEST_ID, () -> true, event -> events.add(event.type()));
            assertEquals("", result.answer());
        } finally {
            ResearchExecution.unbind();
        }

        verify(memory, never()).buildMemoryContext(anyString());
        verify(model, never()).call(any(Prompt.class));
        assertTrue(events.contains("interrupted"));
        assertTrue(events.contains("done"));
    }

    @Test
    void unifiedRequestWithoutToolCallDoesNotRecallLongTermMemory() {
        MemoryService memory = mock(MemoryService.class);
        when(memory.isEnabled()).thenReturn(true);
        when(memory.buildMemoryContext(anyString())).thenReturn(MEMORY_SENTINEL);
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(answer("RAG 是检索增强生成。"));
        McpToolProvider mcp = mock(McpToolProvider.class);
        ReActAgentService react = react(model, memory, mcp);
        UnifiedResearchAgentService unified = new UnifiedResearchAgentService(react,
                mock(PaperSearchService.class), mock(RagService.class), mcp, memory);

        var result = unified.run(new UnifiedResearchAgentService.Request(
                "什么是 RAG", List.of(), "qwen-plus", List.of(), "NONE"), event -> {});

        verify(memory, never()).buildMemoryContext(anyString());
        verify(memory, never()).retrieve(anyString(), anyInt());
        assertEquals(0, result.execution().memoryRecallCalls());
        assertEquals(0, result.execution().count("memory_search"));
        assertTrue(result.answer().contains("检索增强生成"));
    }

    @Test
    void unifiedRequestRecallsOnlyWhenTheModelCallsMemorySearch() {
        MemoryItem item = new MemoryItem();
        item.setId("m1");
        item.setCategory("preference");
        item.setContent("简洁回答");
        MemoryStore store = mock(MemoryStore.class);
        when(store.search(anyList(), eq(3))).thenReturn(List.of(item));
        MemoryService memory = spy(new MemoryService(store, null));
        ReflectionTestUtils.setField(memory, "enabled", true);
        doReturn(MEMORY_SENTINEL).when(memory).buildMemoryContext(anyString());
        ChatModel model = mock(ChatModel.class);
        AtomicInteger calls = new AtomicInteger();
        List<Prompt> prompts = new ArrayList<>();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(prompt);
            if (calls.getAndIncrement() == 0) {
                return toolCall("search-1", "memory_search", "{\"query\":\"我的偏好\",\"topK\":3}");
            }
            assertTrue(prompt.getInstructions().stream()
                            .filter(ToolResponseMessage.class::isInstance)
                            .map(ToolResponseMessage.class::cast)
                            .flatMap(message -> message.getResponses().stream())
                            .anyMatch(response -> response.responseData().contains("简洁回答")),
                    "the tool result must reach the next model turn");
            return answer("你偏好简洁回答。");
        });
        McpToolProvider mcp = mock(McpToolProvider.class);
        ReActAgentService react = react(model, memory, mcp);
        UnifiedResearchAgentService unified = new UnifiedResearchAgentService(react,
                mock(PaperSearchService.class), mock(RagService.class), mcp, memory);

        var result = unified.run(new UnifiedResearchAgentService.Request(
                "你记得我的偏好吗", List.of(), "qwen-plus", List.of(), "NONE"), event -> {});

        verify(memory, never()).buildMemoryContext(anyString());
        verify(memory, times(1)).retrieve("我的偏好", 3);
        assertEquals(1, result.execution().memoryRecallCalls());
        assertEquals(1, result.execution().count("memory_search"));
        assertFalse(systemText(prompts.get(0)).contains(MEMORY_SENTINEL));
        assertTrue(result.answer().contains("你偏好简洁回答"));
    }

    @Test
    void firstTurnCanForceMemorySaveThenReturnsToAutoToolChoice() {
        ToolCallback raw = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn("memory_save");
        when(raw.getToolDefinition()).thenReturn(definition);
        when(raw.call(anyString())).thenReturn("{\"saved\":true}");
        ChatModel model = mock(ChatModel.class);
        List<Prompt> prompts = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            return calls.getAndIncrement() == 0
                    ? toolCall("save-1", "memory_save", "{\"category\":\"fact\",\"content\":\"我是gyl\"}")
                    : answer("done");
        });
        MemoryService memory = mock(MemoryService.class);
        ReActAgentService react = react(model, memory);
        ResearchExecution execution = new ResearchExecution(REQUEST_ID);
        ToolCallback wrapped = execution.wrap("memory_save", raw, null);
        execution.firstCallToolName("memory_save");
        ResearchExecution.bind(execution);
        try {
            var result = react.runWithToolsStreaming("记住我是gyl", "qwen-plus", List.of(wrapped),
                    "BASE", 3, List.of(), REQUEST_ID, () -> false, event -> {});
            assertEquals("done", result.answer());
        } finally {
            ResearchExecution.unbind();
        }

        assertEquals(2, prompts.size());
        assertEquals("memory_save", forcedTool(prompts.get(0)));
        assertFalse(prompts.get(1).getOptions() instanceof ReActAgentService.ToolChoiceOptions);
        verify(raw).call(anyString());
        assertEquals(1, execution.snapshot().count("memory_save"));
    }

    private static String forcedTool(Prompt prompt) {
        DashScopeChatOptions merged = ModelOptionsUtils.merge(prompt.getOptions(),
                new DashScopeChatOptions(), DashScopeChatOptions.class);
        Object choice = merged.getToolChoice();
        if (!(choice instanceof Map<?, ?> map)) return null;
        Object function = map.get("function");
        if (!(function instanceof Map<?, ?> functionMap)) return null;
        Object name = functionMap.get("name");
        return name instanceof String string ? string : null;
    }

    private static ReActAgentService react(ChatModel model, MemoryService memory) {
        return react(model, memory, mock(McpToolProvider.class));
    }

    private static ReActAgentService react(ChatModel model, MemoryService memory, McpToolProvider mcp) {
        MultiModelService multi = mock(MultiModelService.class);
        when(multi.getChatModel("qwen-plus")).thenReturn(model);
        return new ReActAgentService(multi, List.of(), new TokenUsageTracker(),
                mock(PromptService.class), mcp, memory);
    }

    private static String systemText(Prompt prompt) {
        return prompt.getInstructions().stream()
                .filter(SystemMessage.class::isInstance)
                .map(Message::getText)
                .findFirst().orElse("");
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
