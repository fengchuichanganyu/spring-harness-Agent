package com.example.springharness.rag;

import com.example.springharness.service.MultiModelService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RAG 查询预处理器与多轮 Query Rewrite 组件。
 *
 * <p>两层能力：
 * <ol>
 *   <li>零成本确定性预处理（{@link #normalizeForSearch(String)}）：NFC 规范化、折叠空白、剥离无检索价值的
 *       口语/礼貌前后缀，避免稀释向量语义；对本身干净的短词原样透传。</li>
 *   <li>多轮指代消解与改写（{@link #rewriteWithHistory(String, List, String)}）：
 *       检测到多轮上下文中的模糊指代（如“它”“刚才那篇”“该方法”）时：
 *       <ul>
 *         <li>开启 {@code rag.query-rewrite.llm-enabled=true} 时，调用轻量 LLM 结合最近历史生成独立检索问句，
 *             失败时自动降级为规则模式；</li>
 *         <li>默认关闭 LLM 开关时，执行零成本规则上下文补全（从最近历史提取论文名/英文术语/arXiv 编号）。</li>
 *       </ul>
 *   </li>
 * </ol>
 */
@Component
public class QueryRewriter {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriter.class);

    /** 无检索价值的中文口语/礼貌前缀 */
    private static final Pattern FILLER_PREFIX = Pattern.compile(
            "^(?:(?:你好|您好|嗨|哈喽)[，,。！!\\s]*)*"
                    + "(?:(?:请问(?:一下)?|麻烦(?:你|您)?|请(?:你|您)?|能不能|可不可以|可以|能否|"
                    + "我想(?:知道|问(?:一下)?|了解)|帮我|给我|"
                    + "(?:查|查询|找|看|搜|搜索|检索|问|说|讲)一下|告诉我)[，,：:\\s]*)+");

    /** 尾部无检索价值的客套词 */
    private static final Pattern FILLER_SUFFIX = Pattern.compile(
            "[，,。！!？?\\s]*(?:谢谢(?:你|您)?|多谢|感谢(?:你|您)?|辛苦了|拜托了?)[。！!？?\\s]*$");

    /** 多轮模糊指代词（命中且存在历史时触发上下文消解） */
    private static final Pattern COREFERENCE_PATTERN = Pattern.compile(
            "(?iu)(?:它(?:的|们)?|这篇(?:论文|文献|文章)?|该(?:论文|文献|方法|模型|实验)|上述(?:论文|研究|方法|模型)|"
                    + "刚才(?:那篇|提到|说的)|上面(?:那篇|提到)|这两篇|那篇(?:论文|文献)?|这个方法|这个模型|"
                    + "\\b(?:it|its|this paper|that paper|this method|the paper|the method|above)\\b)");

    /** 从历史对话中提取英文学术实体/模型名/arXiv/PDF 文件名 */
    private static final Pattern TECHNICAL_ENTITY = Pattern.compile(
            "(?:arXiv:[0-9]{4}\\.[0-9]{4,5}(?:v\\d+)?|[A-Za-z0-9_.-]+\\.pdf|[A-Z][A-Za-z0-9_-]{2,24})");

    private static final Set<String> ENTITY_STOP_WORDS = Set.of(
            "PDF", "RAG", "LLM", "HTTP", "JSON", "SQL", "API", "URL", "DOC", "ID", "ALL", "NONE", "SELECTED"
    );

    private static final int MAX_REWRITE_CHARS = 300;
    private static final int MAX_HISTORY_TURNS = 4;

    public record RewriteResult(String originalQuery, String rewrittenQuery, boolean changed, String mode) {}

    private final MultiModelService multiModelService;
    private final boolean enabled;
    private final boolean llmEnabled;
    private final String rewriteModel;

    @Autowired
    public QueryRewriter(ObjectProvider<MultiModelService> multiModelServiceProvider,
                         @Value("${rag.query-rewrite.enabled:true}") boolean enabled,
                         @Value("${rag.query-rewrite.llm-enabled:false}") boolean llmEnabled,
                         @Value("${rag.query-rewrite.model:}") String rewriteModel) {
        this(multiModelServiceProvider.getIfAvailable(), enabled, llmEnabled, rewriteModel);
    }

    public QueryRewriter(MultiModelService multiModelService, boolean enabled,
                         boolean llmEnabled, String rewriteModel) {
        this.multiModelService = multiModelService;
        this.enabled = enabled;
        this.llmEnabled = llmEnabled;
        this.rewriteModel = rewriteModel == null ? "" : rewriteModel.trim();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isLlmEnabled() {
        return llmEnabled;
    }

    /**
     * 零成本确定性检索查询清洗：NFC 归一化 + 折叠空白 + 去除口语礼貌前后缀。
     * 对本身干净的短词（如 "methods"、"方法"）原样返回。
     */
    public static String normalizeForSearch(String rawQuery) {
        if (rawQuery == null) {
            return "";
        }
        String normalized = Normalizer.normalize(rawQuery, Normalizer.Form.NFC)
                .replaceAll("[\\p{Cntrl}&&[^\\t\\n\\r]]", "")
                .replaceAll("[\\s\\p{Z}]+", " ")
                .trim();
        if (normalized.isEmpty()) {
            return "";
        }
        String cleaned = FILLER_PREFIX.matcher(normalized).replaceFirst("").trim();
        cleaned = FILLER_SUFFIX.matcher(cleaned).replaceFirst("").trim();
        // 防护底线：避免把极短提问误删空
        if (cleaned.length() < 2) {
            return normalized;
        }
        return cleaned;
    }

    /**
     * 检测问题是否包含依赖上文历史的模糊指代。
     */
    public static boolean hasCoreference(String question) {
        return question != null && !question.isBlank() && COREFERENCE_PATTERN.matcher(question).find();
    }

    /**
     * 结合多轮对话历史执行 Query Rewrite。
     */
    public RewriteResult rewriteWithHistory(String question, List<Message> history, String fallbackModel) {
        if (question == null || question.isBlank()) {
            return new RewriteResult("", "", false, "unchanged");
        }
        String original = question.trim();
        if (!enabled) {
            return new RewriteResult(original, original, false, "disabled");
        }

        String cleaned = normalizeForSearch(original);
        boolean hasHistory = history != null && !history.isEmpty();
        boolean needsCoref = hasHistory && hasCoreference(cleaned);

        if (!needsCoref) {
            boolean changed = !cleaned.equals(original);
            return new RewriteResult(original, cleaned, changed, changed ? "rule-clean" : "unchanged");
        }

        if (llmEnabled && multiModelService != null) {
            String llmRewritten = rewriteByLlm(cleaned, history, fallbackModel);
            if (llmRewritten != null && !llmRewritten.isBlank()) {
                boolean changed = !llmRewritten.equals(original);
                return new RewriteResult(original, llmRewritten, changed, "llm-rewrite");
            }
        }

        // 零成本确定性上下文补全（或 LLM 失败时的安全降级）
        String ruleRewritten = appendHistoryContext(cleaned, history);
        boolean changed = !ruleRewritten.equals(original);
        String mode = (llmEnabled && multiModelService != null)
                ? "fallback"
                : (changed ? "rule-coref" : "unchanged");
        return new RewriteResult(original, ruleRewritten, changed, mode);
    }

    private String rewriteByLlm(String question, List<Message> history, String fallbackModel) {
        try {
            String targetModel = !rewriteModel.isBlank() ? rewriteModel
                    : (fallbackModel == null || fallbackModel.isBlank() ? "qwen-plus" : fallbackModel);
            ChatModel chatModel = multiModelService.getChatModel(targetModel);
            if (chatModel == null) {
                return null;
            }
            String historySnippet = formatRecentHistory(history);
            String sys = "你是科研检索查询改写器。根据最近对话历史，把用户当前包含指代（如“它”“这篇论文”“该方法”）的问题，"
                    + "改写为一句独立、完整、适合向量检索的简洁查询。不要回答问题，不要编造未在历史中出现的事实，"
                    + "只输出改写后的单行查询文本（不超过 120 字）。";
            String user = "【最近对话】\n" + historySnippet + "\n\n【当前问题】\n" + question;
            ChatResponse response = chatModel.call(new Prompt(List.of(
                    new SystemMessage(sys), new UserMessage(user))));
            if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                return null;
            }
            String out = normalizeForSearch(response.getResult().getOutput().getText());
            if (out.length() < 2 || out.length() > MAX_REWRITE_CHARS) {
                return null;
            }
            return out;
        } catch (Exception e) {
            log.warn("Query rewrite LLM call failed; falling back to rule-based rewrite: {}", e.getMessage());
            return null;
        }
    }

    private static String appendHistoryContext(String cleanedQuestion, List<Message> history) {
        Set<String> entities = new LinkedHashSet<>();
        int start = Math.max(0, history.size() - MAX_HISTORY_TURNS);
        for (int i = history.size() - 1; i >= start; i--) {
            String text = history.get(i).getText();
            if (text == null || text.isBlank()) continue;
            Matcher matcher = TECHNICAL_ENTITY.matcher(text);
            while (matcher.find() && entities.size() < 4) {
                String token = matcher.group();
                if (!ENTITY_STOP_WORDS.contains(token.toUpperCase())
                        && !cleanedQuestion.contains(token)) {
                    entities.add(token);
                }
            }
        }
        if (entities.isEmpty()) {
            // 未命中英文实体时，提取最近一条用户提问的精简主题词作为上下文补充
            for (int i = history.size() - 1; i >= start; i--) {
                Message msg = history.get(i);
                if (msg instanceof UserMessage && msg.getText() != null && !msg.getText().isBlank()) {
                    String prior = normalizeForSearch(msg.getText());
                    if (!prior.isBlank() && !prior.equals(cleanedQuestion)) {
                        String snippet = prior.length() > 40 ? prior.substring(0, 40) : prior;
                        String combined = snippet + " " + cleanedQuestion;
                        return combined.length() > MAX_REWRITE_CHARS
                                ? combined.substring(0, MAX_REWRITE_CHARS)
                                : combined;
                    }
                    break;
                }
            }
            return cleanedQuestion;
        }
        String combined = String.join(" ", entities) + " " + cleanedQuestion;
        return combined.length() > MAX_REWRITE_CHARS
                ? combined.substring(0, MAX_REWRITE_CHARS)
                : combined;
    }

    private static String formatRecentHistory(List<Message> history) {
        List<String> lines = new ArrayList<>();
        int start = Math.max(0, history.size() - MAX_HISTORY_TURNS);
        for (int i = start; i < history.size(); i++) {
            Message m = history.get(i);
            String role = m instanceof UserMessage ? "User" : "Assistant";
            String text = m.getText() == null ? "" : m.getText().replaceAll("\\s+", " ").trim();
            if (text.length() > 200) {
                text = text.substring(0, 200) + "…";
            }
            lines.add(role + ": " + text);
        }
        return String.join("\n", lines);
    }
}
