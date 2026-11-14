package com.example.springharness.controller;

import com.example.springharness.agent.ReActAgentService;
import com.example.springharness.pse.TokenUsage;
import com.example.springharness.rag.EvidenceChunk;
import com.example.springharness.rag.ResearchAnalysisService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

class ResearchAnalysisStreamTest {
    @Test
    void sendsToolTraceThenOnlyTheValidatedReport() throws Exception {
        ResearchAnalysisService service = mock(ResearchAnalysisService.class);
        EvidenceChunk evidence = new EvidenceChunk("chunk-1", "a1b2c3d4", "paper.pdf", 1, 1, "Source text");
        when(service.analyzeStream(any(ResearchAnalysisService.AnalysisRequest.class), any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Consumer<ReActAgentService.ReActStreamEvent> events = invocation.getArgument(1);
                    events.accept(new ReActAgentService.ReActStreamEvent("tool_call", 1,
                            new ReActAgentService.ToolCallInfo("search_papers", "{}", null, 0), null, null, null));
                    events.accept(new ReActAgentService.ReActStreamEvent("tool_result", 1,
                            new ReActAgentService.ToolCallInfo("search_papers", "{}", "Source text", 4), null, null, null));
                    return new ResearchAnalysisService.AnalysisResponse("## Method\n\nvalidated-report", true,
                            List.of(evidence), List.of(), List.of(), TokenUsage.ZERO, 2);
                });
        var mvc = MockMvcBuilders.standaloneSetup(new ResearchAnalysisController(service, new ObjectMapper())).build();
        var pending = mvc.perform(post("/api/research/analyze/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"question\":\"What do these two papers discuss?\",\"docIds\":[\"a1b2c3d4\",\"b1c2d3e4\"]}"))
                .andExpect(request().asyncStarted()).andReturn();
        var completed = mvc.perform(asyncDispatch(pending)).andReturn();
        String stream = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(stream).contains("tool_call", "tool_result", "search_papers", "validated-report",
                "\"citationSourceVerified\":true", "chunk-1", "done");
        assertThat(stream.indexOf("tool_result")).isLessThan(stream.indexOf("validated-report"));
        verify(service).analyzeStream(any(ResearchAnalysisService.AnalysisRequest.class), any());
    }
}
