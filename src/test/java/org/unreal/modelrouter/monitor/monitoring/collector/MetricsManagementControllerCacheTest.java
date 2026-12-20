package org.unreal.modelrouter.monitor.monitoring.collector;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.monitor.monitoring.MetricsMemoryManager;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCacheAndRetry;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCircuitBreaker;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsDegradationStrategy;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MonitoringHealthChecker;
import org.unreal.modelrouter.monitor.monitoring.config.DynamicMonitoringConfigUpdater;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2010：{@code /actuator/metrics} 下 6 个只读聚合统计端点有 10 秒 TTL 缓存；自身统计
 * {@code /cache-retry} 与清缓存端点不受缓存影响。
 */
class MetricsManagementControllerCacheTest {

    @Test
    void readOnlyAggregateEndpointsAreCachedAndCacheRetryStaysLive() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            MonitoringProperties properties = mock(MonitoringProperties.class);
            when(properties.isEnabled()).thenReturn(true);
            when(properties.getPrefix()).thenReturn("jairouter");
            when(properties.getEnabledCategories()).thenReturn(Set.of("router"));

            AsyncMetricsCollector async = mock(AsyncMetricsCollector.class);
            AsyncMetricsCollector.PerformanceStats perf = mock(AsyncMetricsCollector.PerformanceStats.class);
            when(perf.isAsyncProcessingEnabled()).thenReturn(true);
            when(async.getPerformanceStats()).thenReturn(perf);

            MetricsCircuitBreaker circuitBreaker = mock(MetricsCircuitBreaker.class);
            MetricsCircuitBreaker.CircuitBreakerStats cbStats = mock(MetricsCircuitBreaker.CircuitBreakerStats.class);
            when(cbStats.getState()).thenReturn("CLOSED");
            when(circuitBreaker.getStats()).thenReturn(cbStats);

            MetricsMemoryManager memoryManager = mock(MetricsMemoryManager.class);
            MetricsMemoryManager.MemoryStats memoryStats = mock(MetricsMemoryManager.MemoryStats.class);
            when(memoryManager.getMemoryStats()).thenReturn(memoryStats);

            DynamicMonitoringConfigUpdater configUpdater = mock(DynamicMonitoringConfigUpdater.class);

            MetricsDegradationStrategy degradation = mock(MetricsDegradationStrategy.class);
            MetricsDegradationStrategy.DegradationStatus degradationStatus =
                    mock(MetricsDegradationStrategy.DegradationStatus.class);
            when(degradationStatus.getLevel()).thenReturn(MetricsDegradationStrategy.DegradationLevel.NONE);
            when(degradation.getDegradationStatus()).thenReturn(degradationStatus);

            MonitoringHealthChecker healthChecker = mock(MonitoringHealthChecker.class);
            MonitoringHealthChecker.HealthCheckResult healthResult =
                    mock(MonitoringHealthChecker.HealthCheckResult.class);
            when(healthResult.isHealthy()).thenReturn(true);
            when(healthResult.getDetails()).thenReturn(Map.of("k", "v"));
            when(healthResult.getIssues()).thenReturn("none");
            when(healthChecker.performHealthCheck()).thenReturn(healthResult);

            MetricsManagementController controller = new MetricsManagementController(properties, async,
                    circuitBreaker, memoryManager, configUpdater, degradation, cache, healthChecker);

            // /memory：两次请求只计算一次
            assertNotNull(controller.getMemoryStats().getBody());
            assertNotNull(controller.getMemoryStats().getBody());
            verify(memoryManager, times(1)).getMemoryStats();

            // /performance：两次请求只计算一次
            clearInvocations(async);
            assertNotNull(controller.getPerformanceStats().getBody());
            assertNotNull(controller.getPerformanceStats().getBody());
            verify(async, times(1)).getPerformanceStats();

            // /status：两次请求只聚合一次（内部读取性能统计与熔断统计，但走自己的缓存键）
            clearInvocations(async, circuitBreaker);
            assertEquals(true, controller.getMonitoringStatus().getBody().get("enabled"));
            assertEquals(true, controller.getMonitoringStatus().getBody().get("enabled"));
            verify(async, times(1)).getPerformanceStats();
            verify(circuitBreaker, times(1)).getStats();

            // /circuit-breaker：两次请求只读取一次
            clearInvocations(circuitBreaker);
            assertNotNull(controller.getCircuitBreakerStats().getBody());
            assertNotNull(controller.getCircuitBreakerStats().getBody());
            verify(circuitBreaker, times(1)).getStats();

            // /degradation：两次请求只读取一次
            clearInvocations(degradation);
            assertNotNull(controller.getDegradationStatus().getBody());
            assertNotNull(controller.getDegradationStatus().getBody());
            verify(degradation, times(1)).getDegradationStatus();

            // /health：两次请求只做一次健康检查
            clearInvocations(healthChecker);
            assertEquals("UP", controller.getHealth().getBody().get("status"));
            assertEquals("UP", controller.getHealth().getBody().get("status"));
            verify(healthChecker, times(1)).performHealthCheck();

            // 6 个缓存键都已回填：misses 6 / hits 6
            assertEquals(6, cache.getCacheStats().getCurrentSize());
            assertEquals(6.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(6.0, registry.get("jairouter.metrics.cache.hits").counter().count());

            // /cache-retry 是自身统计，不缓存：新写入一条缓存后立刻可见
            MetricsCacheAndRetry.CacheStats before = controller.getCacheRetryStats().getBody();
            assertNotNull(before);
            assertEquals(6, before.getCurrentSize());
            cache.cacheMetric("probe", "x", Duration.ofSeconds(5));
            MetricsCacheAndRetry.CacheStats after = controller.getCacheRetryStats().getBody();
            assertNotNull(after);
            assertEquals(7, after.getCurrentSize());

            // clear-cache 端点清空真实缓存；之后 /memory 重新计算并回填
            assertEquals(200, controller.clearCache().getStatusCode().value());
            assertEquals(0, cache.getCacheStats().getCurrentSize());
            clearInvocations(memoryManager);
            assertNotNull(controller.getMemoryStats().getBody());
            verify(memoryManager, times(1)).getMemoryStats();
            assertEquals(7.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(6.0, registry.get("jairouter.metrics.cache.hits").counter().count());
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void loaderFailureIsNotCachedAndEndpointKeepsExisting500Semantics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            MetricsMemoryManager memoryManager = mock(MetricsMemoryManager.class);
            when(memoryManager.getMemoryStats())
                    .thenThrow(new RuntimeException("boom"))
                    .thenReturn(mock(MetricsMemoryManager.MemoryStats.class));
            MetricsManagementController controller = new MetricsManagementController(
                    mock(MonitoringProperties.class), mock(AsyncMetricsCollector.class),
                    mock(MetricsCircuitBreaker.class), memoryManager, mock(DynamicMonitoringConfigUpdater.class),
                    mock(MetricsDegradationStrategy.class), cache, mock(MonitoringHealthChecker.class));

            assertEquals(500, controller.getMemoryStats().getStatusCode().value());
            assertEquals(0, cache.getCacheStats().getCurrentSize());
            assertEquals(1.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(0.0, registry.get("jairouter.metrics.cache.hits").counter().count());

            assertTrue(controller.getMemoryStats().getStatusCode().is2xxSuccessful());
            assertEquals(1, cache.getCacheStats().getCurrentSize());
            assertEquals(2.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(0.0, registry.get("jairouter.metrics.cache.hits").counter().count());
            verify(memoryManager, times(2)).getMemoryStats();
        } finally {
            cache.shutdown();
        }
    }
}
