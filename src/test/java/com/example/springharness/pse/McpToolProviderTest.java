package com.example.springharness.pse;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpToolProviderTest {
    @Test
    void missingMcpConnectionIsReported() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolCallbackProvider> provider = mock(ObjectProvider.class);
        McpToolProvider tools = new McpToolProvider(provider);
        ReflectionTestUtils.setField(tools, "mcpEnabled", true);
        assertThatThrownBy(tools::getTools)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no ToolCallbackProvider");
    }

    @Test
    void failedToolDiscoveryIsReported() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolCallbackProvider> provider = mock(ObjectProvider.class);
        ToolCallbackProvider callbacks = mock(ToolCallbackProvider.class);
        when(provider.getIfAvailable()).thenReturn(callbacks);
        when(callbacks.getToolCallbacks()).thenThrow(new IllegalStateException("connection closed"));
        McpToolProvider tools = new McpToolProvider(provider);
        ReflectionTestUtils.setField(tools, "mcpEnabled", true);
        assertThatThrownBy(tools::getTools)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tools/list failed");
    }
}
