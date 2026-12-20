package org.unreal.modelrouter.monitor.controller;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCacheAndRetry;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #2010：{@code GET /api/dashboard/metrics} 整个响应 10 秒 TTL 缓存（固定 key）。
 */
class DashboardMetricsControllerCacheTest {

    @Test
    void dashboardMetricsResponseIsCachedAndRecomputedAfterClear() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            DashboardMetricsController controller = new DashboardMetricsController(registry, cache);

            RouterResponse<Map<String, Object>> first = controller.getDashboardMetrics().block();
            assertNotNull(first);
            assertTrue(first.isSuccess());
            assertNotNull(first.getData());
            assertTrue(first.getData().containsKey("jvm"));
            assertEquals(1.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(0.0, registry.get("jairouter.metrics.cache.hits").counter().count());
            assertEquals(1, cache.getCacheStats().getCurrentSize());
            List<String> keys = cache.snapshotKeys(10);
            assertEquals(List.of(DashboardMetricsController.DASHBOARD_METRICS_CACHE_KEY), keys);

            RouterResponse<Map<String, Object>> second = controller.getDashboardMetrics().block();
            // 命中缓存：返回同一份已构建响应，不再重新扫描 MeterRegistry
            assertSame(first, second);
            assertEquals(1.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(1.0, registry.get("jairouter.metrics.cache.hits").counter().count());
            assertEquals(1, cache.getCacheStats().getCurrentSize());

            cache.clearCache();
            RouterResponse<Map<String, Object>> third = controller.getDashboardMetrics().block();
            assertNotNull(third);
            assertTrue(third.isSuccess());
            assertNotNull(third.getData());
            assertEquals(2.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(1.0, registry.get("jairouter.metrics.cache.hits").counter().count());
            assertEquals(1, cache.getCacheStats().getCurrentSize());
        } finally {
            cache.shutdown();
        }
    }
}
