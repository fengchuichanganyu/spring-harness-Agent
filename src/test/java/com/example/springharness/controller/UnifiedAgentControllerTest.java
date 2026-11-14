package com.example.springharness.controller;

import com.example.springharness.agent.ReActAgentService;
import com.example.springharness.pse.McpToolProvider;
import com.example.springharness.rag.PaperQuestionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class UnifiedAgentControllerTest {
    @Test
    void disabledMcpReturnsServiceUnavailableBeforeModelOrToolDiscovery() {
        PaperQuestionService papers = mock(PaperQuestionService.class);
        ReActAgentService react = mock(ReActAgentService.class);
        McpToolProvider mcp = mock(McpToolProvider.class);
        var controller = new UnifiedAgentController(papers, react, mcp, new ObjectMapper());

        var response = controller.searchArxiv("搜索 arXiv 论文", "qwen-plus");

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        verify(mcp, never()).getTools();
        verifyNoInteractions(react);
    }
}
