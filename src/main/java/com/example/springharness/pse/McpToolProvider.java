package com.example.springharness.pse;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

/**
 * MCP（Model Context Protocol）工具提供者。
 *
 * 通过 Spring AI MCP 客户端连接外部 MCP 服务器，动态获取工具。
 * MCP 工具会自动转换为 Spring AI 的 ToolCallback 接口，可直接被 Planner/Specialist 使用。
 *
 * 支持的传输方式：
 * - STDIO：启动本地 MCP 服务器进程（如 filesystem、github）
 * - SSE：连接 SSE 协议的 MCP 服务器
 * - Streamable HTTP：连接 Streamable HTTP 协议的 MCP 服务器
 *
 * 配置示例（application.yml）：
 * ```yaml
 * spring:
 *   ai:
 *     mcp:
 *       client:
 *         stdio:
 *           connections:
 *             filesystem:
 *               command: npx
 *               args: -y @modelcontextprotocol/server-filesystem /path/to/dir
 *         streamable-http:
 *           connections:
 *             weather-server:
 *               url: http://localhost:8080
 * ```
 *
 * 启用后，PlannerAgent 和 SpecialistAgent 会自动获得 MCP 工具，无需修改代码。
 */
@Component
public class McpToolProvider implements ToolProvider {

    private static final Logger log = LoggerFactory.getLogger(McpToolProvider.class);

    @Value("${mcp.enabled:false}")
    private boolean mcpEnabled;

    /** MCP 文件系统服务器允许访问的目录（默认隔离到 ./data/mcp-workspace/） */
    @Value("${MCP_FS_DIR:./data/mcp-workspace/}")
    private String mcpFsDir;

    /**
     * 使用 ObjectProvider 延迟注入，避免 MCP 未配置时启动失败。
     * 当 mcp.enabled=false 或未配置 MCP 服务器时，ToolCallbackProvider Bean 可能不存在。
     */
    private final ObjectProvider<ToolCallbackProvider> mcpToolCallbackProvider;

    public McpToolProvider(ObjectProvider<ToolCallbackProvider> mcpToolCallbackProvider) {
        this.mcpToolCallbackProvider = mcpToolCallbackProvider;
    }

    /**
     * 启动时自动创建 MCP 工作目录，避免 MCP 文件系统服务器启动失败。
     */
    @PostConstruct
    public void init() {
        if (mcpFsDir != null && !mcpFsDir.isBlank()) {
            try {
                Path dir = Paths.get(mcpFsDir).toAbsolutePath().normalize();
                if (!Files.exists(dir)) {
                    Files.createDirectories(dir);
                    log.info("MCP 工作目录已创建: {}", dir);
                }
            } catch (IOException e) {
                log.warn("MCP 工作目录创建失败: {}，请手动创建或检查权限", mcpFsDir, e);
            }
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void verifyResearchTools() {
        if (mcpEnabled) {
            List<ToolCallback> tools = getTools(); // invokes MCP tools/list
            if (tools.stream().noneMatch(t -> t.getToolDefinition().name().contains("arxiv_search_papers"))) {
                throw new IllegalStateException("arXiv MCP search tool was not discovered");
            }
        }
    }

    @Override
    public List<ToolCallback> getTools() {
        if (!mcpEnabled) {
            return List.of();
        }

        ToolCallbackProvider provider = mcpToolCallbackProvider.getIfAvailable();
        if (provider == null) {
            throw new IllegalStateException("MCP is enabled but no ToolCallbackProvider is available");
        }

        ToolCallback[] callbacks;
        try {
            callbacks = provider.getToolCallbacks();
        } catch (RuntimeException e) {
            throw new IllegalStateException("MCP tools/list failed; check the arXiv server connection", e);
        }
        if (callbacks == null || callbacks.length == 0) {
            throw new IllegalStateException("MCP connected but no allowed tools were discovered");
        }

        List<ToolCallback> tools = Arrays.asList(callbacks);
        log.info("从 MCP 获取到 {} 个工具: {}", tools.size(),
                tools.stream().map(t -> t.getToolDefinition().name()).toList());
        return tools;
    }

    @Override
    public String getSourceName() {
        return "mcp";
    }

    @Override
    public boolean isEnabled() {
        return mcpEnabled;
    }
}
