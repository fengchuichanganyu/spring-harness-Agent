package com.example.springharness.agent;

import com.example.springharness.util.ErrorSanitizer;
import com.example.springharness.memory.MemoryService;
import com.example.springharness.pse.McpToolProvider;
import com.example.springharness.service.MultiModelService;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.example.springharness.pse.TokenUsage;
import com.example.springharness.pse.TokenUsageTracker;
import com.example.springharness.service.PromptService;
import com.example.springharness.util.ContextGuard;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * ReAct Agent：推理（Reasoning）+ 行动（Acting）多轮循环。
 *
 * 与基础 Agent 的区别：
 * - 基础 Agent：LLM 决策一次 → 调用工具 → 返回结果（单轮）
 * - ReAct Agent：LLM 思考 → 调用工具 → 观察结果 → 再思考 → 再调用工具... 直到任务完成（多轮）
 *
 * 循环流程：
 * 1. Thought：LLM 分析问题，决定下一步行动
 * 2. Action：调用工具（可能同时调用多个）
 * 3. Observation：获取工具返回结果
 * 4. 重复 1-3，直到 LLM 认为任务完成，给出最终答案
 *
 * 最大循环次数由 maxIterations 控制（防止无限循环）。
 */
@Service
public class ReActAgentService {

    private final MultiModelService multiModelService;
    private final List<ToolCallback> toolCallbacks;
    private final TokenUsageTracker tokenUsageTracker;
    private final PromptService promptService;
    private final McpToolProvider mcpToolProvider;
    private final MemoryService memoryService;

    @Value("${MAX_TOKENS:4096}")
    private int maxTokens;

    /** 最大循环次数，防止无限循环 */
    private static final int MAX_ITERATIONS = 10;

    public ReActAgentService(MultiModelService multiModelService, List<ToolCallback> toolCallbacks,
                             TokenUsageTracker tokenUsageTracker,
                             PromptService promptService,
                             McpToolProvider mcpToolProvider,
                             MemoryService memoryService) {
        this.multiModelService = multiModelService;
        this.toolCallbacks = toolCallbacks;
        this.tokenUsageTracker = tokenUsageTracker;
        this.promptService = promptService;
        this.mcpToolProvider = mcpToolProvider;
        this.memoryService = memoryService;
    }

    /**
     * 执行 ReAct 循环，返回最终答案和完整的思考/行动/观察过程。
     */
    public ReActResult run(String userMessage, String model) {
        List<ReActStep> steps = new ArrayList<>();
        String answer = runStream(userMessage, model, event -> {
            if (event.type().equals("step")) {
                steps.add(event.step());
            }
        });
        return new ReActResult(answer, steps, tokenUsageTracker.getTotal(), tokenUsageTracker.getCallCount());
    }

    /** Runs the existing loop with only request-bound tools and without long-term memory. */
    public ReActResult runWithTools(String userMessage, String model, List<ToolCallback> scopedTools,
                                   String systemPrompt, int maxIterations) {
        return runWithToolsStreaming(userMessage, model, scopedTools, systemPrompt, maxIterations, event -> {});
    }

    /** Same scoped loop, with observable tool events for an SSE caller. */
    public ReActResult runWithToolsStreaming(String userMessage, String model, List<ToolCallback> scopedTools,
                                            String systemPrompt, int maxIterations,
                                            Consumer<ReActStreamEvent> callback) {
        return runWithToolsStreamingInternal(userMessage, model, scopedTools, systemPrompt,
                maxIterations, List.of(), false, callback);
    }

    /** One request can offer the registered research tools and prior conversation to the same loop. */
    public ReActResult runWithToolsStreaming(String userMessage, String model, List<ToolCallback> tools,
                                            String systemPrompt, int maxIterations, List<Message> history,
                                            Consumer<ReActStreamEvent> callback) {
        return runWithToolsStreaming(userMessage, model, tools, systemPrompt, maxIterations,
                history, () -> false, callback);
    }

    public ReActResult runWithToolsStreaming(String userMessage, String model, List<ToolCallback> tools,
                                            String systemPrompt, int maxIterations, List<Message> history,
                                            BooleanSupplier cancelled, Consumer<ReActStreamEvent> callback) {
        return runWithToolsStreamingInternal(userMessage, model, tools, systemPrompt,
                maxIterations, history, true, null, cancelled, callback);
    }

