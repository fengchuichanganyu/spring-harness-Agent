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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Explicit opt-in paid evaluation. Uses only generated public test PDFs and a disposable Qdrant collection. */
@EnabledIfEnvironmentVariable(named = "RUN_RAG_EVAL", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.ai.mcp.client.enabled=false", "mcp.enabled=false", "MEMORY_EXTRACT_ENABLED=false"})
class RagEvaluationTest {
    @TempDir Path temp;

    @Autowired QdrantClient qdrant;
    @Autowired EmbeddingModel embedding;
    @Autowired RerankModel rerank;
    @Autowired TokenTextSplitter tokenSplitter;
    @Autowired MarkdownTextSplitter markdownSplitter;
    @Autowired ParagraphTextSplitter paragraphSplitter;

    private record Question(String key, String query, String expectedPaper, String evidencePhrase) {}

    // Fixed before measuring. Each generated PDF has one page and one annotated evidence chunk.
    private static final List<Question> QUESTIONS = List.of(
            new Question("trial-size", "How many synthetic research questions were in the randomized retrieval trial?",
                    "synthetic-trial.pdf", "100"),
            new Question("trial-baseline", "What baseline grounded answer accuracy did the retrieval trial report?",
                    "synthetic-trial.pdf", "70 percent"),
            new Question("survey-size", "How many synthetic abstracts did the survey code manually?",
                    "synthetic-survey.pdf", "80"),
            new Question("survey-corrections", "What fraction of draft citations required correction in the survey?",
                    "synthetic-survey.pdf", "25  percent")
    );

    @Test
    void measureFixedQuestionSet() throws Exception {
        String collection = "eval_papers_" + UUID.randomUUID().toString().replace("-", "");
        var vectorStore = QdrantVectorStore.builder(qdrant, new FixedDimensionsEmbeddingModel(embedding, 1024))
                .collectionName(collection).initializeSchema(true).build();
        vectorStore.afterPropertiesSet();
        try {
            RagService rag = new RagService(vectorStore, tokenSplitter, markdownSplitter,
                    paragraphSplitter, new PaperFileStore(temp.resolve("papers").toString()));
            ReflectionTestUtils.setField(rag, "vectorStoreFile", temp.resolve("vectors.json").toString());
            ReflectionTestUtils.setField(rag, "documentRegistryFile", temp.resolve("registry.json").toString());
            ReflectionTestUtils.setField(rag, "documentContentFile", temp.resolve("contents.json").toString());
            ReflectionTestUtils.setField(rag, "chunkEvidenceFile", temp.resolve("evidence.json").toString());
            rag.loadRegistry();

            Map<String, DocumentInfo> papers = new LinkedHashMap<>();
            for (String name : List.of("synthetic-trial.pdf", "synthetic-survey.pdf")) {
                byte[] bytes = getClass().getResourceAsStream("/rag-eval/" + name).readAllBytes();
                DocumentInfo info = rag.addDocument(new MockMultipartFile("file", name, "application/pdf", bytes));
                assertThat(info.chunkCount()).isEqualTo(1);
                papers.put(name, info);
            }

            int vectorHits = 0, rerankHits = 0, validCitations = 0;
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Question question : QUESTIONS) {
                DocumentInfo paper = papers.get(question.expectedPaper());
                String correctChunk = paper.chunkIds().get(0); // ground truth: the sole labelled page-1 chunk
                long started = System.nanoTime();
                List<Document> candidates = rag.searchPaper(question.query(), paper.docId(), 10);
                long vectorMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertThat(candidates).isNotEmpty().allMatch(d -> paper.docId().equals(d.getMetadata().get("docId")));
                String vectorTop = candidates.get(0).getId();
                if (correctChunk.equals(vectorTop)) vectorHits++;

                started = System.nanoTime();
                var ranked = rerank.call(new RerankRequest(question.query(), candidates)).getResults();
                long rerankMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertThat(ranked).isNotEmpty();
                String rerankTop = ranked.get(0).getOutput().getId();
                if (correctChunk.equals(rerankTop)) rerankHits++;

                EvidenceChunk evidence = rag.getEvidence(paper.docId(), rerankTop);
                boolean citationValid = evidence != null && evidence.docId().equals(paper.docId())
                        && evidence.pageNumber() == 1 && evidence.chunkId().equals(rerankTop)
                        && evidence.content().contains(question.evidencePhrase());
                if (citationValid) validCitations++;
                rows.add(Map.of("key", question.key(), "query", question.query(), "expectedPaper", question.expectedPaper(),
                        "docId", paper.docId(), "correctChunkId", correctChunk, "vectorTopChunkId", vectorTop,
                        "rerankTopChunkId", rerankTop, "vectorMs", vectorMs, "rerankMs", rerankMs,
                        "citationValid", citationValid));
            }
            assertThat(vectorHits).isEqualTo(QUESTIONS.size());
            assertThat(rerankHits).isEqualTo(QUESTIONS.size());
            assertThat(validCitations).isEqualTo(QUESTIONS.size());

            var noEvidence = new ResearchReportValidator(rag)
                    .validate("Unsupported claim", papers.values().stream().map(DocumentInfo::docId).toList(),
                            List.of(), false);
            assertThat(noEvidence.verified()).isFalse();
            assertThat(noEvidence.evidence()).isEmpty();
            assertThat(noEvidence.markdown()).contains("未找到充分证据");

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("dataset", "two generated one-page PDFs; one evidence chunk per PDF");
            result.put("model", "configured DashScope EmbeddingModel and RerankModel");
            result.put("questions", QUESTIONS.size());
            result.put("vectorRecallAt1", vectorHits);
            result.put("rerankRecallAt1", rerankHits);
            result.put("citationTraceable", validCitations);
            result.put("noToolEvidenceRejected", !noEvidence.verified());
            result.put("rows", rows);
            Path output = Path.of("target", "rag-evaluation.json");
            Files.createDirectories(output.getParent());
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(output.toFile(), result);
        } finally {
            qdrant.deleteCollectionAsync(collection).get(10, TimeUnit.SECONDS);
        }
    }
}
