package com.example.springharness.controller;

import com.example.springharness.agent.UnifiedResearchAgentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UnifiedResearchCancellationTest {
    @Test
    void cancelInterruptsTheActualAgentWorker() throws Exception {
        var agent = mock(UnifiedResearchAgentService.class);
        var entered = new CountDownLatch(1);
        var interrupted = new AtomicBoolean(false);
        when(agent.run(any(), anyString(), any(), any(), any())).thenAnswer(invocation -> {
            entered.countDown();
            try { Thread.sleep(30000); }
            catch (InterruptedException e) { interrupted.set(true); Thread.currentThread().interrupt(); }
            return new UnifiedResearchAgentService.Result("", false, List.of(), null, 0, null);
        });
        var controller = new UnifiedResearchAgentController(agent, new ObjectMapper());
        String requestId = "00000000-0000-4000-8000-000000000002";
        controller.stream(new UnifiedResearchAgentService.Request("hello", List.of(), null, List.of()), requestId);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        assertEquals(200, controller.cancel(requestId).getStatusCode().value());
        for (int i = 0; i < 20 && !interrupted.get(); i++) Thread.sleep(10);
        assertTrue(interrupted.get(), "Agent worker should be interrupted");
    }
}
