package org.unreal.modelrouter.config.core.manager;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.common.cluster.ClusterEventBus;
import org.unreal.modelrouter.config.core.ConfigMergeService;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1658：应用历史版本必须产生新版本，而不是原地覆盖当前配置。
 *
 * <p>原地覆盖不会进入版本历史 ⇒ 回滚后无法再回滚回被回滚掉的那一次，且其它副本永远看不到
 * 这次应用（没有新版本号，副本的版本比对认为无事发生）。</p>
 *
 * @since 3.10.0
 */
@DisplayName("#1658 应用版本追加新版本")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConfigVersionManagerApplyVersionTest {

    private static final String CURRENT_KEY = "model-router-config";

    @Mock
    private StoreManager storeManager;
    @Mock
    private ConfigMergeService configMergeService;
    @Mock
    private ConfigComparator configComparator;
    @Mock
    private VersionValidator versionValidator;
    @Mock
    private VersionMetadataManager metadataManager;
    @Mock
    private VersionSyncService syncService;
    @Mock
    private ConfigVersionAllocator versionAllocator;
    @Mock
    private ClusterEventBus clusterEventBus;

    @Test
    @DisplayName("applyVersion 走 saveAsNewVersion，不直接改写当前配置")
    void applyVersionAppendsNewVersion() {
        ConfigVersionManager manager = spy(new ConfigVersionManager(storeManager, configMergeService,
                configComparator, versionValidator, metadataManager, syncService, versionAllocator,
                clusterEventBus));

        Map<String, Object> target = new HashMap<>(Map.of("services", Map.of("chat", Map.of("adapter", "openai"))));
        when(storeManager.getConfigVersions(anyString())).thenReturn(List.of(3));
        when(metadataManager.getVersionHistory(anyString())).thenReturn(Collections.emptyList());
        when(storeManager.getConfigByVersion(anyString(), eq(3))).thenReturn(target);
        when(storeManager.getConfig(anyString())).thenReturn(new HashMap<>());
        doReturn(7).when(manager).saveAsNewVersion(any(), anyString(), any());

        manager.applyVersion(3);

        verify(manager).saveAsNewVersion(eq(target), eq("应用配置版本 3"), any());
        // 应用动作不再有一条「原地改写当前配置」的旁路
        verify(storeManager, never()).saveConfig(eq(CURRENT_KEY), any());
    }
}
