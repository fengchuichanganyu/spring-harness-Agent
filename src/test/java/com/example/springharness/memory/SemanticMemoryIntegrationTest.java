package com.example.springharness.memory;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.test.util.ReflectionTestUtils;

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

/** Opt-in real Qdrant with deterministic, free embeddings and disposable SQLite. */
class SemanticMemoryIntegrationTest {
    @TempDir Path temp;

    @Test
    void semanticRecallRepairRestartAndDelete() throws Exception {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("RUN_QDRANT_TESTS")));
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 6334), 1000);
        }
        String collection = "test_memory_" + UUID.randomUUID().toString().replace("-", "");
        EmbeddingModel embedding = mock(EmbeddingModel.class);
        when(embedding.embed(anyList(), any(), any())).thenAnswer(call -> {
            List<Document> docs = call.getArgument(0);
            return docs.stream().map(doc -> vector(doc.getText())).toList();
        });
        when(embedding.embed(any(String.class))).thenAnswer(call -> vector(call.getArgument(0)));
        when(embedding.embed(any(Document.class))).thenAnswer(call -> vector(((Document) call.getArgument(0)).getText()));
        MemoryStore sqlite = new MemoryStore(temp.resolve("memory.db").toString(), false, "");
        sqlite.init();
        try (QdrantClient client = new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1", 6334, false).build())) {
            try {
                MemoryVectorIndex firstIndex = new MemoryVectorIndex(client, embedding, collection, 2);
                MemoryService first = service(sqlite, firstIndex);
                MemoryItem item = first.remember("preference", "Prefer concise Chinese research summaries");
                String synonym = "What language should the literature report use?";
                assertThat(sqlite.search(first.tokenize(synonym), 3)).isEmpty();
                assertThat(first.retrieve(synonym, 3)).extracting(MemoryItem::getId).containsExactly(item.getId());
                assertThat(first.buildMemoryContext(synonym)).contains(item.getContent());
                assertThat(first.retrieve("How to configure a Docker container?", 3)).isEmpty();
                assertThat(first.reindexMissing()).isZero();

                MemoryStore restartedSqlite = new MemoryStore(temp.resolve("memory.db").toString(), false, "");
                restartedSqlite.init();
                MemoryService restarted = service(restartedSqlite,
                        new MemoryVectorIndex(client, embedding, collection, 2));
                assertThat(restarted.retrieve(synonym, 3)).extracting(MemoryItem::getId).containsExactly(item.getId());
                restarted.delete(item.getId());
                assertThat(restartedSqlite.findById(item.getId())).isNull();
                assertThat(restarted.retrieve(synonym, 3)).isEmpty();

                long now = System.currentTimeMillis();
                MemoryItem old = new MemoryItem(UUID.randomUUID().toString().replace("-", ""),
                        "goal", "Study paper methods", List.of(), "legacy", now, now, 0);
                restartedSqlite.insert(old);
                assertThat(restarted.reindexMissing()).isEqualTo(1);
                assertThat(restarted.reindexMissing()).isZero();
                assertThat(restarted.retrieve("How should I study?", 3))
                        .extracting(MemoryItem::getId).containsExactly(old.getId());
            } finally {
                client.deleteCollectionAsync(collection).get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static MemoryService service(MemoryStore sqlite, MemoryVectorIndex index) {
        MemoryService service = new MemoryService(sqlite, null, index);
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "topK", 3);
        ReflectionTestUtils.setField(service, "maxItems", 200);
        ReflectionTestUtils.setField(service, "similarityThreshold", 0.72);
        ReflectionTestUtils.setField(service, "contextMaxChars", 800);
        return service;
    }

    private static float[] vector(String text) {
        if (text.contains("Docker")) return new float[] {0f, 1f};
        return new float[] {1f, 0f};
    }
}
