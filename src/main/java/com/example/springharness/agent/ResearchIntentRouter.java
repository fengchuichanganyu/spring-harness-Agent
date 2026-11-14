package com.example.springharness.agent;

import java.util.Locale;
import java.util.regex.Pattern;

/** Conservative, request-local routing. A selected PDF alone never changes a general question. */
public final class ResearchIntentRouter {
    public enum Intent { GENERAL_CONCEPT, GENERAL_QA, LOCAL_PAPER_QA, LOCAL_PAPER_ANALYSIS,
        LOCAL_PAPER_COMPARE, EXTERNAL_PAPER_SEARCH, HYBRID_RESEARCH, MEMORY_SAVE, MEMORY_QUERY }

    private static final Pattern TERM = Pattern.compile("(?iu)^(?:什么是|解释(?:一下)?|介绍(?:一下)?)?\\s*(?:PPO|MCP|RAG|ReAct|Rerank|Transformer)[？?。\\s]*$");
    private static final Pattern ACRONYM = Pattern.compile("^[A-Z][A-Z0-9+.-]{1,12}[？?。\\s]*$");
    private ResearchIntentRouter() {}

    public static Intent classify(String question) {
        String q = question == null ? "" : question.trim();
        String lower = q.toLowerCase(Locale.ROOT);
        boolean local = lower.matches("(?s).*(上传|所选|选中|这篇|这两篇|这些|我的|本地).*(论文|文献|pdf).*");
        boolean external = lower.matches("(?s).*(arxiv|最新论文|最新文献|近期研究|外部论文|外部文献|相关研究).*")
                || (!local && lower.matches("(?s).*(搜索|查找|检索).*(论文|文献|研究).*"));
        if (TERM.matcher(q).matches() || ACRONYM.matcher(q).matches()) return Intent.GENERAL_CONCEPT;
        if (q.matches("(?s).*(怎么|如何).*(上传|选择|删除).*(论文|文献|[Pp][Dd][Ff]).*")) return Intent.GENERAL_QA;
        if (q.matches("(?s)^(请)?记住(?:我|：|:|，|,|\\s).*")) return Intent.MEMORY_SAVE;
        if (q.matches("(?s).*(你记得|还记得|我之前说过|我的长期目标|我的哪些偏好|我的回答偏好).*")) return Intent.MEMORY_QUERY;
        if (local && external) return Intent.HYBRID_RESEARCH;
        if (external) return Intent.EXTERNAL_PAPER_SEARCH;
        if (local) {
            if (q.matches("(?s).*(比较|对比|区别|异同|联系|这两篇|多篇).*")) return Intent.LOCAL_PAPER_COMPARE;
            if (q.matches("(?s).*(总结|分析|概述|介绍|研究方法|主要贡献|创新点|实验|局限|整篇|全文).*"))
                return Intent.LOCAL_PAPER_ANALYSIS;
            return Intent.LOCAL_PAPER_QA;
        }
        return Intent.GENERAL_QA;
    }

    public static boolean needsLocal(Intent intent) {
        return intent == Intent.LOCAL_PAPER_QA || intent == Intent.LOCAL_PAPER_ANALYSIS
                || intent == Intent.LOCAL_PAPER_COMPARE || intent == Intent.HYBRID_RESEARCH;
    }

    public static boolean broad(Intent intent) {
        return intent == Intent.LOCAL_PAPER_ANALYSIS || intent == Intent.LOCAL_PAPER_COMPARE
                || intent == Intent.HYBRID_RESEARCH;
    }
}
