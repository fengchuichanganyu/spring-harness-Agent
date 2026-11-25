package com.example.springharness.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ParagraphTextSplitterTest {

    @Test
    void addsOverlapTailBetweenAdjacentChineseParagraphs() {
        ParagraphTextSplitter splitter = new ParagraphTextSplitter(800, 20, 20);
        String p1 = "本文提出了一种基于深度学习的视觉目标跟踪方法，并在多个公开基准数据集上验证了其高精度表现。";
        String p2 = "该方法通过引入动态注意力机制，进一步降低了遮挡场景下的跟踪漂移问题，显著提升了鲁棒性。";

        List<String> chunks = splitter.splitText(p1 + "\n\n" + p2);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0)).isEqualTo(p1);
        assertThat(chunks.get(1))
                .startsWith(p1.substring(p1.length() - 20))
                .endsWith(p2);
    }

    @Test
    void alignsEnglishOverlapToWordBoundaryWithoutSplittingWords() {
        ParagraphTextSplitter splitter = new ParagraphTextSplitter(800, 20, 22);
        // Last 22 chars of p1 would start in the middle of "representation": "entation for tracking."
        String p1 = "Our architecture learns a compact visual representation for tracking.";
        String p2 = "Experimental results on LaSOT confirm consistent gains across challenging sequences.";

        List<String> chunks = splitter.splitText(p1 + "\n\n" + p2);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(1))
                .startsWith("for tracking.\n" + p2)
                .doesNotContain("entation for tracking.");
    }

    @Test
    void disablesOverlapWhenOverlapCharsIsZero() {
        ParagraphTextSplitter splitter = new ParagraphTextSplitter(800, 20, 0);
        String p1 = "First paragraph with enough characters to stay as an independent chunk.";
        String p2 = "Second paragraph with enough characters to stay as an independent chunk.";

        List<String> chunks = splitter.splitText(p1 + "\n\n" + p2);

        assertThat(chunks).containsExactly(p1, p2);
    }

    @Test
    void mergesShortParagraphBeforeApplyingOverlap() {
        ParagraphTextSplitter splitter = new ParagraphTextSplitter(800, 40, 15);
        String p1 = "First substantial paragraph describing the experimental baseline setup in detail.";
        String shortPara = "Short note.";
        String p3 = "Third substantial paragraph explaining the ablation study and final conclusion.";

        List<String> chunks = splitter.splitText(p1 + "\n\n" + shortPara + "\n\n" + p3);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0)).isEqualTo(p1 + "\n\n" + shortPara);
        assertThat(chunks.get(1)).startsWith("Short note.\n" + p3);
    }

    @Test
    void stripsDanglingChinesePunctuationAtOverlapBoundary() {
        String p1 = "第一句阐述背景问题，包含较长的实验环境说明，最后说明关键结论。后续补充细节如下";
        String p2 = "第二段基于上述细节展开消融实验，并给出完整的定量对比表格与误差分析。";
        // "。后续补充细节如下" is 9 chars; overlap=9 starts right on '。'
        ParagraphTextSplitter splitter = new ParagraphTextSplitter(800, 20, 9);

        List<String> chunks = splitter.splitText(p1 + "\n\n" + p2);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(1)).startsWith("后续补充细节如下\n" + p2);
    }

    @Test
    void handlesBlankAndSingleParagraphGracefully() {
        ParagraphTextSplitter splitter = new ParagraphTextSplitter();
        assertThat(splitter.splitText("")).isEmpty();
        assertThat(splitter.splitText("   \n\n  ")).isEmpty();

        String single = "Only one paragraph exists in this document.";
        assertThat(splitter.splitText(single)).containsExactly(single);
        assertThat(splitter.getMaxChunkTokens()).isEqualTo(800);
        assertThat(splitter.getMinChunkChars()).isEqualTo(100);
        assertThat(splitter.getOverlapChars()).isEqualTo(60);
    }

    @Test
    void ragConfigWiresCustomChunkParameters() {
        ParagraphTextSplitter splitter = new RagConfig().paragraphTextSplitter(600, 80, 45);
        assertThat(splitter.getMaxChunkTokens()).isEqualTo(600);
        assertThat(splitter.getMinChunkChars()).isEqualTo(80);
        assertThat(splitter.getOverlapChars()).isEqualTo(45);
    }
}