    /**
     * Explicit request identity for the research path; its callbacks retain their request-bound tools.
     * The research path never injects long-term memory automatically: the model may instead choose the
     * request-bound {@code memory_search} tool when the conversation lacks the information it needs.
     * A caller may also set {@link ResearchExecution#firstCallToolName(String)} to force the first
     * model turn to call one specific request-bound tool (used for an explicit memory-save request).
     */
    public ReActResult runWithToolsStreaming(String userMessage, String model, List<ToolCallback> tools,
                                            String systemPrompt, int maxIterations, List<Message> history,
                                            String requestId, BooleanSupplier cancelled,
                                            Consumer<ReActStreamEvent> callback) {
        ResearchExecution execution = ResearchExecution.current();
        if (execution == null || !execution.requestId().equals(requestId))
            throw new IllegalStateException("Research execution identity mismatch");
        return runWithToolsStreamingInternal(userMessage, model, tools, systemPrompt, maxIterations,
                history, false, execution.firstCallToolName(), cancelled, callback);
    }

    private ReActResult runWithToolsStreamingInternal(String userMessage, String model, List<ToolCallback> tools,
                                            String systemPrompt, int maxIterations, List<Message> history,
                                            boolean includeMemory, Consumer<ReActStreamEvent> callback) {
        return runWithToolsStreamingInternal(userMessage, model, tools, systemPrompt,
                maxIterations, history, includeMemory, null, () -> false, callback);
    }

    private ReActResult runWithToolsStreamingInternal(String userMessage, String model, List<ToolCallback> tools,
                                            String systemPrompt, int maxIterations, List<Message> history,
                                            boolean includeMemory, String firstCallToolName,
                                            BooleanSupplier cancelled,
                                            Consumer<ReActStreamEvent> callback) {
        if (tools == null || maxIterations < 1 || maxIterations > MAX_ITERATIONS) {
            throw new IllegalArgumentException("Invalid scoped tools or iteration limit");
        }
        TokenUsageTracker tracker = new TokenUsageTracker();
        List<ReActStep> steps = new ArrayList<>();
        TokenUsageTracker.bind(tracker);
        try {
            String answer = runStreamInternal(userMessage, model, event -> {
                if ("step".equals(event.type())) steps.add(event.step());
                callback.accept(event);
            }, cancelled, List.copyOf(tools), systemPrompt
                    + (includeMemory ? memoryService.buildMemoryContext(userMessage) : ""),
                    maxIterations, false, firstCallToolName,
                    history == null ? List.of() : List.copyOf(history));
            return new ReActResult(answer, steps, tracker.getTotal(), tracker.getCallCount());
        } finally {
            TokenUsageTracker.unbind();
        }
    }

    /** Streams a request with an explicit tool allowlist; memory is context, never a tool or evidence source. */
    public String runStreamWithTools(String userMessage, String model, List<ToolCallback> scopedTools,
                                     String systemPrompt, int maxIterations,
                                     Consumer<ReActStreamEvent> callback) {
        if (scopedTools == null || scopedTools.isEmpty() || maxIterations < 1 || maxIterations > MAX_ITERATIONS) {
            throw new IllegalArgumentException("Invalid scoped tools or iteration limit");
        }
        TokenUsageTracker tracker = new TokenUsageTracker();
        TokenUsageTracker.bind(tracker);
        try {
            return runStreamInternal(userMessage, model, callback, () -> false,
                    List.copyOf(scopedTools), systemPrompt + memoryService.buildMemoryContext(userMessage),
                    maxIterations, false);
        } finally {
            TokenUsageTracker.unbind();
        }
    }

    /**
     * 流式执行 ReAct 循环，每完成一个步骤就通过回调推送事件。
     * 事件类型：
     * - "thinking": LLM 正在思考（推送思考内容）
     * - "tool_call": 正在调用工具（推送工具调用信息）
     * - "tool_result": 工具调用完成（推送工具结果）
     * - "step": 完成一轮思考+行动（推送完整步骤）
     * - "answer": 最终答案（推送答案内容）
     * - "done": 执行完成
     */
    public String runStream(String userMessage, String model, Consumer<ReActStreamEvent> callback) {
        return runStream(userMessage, model, callback, this.tokenUsageTracker, () -> false);
    }

