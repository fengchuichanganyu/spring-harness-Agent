package com.example.springharness.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SemanticMemoryFailureTest {
    @TempDir Path temp;

    @Test
    void failedIndexIsVisibleAndSqliteCanBeRepaired() {
        MemoryStore sqlite = new MemoryStore(temp.resolve("memory.db").toString(), false, "");
        sqlite.init();
        MemoryVectorIndex index = mock(MemoryVectorIndex.class);
        when(index.ensureIndexed(any())).thenThrow(new IllegalStateException("Qdrant unavailable"))
                .thenReturn(true);
        MemoryService service = service(sqlite, index);
        assertThatThrownBy(() -> service.remember("preference", "Write concise reports"))
                .isInstanceOf(MemoryIndexException.class)
                .hasMessageContaining("index needs repair");
        assertThat(sqlite.count()).isEqualTo(1);
        assertThat(service.reindexMissing()).isEqualTo(1);
    }

    @Test
    void failedSearchSkipsPromptAndFailedDeleteKeepsSqlite() {
        MemoryStore sqlite = new MemoryStore(temp.resolve("memory.db").toString(), false, "");
        sqlite.init();
        MemoryVectorIndex index = mock(MemoryVectorIndex.class);
        MemoryService service = service(sqlite, index);
        MemoryItem item = service.remember("goal", "Study experimental methods");
        when(index.search(any(), anyInt(), anyDouble()))
                .thenThrow(new IllegalStateException("Qdrant unavailable"));
        assertThat(service.buildMemoryContext("experimental design")).isEmpty();
        doThrow(new IllegalStateException("Qdrant unavailable")).when(index).delete(item.getId());
        assertThatThrownBy(() -> service.delete(item.getId())).hasMessageContaining("Qdrant unavailable");
        assertThat(sqlite.findById(item.getId())).isNotNull();
    }

    private static MemoryService service(MemoryStore sqlite, MemoryVectorIndex index) {
        MemoryService service = new MemoryService(sqlite, null, index);
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "maxItems", 200);
        ReflectionTestUtils.setField(service, "topK", 3);
        ReflectionTestUtils.setField(service, "similarityThreshold", 0.72);
        ReflectionTestUtils.setField(service, "contextMaxChars", 800);
        return service;
    }
}
