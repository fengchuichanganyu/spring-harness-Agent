package com.example.springharness.rag;

import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankRequest;
import com.alibaba.cloud.ai.model.RerankResponse;
import com.alibaba.cloud.ai.document.DocumentWithScore;
import com.example.springharness.agent.ResearchExecution;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PaperSearchServiceTest {
    private static final String ALPHA = "a1b2c3d4";
    private static final String BETA = "b1c2d3e4";
    private static final String GAMMA = "c1d2e3f4";

    @Test
    void emptyScopeResolvesToAllUploadedPdfs() {
        RagService rag = mock(RagService.class);
        RerankModel rerank = mock(RerankModel.class);
        when(rag.listPaperIds()).thenReturn(List.of(ALPHA, BETA, GAMMA));

        PaperSearchService service = new PaperSearchService(rag, rerank);

        assertThat(service.resolveScope(List.of())).containsExactly(ALPHA, BETA, GAMMA);
    }

    @Test
    void threePaperSearchUsesOneGlobalRecallAndOneGlobalRerankFallback() {
        RagService rag = mock(RagService.class);
        RerankModel rerank = mock(RerankModel.class);
        List<String> scope = List.of(ALPHA, BETA, GAMMA);
        when(rag.listPaperIds()).thenReturn(scope);

        Document alpha = doc("chunk-alpha", ALPHA, "alpha method");
        Document beta = doc("chunk-beta", BETA, "beta method");
        Document gamma = doc("chunk-gamma", GAMMA, "gamma method");
        when(rag.searchPapers("methods", scope, 32)).thenReturn(List.of(alpha, beta, gamma));

        EvidenceChunk alphaEvidence = evidence("chunk-alpha", ALPHA, "alpha.pdf");
        EvidenceChunk betaEvidence = evidence("chunk-beta", BETA, "beta.pdf");
        EvidenceChunk gammaEvidence = evidence("chunk-gamma", GAMMA, "gamma.pdf");
        when(rag.getEvidence(ALPHA, "chunk-alpha")).thenReturn(alphaEvidence);
        when(rag.getEvidence(BETA, "chunk-beta")).thenReturn(betaEvidence);
        when(rag.getEvidence(GAMMA, "chunk-gamma")).thenReturn(gammaEvidence);
        doThrow(new IllegalStateException("rerank unavailable")).when(rerank).call(any(RerankRequest.class));

        PaperSearchService service = new PaperSearchService(rag, rerank);
        List<PaperSearchService.PaperResults> results = service.search("methods", List.of(), 8);

        assertThat(results).hasSize(3);
        assertThat(results).extracting(PaperSearchService.PaperResults::docId)
                .containsExactly(ALPHA, BETA, GAMMA);
        assertThat(results).allSatisfy(paper -> {
            assertThat(paper.rankMethod()).isEqualTo("vector-fallback");
            assertThat(paper.hits()).hasSize(1);
        });
        verify(rag).searchPapers("methods", scope, 32);
        verify(rerank).call(any(RerankRequest.class));
    }

    @Test
    void rejectsDuplicateOrUnavailableExplicitScope() {
        RagService rag = mock(RagService.class);
        PaperSearchService service = new PaperSearchService(rag, mock(RerankModel.class));

        assertThatThrownBy(() -> service.resolveScope(List.of(ALPHA, ALPHA)))
                .isInstanceOf(IllegalArgumentException.class);
        when(rag.hasPaper(ALPHA)).thenReturn(false);
        assertThatThrownBy(() -> service.resolveScope(List.of(ALPHA)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void twentyPaperScopeUsesOneFilteredRecallForOrdinaryQuestion() {
        RagService rag = mock(RagService.class);
        RerankModel rerank = mock(RerankModel.class);
        List<String> ids = java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> String.format("%08x", i)).toList();
        when(rag.listPaperIds()).thenReturn(ids);
        when(rag.searchPapers("question", ids, 12)).thenReturn(List.of());
        new PaperSearchService(rag, rerank).search("question", List.of(), 2);
        verify(rag).searchPapers("question", ids, 12);
        verifyNoInteractions(rerank);
    }

    @Test
    void coverageSearchFetchesOnlyItsFivePaperBatchAndReranksOnce() {
        RagService rag = mock(RagService.class);
        RerankModel rerank = mock(RerankModel.class);
        List<String> ids = java.util.stream.IntStream.range(0, 5)
                .mapToObj(i -> String.format("%08x", i)).toList();
        for (String id : ids) when(rag.searchPaper(startsWith("methods "), eq(id), eq(2)))
                .thenReturn(List.of(doc("chunk-" + id, id, "method")));
        for (String id : ids) when(rag.getEvidence(id, "chunk-" + id)).thenReturn(evidence("chunk-" + id, id, id + ".pdf"));
        doThrow(new IllegalStateException("rerank down")).when(rerank).call(any(RerankRequest.class));
        var results = new PaperSearchService(rag, rerank).searchCoverage("methods", ids, 1);
        assertThat(results).hasSize(5).allSatisfy(p -> assertThat(p.hits()).hasSize(1));
        verify(rerank).call(any(RerankRequest.class));
        for (String id : ids) verify(rag, times(2)).searchPaper(startsWith("methods "), eq(id), eq(2));
    }

    @Test
    void emptyRerankResponseKeepsVectorEvidence() {
        RagService rag = mock(RagService.class);
        RerankModel rerank = mock(RerankModel.class);
        Document candidate = doc("chunk-alpha", ALPHA, "method");
        when(rag.hasPaper(ALPHA)).thenReturn(true);
        when(rag.searchPapers("method", List.of(ALPHA), 12)).thenReturn(List.of(candidate));
        when(rag.getEvidence(ALPHA, candidate.getId())).thenReturn(evidence(candidate.getId(), ALPHA, "alpha.pdf"));
        when(rerank.call(any(RerankRequest.class))).thenReturn(new RerankResponse(List.of()));

        ResearchExecution execution = new ResearchExecution("00000000-0000-4000-8000-000000000010");
        ResearchExecution.bind(execution);
        List<PaperSearchService.PaperResults> result;
        try { result = new PaperSearchService(rag, rerank).search("method", List.of(ALPHA), 2); }
        finally { ResearchExecution.unbind(); }

        assertThat(result.get(0).rankMethod()).isEqualTo("vector-fallback");
        assertThat(result.get(0).hits()).hasSize(1);
        assertThat(execution.snapshot().diagnostics().rerankReturned()).isZero();
        assertThat(execution.snapshot().diagnostics().rerankFallbackReasons())
                .containsEntry("empty_or_unusable_results", 1);
    }

    @Test
    void coverageRetainsPaperOmittedByReranker() {
        RagService rag = mock(RagService.class);
        RerankModel rerank = mock(RerankModel.class);
        Document alpha = doc("chunk-alpha", ALPHA, "alpha method");
        Document beta = doc("chunk-beta", BETA, "beta method");
        when(rag.searchPaper(startsWith("methods "), eq(ALPHA), eq(2))).thenReturn(List.of(alpha));
        when(rag.searchPaper(startsWith("methods "), eq(BETA), eq(2))).thenReturn(List.of(beta));
        when(rag.getEvidence(ALPHA, alpha.getId())).thenReturn(evidence(alpha.getId(), ALPHA, "alpha.pdf"));
        when(rag.getEvidence(BETA, beta.getId())).thenReturn(evidence(beta.getId(), BETA, "beta.pdf"));
        DocumentWithScore scored = new DocumentWithScore();
        scored.setDocument(alpha);
        scored.setScore(0.9);
        when(rerank.call(any(RerankRequest.class))).thenReturn(new RerankResponse(List.of(scored)));

        ResearchExecution execution = new ResearchExecution("00000000-0000-4000-8000-000000000011");
        ResearchExecution.bind(execution);
        List<PaperSearchService.PaperResults> result;
        try { result = new PaperSearchService(rag, rerank).searchCoverage("methods", List.of(ALPHA, BETA), 1); }
        finally { ResearchExecution.unbind(); }

        assertThat(result).hasSize(2).allSatisfy(paper -> {
            assertThat(paper.rankMethod()).isEqualTo("rerank+vector-coverage");
            assertThat(paper.hits()).hasSize(1);
        });
        assertThat(result.get(1).hits().get(0).score()).isNull();
        assertThat(execution.snapshot().diagnostics().rerankReturned()).isEqualTo(1);
        assertThat(execution.snapshot().diagnostics().rerankUsable()).isEqualTo(1);
    }

    private static Document doc(String id, String docId, String text) {
        return Document.builder().id(id).text(text).metadata(Map.of("docId", docId)).build();
    }

    private static EvidenceChunk evidence(String chunkId, String docId, String name) {
        return new EvidenceChunk(chunkId, docId, name, 1, 1, "evidence for " + name);
    }
}
