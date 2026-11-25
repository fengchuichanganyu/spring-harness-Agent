package com.example.springharness.rag;

import com.example.springharness.agent.ReActAgentService;
import com.example.springharness.agent.UnifiedResearchAgentService;
import com.example.springharness.pse.McpToolProvider;
import com.example.springharness.service.MultiModelService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QueryRewriterTest {

    @Test
    void normalizesConversationalFillersWhileKeepingCleanQueriesIntact() {
        assertThat(QueryRewriter.normalizeForSearch("请问一下，帮我查一下 OSTrack 的实验结果，谢谢！"))
                .isEqualTo("OSTrack 的实验结果");
        assertThat(QueryRewriter.normalizeForSearch("methods")).isEqualTo("methods");
        assertThat(QueryRewriter.normalizeForSearch("question")).isEqualTo("question");
        assertThat(QueryRewriter.normalizeForSearch("方法")).isEqualTo("方法");
        // Guardrail: pure filler must never collapse to empty string
        assertThat(QueryRewriter.normalizeForSearch("请问一下")).isEqualTo("请问一下");
    }

    @Test
    void ruleModeEnrichesMultiTurnCoreferenceUsingHistoryEntities() {
        QueryRewriter rewriter = new QueryRewriter((MultiModelService) null, true, false, "");
        List<Message> history = List.of(
                new UserMessage("帮我介绍 OSTrack 在 LaSOT 上的跟踪架构"),
                new AssistantMessage("OSTrack 通过单流 Transformer 融合模板与搜索区域特征。")
        );

        QueryRewriter.RewriteResult result = rewriter.rewriteWithHistory("它的实验结果和局限性是什么？", history, "qwen-plus");

        assertThat(result.changed()).isTrue();
        assertThat(result.mode()).isEqualTo("rule-coref");
        assertThat(result.rewrittenQuery()).contains("OSTrack").contains("它的实验结果和局限性是什么？");
    }

    @Test
    void ruleModeFallsBackToPriorChineseUserTopicWhenNoAsciiEntitiesExist() {
        QueryRewriter rewriter = new QueryRewriter((MultiModelService) null, true, false, "");
        List<Message> history = List.of(
                new UserMessage("请帮我分析一下这篇视觉目标跟踪论文的核心思想"),
                new AssistantMessage("论文核心思想是联合特征提取与关系建模。")
        );

        QueryRewriter.RewriteResult result = rewriter.rewriteWithHistory("它的实验结果怎么样？", history, "qwen-plus");

        assertThat(result.changed()).isTrue();
        assertThat(result.mode()).isEqualTo("rule-coref");
        assertThat(result.rewrittenQuery()).contains("视觉目标跟踪论文").contains("它的实验结果怎么样？");
    }

    @Test
    void llmModeRewritesCoreferenceAndFallsBackSafelyOnError() {
        MultiModelService multiModel = mock(MultiModelService.class);
        ChatModel chatModel = mock(ChatModel.class);
        when(multiModel.getChatModel("qwen-turbo")).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("OSTrack 视觉目标跟踪模型的消融实验结果与局限性")))));

        QueryRewriter rewriter = new QueryRewriter(multiModel, true, true, "qwen-turbo");
        List<Message> history = List.of(new UserMessage("介绍一下 OSTrack 论文"));

        QueryRewriter.RewriteResult ok = rewriter.rewriteWithHistory("它的消融实验和局限性是什么？", history, "qwen-plus");
        assertThat(ok.mode()).isEqualTo("llm-rewrite");
        assertThat(ok.rewrittenQuery()).isEqualTo("OSTrack 视觉目标跟踪模型的消融实验结果与局限性");

        // Failure fallback must remain available via rule-based enrichment
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("rate limited"));
        QueryRewriter.RewriteResult fallback = rewriter.rewriteWithHistory("它的消融实验和局限性是什么？", history, "qwen-plus");
        assertThat(fallback.mode()).isEqualTo("fallback");
        assertThat(fallback.rewrittenQuery()).contains("OSTrack");
    }

    @Test
    void disabledRewriterPassesQueryThroughUnchanged() {
        QueryRewriter rewriter = new QueryRewriter((MultiModelService) null, false, false, "");
        List<Message> history = List.of(new UserMessage("OSTrack 论文"));
        QueryRewriter.RewriteResult result = rewriter.rewriteWithHistory("请问它的实验是什么？", history, "qwen-plus");
        assertThat(result.changed()).isFalse();
        assertThat(result.mode()).isEqualTo("disabled");
        assertThat(result.rewrittenQuery()).isEqualTo("请问它的实验是什么？");
    }

    @Test
    void unifiedResearchAgentInjectsRewriteHintOnMultiTurnCoreference() {
        ReActAgentService react = mock(ReActAgentService.class);
        PaperSearchService paperSearch = mock(PaperSearchService.class);
        RagService rag = mock(RagService.class);
        McpToolProvider mcp = mock(McpToolProvider.class);
        QueryRewriter rewriter = new QueryRewriter((MultiModelService) null, true, false, "");
        when(mcp.isEnabled()).thenReturn(false);
        when(rag.listPaperResources()).thenReturn(List.of());
        when(react.runWithToolsStreaming(anyString(), anyString(), anyList(), anyString(), eq(5),
                anyList(), anyString(), any(), any())).thenAnswer(invocation -> {
            String systemPrompt = invocation.getArgument(3);
            assertThat(systemPrompt).contains("多轮指代改写参考").contains("OSTrack");
            return new ReActAgentService.ReActResult("总结完成", List.of(), null, 1);
        });

        UnifiedResearchAgentService agent = new UnifiedResearchAgentService(react, paperSearch, rag, mcp, null, rewriter);
        agent.run(new UnifiedResearchAgentService.Request(
                "它的实验结果怎么样？",
                List.of(),
                "qwen-plus",
                List.of(new UnifiedResearchAgentService.Turn("user", "分析 OSTrack 论文的方法")),
                "NONE"), event -> {});
    }
}
