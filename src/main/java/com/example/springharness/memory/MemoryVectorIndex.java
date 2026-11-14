package com.example.springharness.memory;

import com.example.springharness.config.FixedDimensionsEmbeddingModel;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Separate Qdrant collection for semantic user context; SQLite owns the records. */
public final class MemoryVectorIndex {
    private static final Logger log = LoggerFactory.getLogger(MemoryVectorIndex.class);
    public record Hit(String memoryId, double score, String indexedContent) {}

    private final QdrantClient client;
    private final String collection;
    private final QdrantVectorStore vectorStore;

    public MemoryVectorIndex(QdrantClient client, EmbeddingModel embeddingModel,
                             String collection, int dimensions) throws Exception {
        if (collection == null || !collection.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid memory collection name");
        }
        this.client = client;
        this.collection = collection;
        this.vectorStore = QdrantVectorStore.builder(client,
                        new FixedDimensionsEmbeddingModel(embeddingModel, dimensions))
                .collectionName(collection).initializeSchema(true).build();
        this.vectorStore.afterPropertiesSet();
    }

    public boolean ensureIndexed(MemoryItem item) {
        if (item == null || item.getId() == null || item.getContent() == null || item.getContent().isBlank()) {
            throw new IllegalArgumentException("Invalid memory record");
        }
        RetrievedPoint current = retrieve(item.getId());
        if (current != null && matches(current, item)) return false;
        Document document = Document.builder()
                .id(pointId(item.getId()).toString())
                .text(item.getContent())
                .metadata(Map.of("memoryId", item.getId(),
                        "category", value(item.getCategory()), "source", value(item.getSource())))
                .build();
        vectorStore.add(List.of(document));
        return true;
    }

    public List<Hit> search(String query, int topK, double threshold) {
        if (query == null || query.isBlank() || topK < 1) return List.of();
        return vectorStore.similaritySearch(SearchRequest.builder()
                        .query(query).topK(topK).similarityThreshold(0.0).build())
                .stream()
                .filter(document -> document.getMetadata().get("memoryId") instanceof String)
                .map(document -> new Hit((String) document.getMetadata().get("memoryId"),
                        document.getScore() == null ? 0.0 : document.getScore(), document.getText()))
                .peek(hit -> log.debug("Memory candidate similarity score={}", hit.score()))
                .filter(hit -> hit.score() >= threshold)
                .toList();
    }

    public void delete(String memoryId) { deleteAll(List.of(memoryId)); }

    public void deleteAll(List<String> memoryIds) {
        if (memoryIds == null || memoryIds.isEmpty()) return;
        vectorStore.delete(memoryIds.stream().map(id -> pointId(id).toString()).toList());
    }

    private RetrievedPoint retrieve(String memoryId) {
        try {
            var found = client.retrieveAsync(collection, PointIdFactory.id(pointId(memoryId)),
                    true, false, null).get(5, TimeUnit.SECONDS);
            return found.isEmpty() ? null : found.get(0);
        } catch (Exception e) {
            throw new IllegalStateException("Memory vector index is unavailable", e);
        }
    }

    private static boolean matches(RetrievedPoint point, MemoryItem item) {
        var payload = point.getPayloadMap();
        return payload.containsKey("memoryId") && item.getId().equals(payload.get("memoryId").getStringValue())
                && payload.containsKey("doc_content") && item.getContent().equals(payload.get("doc_content").getStringValue())
                && payload.containsKey("category") && value(item.getCategory()).equals(payload.get("category").getStringValue())
                && payload.containsKey("source") && value(item.getSource()).equals(payload.get("source").getStringValue());
    }

    private static UUID pointId(String memoryId) {
        return UUID.nameUUIDFromBytes(("spring-harness-memory:" + memoryId).getBytes(StandardCharsets.UTF_8));
    }

    private static String value(String text) { return text == null ? "" : text; }
}
