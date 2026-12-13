package org.unreal.modelrouter.router.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1810：资源池策略名缺失/未知时必须回退到该服务类型的负载均衡器，
 * 不能把 null 当 serviceType 传进 {@code LoadBalancerManager.getLoadBalancer}。
 */
@DisplayName("资源池策略 → 负载均衡器回退")
@ExtendWith(MockitoExtension.class)
class ModelServiceRegistryPoolLoadBalancerTest {

    @Mock private LoadBalancerManager loadBalancerManager;
    @Mock private LoadBalancer byStrategy;
    @Mock private LoadBalancer byServiceType;

    @Test
    @DisplayName("POOL-LB-001: 策略名有效时直接使用策略实例")
    void usesStrategyLoadBalancerWhenResolved() {
        when(loadBalancerManager.getLoadBalancerByStrategy("round-robin")).thenReturn(byStrategy);

        assertSame(byStrategy,
                ModelServiceRegistry.resolvePoolLoadBalancer(loadBalancerManager, "round-robin",
                        ModelServiceRegistry.ServiceType.chat));
        verify(loadBalancerManager).getLoadBalancerByStrategy("round-robin");
    }

    @Test
    @DisplayName("POOL-LB-002: 策略为 null 时回退到服务类型负载均衡器，不传 null serviceType")
    void fallsBackToServiceTypeWhenStrategyIsNull() {
        when(loadBalancerManager.getLoadBalancerByStrategy(null)).thenReturn(null);
        when(loadBalancerManager.getLoadBalancer(ModelServiceRegistry.ServiceType.chat)).thenReturn(byServiceType);

        assertSame(byServiceType,
                ModelServiceRegistry.resolvePoolLoadBalancer(loadBalancerManager, null,
                        ModelServiceRegistry.ServiceType.chat));
        // A/B 反证：旧实现此处调用 getLoadBalancer(null)，在真实 manager 上抛 NPE
        verify(loadBalancerManager).getLoadBalancer(ModelServiceRegistry.ServiceType.chat);
    }

    @Test
    @DisplayName("POOL-LB-003: 未知策略名回退到服务类型负载均衡器")
    void fallsBackToServiceTypeWhenStrategyUnknown() {
        when(loadBalancerManager.getLoadBalancerByStrategy("no-such-strategy")).thenReturn(null);
        when(loadBalancerManager.getLoadBalancer(ModelServiceRegistry.ServiceType.embedding)).thenReturn(byServiceType);

        assertSame(byServiceType,
                ModelServiceRegistry.resolvePoolLoadBalancer(loadBalancerManager, "no-such-strategy",
                        ModelServiceRegistry.ServiceType.embedding));
    }
}
