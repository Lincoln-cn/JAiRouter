/**
 * issue #1343 配套测试：配置更新写操作必须带改动前后值写审计。
 */
package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.manager.ConfigComparisonService;
import org.unreal.modelrouter.config.core.manager.ConfigValidator;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.core.manager.InstanceManager;
import org.unreal.modelrouter.config.core.manager.TracingConfigManager;
import org.unreal.modelrouter.config.core.service.ConfigQueryService;
import org.unreal.modelrouter.config.core.service.InstanceOperationService;
import org.unreal.modelrouter.config.core.service.ServiceConfigUpdateService;
import org.unreal.modelrouter.config.dto.UpdateServiceConfigRequest;
import org.unreal.modelrouter.monitor.tracing.config.SamplingConfigurationValidator;
import org.unreal.modelrouter.persistence.store.StoreManager;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ConfigurationService#updateServiceConfigDto} 的审计接线（issue #1343）。
 *
 * <p>更新必须同时带「改动前值」与「改动后值」—— 这是本 issue 要补的核心；
 * 审计失败时配置更新照常完成、不得被 {@code catch (Exception)} 反噬成 500。</p>
 */
@ExtendWith(MockitoExtension.class)
class ConfigurationServiceConfigAuditTest {

    private static final String SERVICE_TYPE = "chat";

    @Mock
    private StoreManager storeManager;
    @Mock
    private ConfigConverterHelper configConverterHelper;
    @Mock
    private ConfigMergeService configMergeService;
    @Mock
    private ServiceStateManager serviceStateManager;
    @Mock
    private SamplingConfigurationValidator samplingValidator;
    @Mock
    private ServiceConfigManager serviceConfigManager;
    @Mock
    private InstanceManager instanceManager;
    @Mock
    private ConfigVersionManager configVersionManager;
    @Mock
    private ConfigValidator configValidator;
    @Mock
    private TracingConfigManager tracingConfigManager;
    @Mock
    private ConfigComparisonService configComparisonService;
    @Mock
    private ConfigQueryService configQueryService;
    @Mock
    private InstanceOperationService instanceOperationService;
    @Mock
    private ServiceConfigUpdateService serviceConfigUpdateService;
    @Mock
    private ConfigChangeAuditService configChangeAuditService;
    @Mock
    private InstanceConfigService instanceConfigService;
    @Mock
    private ModelServiceRegistry modelServiceRegistry;

    private ConfigurationService configurationService;

    @BeforeEach
    void setUp() {
        configurationService = new ConfigurationService(storeManager, configConverterHelper, configMergeService,
                serviceStateManager, samplingValidator, serviceConfigManager, instanceManager, configVersionManager,
                configValidator, tracingConfigManager, configComparisonService, configQueryService,
                instanceOperationService, serviceConfigUpdateService, configChangeAuditService);
        // 这两个是字段注入（无构造器参数），测试里手动装配
        ReflectionTestUtils.setField(configurationService, "instanceConfigService", instanceConfigService);
        ReflectionTestUtils.setField(configurationService, "modelServiceRegistry", modelServiceRegistry);
    }

    /** 现状配置：一个 adapter=openai 的 chat 服务。 */
    private Map<String, Object> stubCurrentConfig() {
        final Map<String, Object> existing = new HashMap<>();
        existing.put("adapter", "openai");
        final Map<String, Object> services = new HashMap<>();
        services.put(SERVICE_TYPE, existing);
        final Map<String, Object> currentConfig = new HashMap<>();
        currentConfig.put("services", services);
        when(instanceConfigService.getServicesFromConfig(currentConfig)).thenReturn(services);
        // #1658：读改写改走 StoreManager.updateConfig（行锁内执行 updater），
        // mock 需真实执行 mutator 才能模拟「读到现状 → 合并 → 写回」的语义。
        doAnswer(invocation -> {
            final UnaryOperator<Map<String, Object>> mutator = invocation.getArgument(1);
            mutator.apply(currentConfig);
            return null;
        }).when(storeManager).updateConfig(eq("model-router-config"),
                org.mockito.ArgumentMatchers.<UnaryOperator<Map<String, Object>>>any());
        return currentConfig;
    }

    @Test
    @DisplayName("#1343: 更新配置同时记录改动前值与改动后值")
    void updateRecordsBothOldAndNewValues() {
        stubCurrentConfig();
        final Map<String, Object> newConfig = new HashMap<>();
        newConfig.put("adapter", "anthropic");
        when(serviceConfigUpdateService.buildServiceConfigUpdate(any(), any())).thenReturn(newConfig);

        configurationService.updateServiceConfigDto(SERVICE_TYPE, new UpdateServiceConfigRequest(), null, null);

        final ArgumentCaptor<Map<String, Object>> oldCaptor = ArgumentCaptor.forClass(Map.class);
        final ArgumentCaptor<Map<String, Object>> newCaptor = ArgumentCaptor.forClass(Map.class);
        verify(configChangeAuditService).recordConfigUpdate(eq(SERVICE_TYPE), eq("SERVICE_CONFIG"),
                oldCaptor.capture(), newCaptor.capture(), anyString(), any(), any());
        assertNotNull(oldCaptor.getValue(), "改动前值缺失");
        assertNotNull(newCaptor.getValue(), "改动后值缺失");
        assertEquals("openai", oldCaptor.getValue().get("adapter"), "改动前值应是更新前的配置");
        assertEquals("anthropic", newCaptor.getValue().get("adapter"), "改动后值应是更新后的配置");
    }

    @Test
    @DisplayName("#1343: 审计抛异常不影响配置更新（不得被 catch(Exception) 反噬）")
    void auditFailureDoesNotBreakUpdate() {
        stubCurrentConfig();
        final Map<String, Object> newConfig = new HashMap<>();
        newConfig.put("adapter", "anthropic");
        when(serviceConfigUpdateService.buildServiceConfigUpdate(any(), any())).thenReturn(newConfig);
        doThrow(new RuntimeException("审计存储不可用"))
                .when(configChangeAuditService).recordConfigUpdate(anyString(), anyString(), any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> configurationService.updateServiceConfigDto(SERVICE_TYPE, new UpdateServiceConfigRequest(), null, null),
                "审计失败必须只记 warn，配置更新照常完成");
        verify(storeManager).updateConfig(eq("model-router-config"),
                org.mockito.ArgumentMatchers.<UnaryOperator<Map<String, Object>>>any());
    }

    @Test
    @DisplayName("#1433: 更新审计行记录操作人 IP 与变更原因")
    void updateRecordsOperatorIpAndChangeReason() {
        stubCurrentConfig();
        final Map<String, Object> newConfig = new HashMap<>();
        newConfig.put("adapter", "anthropic");
        when(serviceConfigUpdateService.buildServiceConfigUpdate(any(), any())).thenReturn(newConfig);

        configurationService.updateServiceConfigDto(SERVICE_TYPE, new UpdateServiceConfigRequest(),
                "203.0.113.9", "ops-review-1433");

        verify(configChangeAuditService).recordConfigUpdate(eq(SERVICE_TYPE), eq("SERVICE_CONFIG"), any(), any(),
                any(), eq("203.0.113.9"), eq("ops-review-1433"));
    }
}
