package org.unreal.modelrouter.router.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.config.core.ConfigMergeService;
import org.unreal.modelrouter.router.model.WebClientCacheManager;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.fallback.FallbackManager;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.loadbalancer.monitor.RoutingMonitorService;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;

/**
 * #1368：全局限流配置的热更新回归。
 *
 * <p>配置刷新链路里服务级限流走 {@code services} 子树，而全局限流段在合并配置顶层。
 * 只回写/只应用 {@code services} 时，Web 上改全局限流会「回显成功但不生效」，
 * 必须重启才读到新参数 —— 本测试锁住这条链路。</p>
 */
@ExtendWith(MockitoExtension.class)
class ModelServiceRegistryGlobalRateLimitRefreshTest {

    @Mock private ServiceStateManager serviceStateManager;
    @Mock private RateLimitManager rateLimitManager;
    @Mock private LoadBalancerManager loadBalancerManager;
    @Mock private CircuitBreakerManager circuitBreakerManager;
    @Mock private FallbackManager fallbackManager;
    @Mock private ConfigMergeService configMergeService;
    @Mock private ServiceTypeResolver serviceTypeResolver;
    @Mock private WebClientCacheManager webClientCacheManager;
    @Mock private RoutingMonitorService routingMonitorService;

    private ModelRouterProperties properties;
    private ModelServiceRegistry registry;

    @BeforeEach
    void setUp() {
        properties = new ModelRouterProperties();
        registry = new ModelServiceRegistry(
                properties,
                serviceStateManager,
                rateLimitManager,
                loadBalancerManager,
                circuitBreakerManager,
                fallbackManager,
                configMergeService,
                serviceTypeResolver,
                new ConfigConverterHelper(),
                webClientCacheManager,
                routingMonitorService);
        lenient().when(serviceTypeResolver.getServiceConfigKey(any())).thenReturn("chat");
    }

    @Test
    @DisplayName("GLR-001 刷新后全局限流器按持久化配置重建")
    void persistedGlobalRateLimitIsAppliedOnRefresh() {
        when(configMergeService.getPersistedConfig()).thenReturn(Map.of(
                "services", Map.of(),
                "rateLimit", Map.of("enabled", true, "capacity", 2000, "rate", 500)));

        registry.refreshFromMergedConfig();

        final ArgumentCaptor<ModelRouterProperties.RateLimitConfig> captor =
                ArgumentCaptor.forClass(ModelRouterProperties.RateLimitConfig.class);
        verify(rateLimitManager).updateGlobalRateLimiter(captor.capture());
        final ModelRouterProperties.RateLimitConfig applied = captor.getValue();
        assertEquals(Boolean.TRUE, applied.getEnabled());
        assertEquals(2000L, applied.getCapacity());
        assertEquals(500L, applied.getRate());
        // 回写：后续任何读 originalProperties.getRateLimit() 的地方看到的是新值
        assertEquals(2000L, properties.getRateLimit().getCapacity());
        assertEquals(500L, properties.getRateLimit().getRate());
    }

    @Test
    @DisplayName("GLR-002 配置里没有全局限流段时不触碰运行时限流器")
    void missingGlobalRateLimitLeavesRuntimeLimiterUntouched() {
        when(configMergeService.getPersistedConfig()).thenReturn(Map.of("services", Map.of()));

        registry.refreshFromMergedConfig();

        verify(rateLimitManager, never()).updateGlobalRateLimiter(any());
    }

    @Test
    @DisplayName("GLR-003 持久化配置只含部分字段时，未给出的字段沿用 yml 值")
    void partialGlobalConfigKeepsYamlValues() {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setCapacity(1000L);
        properties.getRateLimit().setRate(100L);
        when(configMergeService.getPersistedConfig()).thenReturn(Map.of(
                "services", Map.of(),
                "rateLimit", Map.of("rate", 500)));

        registry.refreshFromMergedConfig();

        final ArgumentCaptor<ModelRouterProperties.RateLimitConfig> captor =
                ArgumentCaptor.forClass(ModelRouterProperties.RateLimitConfig.class);
        verify(rateLimitManager).updateGlobalRateLimiter(captor.capture());
        final ModelRouterProperties.RateLimitConfig applied = captor.getValue();
        assertEquals(Boolean.TRUE, applied.getEnabled(), "enabled 不能被默认值 false 冲掉");
        assertEquals(1000L, applied.getCapacity(), "capacity 未被持久化配置覆盖时应沿用 yml");
        assertEquals(500L, applied.getRate());
        assertEquals(Boolean.TRUE, properties.getRateLimit().getEnabled());
        assertEquals(1000L, properties.getRateLimit().getCapacity());
    }

    @Test
    @DisplayName("GLR-004 显式关闭全局限流时运行时限流器被移除")
    void disablingGlobalRateLimitRemovesLimiter() {
        when(configMergeService.getPersistedConfig()).thenReturn(Map.of(
                "services", Map.of(),
                "rateLimit", Map.of("enabled", false)));

        registry.refreshFromMergedConfig();

        final ArgumentCaptor<ModelRouterProperties.RateLimitConfig> captor =
                ArgumentCaptor.forClass(ModelRouterProperties.RateLimitConfig.class);
        verify(rateLimitManager).updateGlobalRateLimiter(captor.capture());
        assertEquals(Boolean.FALSE, captor.getValue().getEnabled());
    }
}
