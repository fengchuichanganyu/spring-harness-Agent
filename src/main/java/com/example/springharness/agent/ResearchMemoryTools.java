package com.example.springharness.agent;

import com.example.springharness.memory.MemoryItem;
import com.example.springharness.memory.MemoryService;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Request-bound, read-only recall and explicitly authorised single-item save. */
public final class ResearchMemoryTools {
    public record SearchRequest(String query, String category, Integer topK) {}
    public record MemoryFact(String category, String content) {}
    public record SearchResponse(List<MemoryFact> memories, String message) {}
    public record SaveRequest(String category, String content) {}
    public record SaveResponse(boolean saved, String category, String content) {}

    private ResearchMemoryTools() {}

    public static Function<SearchRequest, SearchResponse> search(MemoryService memory) {
        return request -> {
            if (request == null) throw new IllegalArgumentException("Memory search request is required");
            int limit = request.topK() == null ? 3 : Math.min(Math.max(request.topK(), 1), 5);
            String category = request.category() == null ? "" : request.category().trim();
            if (!category.isEmpty() && !Set.of("preference", "goal", "fact").contains(category))
                throw new IllegalArgumentException("Invalid memory category");
            List<MemoryItem> found;
            if (!category.isEmpty()) found = memory.listAll().stream()
                    .filter(item -> category.equals(item.getCategory())).limit(limit).toList();
            else {
                if (request.query() == null || request.query().isBlank() || request.query().length() > 200)
                    throw new IllegalArgumentException("Memory query must contain 1..200 characters");
                found = memory.retrieve(request.query(), limit);
            }
            return new SearchResponse(found.stream()
                    .map(item -> new MemoryFact(item.getCategory(), item.getContent())).toList(),
                    found.isEmpty() ? "没有检索到相关长期记忆" : "仅供用户偏好和目标上下文使用，不能作为论文证据");
        };
    }

    public static Function<SaveRequest, SaveResponse> save(MemoryService memory, boolean authorised) {
        return request -> {
            if (!authorised) throw new IllegalStateException("本轮用户没有明确授权保存长期记忆");
            if (request == null || request.content() == null || request.content().isBlank())
                throw new IllegalArgumentException("Memory content is required");
            MemoryItem saved = memory.remember(request.category(), request.content());
            return new SaveResponse(true, saved.getCategory(), saved.getContent());
        };
    }
}
