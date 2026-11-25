package com.example.springharness.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import com.example.springharness.config.FixedDimensionsEmbeddingModel;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;
import java.util.concurrent.TimeUnit;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;

/**
 * RAG 配置类：向量库、文本切分器。
 *
 * 默认使用 Qdrant 持久化向量；rag.vector-store=simple 可回退到原 JSON 向量库。
 *
 * 两个 VectorStore Bean 由互斥配置控制，业务层继续依赖 VectorStore 接口。
 */
@Configuration
public class RagConfig {

    private static final Logger log = LoggerFactory.getLogger(RagConfig.class);

    @Value("${rag.vector-store-file:data/vector-store.json}")
    private String vectorStoreFile;

    /**
     * 文件持久化向量库。启动时自动加载已有数据。
     */
    @Bean
    @ConditionalOnProperty(name = "rag.vector-store", havingValue = "simple")
    public VectorStore vectorStore(EmbeddingModel embeddingModel) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();

        File file = new File(vectorStoreFile);
        if (file.exists() && file.length() > 0) {
            try {
                store.load(file);
                log.info("向量库已从文件加载: {} ({} bytes)", vectorStoreFile, file.length());
            } catch (Exception e) {
                log.warn("向量库文件加载失败，将使用空向量库: {}", e.getMessage());
            }
        } else {
            log.info("向量库文件不存在，将创建新的空向量库: {}", vectorStoreFile);
            // 确保父目录存在
            File parentDir = file.getParentFile();
            if (parentDir != null && !parentDir.exists()) {
                parentDir.mkdirs();
            }
        }

        return store;
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "rag.vector-store", havingValue = "qdrant", matchIfMissing = true)
    public QdrantClient qdrantClient(@Value("${rag.qdrant.host:127.0.0.1}") String host,
                                     @Value("${rag.qdrant.grpc-port:6334}") int port) {
        return new QdrantClient(QdrantGrpcClient.newBuilder(host, port, false).build());
    }

    @Bean
    @ConditionalOnProperty(name = "rag.vector-store", havingValue = "qdrant", matchIfMissing = true)
    public VectorStore qdrantVectorStore(QdrantClient client, EmbeddingModel embeddingModel,
            @Value("${rag.qdrant.collection:spring_harness_papers}") String collection,
            @Value("${rag.embedding-dimensions:1024}") int dimensions) {
        if (dimensions < 1) throw new IllegalArgumentException("rag.embedding-dimensions must be positive");
        try {
            client.listCollectionsAsync().get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Qdrant is unavailable; start compose.qdrant.yml before the backend", e);
        }
        // qwen3.7-text-embedding is not in the SDK's known-dimensions map. Its
        // dimensions() would otherwise make an extra paid embedding request.
        EmbeddingModel fixedDimensions = new FixedDimensionsEmbeddingModel(embeddingModel, dimensions);
        return QdrantVectorStore.builder(client, fixedDimensions)
                .collectionName(collection)
                .initializeSchema(true)
                .build();
    }

    @Bean
    @ConditionalOnProperty(name = "rag.vector-store", havingValue = "qdrant", matchIfMissing = true)
    public HealthIndicator qdrantHealthIndicator(QdrantClient client) {
        return () -> {
            try {
                client.listCollectionsAsync().get(2, TimeUnit.SECONDS);
                return Health.up().build();
            } catch (Exception e) {
                return Health.down().withDetail("reason", "Qdrant unavailable").build();
            }
        };
    }

    /**
     * 文本切分器：按 token 数切分，chunk 之间保留重叠。
     * 使用默认配置（约 800 token/chunk）。
     */
    @Bean
    public TokenTextSplitter textSplitter() {
        return new TokenTextSplitter();
    }

    /**
     * Markdown 结构化切分器：按标题层级（# / ## / ###）切分。
     * 适用于 .md 文件，保留标题作为块元数据。
     */
    @Bean
    public MarkdownTextSplitter markdownTextSplitter() {
        return new MarkdownTextSplitter();
    }

    /**
     * 段落切分器：按空行分段并支持滑动窗口重叠，适用于 PDF、DOC 等按段落组织的文档。
     */
    @Bean
    public ParagraphTextSplitter paragraphTextSplitter(
            @Value("${rag.chunk.max-tokens:800}") int maxChunkTokens,
            @Value("${rag.chunk.min-chars:100}") int minChunkChars,
            @Value("${rag.chunk.overlap-chars:60}") int overlapChars) {
        return new ParagraphTextSplitter(maxChunkTokens, minChunkChars, overlapChars);
    }
}
