package com.example.springharness.rag;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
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
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import org.junit.jupiter.api.Assumptions;

/** Opt-in real Qdrant test; embeddings are deterministic and never call DashScope. */
class QdrantRagIntegrationTest {
    @TempDir Path temp;

    @Test
    void filteredSearchSurvivesRestartAndDeletingOnePaper() throws Exception {
        String enabled = System.getenv("RUN_QDRANT_TESTS");
        Assumptions.assumeTrue("true".equalsIgnoreCase(enabled), "Set RUN_QDRANT_TESTS=true for the real database test");
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 6334), 1000);
        }
        String collection = "test_papers_" + UUID.randomUUID().toString().replace("-", "");
        EmbeddingModel embedding = mock(EmbeddingModel.class);
        when(embedding.dimensions()).thenReturn(2);
        when(embedding.embed(anyList(), any(), any())).thenAnswer(invocation -> {
            List<Document> docs = invocation.getArgument(0);
            return docs.stream().map(doc -> vector(doc.getText())).toList();
        });
        when(embedding.embed(any(String.class))).thenAnswer(invocation -> vector(invocation.getArgument(0)));
        try (QdrantClient client = new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", 6334, false).build())) {
            try {
                QdrantVectorStore firstStore = store(client, embedding, collection);
                RagService first = service(firstStore);
                var alpha = first.addDocument(pdf("alpha.pdf", "ALPHA METHOD uses a randomized trial"));
                var beta = first.addDocument(pdf("beta.pdf", "BETA METHOD uses a survey"));

                List<String> twentyIds = new java.util.ArrayList<>(List.of(alpha.docId(), beta.docId()));
                for (int i = 0; i < 18; i++) {
                    twentyIds.add(first.addDocument(pdf("paper-" + i + ".pdf", "BETA METHOD paper " + i)).docId());
                }
                assertThat(first.searchPapers("BETA", twentyIds, 20)).hasSize(20)
                        .allMatch(doc -> twentyIds.contains(doc.getMetadata().get("docId")));
                assertThat(first.searchPapers("BETA", List.of(alpha.docId(), beta.docId()), 20))
                        .allMatch(doc -> List.of(alpha.docId(), beta.docId()).contains(doc.getMetadata().get("docId")));

                // Query favors beta globally. The alpha result must still be returned
                // with topK=1, proving docId filtering happened in Qdrant.
                assertThat(first.searchPaper("BETA", alpha.docId(), 1)).hasSize(1)
                        .allMatch(doc -> alpha.docId().equals(doc.getMetadata().get("docId")));
                assertThat(first.searchPaper("BETA", beta.docId(), 1)).hasSize(1)
                        .allMatch(doc -> beta.docId().equals(doc.getMetadata().get("docId")));

                RagService restarted = service(store(client, embedding, collection));
                restarted.loadRegistry();
                assertThat(restarted.searchPaper("BETA", alpha.docId(), 1)).hasSize(1);
                assertThat(restarted.getEvidence(alpha.docId(), alpha.chunkIds().get(0)).pageNumber()).isEqualTo(1);
                assertThat(restarted.deleteDocument(alpha.docId())).isTrue();
                assertThat(restarted.searchPaper("BETA", beta.docId(), 1)).hasSize(1);
                assertThat(restarted.search("ALPHA", 10)).noneMatch(doc -> alpha.docId().equals(doc.getMetadata().get("docId")));
                assertThat(firstStore.similaritySearch(SearchRequest.builder().query("ALPHA").topK(10)
                        .filterExpression("docId == '" + alpha.docId() + "'").build())).isEmpty();

                var uploadedAgain = restarted.addDocument(pdf("alpha.pdf", "ALPHA METHOD uses a randomized trial"));
                assertThat(uploadedAgain.docId()).isNotEqualTo(alpha.docId());
                assertThat(uploadedAgain.chunkIds()).doesNotContainAnyElementsOf(alpha.chunkIds());
                assertThat(restarted.searchPaper("ALPHA", uploadedAgain.docId(), 1)).hasSize(1)
                        .allMatch(doc -> uploadedAgain.docId().equals(doc.getMetadata().get("docId"))
                                && uploadedAgain.chunkIds().contains(doc.getId()));
                assertThat(restarted.getEvidence(uploadedAgain.docId(), uploadedAgain.chunkIds().get(0)).pageNumber())
                        .isEqualTo(1);
                assertThat(restarted.searchPaper("BETA", beta.docId(), 1)).hasSize(1);
            } finally {
                client.deleteCollectionAsync(collection).get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static float[] vector(String text) {
        return text.contains("ALPHA") ? new float[]{0.8f, 0.2f} : new float[]{0.2f, 0.8f};
    }

    private static QdrantVectorStore store(QdrantClient client, EmbeddingModel embedding, String collection) throws Exception {
        var store = QdrantVectorStore.builder(client, embedding)
                .collectionName(collection).initializeSchema(true).build();
        store.afterPropertiesSet();
        return store;
    }

    private RagService service(QdrantVectorStore store) {
        RagService rag = new RagService(store, new TokenTextSplitter(), new MarkdownTextSplitter(),
                new ParagraphTextSplitter(), new PaperFileStore(temp.resolve("private-papers").toString()));
        ReflectionTestUtils.setField(rag, "vectorStoreFile", temp.resolve("legacy-vectors.json").toString());
        ReflectionTestUtils.setField(rag, "documentRegistryFile", temp.resolve("registry.json").toString());
        ReflectionTestUtils.setField(rag, "documentContentFile", temp.resolve("contents.json").toString());
        ReflectionTestUtils.setField(rag, "chunkEvidenceFile", temp.resolve("evidence.json").toString());
        return rag;
    }

    private static MockMultipartFile pdf(String name, String text) throws Exception {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700);
                content.showText(text);
                content.endText();
            }
            document.save(bytes);
            return new MockMultipartFile("file", name, "application/pdf", bytes.toByteArray());
        }
    }
}
