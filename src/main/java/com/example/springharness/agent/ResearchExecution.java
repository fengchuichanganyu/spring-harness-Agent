package com.example.springharness.agent;

import com.example.springharness.memory.MemoryIndexException;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One request's shared execution budget and observed counts. Never shared across users or turns. */
public final class ResearchExecution {
    private static final Logger log = LoggerFactory.getLogger(ResearchExecution.class);
    private static final ThreadLocal<ResearchExecution> CURRENT = new ThreadLocal<>();
    public static final int MAX_ITERATIONS = 5;
    public static final int MAX_LOCAL_CALLS = 4;
    public static final int MAX_MCP_CALLS = 2;
    public static final int MAX_RERANK_CALLS = 4;
    public static final int MAX_VECTOR_QUERIES = 20;
    public static final int MAX_TOTAL_TOOL_CALLS = 8;
    public static final int MAX_EVIDENCE = 20;
    public static final int MAX_TOOL_OUTPUT_CHARS = 12000;
    public static final int MAX_TOTAL_TOOL_OUTPUT_CHARS = 26040;
    public static final long TIMEOUT_MS = 180_000;

    public record Counts(int requested, int succeeded, int failed) {}
    public record Snapshot(Map<String, Counts> tools, int vectorQueries, int vectorCandidates,
                           int vectorAccepted,
                           int rerankCalls, int rerankFailures, int localEvidenceFragments,
                           int memoryRecallCalls, int memoryRecallFailures,
                           int toolOutputChars, long elapsedMs, Diagnostics diagnostics) {
        public int count(String name) { return tools.getOrDefault(name, new Counts(0, 0, 0)).succeeded(); }
    }
    public record ToolCallStatus(String callId, String name, String callbackStatus,
                                 String responseAttachStatus, String failureType, int sequence) {}
    public record McpDiscovery(String status, List<String> toolNames,
                               Map<String, List<String>> schemaFields,
                               Map<String, String> schemaStatus) {}
    public record Diagnostics(int modelCallsStarted, int modelCallsSucceeded, int modelCallsFailed,
                              Map<String, Integer> modelFailureTypes,
                              int vectorQueriesSucceeded, int vectorQueriesFailed,
                              int vectorDocIdAccepted, int toolCacheHits,
                              int rerankReturned, int rerankUsable,
                              Map<String, Integer> rerankFallbackReasons,
                              McpDiscovery mcpDiscovery, int mcpPapersParsed,
                              int mcpAbstractsParsed, String mcpFullTextStatus,
                              int toolResponsesAttached, int toolResponsesAttachFailed,
                              List<ToolCallStatus> toolCalls) {}
    public static final class BudgetExceeded extends IllegalStateException {
        public BudgetExceeded(String message) { super(message); }
    }

    private final long started = System.currentTimeMillis();
    private final String requestId;
    /** Optional request-scoped tool the first model turn must call (for example memory_save). */
    private String firstCallToolName;
    private final Map<String, AtomicIntegerArray> tools = new ConcurrentHashMap<>();
    private final AtomicInteger vectorQueries = new AtomicInteger();
    private final AtomicInteger vectorCandidates = new AtomicInteger();
    private final AtomicInteger vectorAccepted = new AtomicInteger();
    private final AtomicInteger rerankCalls = new AtomicInteger();
    private final AtomicInteger rerankFailures = new AtomicInteger();
    private final AtomicInteger localEvidenceFragments = new AtomicInteger();
    private final AtomicInteger memoryRecallCalls = new AtomicInteger();
    private final AtomicInteger memoryRecallFailures = new AtomicInteger();
    private final AtomicInteger outputChars = new AtomicInteger();
    private final AtomicInteger modelStarted = new AtomicInteger();
    private final AtomicInteger modelSucceeded = new AtomicInteger();
    private final AtomicInteger modelFailed = new AtomicInteger();
    private final Map<String, AtomicInteger> modelFailureTypes = new ConcurrentHashMap<>();
    private final AtomicInteger vectorSucceeded = new AtomicInteger();
    private final AtomicInteger vectorFailed = new AtomicInteger();
    private final AtomicInteger vectorDocIdAccepted = new AtomicInteger();
    private final AtomicInteger toolCacheHits = new AtomicInteger();
    private final AtomicInteger rerankReturned = new AtomicInteger();
    private final AtomicInteger rerankUsable = new AtomicInteger();
    private final Map<String, AtomicInteger> rerankFallbackReasons = new ConcurrentHashMap<>();
    private final AtomicInteger mcpPapersParsed = new AtomicInteger();
    private final AtomicInteger mcpAbstractsParsed = new AtomicInteger();
    private final AtomicInteger responsesAttached = new AtomicInteger();
    private final AtomicInteger responsesAttachFailed = new AtomicInteger();
    private final AtomicInteger toolSequence = new AtomicInteger();
    private final Map<String, ToolCallStatus> toolCalls = new ConcurrentHashMap<>();
    private final ThreadLocal<String> activeToolCallId = new ThreadLocal<>();
    private volatile McpDiscovery mcpDiscovery = new McpDiscovery("not_configured", List.of(), Map.of(), Map.of());

