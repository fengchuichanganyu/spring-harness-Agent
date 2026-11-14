package com.example.springharness.rag;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ResearchReportValidatorMultiTest {
    @Test
    void sourceIdentityPassesEvenWhenExperimentalNumberIsWrong() {
        RagService rag = mock(RagService.class);
        var evidence = new EvidenceChunk("chunk-a", "a1b2c3d4", "trial.pdf", 1, 1,
                "原文实验准确率为 91%。");
        when(rag.getEvidence(evidence.docId(), evidence.chunkId())).thenReturn(evidence);
        String wrongClaim = "实验准确率为 99% [docId=a1b2c3d4;pageNumber=1;chunkId=chunk-a]";

        var checked = new ResearchReportValidator(rag).validateAnswer(wrongClaim,
                List.of(evidence.docId()), List.of(evidence));

        // verified() means citation source identity only; this test prevents claiming semantic verification.
        assertThat(checked.verified()).isTrue();
        assertThat(checked.markdown()).contains("99%");
        assertThat(evidence.content()).contains("91%");
    }

    @Test
    void acceptsThreeRealCitationsAndRejectsWrongPageOrOutsideScope() {
        RagService rag = mock(RagService.class);
        var ids = List.of("a1b2c3d4", "b1c2d3e4", "c1d2e3f4");
        var evidence = List.of(
                new EvidenceChunk("chunk-a", ids.get(0), "a.pdf", 1, 1, "A"),
                new EvidenceChunk("chunk-b", ids.get(1), "b.pdf", 2, 2, "B"),
                new EvidenceChunk("chunk-c", ids.get(2), "c.pdf", 3, 3, "C"));
        for (var chunk : evidence) when(rag.getEvidence(chunk.docId(), chunk.chunkId())).thenReturn(chunk);
        var validator = new ResearchReportValidator(rag);
        String good = "";
        for (var chunk : evidence) good += " [docId=" + chunk.docId() + ";pageNumber="
                + chunk.pageNumber() + ";chunkId=" + chunk.chunkId() + "]";
        var checked = validator.validateAnswer(good, ids, evidence);
        assertThat(checked.verified()).isTrue();
        assertThat(checked.evidence()).hasSize(3);
        var invalid = validator.validateAnswer("[docId=c1d2e3f4;pageNumber=4;chunkId=chunk-c]", ids, evidence);
        assertThat(invalid.verified()).isFalse();
        assertThat(invalid.markdown()).contains("未找到充分证据");
        assertThat(validator.validateAnswer(good, ids.subList(0, 2), evidence).evidence()).hasSize(2);
    }
}
