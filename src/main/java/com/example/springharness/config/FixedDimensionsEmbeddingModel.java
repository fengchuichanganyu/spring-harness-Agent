package com.example.springharness.config;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.BatchingStrategy;
import java.util.List;

/** Avoid a remote dimensions() probe for embedding models unknown to the SDK. */
public final class FixedDimensionsEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel delegate;
    private final int dimensions;

    public FixedDimensionsEmbeddingModel(EmbeddingModel delegate, int dimensions) {
        if (delegate == null || dimensions < 1) throw new IllegalArgumentException("Invalid embedding model or dimensions");
        this.delegate = delegate;
        this.dimensions = dimensions;
    }

    @Override public EmbeddingResponse call(EmbeddingRequest request) { return delegate.call(request); }
    @Override public float[] embed(Document document) { return delegate.embed(document); }
    @Override public float[] embed(String text) { return delegate.embed(text); }
    @Override public List<float[]> embed(List<Document> documents, EmbeddingOptions options,
                                          BatchingStrategy batchingStrategy) {
        return delegate.embed(documents, options, batchingStrategy);
    }
    @Override public int dimensions() { return dimensions; }
}
