package com.example.springharness.agent;

import com.example.springharness.memory.MemoryItem;
import com.example.springharness.memory.MemoryService;
import com.example.springharness.memory.MemoryStore;
import com.example.springharness.memory.MemoryVectorIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Memory tool behaviour: semantic query, authoritative category list and explicit save. */
class ResearchMemoryToolsTest {
    @TempDir
    Path temp;

    private static MemoryService service(MemoryStore store, MemoryVectorIndex index) {
        MemoryService service = new MemoryService(store, null, index);
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "maxItems", 200);
        ReflectionTestUtils.setField(service, "topK", 5);
        ReflectionTestUtils.setField(service, "similarityThreshold", 0.43);
        return service;
    }

    private static MemoryItem item(String id, String category, String content) {
        MemoryItem item = new MemoryItem();
        item.setId(id);
        item.setCategory(category);
        item.setContent(content);
        return item;
    }

    @Test
    void queryModeUsesSemanticRetrieveAndKeepsAccessCounting() {
        MemoryStore store = mock(MemoryStore.class);
        when(store.search(anyList(), eq(3))).thenReturn(List.of(item("m1", "preference", "简洁回答")));
        MemoryService service = service(store, null);

        var response = ResearchMemoryTools.search(service)
                .apply(new ResearchMemoryTools.SearchRequest("我的偏好", null, 3));

        assertEquals(List.of(new ResearchMemoryTools.MemoryFact("preference", "简洁回答")),
                response.memories());
        assertTrue(response.message().contains("不能作为论文证据"));
        verify(store).search(anyList(), eq(3));
        verify(store).incrementAccess("m1");
        verify(store, never()).listAll();
    }

    @Test
    void queryModeClampsTopKAndRejectsBlankQuery() {
        MemoryStore store = mock(MemoryStore.class);
        when(store.search(anyList(), anyInt())).thenReturn(List.of());
        MemoryService service = service(store, null);

        ResearchMemoryTools.search(service).apply(new ResearchMemoryTools.SearchRequest("偏好", null, 99));
        ResearchMemoryTools.search(service).apply(new ResearchMemoryTools.SearchRequest("偏好", null, 0));

        verify(store).search(anyList(), eq(5));
        verify(store).search(anyList(), eq(1));
        assertThrows(IllegalArgumentException.class, () -> ResearchMemoryTools.search(service)
                .apply(new ResearchMemoryTools.SearchRequest(" ", null, 3)));
    }

    @Test
    void categoryModeUsesAuthoritativeListWithoutSemanticRetrieveOrAccessCount() {
        MemoryStore store = mock(MemoryStore.class);
        when(store.listAll()).thenReturn(List.of(
                item("m1", "goal", "完成论文复现"),
                item("m2", "fact", "常住上海")));
        MemoryService service = service(store, null);

        var response = ResearchMemoryTools.search(service)
                .apply(new ResearchMemoryTools.SearchRequest(null, "goal", 5));

        assertEquals(List.of(new ResearchMemoryTools.MemoryFact("goal", "完成论文复现")),
                response.memories());
        verify(store).listAll();
        verify(store, never()).search(anyList(), anyInt());
        verify(store, never()).incrementAccess(anyString());
    }

    @Test
    void unsupportedCategoryIsRejectedBeforeTouchingTheStore() {
        MemoryStore store = mock(MemoryStore.class);
        MemoryService service = service(store, null);

        assertThrows(IllegalArgumentException.class, () -> ResearchMemoryTools.search(service)
                .apply(new ResearchMemoryTools.SearchRequest(null, "unknown", 3)));
        verifyNoInteractions(store);
    }

    @Test
    void unauthorisedSaveIsRejectedBeforeAnyWrite() {
        MemoryStore store = mock(MemoryStore.class);
        MemoryService service = service(store, null);

        assertThrows(IllegalStateException.class, () -> ResearchMemoryTools.save(service, false)
                .apply(new ResearchMemoryTools.SaveRequest("preference", "简洁回答")));
        verifyNoInteractions(store);
    }

    @Test
    void authorisedSavePersistsToTemporarySqlite() {
        MemoryStore store = new MemoryStore(temp.resolve("memory.db").toString(), false, "");
        store.init();
        MemoryVectorIndex index = mock(MemoryVectorIndex.class);
        MemoryService service = service(store, index);

        var response = ResearchMemoryTools.save(service, true)
                .apply(new ResearchMemoryTools.SaveRequest("fact", "我是gyl"));

        assertTrue(response.saved());
        MemoryItem stored = store.findByContent("我是gyl");
        assertNotNull(stored);
        assertEquals("fact", stored.getCategory());
        assertEquals("manual", stored.getSource());
        verify(index).ensureIndexed(any(MemoryItem.class));
    }

    @Test
    void duplicateSaveReturnsCanonicalExistingFields() {
        MemoryStore store = new MemoryStore(temp.resolve("memory-duplicate.db").toString(), false, "");
        store.init();
        MemoryVectorIndex index = mock(MemoryVectorIndex.class);
        MemoryService service = service(store, index);

        var first = ResearchMemoryTools.save(service, true)
                .apply(new ResearchMemoryTools.SaveRequest("fact", "用户希望被称为 gyl"));
        var second = ResearchMemoryTools.save(service, true)
                .apply(new ResearchMemoryTools.SaveRequest("preference", "用户希望被称为 gyl"));

        assertEquals("fact", first.category());
        assertEquals("fact", second.category());
        assertEquals("用户希望被称为 gyl", second.content());
        assertTrue(second.saved());
        assertEquals(1, store.count());
        verify(index, times(2)).ensureIndexed(any(MemoryItem.class));
    }

    @Test
    void authorisedSaveStillWritesSqliteAndIndexesTheMemory() {
        MemoryStore store = mock(MemoryStore.class);
        MemoryVectorIndex index = mock(MemoryVectorIndex.class);
        when(store.findByContent("简洁回答")).thenReturn(null);
        when(store.count()).thenReturn(0);
        MemoryService service = service(store, index);

        var response = ResearchMemoryTools.save(service, true)
                .apply(new ResearchMemoryTools.SaveRequest("preference", "简洁回答"));

        assertTrue(response.saved());
        assertEquals("preference", response.category());
        verify(store).insert(any(MemoryItem.class));
        verify(index).ensureIndexed(any(MemoryItem.class));
    }
}
