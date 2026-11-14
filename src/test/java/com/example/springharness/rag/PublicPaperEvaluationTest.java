package com.example.springharness.rag;

import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankRequest;
import com.example.springharness.config.FixedDimensionsEmbeddingModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qdrant.client.QdrantClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in evaluation on a locally downloaded public arXiv PDF; the paper is not committed. */
@EnabledIfEnvironmentVariable(named = "RUN_PUBLIC_PAPER_EVAL", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.ai.mcp.client.enabled=false", "mcp.enabled=false", "MEMORY_EXTRACT_ENABLED=false"})
class PublicPaperEvaluationTest {
    private static final Path PDF = Path.of("target", "rag-eval", "attention-is-all-you-need.pdf");
    private static final String SHA256 = "BDFAA68D8984F0DC02BEACA527B76F207D99B666D31D1DA728EE0728182DF697";
    private record Question(String key, String query, String requiredPhrase) {}
    private static final List<Question> QUESTIONS = List.of(
            new Question("en-de-bleu", "What BLEU score did the Transformer achieve on WMT 2014 English-to-German?", "28.4"),
            new Question("en-fr-bleu", "What BLEU score did the paper report for English-to-French translation?", "41.8")
    );

    @TempDir Path temp;
    @Autowired QdrantClient qdrant;
    @Autowired EmbeddingModel embedding;
    @Autowired RerankModel rerank;
    @Autowired TokenTextSplitter tokenSplitter;
    @Autowired MarkdownTextSplitter markdownSplitter;
    @Autowired ParagraphTextSplitter paragraphSplitter;

    @Test
    void measurePublicPaper() throws Exception {
        assertThat(Files.isRegularFile(PDF)).as("Download the public PDF as documented first").isTrue();
        byte[] bytes = Files.readAllBytes(PDF);
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                .isEqualToIgnoringCase(SHA256);
        String collection = "eval_public_" + UUID.randomUUID().toString().replace("-", "");
        var vectors = QdrantVectorStore.builder(qdrant, new FixedDimensionsEmbeddingModel(embedding, 1024))
                .collectionName(collection).initializeSchema(true).build();
        vectors.afterPropertiesSet();
        try {
            RagService rag = new RagService(vectors, tokenSplitter, markdownSplitter,
                    paragraphSplitter, new PaperFileStore(temp.resolve("papers").toString()));
            ReflectionTestUtils.setField(rag, "vectorStoreFile", temp.resolve("vectors.json").toString());
            ReflectionTestUtils.setField(rag, "documentRegistryFile", temp.resolve("registry.json").toString());
            ReflectionTestUtils.setField(rag, "documentContentFile", temp.resolve("contents.json").toString());
            ReflectionTestUtils.setField(rag, "chunkEvidenceFile", temp.resolve("evidence.json").toString());
            rag.loadRegistry();
            long uploadedAt = System.nanoTime();
            DocumentInfo paper = rag.addDocument(new MockMultipartFile("file", "attention-is-all-you-need.pdf",
                    "application/pdf", bytes));
            long uploadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - uploadedAt);
            assertThat(paper.chunkCount()).isGreaterThan(1);

            List<Map<String, Object>> rows = new ArrayList<>();
            int vectorAt1 = 0, vectorAt3 = 0, rerankAt1 = 0, traceable = 0;
            for (Question question : QUESTIONS) {
                Set<String> relevant = paper.chunkIds().stream()
                        .filter(id -> {
                            EvidenceChunk chunk = rag.getEvidence(paper.docId(), id);
                            return chunk != null && chunk.content().contains(question.requiredPhrase());
                        }).collect(Collectors.toSet());
                assertThat(relevant).as("Pre-labelled evidence for " + question.key()).isNotEmpty();
                long started = System.nanoTime();
                List<Document> candidates = rag.searchPaper(question.query(), paper.docId(), 10);
                long vectorMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertThat(candidates).isNotEmpty().allMatch(d -> paper.docId().equals(d.getMetadata().get("docId")));
                if (relevant.contains(candidates.get(0).getId())) vectorAt1++;
                if (candidates.stream().limit(3).anyMatch(d -> relevant.contains(d.getId()))) vectorAt3++;

                started = System.nanoTime();
                var ranked = rerank.call(new RerankRequest(question.query(), candidates)).getResults();
                long rerankMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertThat(ranked).isNotEmpty();
                String rerankTop = ranked.get(0).getOutput().getId();
                if (relevant.contains(rerankTop)) rerankAt1++;
                EvidenceChunk evidence = rag.getEvidence(paper.docId(), rerankTop);
                boolean valid = evidence != null && evidence.docId().equals(paper.docId())
                        && evidence.chunkId().equals(rerankTop) && evidence.pageNumber() > 0;
                if (valid) traceable++;
                rows.add(Map.of("key", question.key(), "query", question.query(), "relevantChunkCount", relevant.size(),
                        "vectorTopRelevant", relevant.contains(candidates.get(0).getId()),
                        "vectorTop3Relevant", candidates.stream().limit(3).anyMatch(d -> relevant.contains(d.getId())),
                        "rerankTopRelevant", relevant.contains(rerankTop), "citationTraceable", valid,
                        "pageNumber", valid ? evidence.pageNumber() : -1,
                        "vectorMs", vectorMs, "rerankMs", rerankMs));
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("source", "https://arxiv.org/pdf/1706.03762");
            result.put("sha256", SHA256);
            result.put("paper", "Attention Is All You Need");
            result.put("chunkCount", paper.chunkCount());
            result.put("uploadMs", uploadMs);
            result.put("questions", QUESTIONS.size());
            result.put("vectorRecallAt1", vectorAt1);
            result.put("vectorRecallAt3", vectorAt3);
            result.put("rerankRecallAt1", rerankAt1);
            result.put("citationTraceable", traceable);
            result.put("rows", rows);
            new ObjectMapper().writerWithDefaultPrettyPrinter()
                    .writeValue(Path.of("target", "rag-evaluation-public.json").toFile(), result);
        } finally {
            qdrant.deleteCollectionAsync(collection).get(10, TimeUnit.SECONDS);
        }
    }
}
