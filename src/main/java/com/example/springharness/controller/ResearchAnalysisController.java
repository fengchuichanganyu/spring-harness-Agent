package com.example.springharness.controller;

import com.example.springharness.rag.ResearchAnalysisService;
import com.example.springharness.util.ErrorSanitizer;
import com.example.springharness.util.SseSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/research")
public class ResearchAnalysisController {
    private final ResearchAnalysisService analysisService;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public ResearchAnalysisController(ResearchAnalysisService analysisService, ObjectMapper mapper) {
        this.analysisService = analysisService;
        this.mapper = mapper;
    }

    @PostMapping("/analyze")
    public ResponseEntity<?> analyze(@RequestBody ResearchAnalysisService.AnalysisRequest request) {
        try {
            return ResponseEntity.ok(analysisService.analyze(request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping(value = "/analyze/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter analyzeStream(@RequestBody ResearchAnalysisService.AnalysisRequest request) {
        SseEmitter emitter = new SseEmitter(180000L);
        AtomicBoolean completed = new AtomicBoolean(false);
        SseSupport.startHeartbeat(emitter);
        emitter.onCompletion(() -> completed.set(true));
        emitter.onTimeout(() -> completed.set(true));
        emitter.onError(error -> completed.set(true));
        executor.execute(() -> {
            try {
                var report = analysisService.analyzeStream(request, event -> {
                    if (!completed.get()) send(emitter, Map.of(
                            "type", event.type(), "iteration", event.iteration(),
                            "toolCall", event.toolCall() == null ? "" : event.toolCall()));
                });
                if (!completed.get()) {
                    send(emitter, Map.of("type", "answer", "content", report.markdown(),
                            "citationSourceVerified", report.citationSourceVerified(), "evidence", report.evidence(),
                            "tokenUsage", report.tokenUsage(), "llmCallCount", report.llmCallCount()));
                    send(emitter, Map.of("type", "done"));
                    emitter.complete();
                }
            } catch (Exception e) {
                if (!completed.get()) {
                    try {
                        send(emitter, Map.of("type", "error", "content", ErrorSanitizer.sanitize(e)));
                        emitter.complete();
                    } catch (Exception ignored) { emitter.completeWithError(e); }
                }
            }
        });
        return emitter;
    }

    private void send(SseEmitter emitter, Map<String, ?> payload) {
        try {
            emitter.send(SseEmitter.event().data(mapper.writeValueAsString(payload)));
        } catch (IOException e) {
            throw new IllegalStateException("SSE client disconnected", e);
        }
    }
}
