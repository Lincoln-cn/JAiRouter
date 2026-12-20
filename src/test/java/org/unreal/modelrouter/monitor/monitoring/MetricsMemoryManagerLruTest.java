package org.unreal.modelrouter.monitor.monitoring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.MonitoringProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #2011：缓存淘汰必须按「最近访问」而不是「写入顺序」——被读过的旧条目要留下，
 * 未被访问的条目先淘汰；命中/未命中计数同步反映。
 */
@DisplayName("MetricsMemoryManager LRU 淘汰与统计（#2011）")
class MetricsMemoryManagerLruTest {

    private MetricsMemoryManager manager;

    @BeforeEach
    void setUp() {
        manager = new MetricsMemoryManager(new MonitoringProperties());
    }

    @AfterEach
    void tearDown() {
        manager.shutdown();
    }

    @Test
    @DisplayName("访问过的旧条目在淘汰时保留，未访问的条目先被淘汰")
    void recentlyAccessedEntrySurvivesEviction() {
        for (int i = 0; i < 10000; i++) {
            manager.putCacheEntry("key-" + i, "value-" + i);
        }
        assertEquals(10000, manager.getMemoryStats().getCacheSize());
        assertEquals(0L, manager.getMemoryStats().getEvictions());

        // 访问最早写入的 key-0，使其成为最近使用条目
        MetricsMemoryManager.CacheEntry refreshed = manager.getCacheEntry("key-0");
        assertNotNull(refreshed);
        assertEquals("value-0", refreshed.getValue());

        // 写入第 10001 个条目：触发淘汰到 80%（8000），随后写入新条目后为 8001
        manager.putCacheEntry("key-10000", "value-10000");

        MetricsMemoryManager.MemoryStats stats = manager.getMemoryStats();
        assertEquals(8001, stats.getCacheSize());
        assertEquals(2000L, stats.getEvictions());
        assertEquals(1L, stats.getCacheHits());
        assertEquals(0L, stats.getCacheMisses());

        assertNull(manager.getCacheEntry("key-1"), "key-1 未被访问且最旧，应先被淘汰");
        assertNull(manager.getCacheEntry("key-2000"), "淘汰 2000 条内应包含 key-2000");
        assertNotNull(manager.getCacheEntry("key-0"), "刚刚访问过的 key-0 不应被淘汰");
        assertNotNull(manager.getCacheEntry("key-10000"));
        assertNotNull(manager.getCacheEntry("key-2001"), "第 2001 条不在本次淘汰范围");
        assertEquals(1L, stats.getCacheHits());
    }

    @Test
    @DisplayName("命中/未命中统计随读写准确累计")
    void hitAndMissCountersTrackLookups() {
        manager.putCacheEntry("a", 1);
        assertNotNull(manager.getCacheEntry("a"));
        assertNotNull(manager.getCacheEntry("a"));
        assertNull(manager.getCacheEntry("missing"));

        MetricsMemoryManager.MemoryStats stats = manager.getMemoryStats();
        assertEquals(1, stats.getCacheSize());
        assertEquals(2L, stats.getCacheHits());
        assertEquals(1L, stats.getCacheMisses());
        assertEquals(2.0 / 3.0, stats.getCacheHitRatio(), 1e-9);
        assertTrue(stats.getEvictions() == 0L);
    }

    @Test
    @DisplayName("clearCache 清空条目并保留累计统计")
    void clearCacheKeepsCounters() {
        manager.putCacheEntry("a", 1);
        manager.getCacheEntry("a");
        manager.getCacheEntry("missing");

        manager.clearCache();

        MetricsMemoryManager.MemoryStats stats = manager.getMemoryStats();
        assertEquals(0, stats.getCacheSize());
        assertEquals(1L, stats.getCacheHits());
        assertEquals(1L, stats.getCacheMisses());
        assertNull(manager.getCacheEntry("a"));
    }
}
