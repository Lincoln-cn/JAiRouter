package org.unreal.modelrouter.router.circuitbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.unreal.modelrouter.config.core.ConfigMergeService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.fallback.FallbackManager;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.loadbalancer.monitor.RoutingMonitorService;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.model.WebClientCacheManager;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;

/**
 * #1362：熔断阈值/超时/成功阈值的配置热更新回归。
 *
 * <p>缺陷是「熔断参数只在熔断器创建时读取」：配置改了、页面回显了、库也写了，
 * 已存在的熔断器仍按旧阈值判定。本测试锁住三层：</p>
 * <ol>
 *   <li>{@code applyConfig} 真的让重建后的熔断器按新阈值判定（ACP-001）；</li>
 *   <li>值没变时不重建，避免把失败计数清零（ACP-002）；</li>
 *   <li>实例级覆盖（#653）不被全局更新清掉（ACP-003）；</li>
 *   <li>只改 timeout 不牵连两个阈值（ACP-004）；</li>
 *   <li>配置刷新链路真的把库里的熔断段回写并交给 {@code applyConfig}，且缺省字段沿用 yml 值（ACP-005）。</li>
 * </ol>
 */
class CircuitBreakerManagerApplyConfigTest {

    private static final String INSTANCE = "inst-apply-config";
    private static final String PLAIN = "inst-no-override";

    // ==================== 单元层：applyConfig 本身 ====================

    @Test
    @DisplayName("ACP-001: 阈值从 5 改到 3 后，已存在的熔断器按新阈值熔断（3 次失败即打开）")
    void changedThresholdRebuildsBreakers() {
        final CircuitBreakerManager manager = newManager();
        final CircuitBreaker breaker = manager.getCircuitBreaker(INSTANCE, null);
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
        breaker.onFailure();
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(), "2 次失败还没到旧阈值 5");

        manager.applyConfig(config(3, null, null));

        final CircuitBreaker rebuilt = manager.getCircuitBreaker(INSTANCE, null);
        assertNotSame(breaker, rebuilt, "阈值变了必须重建熔断器");
        assertEquals(3, intDetail(manager, INSTANCE, "failureThreshold"), "重建后阈值必须是新值 3");

