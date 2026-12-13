package org.unreal.modelrouter.router.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link TagsHeaderConfigStore} 测试（issue #1776）.
 *
 * <p>覆盖：无记录、正常记录、文件存储把值序列化成字符串时的容错、结构不完整、
 * 写入内容形状。</p>
 */
@DisplayName("TagsHeaderConfigStore 测试")
class TagsHeaderConfigStoreTest {

    @Test
    @DisplayName("没有持久化记录时返回空，调用方继续用 yml 值")
    void loadReturnsEmptyWhenAbsent() {
        final StoreManager storeManager = mock(StoreManager.class);
        when(storeManager.getConfig(TagsHeaderConfigStore.STORE_KEY)).thenReturn(null);

        assertTrue(new TagsHeaderConfigStore(storeManager).load().isEmpty());
    }

    @Test
    @DisplayName("正常记录还原为快照")
    void loadReturnsSnapshot() {
        final StoreManager storeManager = mock(StoreManager.class);
        when(storeManager.getConfig(TagsHeaderConfigStore.STORE_KEY)).thenReturn(sample(false, "app-", 123L, "admin"));

        final Optional<TagsHeaderConfigStore.Snapshot> snapshot = new TagsHeaderConfigStore(storeManager).load();

        assertTrue(snapshot.isPresent());
        assertFalse(snapshot.get().enabled());
        assertEquals("app-", snapshot.get().allowedPrefix());
        assertEquals(123L, snapshot.get().updatedAt());
        assertEquals("admin", snapshot.get().updatedBy());
    }

    @Test
    @DisplayName("文件存储把布尔/时间序列化成字符串时仍能解析")
    void loadToleratesStringEncodedValues() {
        final StoreManager storeManager = mock(StoreManager.class);
        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("enabled", "true");
        raw.put("allowedPrefix", "x-");
        raw.put("updatedAt", "456");
        raw.put("updatedBy", "admin");
        when(storeManager.getConfig(TagsHeaderConfigStore.STORE_KEY)).thenReturn(raw);

        final TagsHeaderConfigStore.Snapshot snapshot = new TagsHeaderConfigStore(storeManager).load().orElseThrow();

        assertTrue(snapshot.enabled());
        assertEquals(456L, snapshot.updatedAt());
    }

    @Test
    @DisplayName("结构不完整时按未持久化处理，不用半个配置覆盖 yml")
    void loadReturnsEmptyWhenIncomplete() {
        final StoreManager storeManager = mock(StoreManager.class);
        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("enabled", true);
        when(storeManager.getConfig(TagsHeaderConfigStore.STORE_KEY)).thenReturn(raw);

        assertTrue(new TagsHeaderConfigStore(storeManager).load().isEmpty());
    }

    @Test
    @DisplayName("写入内容包含 enabled/allowedPrefix/updatedAt/updatedBy")
    void saveWritesExpectedShape() {
        final StoreManager storeManager = mock(StoreManager.class);
        final TagsHeaderConfigStore store = new TagsHeaderConfigStore(storeManager);

        final TagsHeaderConfigStore.Snapshot snapshot = store.save(true, "", "admin");

        final Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("enabled", true);
        expected.put("allowedPrefix", "");
        expected.put("updatedAt", snapshot.updatedAt());
        expected.put("updatedBy", "admin");
        verify(storeManager).saveConfig(eq(TagsHeaderConfigStore.STORE_KEY), eq(expected));
        assertTrue(snapshot.updatedAt() > 0L);
        assertEquals("", snapshot.allowedPrefix());
    }

    private static Map<String, Object> sample(final boolean enabled, final String prefix,
                                              final long updatedAt, final String updatedBy) {
        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("enabled", enabled);
        raw.put("allowedPrefix", prefix);
        raw.put("updatedAt", updatedAt);
        raw.put("updatedBy", updatedBy);
        return raw;
    }
}
