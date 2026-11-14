package com.example.springharness.config;

import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResearchMcpToolFilterConfigTest {
    @Test
    void onlyPublicPaperSearchIsExposed() {
        var filter = new ResearchMcpToolFilterConfig().researchMcpToolFilter();
        Tool search = mock(Tool.class);
        when(search.name()).thenReturn("arxiv_search_papers");
        Tool fullText = mock(Tool.class);
        when(fullText.name()).thenReturn("arxiv_read_paper");
        assertThat(filter.test(null, search)).isTrue();
        assertThat(filter.test(null, fullText)).isFalse();
    }
}
