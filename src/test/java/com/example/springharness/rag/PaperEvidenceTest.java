package com.example.springharness.rag;

import com.alibaba.cloud.ai.document.DocumentWithScore;
import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankResponse;
import com.example.springharness.agent.ResearchExecution;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PaperEvidenceTest {
    @TempDir Path temp;

    @Test
    void vectorFailureIsVisibleAndDoesNotForgetDocumentOnFailedDelete() throws Exception {
        VectorStore unavailable = mock(VectorStore.class);
        RagService rag = service(unavailable);
        DocumentInfo paper = rag.addDocument(pdf("failure.pdf", "METHOD trial", "RESULT 91 percent"));
        when(unavailable.similaritySearch(any(org.springframework.ai.vectorstore.SearchRequest.class)))
                .thenThrow(new IllegalStateException("Qdrant unavailable"));
        ResearchExecution failedQuery = new ResearchExecution("00000000-0000-4000-8000-000000000008");
        ResearchExecution.bind(failedQuery);
        try {
            assertThatThrownBy(() -> rag.searchPaper("trial", paper.docId(), 1))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Qdrant unavailable");
        } finally { ResearchExecution.unbind(); }
        assertThat(failedQuery.snapshot().diagnostics().vectorQueriesFailed()).isEqualTo(1);
        assertThat(failedQuery.snapshot().diagnostics().vectorQueriesSucceeded()).isZero();
        doThrow(new IllegalStateException("Qdrant unavailable")).when(unavailable).delete(anyList());
        assertThatThrownBy(() -> rag.deleteDocument(paper.docId()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Qdrant unavailable");
        assertThat(rag.listDocuments()).extracting(DocumentInfo::docId).contains(paper.docId());
        assertThat(rag.getEvidence(paper.docId(), paper.chunkIds().get(0))).isNotNull();
        assertThatThrownBy(rag::clearAll).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Qdrant unavailable");
        assertThat(rag.listDocuments()).extracting(DocumentInfo::docId).contains(paper.docId());
    }

    @Test
    void existingOriginalPdfIsNeverDeletedOnIdCollision() throws Exception {
        PaperFileStore files = new PaperFileStore(temp.resolve("private-papers").toString());
        var upload = pdf("first.pdf", "FIRST PAGE", "SECOND PAGE");
        Path stored = files.store("a1b2c3d4", upload);
        byte[] before = Files.readAllBytes(stored);
        assertThatThrownBy(() -> files.store("a1b2c3d4", upload)).isInstanceOf(java.io.IOException.class);
        assertThat(Files.readAllBytes(stored)).isEqualTo(before);
        assertThatThrownBy(() -> files.find("../other")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preservesPagesAndSeparatesTopKAndRerank() throws Exception {
        EmbeddingModel embedding = mock(EmbeddingModel.class);
        when(embedding.embed(any(Document.class))).thenReturn(new float[]{1, 0});
        when(embedding.embed(any(String.class))).thenReturn(new float[]{1, 0});
        when(embedding.dimensions()).thenReturn(2);
        VectorStore store = SimpleVectorStore.builder(embedding).build();
        RagService rag = service(store);
        DocumentInfo alpha = rag.addDocument(pdf("alpha.pdf", "ALPHA METHOD randomized trial", "ALPHA RESULT accuracy 91 percent"));
        DocumentInfo beta = rag.addDocument(pdf("beta.pdf", "BETA METHOD survey study", "BETA RESULT accuracy 72 percent"));

        assertThat(alpha.chunkIds()).hasSize(2);
        assertThat(beta.chunkIds()).hasSize(2);
        EvidenceChunk alphaPage2 = rag.getEvidence(alpha.docId(), alpha.chunkIds().get(1));
        assertThat(alphaPage2.pageNumber()).isEqualTo(2);
        assertThat(alphaPage2.endPageNumber()).isEqualTo(2);
        assertThat(alphaPage2.paperName()).isEqualTo("alpha.pdf");
        assertThat(alphaPage2.content()).contains("91", "percent");
        assertThat(rag.searchPaper("accuracy", alpha.docId(), 2)).allSatisfy(doc -> {
            assertThat(doc.getMetadata()).containsEntry("paperId", alpha.docId());
            assertThat(doc.getMetadata()).containsEntry("chunkId", doc.getId());
            assertThat(doc.getMetadata()).containsKey("page_number");
        });
        assertThat(rag.getEvidence(beta.docId(), alphaPage2.chunkId())).isNull();
        assertThat(rag.searchPaper("accuracy", alpha.docId(), 1)).hasSize(1)
                .allMatch(doc -> alpha.docId().equals(doc.getMetadata().get("docId")));
        ResearchExecution execution = new ResearchExecution("00000000-0000-4000-8000-000000000006");
        ResearchExecution.bind(execution);
        try {
            rag.searchPaper("accuracy", alpha.docId(), 2);
        } finally { ResearchExecution.unbind(); }
        assertThat(execution.snapshot().vectorQueries()).isEqualTo(1);
        assertThat(execution.snapshot().vectorCandidates()).isEqualTo(execution.snapshot().vectorAccepted());
        assertThat(execution.snapshot().diagnostics().vectorQueriesSucceeded()).isEqualTo(1);

        RerankModel rerank = mock(RerankModel.class);
        when(rerank.call(any())).thenAnswer(invocation -> {
            var request = (com.alibaba.cloud.ai.model.RerankRequest) invocation.getArgument(0);
            List<DocumentWithScore> scored = request.getInstructions().stream().map(doc -> {
                DocumentWithScore item = new DocumentWithScore();
                item.setDocument(doc);
                item.setScore(0.8);
                return item;
            }).toList();
            return new RerankResponse(scored);
        });
        var result = new PaperSearchService(rag, rerank).search("accuracy", List.of(alpha.docId(), beta.docId()), 2);
        assertThat(result).hasSize(2);
        assertThat(result.get(0).rankMethod()).isEqualTo("rerank");
        assertThat(result.get(1).rankMethod()).isEqualTo("rerank");
        assertThat(result.get(0).hits()).hasSize(1).allMatch(hit -> hit.evidence().docId().equals(alpha.docId()));
        assertThat(result.get(1).hits()).hasSize(1).allMatch(hit -> hit.evidence().docId().equals(beta.docId()));
        verify(rerank, times(1)).call(any());
        assertThat(rag.search("accuracy", 3)).isNotNull();

        RagService reloaded = service(store);
        reloaded.loadRegistry();
        assertThat(reloaded.getEvidence(alpha.docId(), alphaPage2.chunkId())).isEqualTo(alphaPage2);
    }

    private RagService service(VectorStore store) {
        RagService rag = new RagService(store, new TokenTextSplitter(), new MarkdownTextSplitter(),
                new ParagraphTextSplitter(), new PaperFileStore(temp.resolve("private-papers").toString()));
        ReflectionTestUtils.setField(rag, "vectorStoreFile", temp.resolve("vectors.json").toString());
        ReflectionTestUtils.setField(rag, "documentRegistryFile", temp.resolve("registry.json").toString());
        ReflectionTestUtils.setField(rag, "documentContentFile", temp.resolve("contents.json").toString());
        ReflectionTestUtils.setField(rag, "chunkEvidenceFile", temp.resolve("evidence.json").toString());
        return rag;
    }

    @Test
    void recordsCandidatesDiscardedByMissingOriginalChunkMapping() throws Exception {
        VectorStore store = mock(VectorStore.class);
        RagService rag = service(store);
        DocumentInfo paper = rag.addDocument(pdf("mapped.pdf", "METHOD", "RESULT"));
        Document orphan = Document.builder().id("orphan-chunk").text("orphan")
                .metadata(java.util.Map.of("docId", paper.docId())).build();
        when(store.similaritySearch(any(org.springframework.ai.vectorstore.SearchRequest.class)))
                .thenReturn(List.of(orphan));
        ResearchExecution execution = new ResearchExecution("00000000-0000-4000-8000-000000000007");
        ResearchExecution.bind(execution);
        try { assertThat(rag.searchPaper("method", paper.docId(), 2)).isEmpty(); }
        finally { ResearchExecution.unbind(); }
        assertThat(execution.snapshot().vectorCandidates()).isEqualTo(1);
        assertThat(execution.snapshot().diagnostics().vectorDocIdAccepted()).isEqualTo(1);
        assertThat(execution.snapshot().vectorAccepted()).isZero();
    }

    @Test
    void recordsDocIdFilterSeparatelyFromMissingChunkMapping() throws Exception {
        VectorStore store = mock(VectorStore.class);
        RagService rag = service(store);
        DocumentInfo paper = rag.addDocument(pdf("scope.pdf", "METHOD", "RESULT"));
        Document wrongPaper = Document.builder().id("foreign-chunk").text("foreign")
                .metadata(java.util.Map.of("docId", "ffffffff")).build();
        when(store.similaritySearch(any(org.springframework.ai.vectorstore.SearchRequest.class)))
                .thenReturn(List.of(wrongPaper));
        ResearchExecution execution = new ResearchExecution("00000000-0000-4000-8000-000000000009");
        ResearchExecution.bind(execution);
        try { assertThat(rag.searchPaper("method", paper.docId(), 2)).isEmpty(); }
        finally { ResearchExecution.unbind(); }
        assertThat(execution.snapshot().vectorCandidates()).isEqualTo(1);
        assertThat(execution.snapshot().diagnostics().vectorDocIdAccepted()).isZero();
        assertThat(execution.snapshot().vectorAccepted()).isZero();
    }

    private static MockMultipartFile pdf(String filename, String first, String second) throws Exception {
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            for (String line : List.of(first, second)) {
                PDPage page = new PDPage();
                pdf.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(pdf, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(50, 700);
                    content.showText(line);
                    content.endText();
                }
            }
            pdf.save(bytes);
            return new MockMultipartFile("file", filename, "application/pdf", bytes.toByteArray());
        }
    }
}
