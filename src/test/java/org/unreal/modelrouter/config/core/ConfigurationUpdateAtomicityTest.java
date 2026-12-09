package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;
import org.unreal.modelrouter.config.core.manager.ConfigComparisonService;
import org.unreal.modelrouter.config.core.manager.ConfigValidator;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.core.manager.InstanceManager;
import org.unreal.modelrouter.config.core.manager.TracingConfigManager;
import org.unreal.modelrouter.config.core.service.ConfigQueryService;
import org.unreal.modelrouter.config.core.service.InstanceOperationService;
import org.unreal.modelrouter.config.core.service.ServiceConfigUpdateService;
import org.unreal.modelrouter.config.dto.UpdateServiceConfigRequest;
import org.unreal.modelrouter.persistence.store.StoreManager;
import org.unreal.modelrouter.router.checker.ServiceStateManager;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1658：服务配置更新的读-改-写必须在存储层行锁内完成。
 *
 * <p>修复前 {@code updateServiceConfigDto} 先读整份配置、在本进程改一个服务、再整份写回；
 * 两个管理员同时改不同服务时后写的一方会把先写的改动覆盖掉。这里用「顺序执行两个
 * mutator」模拟两副本在同一行锁上串行化，断言两次改动都留在最终配置里。</p>
 *
 * @since 3.10.0
 */
@DisplayName("#1658 配置更新原子性")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConfigurationUpdateAtomicityTest {

    @Mock
    private StoreManager storeManager;
    @Mock
    private ConfigVersionManager configVersionManager;
    @Mock
    private ServiceConfigUpdateService serviceConfigUpdateService;
    @Mock
    private ConfigChangeAuditService configChangeAuditService;
    @Mock
    private ConfigMergeService configMergeService;

    @Mock
    private ServiceStateManager serviceStateManager;
    @Mock
    private ConfigValidator configValidator;
    @Mock
    private InstanceManager instanceManager;
    @Mock
    private TracingConfigManager tracingConfigManager;
    @Mock
    private ConfigComparisonService configComparisonService;
    @Mock
    private ConfigQueryService configQueryService;
    @Mock
    private InstanceOperationService instanceOperationService;

    @InjectMocks
    private ConfigurationService configurationService;

    private InstanceConfigService instanceConfigService;

    /** 模拟存储里那一行当前配置。 */
    private AtomicReference<Map<String, Object>> stored;

    @BeforeEach
    void setUp() {
        instanceConfigService = mock(InstanceConfigService.class);
        ReflectionTestUtils.setField(configurationService, "instanceConfigService", instanceConfigService);

        stored = new AtomicReference<>(new HashMap<>(Map.of(
                "services", new HashMap<>(Map.of("chat", new HashMap<>(Map.of("adapter", "openai")))))));

        // 存储层行锁语义：mutator 串行执行，返回值落库
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            UnaryOperator<Map<String, Object>> mutator = inv.getArgument(1);
            Map<String, Object> next = mutator.apply(stored.get());
            stored.set(next);
            return null;
        }).when(storeManager).updateConfig(anyString(), any(UnaryOperator.class));

        doAnswer(inv -> {
            Map<String, Object> cfg = inv.getArgument(0);
            @SuppressWarnings("unchecked")
            Map<String, Object> services = (Map<String, Object>) cfg.computeIfAbsent(
                    "services", k -> new HashMap<>());
            return services;
        }).when(instanceConfigService).getServicesFromConfig(any());

        doAnswer(inv -> {
            Map<String, Object> existing = inv.getArgument(0);
            UpdateServiceConfigRequest req = inv.getArgument(1);
            Map<String, Object> copy = existing == null ? new HashMap<>() : new HashMap<>(existing);
            copy.put("adapter", req.getAdapter());
            return copy;
        }).when(serviceConfigUpdateService).buildServiceConfigUpdate(any(), any());
    }

    @Test
    @DisplayName("两个管理员并发改不同服务：两次改动都保留，且版本不整份回写")
    void concurrentUpdatesOfDifferentServicesAreBothKept() {
        UpdateServiceConfigRequest chat = new UpdateServiceConfigRequest();
        chat.setAdapter("openai-v2");
        UpdateServiceConfigRequest embedding = new UpdateServiceConfigRequest();
        embedding.setAdapter("dashscope");

        configurationService.updateServiceConfigDto("chat", chat, "10.0.0.1", "调整 chat");
        configurationService.updateServiceConfigDto("embedding", embedding, "10.0.0.2", "新增 embedding");

        @SuppressWarnings("unchecked")
        Map<String, Object> services = (Map<String, Object>) stored.get().get("services");
        assertNotNull(services);
        assertEquals("openai-v2", ((Map<?, ?>) services.get("chat")).get("adapter"));
        assertEquals("dashscope", ((Map<?, ?>) services.get("embedding")).get("adapter"),
                "第二次更新不能把第一次的改动覆盖掉");

        // 当前配置已在行锁内写入，版本创建只追加版本行，不再整份回写
        verify(configVersionManager, org.mockito.Mockito.times(2))
                .saveAsNewVersion(any(), anyString(), any(), eq(false));
        verify(storeManager, never()).saveConfig(eq("model-router-config"), any());
    }

    @Test
    @DisplayName("行锁内读不到配置时回落 YAML 默认值")
    void fallsBackToDefaultConfigInsideLock() {
        stored.set(null);
        when(configMergeService.getDefaultConfig())
                .thenReturn(new HashMap<>(Map.of("services", new HashMap<>())));
        UpdateServiceConfigRequest req = new UpdateServiceConfigRequest();
        req.setAdapter("openai");

        configurationService.updateServiceConfigDto("chat", req, "10.0.0.1", null);

        @SuppressWarnings("unchecked")
        Map<String, Object> services = (Map<String, Object>) stored.get().get("services");
        assertEquals("openai", ((Map<?, ?>) services.get("chat")).get("adapter"));
    }
}