    /**
     * 流式执行 ReAct 循环（长时任务专用重载）。
     *
     * @param userMessage 用户消息
     * @param model       模型
     * @param callback    事件回调
     * @param tracker     独立 token 追踪器（每个任务一个，避免共享单例并发污染）
     * @param cancelled   取消信号（每轮循环前检查，true 则中断）
     * @return 最终答案；被中断时返回空串（调用方据 cancelled 判断）
     */
    public String runStream(String userMessage, String model, Consumer<ReActStreamEvent> callback,
                            TokenUsageTracker tracker, BooleanSupplier cancelled) {
        tracker.reset();
        TokenUsageTracker.bind(tracker);
        try {
            return runStreamInternal(userMessage, model, callback, cancelled,
                    getAllTools(), buildSystemPrompt(userMessage), MAX_ITERATIONS, true);
        } finally {
            TokenUsageTracker.unbind();
        }
    }

    /**
     * ReAct 循环主体（tracker 已由外部绑定到任务作用域）。
     */
    private String runStreamInternal(String userMessage, String model,
                                     Consumer<ReActStreamEvent> callback, BooleanSupplier cancelled,
                                     List<ToolCallback> availableTools, String systemPrompt,
                                     int maxIterations, boolean remember) {
        return runStreamInternal(userMessage, model, callback, cancelled, availableTools, systemPrompt,
                maxIterations, remember, null, List.of());
    }

    private String runStreamInternal(String userMessage, String model,
                                     Consumer<ReActStreamEvent> callback, BooleanSupplier cancelled,
                                     List<ToolCallback> availableTools, String systemPrompt,
                                     int maxIterations, boolean remember, String firstCallToolName,
                                     List<Message> history) {
        // 构建对话历史：基础系统提示 + 长期记忆
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(systemPrompt));
        messages.addAll(history);
        messages.add(new UserMessage(userMessage));

        // 记录每一轮的过程
        List<ReActStep> steps = new ArrayList<>();

        String finalAnswer = "";

