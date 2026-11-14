package com.example.springharness.config;

import org.springframework.ai.mcp.McpToolFilter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Only expose the read-only paper search capability to the general ReAct agent. */
@Configuration
public class ResearchMcpToolFilterConfig {
    @Bean
    @ConditionalOnProperty(name = "mcp.enabled", havingValue = "true")
    public McpToolFilter researchMcpToolFilter() {
        return (connection, tool) -> "arxiv_search_papers".equals(tool.name());
    }
}