    public ResearchExecution() { this("internal"); }
    public ResearchExecution(String requestId) { this.requestId = requestId; }
    public String requestId() { return requestId; }

    public synchronized void firstCallToolName(String name) { this.firstCallToolName = name; }

    public synchronized String firstCallToolName() { return firstCallToolName; }

    public static void bind(ResearchExecution execution) { CURRENT.set(execution); }
    public static ResearchExecution current() { return CURRENT.get(); }
    public static void unbind() { CURRENT.remove(); }

    public void checkTime() {
        if (System.currentTimeMillis() - started >= TIMEOUT_MS)
            throw new BudgetExceeded("研究任务已达到 180 秒预算");
    }
    public void modelCallStarted(int iteration, int toolDefinitions) {
        modelStarted.incrementAndGet();
        log.info("research_model_call_started requestId={} iteration={} toolDefinitions={}",
                requestId, iteration, toolDefinitions);
    }
    public void modelCallCompleted(int iteration, int toolCalls) {
        modelSucceeded.incrementAndGet();
        log.info("research_model_call_completed requestId={} iteration={} toolCalls={}",
                requestId, iteration, toolCalls);
    }
    public void modelCallFailed(int iteration, Throwable error) {
        modelFailed.incrementAndGet();
        String type = error.getClass().getSimpleName();
        modelFailureTypes.computeIfAbsent(type, ignored -> new AtomicInteger()).incrementAndGet();
        log.warn("research_model_call_failed requestId={} iteration={} errorType={}", requestId, iteration, type);
    }
    public void beginToolCall(String callId, String name) {
        activeToolCallId.set(callId);
        toolCalls.put(callId, new ToolCallStatus(callId, name, "requested", "pending", null,
                toolSequence.incrementAndGet()));
    }
    public void endToolCall() { activeToolCallId.remove(); }
    private void callbackStatus(String status, String errorType) {
        String id = activeToolCallId.get();
        if (id != null) toolCalls.computeIfPresent(id, (key, old) -> new ToolCallStatus(
                old.callId(), old.name(), status, old.responseAttachStatus(), errorType, old.sequence()));
    }
    public void responseAttached(List<String> callIds) {
        responsesAttached.addAndGet(callIds.size());
        callIds.forEach(id -> toolCalls.computeIfPresent(id, (key, old) -> new ToolCallStatus(
                old.callId(), old.name(), old.callbackStatus(), "attached", old.failureType(), old.sequence())));
    }
    public void responseAttachFailed(List<String> callIds, Throwable error) {
        responsesAttachFailed.addAndGet(callIds.size());
        callIds.forEach(id -> toolCalls.computeIfPresent(id, (key, old) -> new ToolCallStatus(
                old.callId(), old.name(), old.callbackStatus(), "failed", old.failureType(), old.sequence())));
        log.warn("research_tool_response_attach_failed requestId={} errorType={}",
                requestId, error.getClass().getSimpleName());
    }
    public void cacheHit() { toolCacheHits.incrementAndGet(); }
    public void vectorQuerySucceeded() { vectorSucceeded.incrementAndGet(); }
    public void vectorQueryFailed(Throwable error) {
        vectorFailed.incrementAndGet();
        log.warn("research_vector_query_failed requestId={} errorType={}",
                requestId, error.getClass().getSimpleName());
    }
    public void addVectorDocIdAccepted(int count) { vectorDocIdAccepted.addAndGet(Math.max(0, count)); }
    public void rerankResults(int returned, int usable) {
        rerankReturned.addAndGet(Math.max(0, returned));
        rerankUsable.addAndGet(Math.max(0, usable));
    }
    public void rerankFallback(String reason) {
        rerankFallbackReasons.computeIfAbsent(reason, ignored -> new AtomicInteger()).incrementAndGet();
    }
    public void mcpDiscovery(McpDiscovery discovery) { this.mcpDiscovery = discovery; }
    public void mcpParsed(int papers, int abstracts) {
        mcpPapersParsed.addAndGet(Math.max(0, papers));
        mcpAbstractsParsed.addAndGet(Math.max(0, abstracts));
    }

