package org.unreal.modelrouter.router.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.monitor.RoutingMonitorService;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #1850：熔断状态判定必须是只读的——过滤阶段不得把 OPEN 推进到 HALF_OPEN，
 * 只有真正选中要执行的实例时才占用一次探针名额。
 */
class SelectInstanceCircuitProbeTest {

    private static ModelRouterProperties.ModelInstance instance(final String id, final String name,
                                                                final String baseUrl) {
        ModelRouterProperties.ModelInstance i = new ModelRouterProperties.ModelInstance();
        i.setInstanceId(id);
        i.setName(name);
        i.setBaseUrl(baseUrl);
        i.setStatus("active");
        return i;
    }

    @Test
    @DisplayName("1850-003 过滤阶段不推进熔断状态、不占探测位；选中实例才转 HALF_OPEN")
    void filteringDoesNotAdvanceCircuitState() throws Exception {
        final CircuitBreakerManager manager = new CircuitBreakerManager();
        ModelRouterProperties.CircuitBreakerConfig cfg = new ModelRouterProperties.CircuitBreakerConfig();
        cfg.setFailureThreshold(1);
        cfg.setTimeout(40L);
        cfg.setSuccessThreshold(2);
        manager.applyConfig(cfg);

        final ServiceStateManager health = mock(ServiceStateManager.class);
        when(health.isInstanceHealthy(any(), any())).thenReturn(true);
        final SelectInstanceOptimizer optimizer = new SelectInstanceOptimizer(health, manager);

        ModelRouterProperties.ModelInstance a = instance("inst-a", "gpt-4", "http://a.local");
        ModelRouterProperties.ModelInstance b = instance("inst-b", "gpt-4", "http://b.local");

        manager.recordFailure(a.getInstanceId(), a.getBaseUrl());
        manager.recordFailure(b.getInstanceId(), b.getBaseUrl());
        assertEquals(CircuitBreaker.State.OPEN, manager.getState(a.getInstanceId(), a.getBaseUrl()));
        assertEquals(CircuitBreaker.State.OPEN, manager.getState(b.getInstanceId(), b.getBaseUrl()));
        Thread.sleep(80);

        List<ModelRouterProperties.ModelInstance> filtered =
                optimizer.filterAvailableInstances(List.of(a, b), "gpt-4", ModelServiceRegistry.ServiceType.chat);

        assertEquals(2, filtered.size(), "OPEN 超时后应视为可用并进入候选集");
        assertEquals(CircuitBreaker.State.OPEN, manager.getState(a.getInstanceId(), a.getBaseUrl()),
                "过滤阶段必须只读，不得把 OPEN 推进为 HALF_OPEN");

        final RateLimitManager rateLimit = mock(RateLimitManager.class);
        when(rateLimit.tryAcquireInstance(any())).thenReturn(true);
        final RoutingMonitorService monitor = mock(RoutingMonitorService.class);
        final ServiceInstanceSelector selector =
                new ServiceInstanceSelector(health, rateLimit, manager, monitor);
        final LoadBalancer lb = mock(LoadBalancer.class);
        when(lb.selectInstance(anyList(), any(), any())).thenReturn(b);

        ModelRouterProperties.ModelInstance selected = selector.selectWithRateLimit(
                filtered, lb, null, "1.2.3.4", ModelServiceRegistry.ServiceType.chat, "gpt-4");

        assertSame(b, selected);
        assertEquals(CircuitBreaker.State.HALF_OPEN, manager.getState(b.getInstanceId(), b.getBaseUrl()),
                "被选中的实例应占用一次探针名额并转为 HALF_OPEN");
        assertEquals(CircuitBreaker.State.OPEN, manager.getState(a.getInstanceId(), a.getBaseUrl()),
                "未被选中的 a 仍应停在 OPEN");
    }
}
