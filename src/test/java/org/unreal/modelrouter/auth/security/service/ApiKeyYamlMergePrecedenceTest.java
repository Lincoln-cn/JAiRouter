package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * YAML 种子与管理面改动的优先级（P0：重启时 YAML 合并把管理面改动覆盖回去）.
 *
 * <p>四条语义：① 持久化里已有的 keyId，YAML 一律不得覆盖（禁用/轮换后的 hash 均为管理面权威）；
 * ② 管理面删除过的 keyId 以墓碑记录，重启后 YAML 不得把它加回来；③ 存储里不存在的新 keyId 才播种；
 * ④ 墓碑在后续任意写回中保留，不会被普通文档覆写冲掉。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("YAML 种子与管理面改动的优先级")
class ApiKeyYamlMergePrecedenceTest {

    private static final String STORE_KEY = "security.api-keys";
    private static final String HASH_PERSISTED = "a".repeat(64);
    private static final String HASH_YAML = "b".repeat(64);
    private static final String HASH_NEW = "c".repeat(64);

    @Mock
    private StoreManager storeManager;

    private ApiKeyPersistenceService service;
    private Map<String, ApiKey> cache;
    private Map<String, String> keyIdIndex;

    @BeforeEach
    void setUp() {
        service = new ApiKeyPersistenceService(storeManager,
                org.unreal.modelrouter.common.util.JacksonHelper.createNewObjectMapper());
        cache = new ConcurrentHashMap<>();
        keyIdIndex = new ConcurrentHashMap<>();
    }

    private void persisted(String keyId, String keyHash, boolean enabled) {
        final Map<String, Object> entry = new HashMap<>();
        entry.put("keyId", keyId);
        entry.put("keyHash", keyHash);
        entry.put("enabled", enabled);
        final Map<String, Object> config = new HashMap<>();
        config.put(ApiKeyPersistenceService.STORE_API_KEYS, new ArrayList<>(List.of(entry)));
        when(storeManager.getConfigVersions(STORE_KEY)).thenReturn(List.of(1));
        when(storeManager.getConfigByVersion(STORE_KEY, 1)).thenReturn(config);
    }

    private void tombstones(String... keyIds) {
        final Map<String, Object> config = new HashMap<>();
        config.put(ApiKeyPersistenceService.STORE_API_KEYS, new ArrayList<>());
        config.put("deletedKeyIds", new ArrayList<>(List.of(keyIds)));
        when(storeManager.getConfig(STORE_KEY)).thenReturn(config);
    }

    private static ApiKey yamlKey(String keyId, String keyHash, boolean enabled) {
        return ApiKey.builder()
                .keyId(keyId)
                .keyHash(keyHash)
                .enabled(enabled)
                .build();
    }

    @Test
    @DisplayName("YAML-MERGE-001 持久化已存在的 keyId 不被 YAML 的启用状态与旧 hash 覆盖")
    void persistedKeyIdIsNotOverwrittenByYaml() {
        persisted("k1", HASH_PERSISTED, false);
        when(storeManager.getConfig(STORE_KEY)).thenReturn(new HashMap<>());

        service.loadAndMergeWithYaml(cache, keyIdIndex, List.of(yamlKey("k1", HASH_YAML, true)));

        assertTrue(cache.containsKey(HASH_PERSISTED), "持久化条目必须保留");
        assertFalse(cache.get(HASH_PERSISTED).isEnabled(), "管理面禁用不能被 YAML 的 enabled=true 回滚");
        assertNull(cache.get(HASH_YAML), "YAML 的旧 hash 不得复活");
        assertEquals(HASH_PERSISTED, keyIdIndex.get("k1"));
        verify(storeManager, never()).saveConfig(eq(STORE_KEY), any());
    }

    @Test
    @DisplayName("YAML-MERGE-002 管理面删除过的 keyId 不会在重启时被 YAML 加回")
    void tombstonedKeyIdIsNotResurrected() {
        when(storeManager.getConfigVersions(STORE_KEY)).thenReturn(List.of());
        tombstones("k1");

        service.loadAndMergeWithYaml(cache, keyIdIndex, List.of(yamlKey("k1", HASH_YAML, true)));

        assertTrue(cache.isEmpty(), "墓碑 keyId 不得被 YAML 播种");
        assertTrue(keyIdIndex.isEmpty());
        verify(storeManager, never()).saveConfig(eq(STORE_KEY), any());
    }

    @Test
    @DisplayName("YAML-MERGE-003 存储里不存在的新 keyId 仍按 YAML 播种")
    void newYamlKeyIsSeeded() {
        when(storeManager.getConfigVersions(STORE_KEY)).thenReturn(List.of());
        when(storeManager.getConfig(STORE_KEY)).thenReturn(new HashMap<>());

        service.loadAndMergeWithYaml(cache, keyIdIndex, List.of(yamlKey("k2", HASH_NEW, true)));

        assertTrue(cache.containsKey(HASH_NEW));
        assertEquals(HASH_NEW, keyIdIndex.get("k2"));
        final ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(storeManager).saveConfig(eq(STORE_KEY), captor.capture());
        assertEquals(1, ((List<?>) captor.getValue().get(ApiKeyPersistenceService.STORE_API_KEYS)).size());
    }

    @Test
    @DisplayName("YAML-MERGE-004 单键写回时墓碑原样保留")
    void tombstoneSurvivesSingleKeyWrite() {
        final Map<String, Object> storedEntry = new HashMap<>();
        storedEntry.put("keyId", "k1");
        storedEntry.put("keyHash", HASH_PERSISTED);
        storedEntry.put("enabled", true);
        final Map<String, Object> stored = new HashMap<>();
        stored.put(ApiKeyPersistenceService.STORE_API_KEYS, new ArrayList<>(List.of(storedEntry)));
        stored.put("deletedKeyIds", new ArrayList<>(List.of("k-deleted")));
        when(storeManager.getConfig(STORE_KEY)).thenReturn(stored);
        final ApiKey local = ApiKey.builder().keyId("k1").keyHash(HASH_PERSISTED).enabled(true).build();
        cache.put(HASH_PERSISTED, local);

        service.saveSingleApiKey(cache, HASH_PERSISTED);

        final ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(storeManager).saveConfig(eq(STORE_KEY), captor.capture());
        assertEquals(List.of("k-deleted"), captor.getValue().get("deletedKeyIds"),
                "墓碑不能在写回时丢失，否则下次重启 YAML 又会复活被删的 Key");
    }
}