        for (int iteration = 0; iteration < maxIterations; iteration++) {
            ResearchExecution research = ResearchExecution.current();
            if (research != null) research.checkTime();
            // 检查取消信号：每轮循环开始前可中断
            if (cancelled.getAsBoolean()) {
                callback.accept(new ReActStreamEvent("interrupted", iteration + 1, null,
                        "任务已被用户中断，已执行到第 " + iteration + " 轮", null, null));
                callback.accept(new ReActStreamEvent("done", iteration + 1, null, null, null, null));
                return "";
            }

            // 1. 调用 LLM
            callback.accept(new ReActStreamEvent("thinking", iteration + 1, null, null, null, null));
            Prompt prompt = buildPrompt(messages, model, availableTools,
                    remember ? maxTokens : Math.min(Math.max(maxTokens, 1), 1500),
                    iteration == 0, firstCallToolName);
            if (research != null) research.modelCallStarted(iteration + 1, availableTools.size());
            ChatResponse response;
            AssistantMessage assistantMsg;
            try {
                response = multiModelService.getChatModel(model).call(prompt);
                TokenUsageTracker.current(tokenUsageTracker).record(response);
                assistantMsg = response.getResult().getOutput();
            } catch (RuntimeException error) {
                if (research != null) research.modelCallFailed(iteration + 1, error);
                throw error;
            }
            if (research != null) research.modelCallCompleted(iteration + 1,
                    assistantMsg.getToolCalls() == null ? 0 : assistantMsg.getToolCalls().size());

            // 2. 检查是否有工具调用
            if (!response.hasToolCalls() || assistantMsg.getToolCalls() == null || assistantMsg.getToolCalls().isEmpty()) {
                // 没有工具调用，LLM 给出了最终答案
                finalAnswer = assistantMsg.getText() != null ? assistantMsg.getText() : "";
                ReActStep step = new ReActStep(iteration + 1, "最终回答", finalAnswer, null, null);
                steps.add(step);
                callback.accept(new ReActStreamEvent("answer", iteration + 1, null, finalAnswer, step, null));
                callback.accept(new ReActStreamEvent("done", iteration + 1, null, null, null, null));
                break;
            }

            // 3. 有工具调用，记录 Thought（LLM 的思考内容）
            // 注意：部分模型（如 agnes-2.0-flash）返回工具调用时 text 可能为空白
            //（推理内容在独立 reasoning 字段，未进入 getText()），需兜底避免空步骤
            String thought = (assistantMsg.getText() != null && !assistantMsg.getText().isBlank())
                    ? assistantMsg.getText().trim()
                    : "(正在思考，准备调用工具...)";
            messages.add(assistantMsg);
            callback.accept(new ReActStreamEvent("thinking", iteration + 1, null, thought, null, null));

            // 4. 执行所有工具调用
            List<ToolResponseMessage.ToolResponse> toolResponses = new ArrayList<>();
            List<ToolCallInfo> toolCallInfos = new ArrayList<>();
            List<String> invocationIds = new ArrayList<>();

            for (var toolCall : assistantMsg.getToolCalls()) {
                if (cancelled.getAsBoolean()) return "";
                if (research != null) research.checkTime();
                String toolName = toolCall.name();
                String toolInput = toolCall.arguments();
                String toolId = toolCall.id();
                String invocationId = UUID.randomUUID().toString();
                invocationIds.add(invocationId);
                if (research != null) research.beginToolCall(invocationId, toolName);

                long startTime = System.currentTimeMillis();
                String toolResult;
                try {
                    callback.accept(new ReActStreamEvent("tool_call", iteration + 1,
                            new ToolCallInfo(invocationId, toolName, toolInput, null, 0), null, null, null));
                    toolResult = ContextGuard.truncateToolOutput(executeTool(toolName, toolInput, availableTools));
                } finally {
                    if (research != null) research.endToolCall();
                }
                long durationMs = System.currentTimeMillis() - startTime;

                ToolCallInfo toolCallInfo = new ToolCallInfo(invocationId, toolName, toolInput, toolResult, durationMs);
                toolResponses.add(new ToolResponseMessage.ToolResponse(toolId, toolName, toolResult));
                toolCallInfos.add(toolCallInfo);

                boolean failed = toolResult.startsWith("工具执行失败:")
                        || toolResult.startsWith("未找到工具:");
                callback.accept(new ReActStreamEvent(failed ? "tool_error" : "tool_result",
                        iteration + 1, toolCallInfo, null, null, null));
            }

            // 5. 把工具结果加入对话历史
            try {
                messages.add(ToolResponseMessage.builder()
                        .responses(toolResponses)
                        .metadata(Map.of())
                        .build());
                if (research != null) research.responseAttached(invocationIds);
            } catch (RuntimeException error) {
                if (research != null) research.responseAttachFailed(invocationIds, error);
                throw error;
            }

            // 上下文防护：裁剪过大的历史，防止 LLM 上下文超长
            ContextGuard.trimMessages(messages, ContextGuard.MAX_HISTORY_CHARS);

            // 6. 记录这一轮的过程
            ReActStep step = new ReActStep(iteration + 1, "思考+行动", thought, toolCallInfos, null);
            steps.add(step);
            callback.accept(new ReActStreamEvent("step", iteration + 1, null, null, step, null));

            // 如果达到最大循环次数，强制结束
            if (iteration == maxIterations - 1) {
                finalAnswer = "(达到最大循环次数 " + maxIterations + "，任务可能未完成)";
                ReActStep finalStep = new ReActStep(iteration + 2, "强制结束", finalAnswer, null, null);
                steps.add(finalStep);
                callback.accept(new ReActStreamEvent("answer", iteration + 2, null, finalAnswer, finalStep, null));
                callback.accept(new ReActStreamEvent("done", iteration + 2, null, null, null, null));
            }
        }

        // 抽取用户消息中的长期记忆（异步）
        if (remember) memoryService.extractAndStore(userMessage, "react");

