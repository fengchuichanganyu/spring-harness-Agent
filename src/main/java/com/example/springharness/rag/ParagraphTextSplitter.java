package com.example.springharness.rag;

import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TextSplitter;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;

import java.util.ArrayList;
import java.util.List;

/**
 * 段落切分器：按空行（连续两个以上换行）分段，并在相邻块之间保留滑动窗口重叠。
 *
 * 切分规则：
 * 1. 按空行（\n\n 或更多）将文本分成多个段落
 * 2. 过短的段落（小于 minChunkChars）会合并到前一段
 * 3. 如果单个段落超过 maxChunkTokens，用 TokenTextSplitter 二次切分
 * 4. 当 overlapChars > 0 时，从前一块末尾提取最多 overlapChars 字符作为后一块前缀，
 *    自动避开英文单词中间截断，防止相邻 chunk 边界语义断裂
 *
 * 适用于 PDF、DOC 等按段落组织的文档。
 */
public class ParagraphTextSplitter extends TextSplitter {

    private final int maxChunkTokens;
    private final int minChunkChars;
    private final int overlapChars;
    private final TokenTextSplitter fallbackSplitter;

    public ParagraphTextSplitter() {
        this(800, 100, 60);
    }

    public ParagraphTextSplitter(int maxChunkTokens, int minChunkChars) {
        this(maxChunkTokens, minChunkChars, 60);
    }

    public ParagraphTextSplitter(int maxChunkTokens, int minChunkChars, int overlapChars) {
        this.maxChunkTokens = Math.max(1, maxChunkTokens);
        this.minChunkChars = Math.max(0, minChunkChars);
        this.overlapChars = Math.max(0, overlapChars);
        this.fallbackSplitter = new TokenTextSplitter();
    }

    public int getMaxChunkTokens() {
        return maxChunkTokens;
    }

    public int getMinChunkChars() {
        return minChunkChars;
    }

    public int getOverlapChars() {
        return overlapChars;
    }

    @Override
    protected List<String> splitText(String text) {
        List<String> rawChunks = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return rawChunks;
        }

        String[] paragraphs = text.split("\\n\\s*\\n", -1);
        StringBuilder merged = new StringBuilder();

        for (String para : paragraphs) {
            String trimmed = para.trim();
            if (trimmed.isEmpty()) {
                continue;
            }

            if (trimmed.length() < minChunkChars && merged.length() > 0) {
                merged.append("\n\n").append(trimmed);
            } else {
                if (merged.length() > 0) {
                    addParagraph(rawChunks, merged.toString());
                }
                merged = new StringBuilder(trimmed);
            }
        }

        if (merged.length() > 0) {
            addParagraph(rawChunks, merged.toString());
        }

        if (overlapChars <= 0 || rawChunks.size() <= 1) {
            return rawChunks;
        }

        List<String> result = new ArrayList<>(rawChunks.size());
        for (int i = 0; i < rawChunks.size(); i++) {
            String current = rawChunks.get(i);
            if (i > 0) {
                String prefix = extractOverlapTail(rawChunks.get(i - 1));
                if (!prefix.isEmpty() && !current.startsWith(prefix)) {
                    current = prefix + "\n" + current;
                }
            }
            result.add(current);
        }

        return result;
    }

    /**
     * 提取前一块末尾的重叠文本：
     * 1. 若截断位置落在英文单词/数字中间，向后对齐到词边界，避免残缺英文词；
     * 2. 跳过截断处残留的前导句末标点与空白（如 ".\n\n"、"。"），保持重叠前缀整洁。
     */
    private String extractOverlapTail(String prev) {
        if (prev == null || prev.isBlank()) {
            return "";
        }
        String trimmed = prev.stripTrailing();
        if (trimmed.length() <= overlapChars) {
            return trimmed.stripLeading();
        }
        int start = trimmed.length() - overlapChars;
        int aligned = start;
        if (aligned > 0 && isAsciiWordChar(trimmed.charAt(aligned - 1)) && isAsciiWordChar(trimmed.charAt(aligned))) {
            while (aligned < trimmed.length() && isAsciiWordChar(trimmed.charAt(aligned))) {
                aligned++;
            }
        }
        while (aligned < trimmed.length()
                && (Character.isWhitespace(trimmed.charAt(aligned)) || isLeadingBoundaryPunctuation(trimmed.charAt(aligned)))) {
            aligned++;
        }
        if (aligned < trimmed.length()) {
            start = aligned;
        }
        return trimmed.substring(start).stripLeading();
    }

    private static boolean isLeadingBoundaryPunctuation(char c) {
        return ".,;:!?)]}。，；：！？、）】》」』".indexOf(c) >= 0;
    }

    private static boolean isAsciiWordChar(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '-';
    }

    private void addParagraph(List<String> result, String content) {
        int estimatedTokens = estimateTokens(content);

        if (estimatedTokens <= maxChunkTokens) {
            result.add(content);
        } else {
            List<String> subChunks = splitWithFallback(content);
            result.addAll(subChunks);
        }
    }

    /**
     * 用 TokenTextSplitter 二次切分（通过 apply 方法，因为 splitText 是 protected）。
     */
    private List<String> splitWithFallback(String content) {
        List<Document> docs = fallbackSplitter.apply(List.of(new Document(content)));
        return docs.stream().map(Document::getText).toList();
    }

    private int estimateTokens(String text) {
        int chineseChars = 0;
        int otherChars = 0;
        for (char c : text.toCharArray()) {
            if (c >= 0x4E00 && c <= 0x9FFF) {
                chineseChars++;
            } else {
                otherChars++;
            }
        }
        return (int) (chineseChars / 1.5 + otherChars / 4.0);
    }
}
