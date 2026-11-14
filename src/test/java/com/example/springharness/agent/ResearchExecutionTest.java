package com.example.springharness.agent;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ResearchExecutionTest {
    @Test
    void twoConcurrentRequestsKeepDiagnosticsAndToolCallsIsolated() throws Exception {
        ResearchExecution first = new ResearchExecution("00000000-0000-4000-8000-000000000013");
        ResearchExecution second = new ResearchExecution("00000000-0000-4000-8000-000000000014");
        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.call(anyString())).thenReturn("ok");
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {
                ResearchExecution.bind(first);
                try {
                    ready.countDown(); start.await();
                    first.modelCallStarted(1, 1);
                    first.beginToolCall("call-A", "search_papers");
                    first.wrap("search_papers", delegate, null).call("{}");
                    first.endToolCall();
                    first.beforeVectorQuery(); first.vectorQuerySucceeded();
                } finally { ResearchExecution.unbind(); }
                return null;
            });
            var b = pool.submit(() -> {
                ResearchExecution.bind(second);
                try {
                    ready.countDown(); start.await();
                    second.beginToolCall("call-B", "arxiv_search_papers");
                    second.wrap("arxiv_search_papers", delegate, null).call("{}");
                    second.endToolCall();
                    second.beforeRerank();
                } finally { ResearchExecution.unbind(); }
                return null;
            });
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            start.countDown();
            a.get(2, TimeUnit.SECONDS); b.get(2, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        assertEquals(1, first.snapshot().tools().get("search_papers").succeeded());
        assertFalse(first.snapshot().tools().containsKey("arxiv_search_papers"));
        assertEquals(1, first.snapshot().diagnostics().vectorQueriesSucceeded());
        assertEquals("call-A", first.snapshot().diagnostics().toolCalls().get(0).callId());
        assertEquals(1, second.snapshot().tools().get("arxiv_search_papers").succeeded());
        assertFalse(second.snapshot().tools().containsKey("search_papers"));
        assertEquals(0, second.snapshot().diagnostics().vectorQueriesSucceeded());
        assertEquals(1, second.snapshot().rerankCalls());
        assertEquals("call-B", second.snapshot().diagnostics().toolCalls().get(0).callId());
    }
    @Test
    void concurrentCallbacksKeepRequestCountsAndBudgetsConsistent() throws Exception {
        ResearchExecution execution = new ResearchExecution("00000000-0000-4000-8000-000000000004");
        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.call(anyString())).thenReturn("ok");
        ToolCallback tool = execution.wrap("search_papers", delegate, null);
        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(8);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 8; i++) futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try { tool.call("{}"); } catch (ResearchExecution.BudgetExceeded ignored) {}
                return null;
            }));
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            start.countDown();
            for (var future : futures) future.get(2, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        assertEquals(8, execution.snapshot().tools().get("search_papers").requested());
        assertEquals(4, execution.snapshot().tools().get("search_papers").succeeded());
        assertEquals(4, execution.snapshot().tools().get("search_papers").failed());
    }

    @Test
    void diagnosticLogsDoNotContainQuestionOrToolOutput() {
        Logger logger = (Logger) LoggerFactory.getLogger(ResearchExecution.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ResearchExecution execution = new ResearchExecution("00000000-0000-4000-8000-000000000005");
            ToolCallback delegate = mock(ToolCallback.class);
            when(delegate.call(anyString())).thenReturn("private paper content");
            execution.wrap("search_papers", delegate, null).call("private user question");
            String logText = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .reduce("", String::concat);
            assertFalse(logText.contains("private user question"));
            assertFalse(logText.contains("private paper content"));
        } finally { logger.detachAppender(appender); appender.stop(); }
    }
    @Test
    void sharedBudgetRejectsExtraSearchWithoutExecutingIt() {
        ResearchExecution execution = new ResearchExecution();
        ToolCallback delegate = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn("search_papers");
        when(delegate.getToolDefinition()).thenReturn(definition);
        when(delegate.call(anyString())).thenReturn("{\"papers\":[]}");
        ToolCallback tool = execution.wrap("search_papers", delegate, null);
        for (int i = 0; i < ResearchExecution.MAX_LOCAL_CALLS; i++) tool.call("{}");
        assertThrows(ResearchExecution.BudgetExceeded.class, () -> tool.call("{}"));
        verify(delegate, times(ResearchExecution.MAX_LOCAL_CALLS)).call(anyString());
        assertEquals(ResearchExecution.MAX_LOCAL_CALLS + 1,
                execution.snapshot().tools().get("search_papers").requested());
        assertEquals(1, execution.snapshot().tools().get("search_papers").failed());
    }

    @Test
    void explicitToolFailureAndUnknownToolCannotCountAsSuccess() {
        ResearchExecution execution = new ResearchExecution();
        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.call(anyString())).thenReturn("{\"isError\":true}");
        assertThrows(IllegalStateException.class, () -> execution.wrap("arxiv_search_papers", delegate, null).call("{}"));
        execution.unregisteredTool("filesystem_read_file");
        assertEquals(1, execution.snapshot().tools().get("arxiv_search_papers").failed());
        assertEquals(0, execution.snapshot().count("arxiv_search_papers"));
        assertEquals(1, execution.snapshot().tools().get("filesystem_read_file").failed());
    }

    @Test
    void rerankAndOutputBudgetAreSharedAcrossTools() {
        ResearchExecution execution = new ResearchExecution();
        for (int i = 0; i < ResearchExecution.MAX_VECTOR_QUERIES; i++) execution.beforeVectorQuery();
        assertThrows(ResearchExecution.BudgetExceeded.class, execution::beforeVectorQuery);
        for (int i = 0; i < ResearchExecution.MAX_RERANK_CALLS; i++) execution.beforeRerank();
        assertThrows(ResearchExecution.BudgetExceeded.class, execution::beforeRerank);
        assertEquals(ResearchExecution.MAX_VECTOR_QUERIES, execution.snapshot().vectorQueries());
        assertEquals(ResearchExecution.MAX_RERANK_CALLS, execution.snapshot().rerankCalls());
        String output = execution.boundOutput("x".repeat(ResearchExecution.MAX_TOOL_OUTPUT_CHARS + 20));
        assertTrue(output.contains("工具输出已截断"));
        assertEquals(ResearchExecution.MAX_TOOL_OUTPUT_CHARS, execution.snapshot().toolOutputChars());
    }
}
