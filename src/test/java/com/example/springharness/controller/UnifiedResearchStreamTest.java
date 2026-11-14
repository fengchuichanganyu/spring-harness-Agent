package com.example.springharness.controller;

import com.example.springharness.agent.ReActAgentService;
import com.example.springharness.agent.UnifiedResearchAgentService;
import com.example.springharness.agent.ResearchTaskStatus;
import com.example.springharness.pse.TokenUsage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

class UnifiedResearchStreamTest {
    @Test
    void sendsActualToolEventsBeforeFinalAnswer() throws Exception {
        var agent = mock(UnifiedResearchAgentService.class);
        when(agent.run(any(), anyString(), any(), any(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Consumer<UnifiedResearchAgentService.ScopeSnapshot> scopes = invocation.getArgument(3);
            scopes.accept(new UnifiedResearchAgentService.ScopeSnapshot("ALL", List.of("a1b2c3d4")));
            @SuppressWarnings("unchecked")
            Consumer<ReActAgentService.ReActStreamEvent> events = invocation.getArgument(4);
            events.accept(new ReActAgentService.ReActStreamEvent("tool_call", 1,
                    new ReActAgentService.ToolCallInfo("search_papers", "{}", null, 0), null, null, null));
            events.accept(new ReActAgentService.ReActStreamEvent("tool_result", 1,
                    new ReActAgentService.ToolCallInfo("search_papers", "{}", "found", 12), null, null, null));
            events.accept(new ReActAgentService.ReActStreamEvent("step", 1, null, null,
                    new ReActAgentService.ReActStep(1, "tool", null, List.of(), "complete"), null));
            var status = new ResearchTaskStatus("partial", 2, List.of("a1b2c3d4"),
                    List.of("a1b2c3d4"), List.of(), List.of(), List.of("b1c2d3e4"),
                    java.util.Map.of("b1c2d3e4", "尚未逐篇检索"));
            return new UnifiedResearchAgentService.Result("answer", true, List.of(), TokenUsage.ZERO, 2,
                    status, List.of(), null,
                    new UnifiedResearchAgentService.SourceVerification(true, List.of(), List.of(), false, false));
        });
        var mvc = MockMvcBuilders.standaloneSetup(new UnifiedResearchAgentController(agent, new ObjectMapper())).build();
        var pending = mvc.perform(post("/api/assistant/agent/stream")
                .header("X-Request-Id", "00000000-0000-4000-8000-000000000001")
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                .content("{\"question\":\"hello\",\"docIds\":[],\"history\":[]}"))
                .andExpect(request().asyncStarted()).andReturn();
        var completed = mvc.perform(asyncDispatch(pending)).andReturn();
        String stream = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(stream).contains("scope", "tool_call", "tool_result", "search_papers", "step", "answer", "done");
        assertThat(stream).contains("\"citationSourceVerified\":true", "\"status\":\"partial\"",
                "\"researchStatus\":\"partial\"");
        assertThat(stream).doesNotContain("\"verified\":true");
        assertThat(stream.indexOf("tool_result")).isLessThan(stream.indexOf("\"content\":\"answer\""));
        assertThat(stream.indexOf("\"type\":\"scope\"")).isLessThan(stream.indexOf("\"type\":\"tool_call\""));
        assertThat(stream).contains("\"step\":{", "\"requestId\":\"00000000-0000-4000-8000-000000000001\"");
        assertThat(stream).contains("\"sourceVerification\":{");
    }
}