        return finalAnswer;
    }

    /**
     * 构建 Prompt，包含工具回调配置。
     * 关键：internalToolExecutionEnabled(false) 禁用内部工具执行，
     * 这样 LLM 返回工具调用后不会自动执行，由我们手动执行并控制多轮循环。
     */
    private Prompt buildPrompt(List<Message> messages, String model, List<ToolCallback> availableTools,
                               int outputTokenLimit, boolean firstIteration, String firstCallToolName) {
        boolean forceFirstTool = firstIteration && firstCallToolName != null
                && availableTools.stream()
                        .anyMatch(tool -> firstCallToolName.equals(tool.getToolDefinition().name()));
        if (forceFirstTool) {
            // Provider options (DashScope/OpenAI) accept a specific tool_choice; the generic
            // ToolCallingChatOptions interface does not expose it, so carry it as a bean property
            // that Spring AI's ModelOptionsUtils.merge copies into the provider-specific options.
            ToolChoiceOptions options = new ToolChoiceOptions();
            options.setToolCallbacks(availableTools);
            options.setInternalToolExecutionEnabled(false);
            options.setMaxTokens(outputTokenLimit);
            if (model != null && !model.isBlank()) options.setModel(model);
            options.setToolChoice(Map.of("type", "function",
                    "function", Map.of("name", firstCallToolName)));
            return new Prompt(messages, options);
        }
        ToolCallingChatOptions.Builder optionsBuilder = ToolCallingChatOptions.builder()
                .toolCallbacks(availableTools)
                .internalToolExecutionEnabled(false)
                .maxTokens(outputTokenLimit);

        if (model != null && !model.isBlank()) {
            optionsBuilder.model(model);
        }

        return new Prompt(messages, optionsBuilder.build());
    }

    /** Adds the provider-neutral tool_choice property expected by DashScope/OpenAI option merging. */
    static final class ToolChoiceOptions extends DefaultToolCallingChatOptions {
        private Object toolChoice;

        @JsonProperty("tool_choice")
        public Object getToolChoice() { return toolChoice; }

        @JsonProperty("tool_choice")
        public void setToolChoice(Object toolChoice) { this.toolChoice = toolChoice; }

        /** Tool callbacks are merged separately by the provider; they are not JSON options. */
        @Override
        @JsonIgnore
        public List<ToolCallback> getToolCallbacks() { return super.getToolCallbacks(); }
    }

    /**
     * 执行单个工具。
     */
    private String executeTool(String toolName, String toolInput, List<ToolCallback> availableTools) {
        for (ToolCallback callback : availableTools) {
            if (callback.getToolDefinition().name().equals(toolName)) {
                try {
                    // 工具输出脱敏：过滤 API Key/token/secret 等敏感凭证，防止泄露到 LLM 上下文或持久化存储
                    return ErrorSanitizer.sanitizeContent(callback.call(toolInput));
                } catch (Exception e) {
                    return "工具执行失败: " + ErrorSanitizer.sanitize(e);
                }
            }
        }
        ResearchExecution research = ResearchExecution.current();
        if (research != null) research.unregisteredTool(toolName);
        return "未找到工具: " + toolName;
    }

    /**
     * 聚合全部可用工具：本地工具（含 skills 的 skill_run）+ MCP 工具。
     * 自动去重：本地工具优先，MCP 工具与本地重名时跳过。
     */
    private List<ToolCallback> getAllTools() {
        // 使用 LinkedHashMap 按工具名去重，保持插入顺序，本地工具优先
        java.util.LinkedHashMap<String, ToolCallback> uniqueTools = new java.util.LinkedHashMap<>();
        for (ToolCallback tool : toolCallbacks) {
            uniqueTools.put(tool.getToolDefinition().name(), tool);
        }
        if (mcpToolProvider != null && mcpToolProvider.isEnabled()) {
            List<ToolCallback> mcpTools = mcpToolProvider.getTools();
            for (ToolCallback tool : mcpTools) {
                String name = tool.getToolDefinition().name();
                if (!uniqueTools.containsKey(name)) {
                    uniqueTools.put(name, tool);
                }
            }
        }
        return new ArrayList<>(uniqueTools.values());
    }

    /**
     * 构建 ReAct 系统提示。
     */
    private String buildSystemPrompt(String userMessage) {
        return promptService.reactAgentPrompt() + memoryService.buildMemoryContext(userMessage);
    }

    // ==================== 数据结构 ====================

    /**
     * ReAct 执行结果。
     */
    public record ReActResult(String answer, List<ReActStep> steps,
                               TokenUsage tokenUsage, long llmCallCount) {}

    /**
     * ReAct 流式事件。
     * type: thinking / tool_call / tool_result / step / answer / done
     */
    public record ReActStreamEvent(String type, int iteration,
                                    ToolCallInfo toolCall, String content,
                                    ReActStep step, TokenUsage tokenUsage) {}

    /**
     * ReAct 每一轮的步骤记录。
     */
    public record ReActStep(int iteration, String type, String thought, List<ToolCallInfo> toolCalls, String observation) {}

    /**
     * 工具调用信息。
     */
    public record ToolCallInfo(String callId, String name, String input, String output, long durationMs) {
        public ToolCallInfo(String name, String input, String output, long durationMs) {
            this(null, name, input, output, durationMs);
        }
    }
}
