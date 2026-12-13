package org.unreal.modelrouter.router.loadbalancer.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.router.cost.ModelPrice;
import org.unreal.modelrouter.router.cost.ModelPricingService;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1768：成本感知策略的指标口径。
 *
 * <p>选择计数必须记在「配置的策略」（cost_aware）名下；委托给最少连接时另记一条
 * 委托事件，调用方才能从指标上区分「成本感知生效」与「退化成语义上的 least_connections」。</p>
 */
@DisplayName("#1768 成本感知：指标口径")
class CostAwareLoadBalancerMetricsTest {

    private LeastConnectionsLoadBalancer delegate;
    private ModelPricingService pricing;
    private MetricsCollector metrics;
    private CostAwareLoadBalancer loadBalancer;

    @BeforeEach
    void setUp() {
        delegate = mock(LeastConnectionsLoadBalancer.class);
        pricing = mock(ModelPricingService.class);
        metrics = mock(MetricsCollector.class);
        loadBalancer = new CostAwareLoadBalancer(delegate, pricing, metrics);
    }

    private static ModelRouterProperties.ModelInstance instance(final String id, final String provider,
                                                              final String model) {
        final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setName(id);
        instance.setBaseUrl("http://" + id + ".test");
        if (provider != null) {
            final Map<String, String> tags = new HashMap<>();
            tags.put("provider", provider);
            tags.put("model", model);
            instance.setTags(tags);
        }
        return instance;
    }

    private void price(final String provider, final String model, final String input, final String output) {
        when(pricing.lookupCurrent(eq(provider), eq(model))).thenReturn(Optional.of(
                new ModelPrice(new BigDecimal(input), new BigDecimal(output), "USD")));
    }

    @Test
    @DisplayName("METRIC-001 由成本档直选时，选择计数归到 cost_aware，且不记委托事件")
    void recordsConfiguredStrategyWhenCostDecides() {
        final ModelRouterProperties.ModelInstance cheap = instance("cheap", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance pricey = instance("pricey", "openai", "gpt-4");
        price("openai", "gpt-4o", "1", "0");
        price("openai", "gpt-4", "2", "0");

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(List.of(cheap, pricey), "10.0.0.1", "chat");

        assertThat(selected).isSameAs(cheap);
        verify(metrics).recordLoadBalancer("chat", "cost_aware", "cheap");
        verify(metrics, never()).recordLoadBalancerDelegation(anyString(), anyString(), anyString());
        verify(delegate, never()).selectInstance(anyList(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("METRIC-002 价格表为空而委托时，记一条 cost_aware → least_connections 的委托事件")
    void recordsDelegationWhenAllUnpriced() {
        final ModelRouterProperties.ModelInstance a = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance b = instance("b", "openai", "gpt-4");
        final List<ModelRouterProperties.ModelInstance> instances = List.of(a, b);
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(a);

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(instances, "10.0.0.1", "chat");

        assertThat(selected).isSameAs(a);
        verify(metrics).recordLoadBalancerDelegation("chat", "cost_aware", "least_connections");
        verify(metrics, never()).recordLoadBalancer(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("METRIC-003 同价档存在多个实例时，委托被委托策略并记委托事件")
    void recordsDelegationWhenCheapestTierIsAmbiguous() {
        final ModelRouterProperties.ModelInstance a = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance b = instance("b", "openai", "gpt-4o-mini");
        final ModelRouterProperties.ModelInstance c = instance("c", "openai", "gpt-4");
        final List<ModelRouterProperties.ModelInstance> instances = List.of(a, b, c);
        price("openai", "gpt-4o", "1", "0");
        price("openai", "gpt-4o-mini", "1", "0");
        price("openai", "gpt-4", "3", "0");
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(b);

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(instances, "10.0.0.1", "chat");

        assertThat(selected).isSameAs(b);
        verify(metrics).recordLoadBalancerDelegation("chat", "cost_aware", "least_connections");
    }

    @Test
    @DisplayName("METRIC-004 未注入指标出口时不抛异常，选择语义不变")
    void selectionWorksWithoutMetrics() {
        final CostAwareLoadBalancer withoutMetrics = new CostAwareLoadBalancer(delegate, pricing, null);
        final ModelRouterProperties.ModelInstance only = instance("only", "openai", "gpt-4o");

        assertThat(withoutMetrics.selectInstance(List.of(only), "10.0.0.1", "chat")).isSameAs(only);
    }
}
