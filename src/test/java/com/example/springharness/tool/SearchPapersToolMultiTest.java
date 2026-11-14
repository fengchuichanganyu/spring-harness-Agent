package com.example.springharness.tool;

import com.example.springharness.agent.ResearchExecution;
import com.example.springharness.rag.EvidenceChunk;
import com.example.springharness.rag.PaperSearchService;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SearchPapersToolMultiTest {
    @Test
    void repeatedSearchCountsCacheHitWithoutAnotherVectorSearch() {
        var search = mock(PaperSearchService.class);
        var ids = List.of("a1b2c3d4");
        when(search.search("question", ids, 2)).thenReturn(List.of());
        var execution = new ResearchExecution("00000000-0000-4000-8000-000000000015");
        ResearchExecution.bind(execution);
        try {
            var tool = new SearchPapersTool(search, ids);
            tool.apply(new SearchPapersTool.Request("question", 2));
            tool.apply(new SearchPapersTool.Request("question", 2));
        } finally {
            ResearchExecution.unbind();
        }
        verify(search, times(1)).search("question", ids, 2);
        assertThat(execution.snapshot().diagnostics().toolCacheHits()).isEqualTo(1);
        assertThat(execution.snapshot().vectorQueries()).isZero();
    }

    @Test
    void emptyLibraryReturnsStructuredResultWithoutSearching() {
        var search = mock(PaperSearchService.class);
        var result = new SearchPapersTool(search, List.of()).apply(new SearchPapersTool.Request("question", 2));
        assertThat(result.totalPapers()).isZero();
        assertThat(result.papers()).isEmpty();
        verifyNoInteractions(search);
    }

    @Test
    void twentyPapersAreCoveredInFourBoundedCallsWithMissingIdsVisible() {
        var search = mock(PaperSearchService.class);
        var ids = java.util.stream.IntStream.range(0, 20).mapToObj(i -> String.format("%08x", i)).toList();
        when(search.searchCoverage(eq("method"), anyList(), eq(1))).thenAnswer(invocation -> {
            List<String> batch = invocation.getArgument(1);
            return batch.stream().map(id -> {
                var evidence = new EvidenceChunk("chunk-" + id, id, id + ".pdf", 1, 1, "method");
                return new PaperSearchService.PaperResults(id, "rerank",
                        id.equals(batch.get(0)) ? List.of() : List.of(new PaperSearchService.Hit(evidence, 0.8)));
            }).toList();
        });
        var tool = new SearchPapersTool(search, ids);
        for (int offset = 0; offset < 20; offset += 5) {
            var result = tool.apply(new SearchPapersTool.Request("method", 1, true, offset));
            assertThat(result.papers()).hasSize(5);
            assertThat(result.insufficientEvidenceDocIds()).hasSize(1);
            assertThat(result.nextOffset()).isEqualTo(offset + 5);
        }
        assertThat(tool.uncoveredDocIds()).isEmpty();
        assertThat(tool.retrievedDocIds()).hasSize(16);
        assertThatThrownBy(() -> tool.apply(new SearchPapersTool.Request("new query", 1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("limit");
        verify(search, times(4)).searchCoverage(eq("method"), anyList(), eq(1));
    }

    @Test
    void toolInstanceCannotSearchOutsideItsOwnRequestScope() {
        var search = mock(PaperSearchService.class);
        var first = new SearchPapersTool(search, List.of("a1b2c3d4"));
        var second = new SearchPapersTool(search, List.of("b1c2d3e4"));
        first.apply(new SearchPapersTool.Request("q", 1));
        second.apply(new SearchPapersTool.Request("q", 1));
        verify(search).search("q", List.of("a1b2c3d4"), 1);
        verify(search).search("q", List.of("b1c2d3e4"), 1);
    }
}