    public synchronized void beforeTool(String name) {
        checkTime();
        int total = tools.values().stream().mapToInt(values -> values.get(0)).sum();
        AtomicIntegerArray counters = tools.computeIfAbsent(name, ignored -> new AtomicIntegerArray(3));
        int count = counters.get(0);
        int max = switch (name) {
            case "search_papers" -> MAX_LOCAL_CALLS;
            case "arxiv_search_papers" -> MAX_MCP_CALLS;
            case "memory_search" -> 2;
            case "memory_save" -> 1;
            default -> 0;
        };
        if (max == 0 || count >= max || total >= MAX_TOTAL_TOOL_CALLS) {
            counters.incrementAndGet(0);
            counters.incrementAndGet(2);
            log.warn("research_tool_budget_denied requestId={} tool={}", requestId, name);
            throw new BudgetExceeded("工具调用预算已用尽：" + name);
        }
        counters.incrementAndGet(0);
        log.info("research_tool_requested requestId={} tool={} count={}", requestId, name, counters.get(0));
    }

    public synchronized void unregisteredTool(String name) {
        AtomicIntegerArray counters = tools.computeIfAbsent(name, ignored -> new AtomicIntegerArray(3));
        counters.incrementAndGet(0);
        counters.incrementAndGet(2);
        callbackStatus("failed", "UnregisteredTool");
        log.warn("research_tool_unregistered requestId={}", requestId);
    }

