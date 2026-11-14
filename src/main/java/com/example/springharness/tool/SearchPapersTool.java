package com.example.springharness.tool;

import com.example.springharness.rag.EvidenceChunk;
import com.example.springharness.rag.PaperSearchService;
import com.example.springharness.agent.ResearchExecution;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.function.Function;

/** One invocation owns its paper scope; the model controls only query and topK. */
public final class SearchPapersTool implements Function<SearchPapersTool.Request, SearchPapersTool.Response> {
    public record Request(String query, Integer topK, Boolean coverAll, Integer offset) {
        public Request(String query, Integer topK) { this(query, topK, false, 0); }
    }
    public record Fragment(String docId, String paperName, int pageNumber, String chunkId,
                           String content, Double score) {}
    public record PaperMatches(String docId, String rankMethod, List<Fragment> fragments) {}
    public record Response(List<String> retrievedDocIds, List<String> insufficientEvidenceDocIds,
                           List<String> failedDocIds, int nextOffset, int totalPapers,
                           List<PaperMatches> papers, String error) {}

    private static final int MAX_FRAGMENT_CHARS = 400;
    private static final int MAX_CONTEXT_CHARS = 9000;
    private final PaperSearchService searchService;
    private final List<String> selectedDocIds;
    private final Map<String, EvidenceChunk> returnedEvidence = new LinkedHashMap<>();
    private final Map<String, Response> cache = new LinkedHashMap<>();
    private final Set<String> retrievedDocIds = new LinkedHashSet<>();
    private final Set<String> coverageAttemptedDocIds = new LinkedHashSet<>();
    private final Set<String> attemptedDocIds = new LinkedHashSet<>();
    private final Set<String> failedDocIds = new LinkedHashSet<>();
    private boolean coverageRequested;
    private int callCount;
    private int emittedChars;
    private String lastError;

    public SearchPapersTool(PaperSearchService searchService, List<String> selectedDocIds) {
        this.searchService = searchService;
        this.selectedDocIds = List.copyOf(selectedDocIds);
        if (this.selectedDocIds.stream().distinct().count() != this.selectedDocIds.size()) {
            throw new IllegalArgumentException("Paper IDs must be distinct");
        }
    }

    @Override
    public Response apply(Request request) {
        long start = System.currentTimeMillis();
        if (request == null || request.query() == null || request.query().isBlank()
                || request.query().length() > 300) {
            throw new IllegalArgumentException("Search query must contain 1..300 characters");
        }
        if (selectedDocIds.isEmpty()) return new Response(List.of(), List.of(), List.of(), 0, 0, List.of(), null);
        boolean coverage = Boolean.TRUE.equals(request.coverAll());
        if (coverage) coverageRequested = true;
        int offset = request.offset() == null ? 0 : request.offset();
        if (offset < 0 || (coverage && offset >= selectedDocIds.size()))
            throw new IllegalArgumentException("Invalid coverage offset");
        String key = request.query().trim() + "|" + request.topK() + "|" + coverage + "|" + offset;
        if (cache.containsKey(key)) {
            ResearchExecution execution = ResearchExecution.current();
            if (execution != null) execution.cacheHit();
            Response cached = cache.get(key);
            lastError = cached.error();
            return cached;
        }
        if (++callCount > 4) {
            throw new IllegalStateException("Paper search limit reached");
        }
        List<String> batch = coverage ? selectedDocIds.subList(offset, Math.min(offset + 5, selectedDocIds.size()))
                : selectedDocIds;
        int maxPerPaper = coverage ? (batch.size() > 2 ? 2 : 3) : 4;
        int topK = request.topK() == null ? maxPerPaper
                : Math.min(Math.max(request.topK(), 1), maxPerPaper);
        attemptedDocIds.addAll(batch);
        if (coverage) coverageAttemptedDocIds.addAll(batch);
        List<PaperMatches> matches = new ArrayList<>();
        List<String> retrieved = new ArrayList<>();
        List<String> insufficient = new ArrayList<>();
        List<PaperSearchService.PaperResults> found;
        try {
            found = coverage ? searchService.searchCoverage(request.query(), batch, topK)
                    : searchService.search(request.query(), batch, topK);
        } catch (RuntimeException e) {
            lastError = e instanceof ResearchExecution.BudgetExceeded ? e.getMessage()
                    : "检索失败；本批论文未完成分析";
            failedDocIds.addAll(batch);
            Response failed = new Response(List.of(), List.of(), List.copyOf(batch),
                    Math.min(offset + batch.size(), selectedDocIds.size()), selectedDocIds.size(),
                    List.of(), lastError);
            cache.put(key, failed);
            ToolCallRecorder.record("search_papers", request, failed.toString(), System.currentTimeMillis() - start);
            return failed;
        }
        for (var paper : found) {
            List<Fragment> fragments = new ArrayList<>();
            for (var hit : paper.hits()) {
                EvidenceChunk evidence = hit.evidence();
                if (!selectedDocIds.contains(evidence.docId())) continue;
                if (!returnedEvidence.containsKey(evidence.chunkId())
                        && returnedEvidence.size() >= ResearchExecution.MAX_EVIDENCE) continue;
                // PDF text extraction may insert layout spaces; collapse them before the output cap.
                String content = evidence.content().replaceAll("\\s+", " ").trim();
                if (content.length() > MAX_FRAGMENT_CHARS) content = content.substring(0, MAX_FRAGMENT_CHARS) + "…";
                if (emittedChars + content.length() > MAX_CONTEXT_CHARS) continue;
                emittedChars += content.length();
                returnedEvidence.put(evidence.chunkId(), evidence);
                fragments.add(new Fragment(evidence.docId(), evidence.paperName(), evidence.pageNumber(),
                        evidence.chunkId(), content, hit.score()));
            }
            matches.add(new PaperMatches(paper.docId(), paper.rankMethod(), fragments));
            if (fragments.isEmpty()) insufficient.add(paper.docId()); else retrieved.add(paper.docId());
        }
        retrievedDocIds.addAll(retrieved);
        lastError = null;
        Response response = new Response(retrieved, insufficient, List.of(),
                coverage ? Math.min(offset + batch.size(), selectedDocIds.size()) : selectedDocIds.size(),
                selectedDocIds.size(), matches, null);
        cache.put(key, response);
        ToolCallRecorder.record("search_papers", request, response.toString(), System.currentTimeMillis() - start);
        return response;
    }

    public int callCount() { return callCount; }
    public String lastError() { return lastError; }
    public boolean coverageRequested() { return coverageRequested; }
    public List<String> retrievedDocIds() { return selectedDocIds.stream().filter(retrievedDocIds::contains).toList(); }
    public List<String> coverageAttemptedDocIds() { return selectedDocIds.stream().filter(coverageAttemptedDocIds::contains).toList(); }
    public List<String> attemptedDocIds() { return selectedDocIds.stream().filter(attemptedDocIds::contains).toList(); }
    public List<String> failedDocIds() { return selectedDocIds.stream().filter(failedDocIds::contains).toList(); }
    public List<String> uncoveredDocIds() { return selectedDocIds.stream()
            .filter(id -> !attemptedDocIds.contains(id)).toList(); }
    public List<EvidenceChunk> returnedEvidence() { return List.copyOf(returnedEvidence.values()); }
}
