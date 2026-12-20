package org.unreal.modelrouter.monitor.controller;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCacheAndRetry;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCircuitBreaker;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsDegradationStrategy;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MonitoringHealthChecker;
import org.unreal.modelrouter.monitor.monitoring.config.DynamicMonitoringConfigUpdater;
import org.unreal.modelrouter.monitor.monitoring.security.SecurityAlertService;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2010：{@code GET /api/monitoring/overview} 主体快照缓存 10 秒；告警数不进入缓存，且
 * 逐请求附加时不会污染缓存里的快照。
 */
class MonitoringOverviewCacheTest {

    @SuppressWarnings("unchecked")
    @Test
    void overviewIsCachedTenSecondsAndAlertsDoNotPolluteSnapshot() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            MonitoringProperties properties = mock(MonitoringProperties.class);
            when(properties.isEnabled()).thenReturn(true);
            when(properties.getPrefix()).thenReturn("jairouter");
            when(properties.getEnabledCategories()).thenReturn(Set.of("router", "adapter"));

            MonitoringHealthChecker healthChecker = mock(MonitoringHealthChecker.class);
            MonitoringHealthChecker.HealthCheckResult healthResult =
                    mock(MonitoringHealthChecker.HealthCheckResult.class);
            when(healthResult.isHealthy()).thenReturn(true);
            when(healthChecker.performHealthCheck()).thenReturn(healthResult);

            MetricsDegradationStrategy degradationStrategy = mock(MetricsDegradationStrategy.class);
            MetricsDegradationStrategy.DegradationStatus degradationStatus =
                    mock(MetricsDegradationStrategy.DegradationStatus.class);
            when(degradationStatus.getLevel()).thenReturn(MetricsDegradationStrategy.DegradationLevel.NONE);
            when(degradationStatus.getSamplingRate()).thenReturn(1.0);
            when(degradationStatus.isAutoModeEnabled()).thenReturn(true);
            when(degradationStrategy.getDegradationStatus()).thenReturn(degradationStatus);

            MetricsCircuitBreaker circuitBreaker = mock(MetricsCircuitBreaker.class);
            MetricsCircuitBreaker.CircuitBreakerStats cbStats = mock(MetricsCircuitBreaker.CircuitBreakerStats.class);
            when(cbStats.getState()).thenReturn("CLOSED");
            when(cbStats.getFailureRate()).thenReturn(0.0);
            when(circuitBreaker.getStats()).thenReturn(cbStats);

            SecurityAlertService alertService = mock(SecurityAlertService.class);
            when(alertService.countAlertsLast24Hours()).thenReturn(Mono.just(7L));
            ObjectProvider<SecurityAlertService> alertProvider = mock(ObjectProvider.class);
            when(alertProvider.getIfAvailable()).thenReturn(alertService);

            MonitoringController controller = new MonitoringController(properties,
                    mock(DynamicMonitoringConfigUpdater.class), healthChecker, cache,
                    degradationStrategy, circuitBreaker, alertProvider, mock(SecurityAuditService.class));