    private static String failureType(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof MemoryIndexException) return MemoryIndexException.class.getSimpleName();
            if (current.getCause() == current) break;
        }
        return error.getClass().getSimpleName();
    }

    public synchronized void succeeded(String name) {
        tools.get(name).incrementAndGet(1);
        log.info("research_tool_succeeded requestId={} tool={}", requestId, name);
    }
    public synchronized void failed(String name) {
        tools.get(name).incrementAndGet(2);
        log.warn("research_tool_failed requestId={} tool={}", requestId, name);
    }
    public synchronized void beforeVectorQuery() {
        checkTime();
        if (vectorQueries.get() >= MAX_VECTOR_QUERIES)
            throw new BudgetExceeded("向量检索预算已用尽");
        vectorQueries.incrementAndGet();
        log.info("research_vector_query requestId={} ordinal={}", requestId, vectorQueries.get());
    }
    public synchronized void addVectorCandidates(int count) {
        vectorCandidates.addAndGet(Math.max(0, count));
        log.info("research_vector_candidates requestId={} added={}", requestId, Math.max(0, count));
    }
    public synchronized void addVectorAccepted(int count) {
        vectorAccepted.addAndGet(Math.max(0, count));
        log.info("research_vector_accepted requestId={} added={}", requestId, Math.max(0, count));
    }
    public synchronized void setLocalEvidenceFragments(int count) {
        localEvidenceFragments.set(Math.min(MAX_EVIDENCE, Math.max(0, count)));
    }
    public synchronized void memoryRecallStarted() { memoryRecallCalls.incrementAndGet(); }
    public synchronized void memoryRecallFailed() { memoryRecallFailures.incrementAndGet(); }
    public synchronized void beforeRerank() {
        checkTime();
        if (rerankCalls.get() >= MAX_RERANK_CALLS) throw new BudgetExceeded("Rerank 调用预算已用尽");
        rerankCalls.incrementAndGet();
        log.info("research_rerank_requested requestId={} ordinal={}", requestId, rerankCalls.get());
    }
    public synchronized void rerankFailed() {
        rerankFailures.incrementAndGet();
        log.warn("research_rerank_failed requestId={}", requestId);
    }

    public synchronized String boundOutput(String output) {
        checkTime();
        if (output == null) output = "";
        int allowed = Math.min(MAX_TOOL_OUTPUT_CHARS, MAX_TOTAL_TOOL_OUTPUT_CHARS - outputChars.get());
        if (allowed <= 0) throw new BudgetExceeded("工具输出字符预算已用尽");
        String visible = output.length() <= allowed ? output : output.substring(0, allowed) + "\n[工具输出已截断]";
        outputChars.addAndGet(Math.min(output.length(), allowed));
        return visible;
    }

    public ToolCallback wrap(String name, ToolCallback delegate, Consumer<String> onSuccess) {
        return new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
            @Override public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
            @Override public String call(String input) {
                callbackStatus("running", null);
                boolean admitted = false;
                try {
                    beforeTool(name);
                    admitted = true;
                    String output = boundOutput(delegate.call(input));
                    if (output.startsWith("工具执行失败") || output.startsWith("Error:")
                            || output.matches("(?s).*\\\"isError\\\"\\s*:\\s*true.*"))
                        throw new IllegalStateException("工具返回失败：" + name);
                    if (onSuccess != null) onSuccess.accept(output);
                    succeeded(name);
                    callbackStatus("succeeded", null);
                    return output;
                } catch (BudgetExceeded error) {
                    if (admitted) failed(name);
                    callbackStatus("failed", ResearchExecution.failureType(error));
                    throw error;
                } catch (RuntimeException error) {
                    if (admitted) failed(name);
                    callbackStatus("failed", ResearchExecution.failureType(error));
                    throw error;
                }
            }
        };
    }

    public synchronized Snapshot snapshot() {
        Map<String, Counts> copy = new LinkedHashMap<>();
        tools.forEach((name, values) -> copy.put(name, new Counts(values.get(0), values.get(1), values.get(2))));
        Diagnostics diagnostics = new Diagnostics(modelStarted.get(), modelSucceeded.get(), modelFailed.get(),
                copyCounts(modelFailureTypes), vectorSucceeded.get(), vectorFailed.get(),
                vectorDocIdAccepted.get(), toolCacheHits.get(), rerankReturned.get(), rerankUsable.get(),
                copyCounts(rerankFallbackReasons), mcpDiscovery, mcpPapersParsed.get(),
                mcpAbstractsParsed.get(), "not_configured", responsesAttached.get(),
                responsesAttachFailed.get(), toolCalls.values().stream()
                        .sorted(Comparator.comparingInt(ToolCallStatus::sequence)).toList());
        return new Snapshot(Map.copyOf(copy), vectorQueries.get(), vectorCandidates.get(), vectorAccepted.get(),
                rerankCalls.get(), rerankFailures.get(), localEvidenceFragments.get(),
                memoryRecallCalls.get(), memoryRecallFailures.get(), outputChars.get(),
                System.currentTimeMillis() - started, diagnostics);
    }
    private static Map<String, Integer> copyCounts(Map<String, AtomicInteger> source) {
        Map<String, Integer> copy = new LinkedHashMap<>();
        source.forEach((name, count) -> copy.put(name, count.get()));
        return Map.copyOf(copy);
    }
}
