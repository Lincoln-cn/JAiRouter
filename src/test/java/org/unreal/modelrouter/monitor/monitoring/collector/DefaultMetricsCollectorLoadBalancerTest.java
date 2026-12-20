package org.unreal.modelrouter.monitor.monitoring.collector;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.monitor.monitoring.MetricsMemoryManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 负载均衡选择计数的实例标签必须逐实例拆序列（#1814）。
 */
class DefaultMetricsCollectorLoadBalancerTest {

    private static double count(final SimpleMeterRegistry registry, final String strategy, final String instance) {
        final Counter counter = registry.find("jairouter_loadbalancer_selections_total")
                .tag("service", "chat")
                .tag("strategy", strategy)
                .tag("instance", instance)
                .counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    @DisplayName("同一策略选到不同实例，instance 标签各成一条序列（#1814）")
    void selectionsKeepPerInstanceSeries() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final MonitoringProperties properties = new MonitoringProperties();
        final DefaultMetricsCollector collector = new DefaultMetricsCollector(registry, properties,
                new MetricsMemoryManager(properties));

        collector.recordLoadBalancer("chat", "least_connections", "inst-a");
        collector.recordLoadBalancer("chat", "least_connections", "inst-b");
        collector.recordLoadBalancer("chat", "least_connections", "inst-a");

        assertThat(count(registry, "least_connections", "inst-a")).isEqualTo(2.0);
        assertThat(count(registry, "least_connections", "inst-b")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("实例名为空时落 unknown 标签，不抛异常（#1814）")
    void nullInstanceFallsBackToUnknown() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final MonitoringProperties properties = new MonitoringProperties();
        final DefaultMetricsCollector collector = new DefaultMetricsCollector(registry, properties,
                new MetricsMemoryManager(properties));

        collector.recordLoadBalancer("chat", "random", null);
        collector.recordLoadBalancer("chat", "random", "  ");

        assertThat(count(registry, "random", "unknown")).isEqualTo(2.0);
    }
}