            RouterResponse<Map<String, Object>> first = controller.getMonitoringOverview().block();
            assertTrue(first != null && first.isSuccess());
            assertEquals(true, first.getData().get("healthy"));
            assertEquals(7L, first.getData().get("alertsLast24Hours"));
            verify(healthChecker, times(1)).performHealthCheck();
            verify(degradationStrategy, times(1)).getDegradationStatus();
            verify(circuitBreaker, times(1)).getStats();
            assertEquals(1.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(0.0, registry.get("jairouter.metrics.cache.hits").counter().count());
            assertEquals(1, cache.getCacheStats().getCurrentSize());

            RouterResponse<Map<String, Object>> second = controller.getMonitoringOverview().block();
            assertTrue(second != null && second.isSuccess());
            // 响应 data 每次都是新副本（first 的 map 已被第一次附加告警数，第二次拿的是缓存副本再附加）
            assertNotSame(first.getData(), second.getData());
            assertEquals(7L, second.getData().get("alertsLast24Hours"));
            // 主体快照来自缓存：健康检查/降级/熔断不再重复查询
            verify(healthChecker, times(1)).performHealthCheck();
            verify(degradationStrategy, times(1)).getDegradationStatus();
            verify(circuitBreaker, times(1)).getStats();
            // 告警数不在 10 秒快照内，按请求实时查询
            verify(alertService, times(2)).countAlertsLast24Hours();
            assertEquals(1.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(1.0, registry.get("jairouter.metrics.cache.hits").counter().count());

            // 缓存快照本身绝不含逐请求附加的 alertsLast24Hours
            Map<String, Object> snapshot = (Map<String, Object>) cache.getCachedMetric(
                    MonitoringController.OVERVIEW_CACHE_KEY, Object.class);
            assertTrue(snapshot != null && snapshot.containsKey("healthy"));
            assertFalse(snapshot.containsKey("alertsLast24Hours"));

            cache.clearCache();
            RouterResponse<Map<String, Object>> third = controller.getMonitoringOverview().block();
            assertTrue(third != null && third.isSuccess());
            assertEquals(7L, third.getData().get("alertsLast24Hours"));
            verify(healthChecker, times(2)).performHealthCheck();
            verify(alertService, times(3)).countAlertsLast24Hours();
            assertEquals(2.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(1, cache.getCacheStats().getCurrentSize());
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void overviewWithoutAlertServiceStillCached() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            MonitoringProperties properties = mock(MonitoringProperties.class);
            when(properties.getEnabledCategories()).thenReturn(Set.of());
            MonitoringHealthChecker healthChecker = mock(MonitoringHealthChecker.class);
            MonitoringHealthChecker.HealthCheckResult healthResult =
                    mock(MonitoringHealthChecker.HealthCheckResult.class);
            when(healthResult.isHealthy()).thenReturn(false);
            when(healthChecker.performHealthCheck()).thenReturn(healthResult);
            MetricsDegradationStrategy degradationStrategy = mock(MetricsDegradationStrategy.class);
            MetricsDegradationStrategy.DegradationStatus degradationStatus =
                    mock(MetricsDegradationStrategy.DegradationStatus.class);
            when(degradationStatus.getLevel()).thenReturn(MetricsDegradationStrategy.DegradationLevel.NONE);
            when(degradationStrategy.getDegradationStatus()).thenReturn(degradationStatus);
            MetricsCircuitBreaker circuitBreaker = mock(MetricsCircuitBreaker.class);
            MetricsCircuitBreaker.CircuitBreakerStats cbStats = mock(MetricsCircuitBreaker.CircuitBreakerStats.class);
            when(cbStats.getState()).thenReturn("OPEN");
            when(cbStats.getFailureRate()).thenReturn(0.75);
            when(circuitBreaker.getStats()).thenReturn(cbStats);
            ObjectProvider<SecurityAlertService> alertProvider = mock(ObjectProvider.class);
            when(alertProvider.getIfAvailable()).thenReturn(null);

            MonitoringController controller = new MonitoringController(properties,
                    mock(DynamicMonitoringConfigUpdater.class), healthChecker, cache,
                    degradationStrategy, circuitBreaker, alertProvider, mock(SecurityAuditService.class));

            RouterResponse<Map<String, Object>> first = controller.getMonitoringOverview().block();
            RouterResponse<Map<String, Object>> second = controller.getMonitoringOverview().block();
            assertTrue(first != null && second != null);
            assertEquals(false, first.getData().get("healthy"));
            assertFalse(first.getData().containsKey("alertsLast24Hours"));
            assertFalse(second.getData().containsKey("alertsLast24Hours"));
            verify(healthChecker, times(1)).performHealthCheck();
            assertEquals(1.0, registry.get("jairouter.metrics.cache.hits").counter().count());
            assertEquals(List.of(MonitoringController.OVERVIEW_CACHE_KEY), cache.snapshotKeys(10));
        } finally {
            cache.shutdown();
        }
    }
}
