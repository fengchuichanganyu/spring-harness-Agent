package com.example.springharness.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class RagRegistryLoadTest {
    @TempDir Path temp;

    @Test
    void corruptRegistryStopsStartupBeforeItCanBeOverwritten() throws Exception {
        Path registry = temp.resolve("document-registry.json");
        Files.writeString(registry, "{broken json");
        RagService rag = new RagService(mock(org.springframework.ai.vectorstore.VectorStore.class),
                mock(org.springframework.ai.transformer.splitter.TokenTextSplitter.class),
                mock(MarkdownTextSplitter.class), mock(ParagraphTextSplitter.class),
                mock(PaperFileStore.class));
        ReflectionTestUtils.setField(rag, "chunkEvidenceFile", temp.resolve("chunk-evidence.json").toString());
        ReflectionTestUtils.setField(rag, "documentRegistryFile", registry.toString());
        ReflectionTestUtils.setField(rag, "documentContentFile", temp.resolve("document-contents.json").toString());

        assertThatThrownBy(rag::loadRegistry).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("document registry");
        org.assertj.core.api.Assertions.assertThat(Files.readString(registry)).isEqualTo("{broken json");
    }
}
