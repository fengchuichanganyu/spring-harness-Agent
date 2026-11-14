package com.example.springharness.memory;

import io.qdrant.client.QdrantClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Creates a memory index without adding another application VectorStore bean. */
@Configuration
public class MemoryVectorConfig {
    @Bean
    @ConditionalOnProperty(name = "rag.vector-store", havingValue = "qdrant", matchIfMissing = true)
    public MemoryVectorIndex memoryVectorIndex(QdrantClient client, EmbeddingModel embeddingModel,
            @Value("${MEMORY_VECTOR_COLLECTION:spring_harness_memory}") String collection,
            @Value("${rag.embedding-dimensions:1024}") int dimensions) throws Exception {
        return new MemoryVectorIndex(client, embeddingModel, collection, dimensions);
    }
}
