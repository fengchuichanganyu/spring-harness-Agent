package com.example.springharness.agent;

import com.example.springharness.rag.EvidenceChunk;
import com.example.springharness.rag.PaperSearchService;
import com.example.springharness.rag.RagService;
import com.example.springharness.rag.ResearchReportValidator;
import com.example.springharness.tool.SearchPapersTool;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ResearchTaskStatusTest {
    private static final String A = "a1b2c3d4";
    private static final String B = "b1c2d3e4";
    private final RagService rag = mock(RagService.class);
    private final PaperSearchService search = mock(PaperSearchService.class);
    private final ResearchReportValidator validator = new ResearchReportValidator(rag);

    @Test void twoPapersCompleteOnlyWithFourStructuredCitedSectionsEach() {
        SearchPapersTool tool = toolWithHits(true, true);
        var result = ResearchTaskStatus.calculate(report(A) + report(B), List.of(A, B), tool, validator);
        assertThat(result.status()).isEqualTo("complete");
        assertThat(result.completedDocIds()).containsExactly(A, B);
        assertThat(result.summaryMarkdown()).contains("目标 2 篇", "已完成 2 篇", "未覆盖 0 篇");
    }

    @Test void oneCompleteAndOneWithoutEvidenceIsPartial() {
        SearchPapersTool tool = toolWithHits(true, false);
        var result = ResearchTaskStatus.calculate(report(A), List.of(A, B), tool, validator);
        assertThat(result.status()).isEqualTo("partial");
        assertThat(result.insufficientEvidenceDocIds()).containsExactly(B);
    }

    @Test void oneCompleteAndOneMalformedAnalysisIsPartialWithFailure() {
        SearchPapersTool tool = toolWithHits(true, true);
        var result = ResearchTaskStatus.calculate(report(A) + "## 论文 docId=" + B + "\n只有证据。",
                List.of(A, B), tool, validator);
        assertThat(result.status()).isEqualTo("partial");
        assertThat(result.failedDocIds()).containsExactly(B);
    }

    @Test void earlyEndLeavesBothPapersUncoveredAndFails() {
        SearchPapersTool tool = new SearchPapersTool(search, List.of(A, B));
        var result = ResearchTaskStatus.calculate("模型声称全部完成", List.of(A, B), tool, validator);
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.uncoveredDocIds()).containsExactly(A, B);
        assertThat(result.completedDocIds()).isEmpty();
    }

    @Test void duplicateRetrievalDoesNotBecomeAdditionalCompletion() {
        SearchPapersTool tool = toolWithHits(true, true);
        tool.apply(new SearchPapersTool.Request("methods", 1, true, 0));
        var result = ResearchTaskStatus.calculate(report(A), List.of(A, B), tool, validator);
        assertThat(tool.callCount()).isEqualTo(1);
        assertThat(result.completedDocIds()).containsExactly(A);
        assertThat(result.failedDocIds()).containsExactly(B);
    }

    @Test void retrievalWithoutStructuredAnalysisIsNotCompletion() {
        SearchPapersTool tool = toolWithHits(true, true);
        var result = ResearchTaskStatus.calculate("有两份论文证据，但没有分析段落。", List.of(A, B), tool, validator);
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.retrievedDocIds()).containsExactly(A, B);
        assertThat(result.failedDocIds()).containsExactly(A, B);
    }

    @Test void unvisitedBatchRemainsUncovered() {
        List<String> ids = List.of(A, B, "00000003", "00000004", "00000005", "00000006");
        for (String id : ids.subList(0, 5)) when(rag.getEvidence(id, "chunk-" + id)).thenReturn(evidence(id));
        when(search.searchCoverage(eq("methods"), anyList(), eq(1))).thenAnswer(call ->
                ((List<String>) call.getArgument(1)).stream().map(id -> paper(id, true)).toList());
        SearchPapersTool tool = new SearchPapersTool(search, ids);
        tool.apply(new SearchPapersTool.Request("methods", 1, true, 0));
        var result = ResearchTaskStatus.calculate(report(A), ids, tool, validator);
        assertThat(result.status()).isEqualTo("partial");
        assertThat(result.uncoveredDocIds()).containsExactly("00000006");
    }

    @Test void invalidPageAndInvalidChunkCannotCompleteAnalysis() {
        SearchPapersTool tool = toolWithHits(true, true);
        String badPage = report(A).replace("pageNumber=1", "pageNumber=9");
        String badChunk = report(B).replace("chunk-" + B, "invented");
        var result = ResearchTaskStatus.calculate(badPage + badChunk, List.of(A, B), tool, validator);
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.failedDocIds()).containsExactly(A, B);
    }

    @Test void coverageServiceFailureIsReportedForItsBatch() {
        when(search.searchCoverage(eq("methods"), eq(List.of(A, B)), eq(1)))
                .thenThrow(new IllegalStateException("qdrant unavailable"));
        SearchPapersTool tool = new SearchPapersTool(search, List.of(A, B));
        var response = tool.apply(new SearchPapersTool.Request("methods", 1, true, 0));
        assertThat(response.failedDocIds()).containsExactly(A, B);
        var result = ResearchTaskStatus.calculate("", List.of(A, B), tool, validator);
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.failedDocIds()).containsExactly(A, B);
    }

    @Test void ordinaryScopedSearchRecordsAttemptedPapersWithoutPretendingCompletion() {
        when(search.search("methods", List.of(A, B), 2)).thenReturn(List.of(
                paper(A, false), paper(B, false)));
        SearchPapersTool tool = new SearchPapersTool(search, List.of(A, B));
        tool.apply(new SearchPapersTool.Request("methods", 2));
        var result = ResearchTaskStatus.calculate("", List.of(A, B), tool, validator);
        assertThat(tool.attemptedDocIds()).containsExactly(A, B);
        assertThat(result.insufficientEvidenceDocIds()).containsExactly(A, B);
        assertThat(result.uncoveredDocIds()).isEmpty();
        assertThat(result.completedDocIds()).isEmpty();
    }

    private SearchPapersTool toolWithHits(boolean first, boolean second) {
        if (first) when(rag.getEvidence(A, "chunk-" + A)).thenReturn(evidence(A));
        if (second) when(rag.getEvidence(B, "chunk-" + B)).thenReturn(evidence(B));
        when(search.searchCoverage("methods", List.of(A, B), 1))
                .thenReturn(List.of(paper(A, first), paper(B, second)));
        SearchPapersTool tool = new SearchPapersTool(search, List.of(A, B));
        tool.apply(new SearchPapersTool.Request("methods", 1, true, 0));
        return tool;
    }

    private static PaperSearchService.PaperResults paper(String id, boolean hasEvidence) {
        return new PaperSearchService.PaperResults(id, "rerank", hasEvidence
                ? List.of(new PaperSearchService.Hit(evidence(id), 0.9)) : List.of());
    }

    private static EvidenceChunk evidence(String id) {
        return new EvidenceChunk("chunk-" + id, id, id + ".pdf", 1, 1, "source text");
    }

    private static String report(String id) {
        String cite = "[docId=" + id + ";pageNumber=1;chunkId=chunk-" + id + "]";
        return "## 论文 docId=" + id + "\n"
                + "### 研究方法\n方法 " + cite + "\n"
                + "### 主要贡献\n贡献 " + cite + "\n"
                + "### 实验结果\n结果 " + cite + "\n"
                + "### 局限性\n局限 " + cite + "\n";
    }
}
