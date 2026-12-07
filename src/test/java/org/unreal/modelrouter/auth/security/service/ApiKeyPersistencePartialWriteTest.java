package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.model.UsageStatistics;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;

/**
 * #1262：管理面与批量操作改成「按 keyHash 的增量写回」。
 *
 * <p>此前的 {@code saveApiKeysToStore(cache)} 用本副本缓存的整份快照覆盖存储文档，多副本下会把
 * 兄弟副本在同一窗口内做的**任何**变更（包括与本次操作无关的禁用 / 删除）一起回滚掉。
 * 本用例守护新语义：只有被点名的条目以本副本为准，其余条目一律沿用存储版本。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.3
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("按 keyHash 的增量写回（#1262）")
class ApiKeyPersistencePartialWriteTest {

    private static final String STORE_KEY = "security.api-keys";

    @Mock
    private StoreManager storeManager;

    private ApiKeyPersistenceService service;

    /** 当前存储文档与最近一次写回结果（模拟 storeManager.updateConfig 的读-改-写）。 */
    private Map<String, Object> currentConfig;
    private Map<String, Object> saved;

    @BeforeEach
    void setUp() {
        service = new ApiKeyPersistenceService(
                storeManager, org.unreal.modelrouter.common.util.JacksonHelper.createNewObjectMapper());
        doAnswer(invocation -> {
            final UnaryOperator<Map<String, Object>> mutator = invocation.getArgument(1);
            final Map<String, Object> updated = mutator.apply(currentConfig);
            currentConfig = updated == null ? new HashMap<>() : updated;
            saved = currentConfig;
            return null;
        }).when(storeManager).updateConfig(eq(STORE_KEY), any(UnaryOperator.class));
    }

    @Test
    @DisplayName("PWR-1262-001 只写目标条目，兄弟副本刚改的无关条目保持存储版本")
    void onlyTargetEntryIsWritten() {
        givenStored(List.of(
                apiKeyAsStoredMap("hash-a", "key-a", 10L, true, null),
                // 兄弟副本刚把这个 Key 禁用了，本副本缓存里还是 enabled=true
                apiKeyAsStoredMap("hash-b", "key-b", 5L, false, null)));

        final Map<String, ApiKey> cache = new ConcurrentHashMap<>();
        cache.put("hash-a", apiKey("key-a", "hash-a", 42L, true));
        cache.put("hash-b", apiKey("key-b", "hash-b", 0L, true));

        service.upsertApiKeys(cache, List.of("hash-a"));

        final List<?> saved = capturedSaved();
        assertEquals(2, saved.size(), "两条都要在，实际: " + saved);
        assertEquals(42L, tokensOf(saved, "hash-a"), "目标条目用本副本的值");
        assertEquals(false, enabledOf(saved, "hash-b"),
                "非目标条目必须沿用存储版本：兄弟副本的禁用不能被本副本的陈旧快照复活");
        assertEquals(5L, tokensOf(saved, "hash-b"), "非目标条目的用量也不能被覆盖");
    }

    @Test
    @DisplayName("PWR-1262-002 目标条目在本副本已删除时，存储里也要移除")
    void locallyRemovedTargetIsDropped() {
        givenStored(List.of(
                apiKeyAsStoredMap("hash-a", "key-a", 10L, true, null),
                apiKeyAsStoredMap("hash-b", "key-b", 5L, true, null)));

        final Map<String, ApiKey> cache = new ConcurrentHashMap<>();
        cache.put("hash-b", apiKey("key-b", "hash-b", 0L, true));

        service.upsertApiKeys(cache, List.of("hash-a"));

        final List<?> saved = capturedSaved();
        assertEquals(1, saved.size(), "被删的那条不能留下，实际: " + saved);
        assertNull(findByHash(saved, "hash-a"), "hash-a 已从缓存删除，存储里也不该再有");
        assertNotNull(findByHash(saved, "hash-b"), "无关条目要保留");
    }

    @Test
    @DisplayName("PWR-1262-003 存储里没有的目标条目作为新增写入")
    void newTargetIsAppended() {
        givenStored(List.of(apiKeyAsStoredMap("hash-b", "key-b", 5L, true, null)));

        final Map<String, ApiKey> cache = new ConcurrentHashMap<>();
        cache.put("hash-b", apiKey("key-b", "hash-b", 0L, true));
        cache.put("hash-new", apiKey("key-new", "hash-new", 7L, true));

        service.upsertApiKeys(cache, List.of("hash-new"));

        final List<?> saved = capturedSaved();
        assertEquals(2, saved.size(), "新增一条，实际: " + saved);
        assertEquals(7L, tokensOf(saved, "hash-new"));
        assertEquals(5L, tokensOf(saved, "hash-b"), "无关条目仍是存储版本");
    }

    @Test
    @DisplayName("PWR-1262-004 删除只剔除目标条目")
    void removeOnlyTouchesTargets() {
        givenStored(List.of(
                apiKeyAsStoredMap("hash-a", "key-a", 10L, true, null),
                apiKeyAsStoredMap("hash-b", "key-b", 5L, true, null)));

        service.removeApiKeys(List.of("hash-a"));

        final List<?> saved = capturedSaved();
        assertEquals(1, saved.size(), "只删一条，实际: " + saved);
        assertNull(findByHash(saved, "hash-a"));
        assertNotNull(findByHash(saved, "hash-b"));
    }

    @Test
    @DisplayName("PWR-1262-005 要删的条目本来就不在存储里时文档内容保持不变")
    void removeSkipsWriteWhenNothingMatched() {
        givenStored(List.of(apiKeyAsStoredMap("hash-b", "key-b", 5L, true, null)));

        service.removeApiKeys(List.of("hash-a"));

        final List<?> after = capturedSaved();
        assertEquals(1, after.size(), "没有匹配项时不应删掉任何条目，实际: " + after);
        assertNotNull(findByHash(after, "hash-b"));
    }

    // ---------- 夹具 ----------

    private void givenStored(final List<Map<String, Object>> storedKeys) {
        final Map<String, Object> config = new HashMap<>();
        config.put(ApiKeyPersistenceService.STORE_API_KEYS, new ArrayList<>(storedKeys));
        currentConfig = config;
        lenient().when(storeManager.getConfig(STORE_KEY)).thenAnswer(invocation -> currentConfig);
    }

    private List<?> capturedSaved() {
        assertNotNull(saved, "updateConfig 的 mutator 必须被执行");
        final Object value = saved.get(ApiKeyPersistenceService.STORE_API_KEYS);
        assertNotNull(value, "写回文档里必须有 Key 列表");
        return (List<?>) value;
    }

    private static ApiKey toApiKey(final Object item) {
        return item instanceof ApiKey apiKey
                ? apiKey
                : org.unreal.modelrouter.common.util.JacksonHelper.createNewObjectMapper()
                        .convertValue(item, ApiKey.class);
    }

    private static Object findByHash(final List<?> saved, final String keyHash) {
        for (final Object item : saved) {
            if (keyHash.equals(toApiKey(item).getKeyHash())) {
                return item;
            }
        }
        return null;
    }

    private static long tokensOf(final List<?> saved, final String keyHash) {
        final Object found = findByHash(saved, keyHash);
        if (found == null) {
            return -1L;
        }
        return toApiKey(found).getUsage().getDailyTokenUsage()
                .values().stream().mapToLong(Long::longValue).sum();
    }

    private static Object enabledOf(final List<?> saved, final String keyHash) {
        final Object found = findByHash(saved, keyHash);
        return found == null ? null : toApiKey(found).isEnabled();
    }

    private static ApiKey apiKey(final String keyId, final String keyHash, final long tokens, final boolean enabled) {
        final ApiKey apiKey = new ApiKey();
        apiKey.setKeyId(keyId);
        apiKey.setKeyHash(keyHash);
        apiKey.setEnabled(enabled);
        final UsageStatistics statistics = new UsageStatistics();
        statistics.incrementTokens(tokens);
        apiKey.setUsage(statistics);
        return apiKey;
    }

    private static Map<String, Object> apiKeyAsStoredMap(final String keyHash, final String keyId,
                                                         final long tokens, final boolean enabled,
                                                         final String description) {
        final Map<String, Object> map = new HashMap<>();
        map.put("keyId", keyId);
        map.put("keyHash", keyHash);
        map.put("enabled", enabled);
        if (description != null) {
            map.put("description", description);
        }
        map.put("usage", Map.of("dailyTokenUsage", Map.of("2026-01-01", tokens)));
        return map;
    }
}
