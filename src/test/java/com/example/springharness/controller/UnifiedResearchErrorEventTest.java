package com.example.springharness.controller;

import com.example.springharness.agent.UnifiedResearchAgentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

class UnifiedResearchErrorEventTest {
    @Test
    void errorEventCarriesTheRequestId() throws Exception {
        var agent = mock(UnifiedResearchAgentService.class);
        when(agent.run(any(), anyString(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("Invalid ALL paper snapshot"));
        var mvc = MockMvcBuilders.standaloneSetup(
                new UnifiedResearchAgentController(agent, new ObjectMapper())).build();

        String requestId = "00000000-0000-4000-8000-000000000003";
        var pending = mvc.perform(post("/api/assistant/agent/stream")
                        .header("X-Request-Id", requestId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"question\":\"hello\",\"docIds\":[],\"history\":[]}"))
                .andExpect(request().asyncStarted()).andReturn();
        var completed = mvc.perform(asyncDispatch(pending)).andReturn();
        String stream = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(stream).contains("\"type\":\"error\"",
                "\"requestId\":\"" + requestId + "\"",
                "Invalid ALL paper snapshot");
    }
}
