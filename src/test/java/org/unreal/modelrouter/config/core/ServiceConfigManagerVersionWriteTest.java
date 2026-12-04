package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.sync.converter.ServiceConfigConverter;
import org.unreal.modelrouter.config.sync.merger.ConfigMerger;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.config.sync.validator.ServiceConfigValidator;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1365 回归：服务级配置写路径必须分配配置版本（含集群广播）并刷新本机运行时。
 *
 * <p>缺陷形态：写路径只调 {@code storeConfigRepository.saveXxxRaw} + 本机热生效，
 * 从不调 {@code configVersionManager.saveAsNewVersion} —— 版本号不推进，其他副本
 * {@code ClusterConfigSyncService}（latest &lt;= applied 就跳过）永远检测不到变化，
 * 集群配置分裂。</p>
 *
 * <p>用 A/B 反证：注释掉 {@code saveVersionAndRefresh} 里的 {@code saveAsNewVersion} 调用，
 * 本类「必须分配版本」用例立即转红。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ServiceConfigManagerVersionWriteTest {

    private static final String SERVICE_TYPE = "chat";

    @Mock
    private ServiceConfigValidator validator;
    @Mock
    private ConfigMerger merger;
    @Mock
    private ServiceConfigConverter converter;
    @Mock
    private StoreConfigRepository configRepository;
    @Mock
    private ServiceConfigRepository jpaRepository;
    @Mock
    private ModelServiceRegistry modelServiceRegistry;
    @Mock
    private ConfigChangeAuditService configChangeAuditService;
    @Mock
    private ConfigVersionManager configVersionManager;

    private ServiceConfigManager manager;

    @BeforeEach
    void setUp() {
        manager = new ServiceConfigManager(validator, merger, converter, configRepository, jpaRepository,
                modelServiceRegistry, configChangeAuditService, configVersionManager);
    }

    @Test
    @DisplayName("#1365: saveServiceConfigRaw 写后分配版本，版本快照含新值且不丢既有字段")
    void saveServiceConfigRawAllocatesVersionWithNewValue() {
        final Map<String, Object> rateLimitMap = Map.of("enabled", true, "capacity", 300L, "rate", 30L);
        // 既有服务配置：带 sticky 字段（#1102：部分更新不得丢字段）
        final Map<String, Object> serviceMap = new HashMap<>();
        serviceMap.put("adapter", "openai");
        serviceMap.put("sticky", Map.of("strategy", "session"));
        final Map<String, Object> services = new HashMap<>();
        services.put(SERVICE_TYPE, serviceMap);
        final Map<String, Object> fullConfig = new HashMap<>();
        fullConfig.put("services", services);
        when(configRepository.getConfigAsMap()).thenReturn(fullConfig);
        // issue #1373: 读-改-写改经 mutateCurrentConfig（假仓库执行传入的 mutator）
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            final java.util.function.UnaryOperator<Map<String, Object>> mutator = inv.getArgument(0);
            mutator.apply(fullConfig);
            return true;
        }).when(configRepository).mutateCurrentConfig(any());

        manager.saveServiceConfigRaw(SERVICE_TYPE, serviceConfig -> {
            serviceConfig.put("rateLimit", rateLimitMap);
            return serviceConfig;
        });

        verify(configRepository).mutateCurrentConfig(any());
        @SuppressWarnings({"unchecked", "rawtypes"})
        final ArgumentCaptor<Map<String, Object>> versionCaptor =
                (ArgumentCaptor<Map<String, Object>>) (ArgumentCaptor<?>) ArgumentCaptor.forClass(Map.class);
        verify(configVersionManager).saveAsNewVersion(versionCaptor.capture(),
                eq("更新服务配置: " + SERVICE_TYPE), anyString());

        final Map<String, Object> versionedConfig = versionCaptor.getValue();
        assertNotNull(versionedConfig, "版本快照必须存在（其他副本靠它同步）");
        @SuppressWarnings("unchecked")
        final Map<String, Object> chatAfter =
                (Map<String, Object>) ((Map<String, Object>) versionedConfig.get("services")).get(SERVICE_TYPE);
        assertEquals(rateLimitMap, chatAfter.get("rateLimit"), "版本快照必须含新保存的限流配置");
        assertNotNull(chatAfter.get("sticky"), "部分更新不得丢既有 sticky 字段（issue #1102）");
        assertEquals("openai", chatAfter.get("adapter"));
        verify(modelServiceRegistry).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("#1365: createService 写后分配版本，且保留单服务精确刷新（#776 契约）")
    void createServiceAllocatesVersion() {
        final ServiceConfiguration config = ServiceConfiguration.defaultConfig();
        when(modelServiceRegistry.refreshServiceConfig(SERVICE_TYPE)).thenReturn(true);

        manager.createService(SERVICE_TYPE, config, null, null);

        verify(configVersionManager).saveAsNewVersion(any(), eq("创建服务配置: " + SERVICE_TYPE), any());
        verify(modelServiceRegistry).refreshFromMergedConfig();
        verify(modelServiceRegistry).refreshServiceConfig(SERVICE_TYPE);
    }

    @Test
    @DisplayName("#1365: deleteServiceConfig 写后同样分配版本（删除也是变更）")
    void deleteServiceConfigAllocatesVersion() {
        when(modelServiceRegistry.refreshServiceConfig(SERVICE_TYPE)).thenReturn(false);

        manager.deleteServiceConfig(SERVICE_TYPE);

        verify(configVersionManager).saveAsNewVersion(any(), eq("删除服务配置: " + SERVICE_TYPE), any());
        verify(modelServiceRegistry).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("#1365: 版本分配失败不影响已落库的写入（不把持久化成功包装成失败）")
    void versionAllocationFailureKeepsWriteResult() {
        final ServiceConfiguration config = ServiceConfiguration.defaultConfig();
        when(configVersionManager.saveAsNewVersion(any(), any(), any()))
                .thenThrow(new IllegalStateException("版本服务不可用"));

        manager.createService(SERVICE_TYPE, config, null, null);

        verify(configRepository).save(SERVICE_TYPE, config);
        // 版本分配被尝试过（失败仅告警），写入结果不受影响
        verify(configVersionManager).saveAsNewVersion(any(), any(), any());
    }
}
