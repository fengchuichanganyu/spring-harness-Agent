package com.example.springharness.rag;

import com.example.springharness.service.MultiModelService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PaperQuestionServiceTest {
    private static final String ID = "a1b2c3d4";
    private static final EvidenceChunk EVIDENCE = new EvidenceChunk("chunk-1", ID, "paper.pdf", 2, 2, "Method uses attention");

    @Test
    void searchesOnlySelectedPaperAndAttachesStoredEvidence() {
        RagService rag = mock(RagService.class);
        when(rag.hasPaper(ID)).thenReturn(true);
        when(rag.getEvidence(ID, "chunk-1")).thenReturn(EVIDENCE);
        PaperSearchService search = mock(PaperSearchService.class);
        when(search.search("方法是什么", List.of(ID), 3)).thenReturn(List.of(
                new PaperSearchService.PaperResults(ID, "rerank", List.of(new PaperSearchService.Hit(EVIDENCE, 0.9)))));
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(
                List.of(new Generation(new AssistantMessage("使用注意力方法 [docId=ffffffff;pageNumber=9;chunkId=made-up]")))));
        MultiModelService models = mock(MultiModelService.class);
        when(models.getChatModel("qwen-plus")).thenReturn(model);

        var answer = new PaperQuestionService(rag, search, models).ask(
                new PaperQuestionService.Request("方法是什么", ID, "qwen-plus"));

        assertThat(answer.answer()).contains("注意力");
        assertThat(answer.answer()).doesNotContain("ffffffff", "made-up");
        assertThat(answer.evidence()).containsExactly(EVIDENCE);
        assertThat(answer.rankMethod()).isEqualTo("rerank");
        verify(search).search("方法是什么", List.of(ID), 3);
        verify(rag).getEvidence(ID, "chunk-1");
    }

    @Test
    void missingPaperOrMissingEvidenceDoesNotCallModel() {
        RagService rag = mock(RagService.class);
        PaperSearchService search = mock(PaperSearchService.class);
        MultiModelService models = mock(MultiModelService.class);
        var service = new PaperQuestionService(rag, search, models);
        assertThatThrownBy(() -> service.ask(new PaperQuestionService.Request("question", ID, null)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(search, models);

        when(rag.hasPaper(ID)).thenReturn(true);
        when(search.search("question", List.of(ID), 3)).thenReturn(List.of(
                new PaperSearchService.PaperResults(ID, "rerank", List.of(new PaperSearchService.Hit(EVIDENCE, 0.9)))));
        assertThat(service.ask(new PaperQuestionService.Request("question", ID, null)).evidence()).isEmpty();
        verifyNoInteractions(models);
    }
}
