package com.example.springharness.controller;

import com.example.springharness.agent.ReActAgentService;
import com.example.springharness.pse.McpToolProvider;
import com.example.springharness.rag.PaperQuestionService;
import com.example.springharness.util.ErrorSanitizer;
import com.example.springharness.util.SseSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Small, scoped entry points for the unified research UI. Legacy endpoints remain available. */
@RestController
@RequestMapping("/api/assistant")
public class UnifiedAgentController {
    private static final String ARXIV_PROMPT = "你是科研论文元数据助手。用户要求搜索 arXiv 时，"
            + "必须调用 arxiv_search_papers；只报告工具实际返回的标题、作者、年份等元数据。"
            + "MCP 元数据不是用户上传 PDF 的原文证据。不要使用其他工具。";

    private final PaperQuestionService paperQuestions;
    private final ReActAgentService react;
    private final McpToolProvider mcp;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public UnifiedAgentController(PaperQuestionService paperQuestions, ReActAgentService react,
                                  McpToolProvider mcp, ObjectMapper mapper) {
        this.paperQuestions = paperQuestions;
        this.react = react;
        this.mcp = mcp;
        this.mapper = mapper;
    }

    @PostMapping("/paper/ask")
    public ResponseEntity<?> askPaper(@RequestBody PaperQuestionService.Request request) {
        try {
            return ResponseEntity.ok(paperQuestions.ask(request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping(value = "/arxiv/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> searchArxiv(@RequestParam String message,
                                         @RequestParam(required = false) String model) {
        if (message.isBlank() || message.length() > 1000) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "Question must contain 1..1000 characters"));
        }
        if (!mcp.isEnabled()) {
            return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "arXiv MCP is disabled; restart with -EnableResearchMcp"));
        }
        List<ToolCallback> allowed;
        try {
            allowed = mcp.getTools().stream()
                    .filter(tool -> "arxiv_search_papers".equals(tool.getToolDefinition().name())).toList();
        } catch (RuntimeException e) {
            return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", ErrorSanitizer.sanitize(e)));
        }
        if (allowed.isEmpty()) {
            return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "arxiv_search_papers is unavailable"));
        }
        SseEmitter emitter = new SseEmitter(180000L);
        AtomicBoolean completed = new AtomicBoolean(false);
        SseSupport.startHeartbeat(emitter);
        emitter.onCompletion(() -> completed.set(true));
        emitter.onTimeout(() -> completed.set(true));
        emitter.onError(error -> completed.set(true));
        executor.execute(() -> {
            AtomicBoolean called = new AtomicBoolean(false);
            AtomicInteger toolCalls = new AtomicInteger();
            try {
                react.runStreamWithTools(message, model, allowed, ARXIV_PROMPT, 4, event -> {
                    if ("tool_call".equals(event.type()) && toolCalls.incrementAndGet() > 2) {
                        throw new IllegalStateException("arXiv search tool call limit reached");
                    }
                    if ("tool_result".equals(event.type())) {
                        if (event.toolCall() == null || !"arxiv_search_papers".equals(event.toolCall().name())
                                || event.toolCall().output() == null) {
                            throw new IllegalStateException("arXiv MCP tool call failed");
                        }
                        String output = event.toolCall().output();
                        if (output.startsWith("工具执行失败") || output.startsWith("未找到工具")
                                || output.startsWith("Error:") || output.contains("\"isError\":true")) {
                            throw new IllegalStateException("arXiv MCP tool call failed: "
                                    + output.substring(0, Math.min(output.length(), 180)));
                        }
                        called.set(true);
                    }
                    if ("answer".equals(event.type()) && !called.get()) {
                        throw new IllegalStateException("arXiv search tool was not called");
                    }
                    if ("thinking".equals(event.type()) || "step".equals(event.type())) return;
                    if (!completed.get()) send(emitter, Map.of(
                            "type", event.type(), "iteration", event.iteration(),
                            "toolCall", event.toolCall() == null ? "" : event.toolCall(),
                            "content", event.content() == null ? "" : event.content()));
                });
                if (!completed.get()) emitter.complete();
            } catch (Exception e) {
                if (!completed.get()) {
                    try {
                        send(emitter, Map.of("type", "error", "content", ErrorSanitizer.sanitize(e)));
                        emitter.complete();
                    } catch (Exception ignored) { emitter.completeWithError(e); }
                }
            }
        });
        return ResponseEntity.ok(emitter);
    }

    private void send(SseEmitter emitter, Map<String, ?> payload) {
        try {
            emitter.send(SseEmitter.event().data(mapper.writeValueAsString(payload)));
        } catch (IOException e) {
            throw new IllegalStateException("SSE client disconnected", e);
        }
    }
}
