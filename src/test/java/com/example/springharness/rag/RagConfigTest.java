package com.example.springharness.rag;

import com.google.common.util.concurrent.SettableFuture;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.actuate.health.Status;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagConfigTest {
    @Test
    void unreachableGrpcPortFailsWithoutStoppingTheRealDatabase() {
        try (QdrantClient client = new QdrantClient(
                QdrantGrpcClient.newBuilder("127.0.0.1", 65534, false).build())) {
            assertThatThrownBy(() -> new RagConfig().qdrantVectorStore(
                    client, mock(EmbeddingModel.class), "test_papers", 1024))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Qdrant is unavailable");
        }
    }

    @Test
    void qdrantConnectionFailureHasActionableStartupError() {
        QdrantClient client = mock(QdrantClient.class);
        SettableFuture<List<String>> failure = SettableFuture.create();
        failure.setException(new IOException("connection refused"));
        when(client.listCollectionsAsync()).thenReturn(failure);
        assertThatThrownBy(() -> new RagConfig().qdrantVectorStore(
                client, mock(EmbeddingModel.class), "test_papers", 1024))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Qdrant is unavailable");
        assertThat(new RagConfig().qdrantHealthIndicator(client).health().getStatus())
                .isEqualTo(Status.DOWN);
    }
}
