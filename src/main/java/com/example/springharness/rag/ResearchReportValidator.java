package com.example.springharness.rag;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Checks citation identity and page against evidence returned by this request's tool calls. */
public final class ResearchReportValidator {
    private static final List<String> SECTIONS = List.of("研究方法", "主要贡献", "实验结果", "局限性");
    private static final Pattern CITATION = Pattern.compile(
            "\\[docId=([0-9a-f]{8});pageNumber=([1-9][0-9]*);chunkId=([A-Za-z0-9-]+)\\]");
    private static final Pattern CITATION_LIKE = Pattern.compile(
            "\\[[^\\]\\r\\n]*(?:docId|pageNumber|chunkId)[^\\]\\r\\n]*\\]");
    private final RagService ragService;

    public record ValidatedReport(String markdown, List<EvidenceChunk> evidence,
                                  boolean citationSourceVerified) {
        /** Compatibility for existing Java callers; this never verifies a claim's meaning. */
        @Deprecated public boolean verified() { return citationSourceVerified; }
    }

    public ResearchReportValidator(RagService ragService) {
        this.ragService = ragService;
    }

    /** Verify only PDF citations returned by this request's local search tool. */
    public ValidatedReport validateAnswer(String draft, List<String> selectedIds,
                                          List<EvidenceChunk> retrieved) {
        if (draft == null) draft = "";
        Map<String, EvidenceChunk> available = new LinkedHashMap<>();
        if (retrieved != null) for (EvidenceChunk chunk : retrieved) {
            if (selectedIds.contains(chunk.docId())) available.put(chunk.chunkId(), chunk);
        }
        Map<String, EvidenceChunk> verified = new LinkedHashMap<>();
        Matcher matcher = CITATION_LIKE.matcher(draft);
        StringBuffer clean = new StringBuffer();
        while (matcher.find()) {
            String citation = matcher.group();
            Matcher fields = CITATION.matcher(citation);
            EvidenceChunk evidence = null;
            if (fields.matches()) {
                EvidenceChunk candidate = available.get(fields.group(3));
                if (candidate != null && candidate.docId().equals(fields.group(1))
                        && Integer.toString(candidate.pageNumber()).equals(fields.group(2))
                        && candidate.equals(ragService.getEvidence(candidate.docId(), candidate.chunkId()))) {
                    evidence = candidate;
                }
            }
            if (evidence != null) verified.put(evidence.chunkId(), evidence);
            matcher.appendReplacement(clean, Matcher.quoteReplacement(
                    evidence == null ? "[未找到充分证据]" : citation));
        }
        matcher.appendTail(clean);
        return new ValidatedReport(clean.toString(), new ArrayList<>(verified.values()), !verified.isEmpty());
    }

    public ValidatedReport validate(String draft, List<String> selectedIds,
                                    List<EvidenceChunk> retrieved, boolean toolExecuted) {
        if (!toolExecuted || retrieved == null || retrieved.isEmpty() || draft == null || draft.isBlank()) {
            return insufficient();
        }
        Map<String, EvidenceChunk> returned = new LinkedHashMap<>();
        for (EvidenceChunk chunk : retrieved) {
            if (selectedIds.contains(chunk.docId())) returned.put(chunk.chunkId(), chunk);
        }
        Map<String, EvidenceChunk> verified = new LinkedHashMap<>();
        StringBuilder report = new StringBuilder("# 文献分析报告\n\n");
        for (String title : SECTIONS) {
            Pattern heading = Pattern.compile("(?ms)^##\\s*" + title + "\\s*\\R(.*?)(?=^##\\s|\\z)");
            Matcher section = heading.matcher(draft);
            String body = section.find() ? section.group(1).trim() : "";
            Map<String, EvidenceChunk> sectionEvidence = new LinkedHashMap<>();
            boolean valid = !body.isEmpty();
            Matcher citations = CITATION.matcher(body);
            int count = 0;
            while (citations.find()) {
                count++;
                String docId = citations.group(1);
                int page;
                try { page = Integer.parseInt(citations.group(2)); }
                catch (NumberFormatException e) { valid = false; continue; }
                String chunkId = citations.group(3);
                EvidenceChunk expected = returned.get(chunkId);
                EvidenceChunk stored = expected != null && docId.equals(expected.docId())
                        ? ragService.getEvidence(docId, chunkId) : null;
                if (expected == null || stored == null || !selectedIds.contains(docId)
                        || page != expected.pageNumber()
                        || !stored.equals(expected)) {
                    valid = false;
                } else {
                    sectionEvidence.put(chunkId, expected);
                }
            }
            int citationLikeCount = 0;
            Matcher citationLike = CITATION_LIKE.matcher(body);
            while (citationLike.find()) citationLikeCount++;
            if (citationLikeCount != count) valid = false;
            report.append("## ").append(title).append("\n\n");
            if (!valid || count == 0) {
                report.append("未找到充分证据。\n\n");
            } else {
                report.append(body).append("\n\n");
                verified.putAll(sectionEvidence);
            }
        }
        return new ValidatedReport(report.toString(), new ArrayList<>(verified.values()), !verified.isEmpty());
    }

    private static ValidatedReport insufficient() {
        StringBuilder report = new StringBuilder("# 文献分析报告\n\n");
        for (String title : SECTIONS) report.append("## ").append(title).append("\n\n未找到充分证据。\n\n");
        return new ValidatedReport(report.toString(), List.of(), false);
    }
}
