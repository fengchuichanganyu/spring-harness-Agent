package com.example.springharness.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

class RagBatchingTest {
    @TempDir Path temp;

    @Test
    void largePdfIsIndexedInBoundedBatches() throws Exception {
        VectorStore vectors = mock(VectorStore.class);
        ParagraphTextSplitter splitter = mock(ParagraphTextSplitter.class);
        when(splitter.apply(anyList())).thenReturn(chunks(30));
        RagService rag = service(vectors, splitter);

        DocumentInfo info = rag.addDocument(testPdf());
        assertThat(info.chunkCount()).isEqualTo(30);
        ArgumentCaptor<List<Document>> batches = documents();
        verify(vectors, times(2)).add(batches.capture());
        assertThat(batches.getAllValues()).extracting(List::size).containsExactly(20, 10);
        assertThat(info.chunkIds()).hasSize(30);
    }

    @Test
    void secondBatchFailureRollsBackAllAttemptedIds() throws Exception {
        VectorStore vectors = mock(VectorStore.class);
        ParagraphTextSplitter splitter = mock(ParagraphTextSplitter.class);
        when(splitter.apply(anyList())).thenReturn(chunks(30));
        doThrow(new IllegalStateException("embedding unavailable"))
                .when(vectors).add(org.mockito.ArgumentMatchers.argThat(batch -> batch.size() == 10));
        RagService rag = service(vectors, splitter);

        assertThatThrownBy(() -> rag.addDocument(testPdf()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("embedding unavailable");
        ArgumentCaptor<List<String>> deleted = ids();
        verify(vectors).delete(deleted.capture());
        assertThat(deleted.getValue()).hasSize(30);
        assertThat(rag.listDocuments()).isEmpty();
        try (var files = Files.list(temp.resolve("papers"))) {
            assertThat(files.count()).isZero();
        }
    }

    private RagService service(VectorStore vectors, ParagraphTextSplitter splitter) {
        RagService rag = new RagService(vectors, new TokenTextSplitter(),
                new MarkdownTextSplitter(), splitter, new PaperFileStore(temp.resolve("papers").toString()));
        ReflectionTestUtils.setField(rag, "vectorStoreFile", temp.resolve("vectors.json").toString());
        ReflectionTestUtils.setField(rag, "documentRegistryFile", temp.resolve("registry.json").toString());
        ReflectionTestUtils.setField(rag, "documentContentFile", temp.resolve("contents.json").toString());
        ReflectionTestUtils.setField(rag, "chunkEvidenceFile", temp.resolve("evidence.json").toString());
        return rag;
    }

    private static List<Document> chunks(int count) {
        List<Document> result = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            result.add(Document.builder().id(UUID.randomUUID().toString())
                    .text("Page 1 synthetic chunk " + i)
                    .metadata(Map.of("page_number", 1, "end_page_number", 1)).build());
        }
        return result;
    }

    private MockMultipartFile testPdf() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("src/test/resources/rag-eval/synthetic-trial.pdf"));
        return new MockMultipartFile("file", "sample.pdf", "application/pdf", bytes);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<List<Document>> documents() { return (ArgumentCaptor) ArgumentCaptor.forClass(List.class); }
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<List<String>> ids() { return (ArgumentCaptor) ArgumentCaptor.forClass(List.class); }
}