        rebuilt.onFailure();
        rebuilt.onFailure();
        assertEquals(CircuitBreaker.State.CLOSED, rebuilt.getState(), "两次失败还不该打开（新阈值 3）");
        rebuilt.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, rebuilt.getState(), "第三次失败应当打开（新阈值 3）");
    }

    @Test
    @DisplayName("ACP-002: 三个值都没变时不重建熔断器，已有失败计数保留")
    void unchangedConfigDoesNotRebuild() {
        final CircuitBreakerManager manager = newManager();
        manager.applyConfig(config(5, 60000L, 2));
        final CircuitBreaker breaker = manager.getCircuitBreaker(INSTANCE, null);
        breaker.onFailure();
        breaker.onFailure();
        assertEquals(2, intDetail(manager, INSTANCE, "failureCount"), "前置：应当累计 2 次失败");

        manager.applyConfig(config(5, 60000L, 2));

        assertSame(breaker, manager.getCircuitBreaker(INSTANCE, null),
                "三个值都没变时不得重建熔断器（重建会清零失败计数）");
        assertEquals(2, intDetail(manager, INSTANCE, "failureCount"), "失败计数不该被清空");
        assertEquals(5, intDetail(manager, INSTANCE, "failureThreshold"));
    }

    @Test
    @DisplayName("ACP-003: 实例级覆盖（updateFailureThreshold）不因全局 applyConfig 被清掉")
    void instanceOverrideSurvivesGlobalApply() {
        final CircuitBreakerManager manager = newManager();
        manager.getCircuitBreaker(INSTANCE, null);
        final CircuitBreaker plain = manager.getCircuitBreaker(PLAIN, null);
        assertTrue(manager.updateFailureThreshold(INSTANCE, null, 3), "实例级覆盖应生效（阈值 5 -> 3）");
        // updateFailureThreshold 内部会丢弃旧实例，下次取时按覆盖值重建
        final CircuitBreaker overridden = manager.getCircuitBreaker(INSTANCE, null);
        assertEquals(3, intDetail(manager, INSTANCE, "failureThreshold"), "前置：覆盖值应为 3");

        manager.applyConfig(config(2, 1234L, 4));

        assertSame(overridden, manager.getCircuitBreaker(INSTANCE, null),
                "带实例级覆盖的熔断器不得被全局 applyConfig 重建");
        assertEquals(3, intDetail(manager, INSTANCE, "failureThreshold"),
                "实例级覆盖必须保留，不得被全局值 2 冲掉");
        // PLAIN 被重建掉了，先按真实读取路径取回新实例再断言
        final CircuitBreaker rebuiltPlain = manager.getCircuitBreaker(PLAIN, null);
        assertEquals(2, intDetail(manager, PLAIN, "failureThreshold"),
                "对照：没有实例级覆盖的实例应按新全局值重建");
        assertNotSame(plain, rebuiltPlain, "对照实例应当被重建");
    }

    @Test
    @DisplayName("ACP-004: 只改 timeout 时失败/成功阈值保持原值")
    void timeoutOnlyChangeKeepsThresholds() {
        final CircuitBreakerManager manager = newManager();
        manager.applyConfig(config(7, 60000L, 3));
        final CircuitBreaker breaker = manager.getCircuitBreaker(INSTANCE, null);

        manager.applyConfig(config(null, 12345L, null));

        final CircuitBreaker rebuilt = manager.getCircuitBreaker(INSTANCE, null);
        assertEquals(7, intDetail(manager, INSTANCE, "failureThreshold"), "只改 timeout 不该动失败阈值");
        assertEquals(3, intDetail(manager, INSTANCE, "successThreshold"), "只改 timeout 不该动成功阈值");
        assertEquals(12345L, longDetail(manager, INSTANCE, "timeout"), "timeout 必须换成新值");
        assertNotSame(breaker, rebuilt, "timeout 变了仍需重建才能生效");
    }

    @Test
    @DisplayName("ACP-007: 全局阈值变化不会把打开中的熔断器清回 CLOSED（#1463）")
    void openBreakerSurvivesGlobalApply() {
        final CircuitBreakerManager manager = newManager();
        manager.applyConfig(config(2, 60000L, 1));
        final CircuitBreaker breaker = manager.getCircuitBreaker(INSTANCE, null);
        breaker.onFailure();
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(), "前置：两次失败后应打开（阈值 2）");

        manager.applyConfig(config(4, 60000L, 1));

        assertSame(breaker, manager.getCircuitBreaker(INSTANCE, null),
                "打开中的熔断器不得被全局 applyConfig 重建（重建会静默解除熔断、清零失败计数）");
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(), "状态必须仍是打开");
    }

    // ==================== 链路层：refreshFromMergedConfig 接线 ====================

    @Test
    @DisplayName("ACP-005: 配置刷新把库里的熔断段回写并交给 applyConfig（缺省字段沿用 yml 值）")
    void refreshAppliesPersistedCircuitBreaker() {
        final ModelRouterProperties properties = new ModelRouterProperties();
        // yml 只配了 successThreshold=4；库里只改 failureThreshold/timeout。
        // 缺省字段若被 new CircuitBreakerConfig() 的默认值 2 冲掉，就是「半截配置覆盖」缺陷。
        properties.setCircuitBreaker(config(null, null, 4));

        final CircuitBreakerManager circuitBreakerManager = mock(CircuitBreakerManager.class);
        final ConfigMergeService configMergeService = mock(ConfigMergeService.class);
        when(configMergeService.getPersistedConfig()).thenReturn(Map.of(
                "services", Map.of(),
                "circuitBreaker", Map.of("failureThreshold", 3, "timeout", 15000L)));

        newRegistry(properties, circuitBreakerManager, configMergeService).refreshFromMergedConfig();

        final ArgumentCaptor<ModelRouterProperties.CircuitBreakerConfig> captor =
                ArgumentCaptor.forClass(ModelRouterProperties.CircuitBreakerConfig.class);
        verify(circuitBreakerManager).applyConfig(captor.capture());
        assertEquals(3, captor.getValue().getFailureThreshold(), "库里给的失败阈值必须生效");
        assertEquals(15000L, captor.getValue().getTimeout(), "库里给的超时必须生效");
        assertEquals(4, captor.getValue().getSuccessThreshold(), "库里没给的字段必须沿用 yml 值，不得被默认值 2 冲掉");
    }

    @Test
    @DisplayName("ACP-006: 库里没有熔断段时不得无谓重建（实例与失败计数保持不变）")
    void noCircuitBreakerSectionDoesNotRebuild() {
        final ModelRouterProperties properties = new ModelRouterProperties();
        properties.setCircuitBreaker(config(7, 60000L, 3));

        final CircuitBreakerManager manager = new CircuitBreakerManager();
        manager.initialize(properties);
        final CircuitBreaker breaker = manager.getCircuitBreaker(INSTANCE, null);
        breaker.onFailure();
        breaker.onFailure();

        final ConfigMergeService configMergeService = mock(ConfigMergeService.class);
        when(configMergeService.getPersistedConfig()).thenReturn(Map.of("services", Map.of()));

        newRegistry(properties, manager, configMergeService).refreshFromMergedConfig();

        assertSame(breaker, manager.getCircuitBreaker(INSTANCE, null), "库里没有熔断段时不得重建熔断器");
        assertEquals(2, intDetail(manager, INSTANCE, "failureCount"), "失败计数不该被清空");
        assertEquals(7, intDetail(manager, INSTANCE, "failureThreshold"));
    }

    @Test
    @DisplayName("ACP-007: 配置刷新后已存在的熔断器真的按新阈值判定（端到端链路）")
    void refreshRebuildsExistingBreakersWithNewThreshold() {
        final ModelRouterProperties properties = new ModelRouterProperties();
        properties.setCircuitBreaker(config(5, 60000L, 2));

        final CircuitBreakerManager manager = new CircuitBreakerManager();
        manager.initialize(properties);
        final CircuitBreaker old = manager.getCircuitBreaker(INSTANCE, null);
        old.onFailure();
        old.onFailure();
        old.onFailure();
        assertEquals(CircuitBreaker.State.CLOSED, old.getState(), "前置：旧阈值 5 下 3 次失败不该熔断");

        final ConfigMergeService configMergeService = mock(ConfigMergeService.class);
        when(configMergeService.getPersistedConfig()).thenReturn(Map.of(
                "services", Map.of(),
                "circuitBreaker", Map.of("failureThreshold", 3)));

        newRegistry(properties, manager, configMergeService).refreshFromMergedConfig();

        final CircuitBreaker rebuilt = manager.getCircuitBreaker(INSTANCE, null);
        assertNotSame(old, rebuilt, "配置刷新必须重建已存在的熔断器");
        assertEquals(3, intDetail(manager, INSTANCE, "failureThreshold"), "重建后阈值必须是库里给的新值 3");
        rebuilt.onFailure();
        rebuilt.onFailure();
        assertEquals(CircuitBreaker.State.CLOSED, rebuilt.getState(), "两次失败还不该打开（新阈值 3）");
        rebuilt.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, rebuilt.getState(), "第三次失败应当打开（新阈值 3）");
    }

    // ==================== 辅助 ====================

    private CircuitBreakerManager newManager() {
        final CircuitBreakerManager manager = new CircuitBreakerManager();
        manager.initialize(new ModelRouterProperties());
        return manager;
    }

    private ModelServiceRegistry newRegistry(final ModelRouterProperties properties,
                                             final CircuitBreakerManager circuitBreakerManager,
                                             final ConfigMergeService configMergeService) {
        final ServiceTypeResolver serviceTypeResolver = mock(ServiceTypeResolver.class);
        when(serviceTypeResolver.getServiceConfigKey(any())).thenReturn("chat");
        return new ModelServiceRegistry(
                properties,
                mock(ServiceStateManager.class),
                mock(RateLimitManager.class),
                mock(LoadBalancerManager.class),
                circuitBreakerManager,
                mock(FallbackManager.class),
                configMergeService,
                serviceTypeResolver,
                new ConfigConverterHelper(),
                mock(WebClientCacheManager.class),
                mock(RoutingMonitorService.class));
    }

    private ModelRouterProperties.CircuitBreakerConfig config(final Integer failureThreshold,
                                                              final Long timeout,
                                                              final Integer successThreshold) {
        final ModelRouterProperties.CircuitBreakerConfig config = new ModelRouterProperties.CircuitBreakerConfig();
        config.setFailureThreshold(failureThreshold);
        config.setTimeout(timeout);
        config.setSuccessThreshold(successThreshold);
        return config;
    }

    private int intDetail(final CircuitBreakerManager manager, final String instanceId, final String field) {
        return ((Number) manager.getCircuitBreakerDetail(instanceId).get(field)).intValue();
    }

    private long longDetail(final CircuitBreakerManager manager, final String instanceId, final String field) {
        return ((Number) manager.getCircuitBreakerDetail(instanceId).get(field)).longValue();
    }
}
