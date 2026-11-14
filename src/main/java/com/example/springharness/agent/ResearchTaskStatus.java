package com.example.springharness.agent;

import com.example.springharness.rag.ResearchReportValidator;
import com.example.springharness.tool.SearchPapersTool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Request-local research outcome. This checks report structure and citation identity, not factual entailment. */
public record ResearchTaskStatus(String status, int targetCount, List<String> retrievedDocIds,
        List<String> completedDocIds, List<String> insufficientEvidenceDocIds,
        List<String> failedDocIds, List<String> uncoveredDocIds, Map<String, String> reasons) {
    private static final List<String> REQUIRED_SECTIONS = List.of("研究方法", "主要贡献", "实验结果", "局限性");
    private static final Pattern PAPER_HEADING = Pattern.compile("(?m)^##\\s+论文\\s+docId=([0-9a-f]{8})\\s*$");
    private static final Pattern SECTION_HEADING = Pattern.compile("(?m)^###\\s+(研究方法|主要贡献|实验结果|局限性)\\s*$");

    public static ResearchTaskStatus calculate(String draft, List<String> targets,
            SearchPapersTool tool, ResearchReportValidator validator) {
        Set<String> retrieved = Set.copyOf(tool.retrievedDocIds());
        Set<String> attempted = Set.copyOf(tool.attemptedDocIds());
        Set<String> searchFailed = Set.copyOf(tool.failedDocIds());
        List<String> completed = new ArrayList<>();
        List<String> insufficient = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<String> uncovered = new ArrayList<>();
        Map<String, String> reasons = new LinkedHashMap<>();
        for (String id : targets) {
            if (searchFailed.contains(id)) {
                failed.add(id);
                reasons.put(id, "检索服务失败");
            } else if (!retrieved.contains(id)) {
                if (attempted.contains(id)) {
                    insufficient.add(id);
                    reasons.put(id, "已检索但没有可回查证据");
                } else {
                    uncovered.add(id);
                    reasons.put(id, "尚未逐篇检索");
                }
            } else {
                String result = reviewPaper(draft, id, tool, validator);
                switch (result) {
                    case "complete" -> completed.add(id);
                    case "insufficient" -> {
                        insufficient.add(id);
                        reasons.put(id, "结构化分析声明证据不足");
                    }
                    default -> {
                        failed.add(id);
                        reasons.put(id, "缺少完整的逐篇结构化分析或引用来源校验失败");
                    }
                }
            }
        }
        String outcome = completed.size() == targets.size() && !targets.isEmpty() ? "complete"
                : completed.isEmpty() ? "failed" : "partial";
        return new ResearchTaskStatus(outcome, targets.size(), tool.retrievedDocIds(),
                List.copyOf(completed), List.copyOf(insufficient), List.copyOf(failed),
                List.copyOf(uncovered), Map.copyOf(reasons));
    }

    private static String reviewPaper(String draft, String id, SearchPapersTool tool,
            ResearchReportValidator validator) {
        if (draft == null || draft.isBlank()) return "failed";
        Matcher papers = PAPER_HEADING.matcher(draft);
        int start = -1;
        int end = draft.length();
        int occurrences = 0;
        while (papers.find()) {
            if (start >= 0 && end == draft.length()) end = papers.start();
            if (id.equals(papers.group(1))) { start = papers.end(); occurrences++; end = draft.length(); }
        }
        if (occurrences != 1) return "failed";
        String block = draft.substring(start, end);
        Matcher headings = SECTION_HEADING.matcher(block);
        Map<String, String> sections = new LinkedHashMap<>();
        String previous = null;
        int bodyStart = 0;
        while (headings.find()) {
            if (previous != null && sections.putIfAbsent(previous, block.substring(bodyStart, headings.start()).trim()) != null)
                return "failed";
            previous = headings.group(1);
            bodyStart = headings.end();
        }
        if (previous != null && sections.putIfAbsent(previous, block.substring(bodyStart).trim()) != null)
            return "failed";
        if (sections.size() != REQUIRED_SECTIONS.size()) return "failed";
        boolean insufficient = false;
        for (String title : REQUIRED_SECTIONS) {
            String body = sections.get(title);
            if (body == null || body.isBlank()) return "failed";
            if (body.contains("未找到充分证据")) {
                insufficient = true;
                continue;
            }
            var checked = validator.validateAnswer(body, List.of(id), tool.returnedEvidence());
            if (!checked.citationSourceVerified() || !checked.markdown().equals(body)) return "failed";
        }
        return insufficient ? "insufficient" : "complete";
    }

    public String summaryMarkdown() {
        String label = switch (status) {
            case "complete" -> "完成";
            case "partial" -> "部分完成";
            default -> "失败";
        };
        StringBuilder summary = new StringBuilder("\n\n### 研究任务状态（服务端计算，仅校验引用来源身份）\n\n")
                .append(label).append("（").append(status).append("） · 目标 ").append(targetCount)
                .append(" 篇；已检索 ").append(retrievedDocIds.size()).append(" 篇；已完成 ")
                .append(completedDocIds.size()).append(" 篇；证据不足 ")
                .append(insufficientEvidenceDocIds.size()).append(" 篇；失败 ").append(failedDocIds.size())
                .append(" 篇；未覆盖 ").append(uncoveredDocIds.size()).append(" 篇。");
        if (!reasons.isEmpty()) {
            summary.append("\n\n未完成原因：\n\n");
            reasons.forEach((id, reason) -> summary.append("- ").append(id).append("：").append(reason).append("\n"));
        }
        return summary.toString();
    }
}
