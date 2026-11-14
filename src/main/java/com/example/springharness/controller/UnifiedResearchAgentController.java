package com.example.springharness.controller;

import com.example.springharness.agent.UnifiedResearchAgentService;
import com.example.springharness.util.ErrorSanitizer;
import com.example.springharness.util.SseSupport;
import com.example.springharness.agent.RuntimeVersionInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.GetMapping;
import org.slf4j.MDC;

@RestController
@RequestMapping("/api/assistant")
public class UnifiedResearchAgentController {
    private final UnifiedResearchAgentService agent;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final ConcurrentHashMap<String, Future<?>> running = new ConcurrentHashMap<>();
    private final RuntimeVersionInfo versionInfo = new RuntimeVersionInfo();

    public UnifiedResearchAgentController(UnifiedResearchAgentService agent, ObjectMapper mapper) {
        this.agent = agent;
        this.mapper = mapper;
    }

    @PostMapping(value = "/agent/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody UnifiedResearchAgentService.Request request,
                             @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        String id = requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId;
        if (!id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
            throw new IllegalArgumentException("Invalid request ID");
        SseEmitter emitter = new SseEmitter(180000L);
        AtomicBoolean completed = new AtomicBoolean(false);
        SseSupport.startHeartbeat(emitter);
        emitter.onCompletion(() -> completed.set(true));
        emitter.onTimeout(() -> { completed.set(true); cancel(id); });
        emitter.onError(error -> { completed.set(true); cancel(id); });
        FutureTask<Void> task = new FutureTask<>(() -> {
            MDC.put("requestId", id);
            try {
                var result = agent.run(request, id, () -> completed.get() || Thread.currentThread().isInterrupted(),
                        scope -> {
                            if (!completed.get()) send(emitter, Map.of("type", "scope", "requestId", id,
                                    "scope", scope));
                        }, event -> {
                            if (!completed.get()) {
                                Map<String, Object> payload = new LinkedHashMap<>();
                                payload.put("type", event.type());
                                payload.put("requestId", id);
                                payload.put("iteration", event.iteration());
                                payload.put("content", event.content() == null ? "" : event.content());
                                payload.put("toolCall", event.toolCall() == null ? "" : event.toolCall());
                                if (event.step() != null) payload.put("step", event.step());
                                send(emitter, payload);
                            }
                        });
                if (!completed.get()) {
                    Map<String, Object> answer = new LinkedHashMap<>();
                    answer.put("type", "answer");
                    answer.put("requestId", id);
                    answer.put("content", result.answer());
                    answer.put("citationSourceVerified", result.citationSourceVerified());
                    answer.put("evidence", result.evidence());
                    answer.put("tokenUsage", result.tokenUsage());
                    answer.put("llmCallCount", result.llmCallCount());
                    answer.put("researchStatus", result.researchStatus());
                    answer.put("externalEvidence", result.externalEvidence());
                    answer.put("execution", result.execution());
                    answer.put("sourceVerification", result.sourceVerification());
                    send(emitter, answer);
                    send(emitter, Map.of("type", "done", "requestId", id, "researchStatus",
                            result.researchStatus() == null ? "not_applicable" : result.researchStatus().status()));
                    emitter.complete();
                }
            } catch (Exception e) {
                if (!completed.get()) {
                    try {
                        send(emitter, Map.of("type", "error", "requestId", id,
                                "content", ErrorSanitizer.sanitize(e)));
                        emitter.complete();
                    } catch (Exception ignored) { emitter.completeWithError(e); }
                }
            } finally { running.remove(id); MDC.remove("requestId"); }
            return null;
        });
        Future<?> previous = running.putIfAbsent(id, task);
        if (previous != null) { task.cancel(true); throw new IllegalArgumentException("Request ID already active"); }
        executor.execute(task);
        return emitter;
    }

    @GetMapping("/runtime")
    public RuntimeVersionInfo.Snapshot runtime() { return versionInfo.snapshot(); }

    @PostMapping("/agent/cancel/{requestId}")
    public ResponseEntity<?> cancel(@org.springframework.web.bind.annotation.PathVariable String requestId) {
        Future<?> task = running.remove(requestId);
        if (task == null) return ResponseEntity.notFound().build();
        task.cancel(true);
        return ResponseEntity.ok(Map.of("cancelled", true));
    }

    private void send(SseEmitter emitter, Map<String, ?> payload) {
        try { emitter.send(SseEmitter.event().data(mapper.writeValueAsString(payload))); }
        catch (IOException e) { throw new IllegalStateException("SSE client disconnected", e); }
    }
}
