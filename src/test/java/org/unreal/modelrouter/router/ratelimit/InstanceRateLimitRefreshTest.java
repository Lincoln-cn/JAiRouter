package org.unreal.modelrouter.router.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

/**
 * #1457：控制台保存服务配置后，实例级限流器必须按新配置重建。
 *
 * <p>修复前走「按服务精确刷新」路径只更新服务级限流器，实例级桶停在旧配置，
 * 新实例上甚至不会创建。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("#1457 实例级限流的运行时刷新")
class InstanceRateLimitRefreshTest {

    @Mock
    private ComponentFactory componentFactory;

    @Mock
    private ServiceTypeResolver serviceTypeResolver;

    @Mock
    private ConfigConverterHelper configConverterHelper;

    private ModelRouterProperties properties;
    private RateLimitManager manager;

    @BeforeEach
    void setUp() {
        properties = new ModelRouterProperties();
        properties.setServices(Map.of());
        final RateLimiter mockLimiter = mock(RateLimiter.class);
        final RateLimitConfig mockConfig = new RateLimitConfig();
        mockConfig.setEnabled(true);
        mockConfig.setAlgorithm("token-bucket");
        mockConfig.setCapacity(50L);
        mockConfig.setRate(5L);
        mockConfig.setScope("instance");
        when(mockLimiter.getConfig()).thenReturn(mockConfig);
        when(componentFactory.createScopedRateLimiter(any(RateLimitConfig.class))).thenReturn(mockLimiter);
        manager = new RateLimitManager(componentFactory, serviceTypeResolver, configConverterHelper, properties);
    }

    @Test
    @DisplayName("1457-001 配置里启用限流的实例会建立实例级桶")
    void enabledInstanceCreatesBucket() {
        manager.applyInstanceRateLimits(ServiceType.chat, List.of(instance("inst-1", true)));

        assertTrue(instanceKeys().containsKey("chat:inst-1"), "应建立实例级限流器：" + instanceKeys());
    }

    @Test
    @DisplayName("1457-002 实例从配置中移除后旧桶被清理")
    void removedInstanceClearsBucket() {
        manager.applyInstanceRateLimits(ServiceType.chat, List.of(instance("inst-1", true), instance("inst-2", true)));
        assertEquals(2, instanceKeys().size());

        manager.applyInstanceRateLimits(ServiceType.chat, List.of(instance("inst-1", true)));

        assertTrue(instanceKeys().containsKey("chat:inst-1"));
        assertFalse(instanceKeys().containsKey("chat:inst-2"), "已删除实例的桶应被清理：" + instanceKeys());
    }

    @Test
    @DisplayName("1457-003 实例限流被关闭时不建立桶")
    void disabledInstanceDoesNotCreateBucket() {
        manager.applyInstanceRateLimits(ServiceType.chat, List.of(instance("inst-1", false)));

        assertTrue(instanceKeys().isEmpty(), "关闭后不应存在实例级限流器：" + instanceKeys());
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> instanceKeys() {
        final Map<String, Object> status = manager.getAllRateLimiterStatus();
        return (Map<String, String>) status.get("instance");
    }

    private ModelRouterProperties.ModelInstance instance(final String instanceId, final boolean rateLimitEnabled) {
        final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId(instanceId);
        instance.setName(instanceId);
        instance.setBaseUrl("http://127.0.0.1:11435");
        final ModelRouterProperties.RateLimitConfig cfg = new ModelRouterProperties.RateLimitConfig();
        cfg.setEnabled(rateLimitEnabled);
        cfg.setAlgorithm("token-bucket");
        cfg.setCapacity(50L);
        cfg.setRate(5L);
        instance.setRateLimit(cfg);
        return instance;
    }
}
