package com.example.springharness.rag;

import com.example.springharness.agent.ResearchExecution;

import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Retrieves scoped PDF evidence and reranks candidates without changing the request's paper scope. */
@Service
public class PaperSearchService {
    private static final Logger log = LoggerFactory.getLogger(PaperSearchService.class);
    private final RagService ragService;
    private final RerankModel rerankModel;

    public record Hit(EvidenceChunk evidence, Double score) {}
    public record PaperResults(String docId, String rankMethod, List<Hit> hits) {}

    public PaperSearchService(RagService ragService, RerankModel rerankModel) {
        this.ragService = ragService;
        this.rerankModel = rerankModel;
    }

    public List<PaperResults> search(String query, List<String> docIds, int topK) {
        docIds = resolveScope(docIds);
        if (docIds.isEmpty()) return List.of();
        validate(query, docIds, topK);
        String effectiveQuery = QueryRewriter.normalizeForSearch(query);
        // One Qdrant filter and one rerank for focused questions, regardless of paper count.
        List<Document> candidates = ragService.searchPapers(effectiveQuery, docIds, Math.min(60, Math.max(12, topK * 4)));
        return rank(effectiveQuery, docIds, candidates, topK, false);
    }

    public List<String> resolveScope(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            List<String> all = ragService.listPaperIds();
            return all == null ? List.of() : List.copyOf(all);
        }
        if (requested.stream().anyMatch(id -> id == null || !id.matches("[0-9a-f]{8}"))
                || new HashSet<>(requested).size() != requested.size()
                || requested.stream().anyMatch(id -> !ragService.hasPaper(id)))
            throw new IllegalArgumentException("Invalid or unavailable PDF scope");
        return List.copyOf(requested);
    }

    /** Two facet queries per paper (at most ten embeddings per batch), then one rerank. */
    public List<PaperResults> searchCoverage(String query, List<String> batchIds, int perPaperK) {
        validate(query, batchIds, perPaperK);
        if (batchIds.size() > 5) throw new IllegalArgumentException("Coverage batch must contain at most five papers");
        String effectiveQuery = QueryRewriter.normalizeForSearch(query);
        List<Document> candidates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : batchIds) {
            for (String facet : List.of("摘要 背景 研究动机 主要贡献 方法 网络结构",
                    "实验设置 数据集 实验结果 消融分析 结论 局限性")) {
                for (Document document : ragService.searchPaper(effectiveQuery + " " + facet, id, Math.max(2, perPaperK))) {
                    if (seen.add(document.getId())) candidates.add(document);
                }
            }
        }
        return rank(effectiveQuery, batchIds, candidates, batchIds.size() * perPaperK, true);
    }

    private static void validate(String query, List<String> ids, int topK) {
        if (query == null || query.isBlank() || ids == null || ids.isEmpty() || topK < 1 || topK > 8
                || new HashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException("Specify a query, distinct paper IDs and topK 1..8");
        }
    }

    private List<PaperResults> rank(String query, List<String> ids, List<Document> candidates,
                                    int limit, boolean coverage) {
        Set<String> allowedChunks = new HashSet<>();
        for (Document candidate : candidates) allowedChunks.add(candidate.getId());
        List<Hit> ordered = new ArrayList<>();
        String method = candidates.isEmpty() ? "no-candidates" : "rerank";
        if (!candidates.isEmpty()) {
            try {
                ResearchExecution execution = ResearchExecution.current();
                if (execution != null) execution.beforeRerank();
                var reranked = rerankModel.call(new RerankRequest(query, candidates));
                int returned = reranked.getResults().size();
                for (var scored : reranked.getResults()) {
                    Document doc = scored.getOutput();
                    if (!allowedChunks.contains(doc.getId())) continue;
                    String id = String.valueOf(doc.getMetadata().get("docId"));
                    if (!ids.contains(id)) continue;
                    EvidenceChunk evidence = ragService.getEvidence(id, doc.getId());
                    if (evidence != null) ordered.add(new Hit(evidence, scored.getScore()));
                }
                if (execution != null) execution.rerankResults(returned, ordered.size());
                if (ordered.isEmpty()) {
                    log.warn("Paper rerank returned no usable results; using vector order");
                    if (execution != null) execution.rerankFailed();
                    if (execution != null) execution.rerankFallback("empty_or_unusable_results");
                    method = "vector-fallback";
                }
            } catch (ResearchExecution.BudgetExceeded e) {
                throw e;
            } catch (Exception e) {
                ResearchExecution execution = ResearchExecution.current();
                if (execution != null) {
                    execution.rerankFailed();
                    execution.rerankFallback("model_exception");
                }
                log.warn("Paper rerank failed; using vector order: {}", e.getClass().getSimpleName());
                method = "vector-fallback";
                ordered.clear();
            }
        }
        if ("vector-fallback".equals(method)) for (Document doc : candidates) {
            String id = String.valueOf(doc.getMetadata().get("docId"));
            if (!ids.contains(id)) continue;
            EvidenceChunk evidence = ragService.getEvidence(id, doc.getId());
            if (evidence != null) ordered.add(new Hit(evidence, null));
        }
        // A reranker may return fewer items than the candidates supplied. For explicit
        // per-paper coverage, keep the best vector candidate for any omitted paper.
        if (coverage && !"vector-fallback".equals(method)) {
            Set<String> rankedPapers = new HashSet<>();
            ordered.forEach(hit -> rankedPapers.add(hit.evidence().docId()));
            for (Document doc : candidates) {
                String id = String.valueOf(doc.getMetadata().get("docId"));
                if (!ids.contains(id) || rankedPapers.contains(id)) continue;
                EvidenceChunk evidence = ragService.getEvidence(id, doc.getId());
                if (evidence != null) {
                    rankedPapers.add(id);
                    ordered.add(new Hit(evidence, null));
                    method = "rerank+vector-coverage";
                }
            }
        }
        // One best hit per paper first, then fill remaining slots by rank.
        List<Hit> chosen = new ArrayList<>();
        Set<String> represented = new HashSet<>();
        for (Hit hit : ordered) if (represented.add(hit.evidence().docId()) && chosen.size() < limit) chosen.add(hit);
        int perPaperLimit = coverage ? Math.max(1, limit / ids.size()) : limit;
        for (Hit hit : ordered) if (chosen.size() < limit && !chosen.contains(hit)
                && chosen.stream().filter(existing -> existing.evidence().docId().equals(hit.evidence().docId())).count() < perPaperLimit)
            chosen.add(hit);
        List<PaperResults> results = new ArrayList<>();
        for (String id : ids) {
            List<Hit> hits = chosen.stream().filter(hit -> id.equals(hit.evidence().docId())).toList();
            results.add(new PaperResults(id, method, hits));
        }
        return results;
    }
}
