package org.unreal.modelrouter.monitor.monitoring.collector;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.monitor.monitoring.MetricsMemoryManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #2011：指标实例缓存必须真正经由 MetricsMemoryManager 落地，命中/未命中/淘汰统计不再空转，
 * 且被淘汰后重新注册仍拿到 Micrometer 中同一个 meter、累计值不丢失。
 */
@DisplayName("DefaultMetricsCollector 指标实例缓存接线（#2011）")
class MeterCacheWiringTest {

    private MonitoringProperties properties;
    private MetricsMemoryManager memoryManager;
    private SimpleMeterRegistry registry;
    private DefaultMetricsCollector collector;

    @BeforeEach
    void setUp() {
        properties = new MonitoringProperties();
        properties.setPrefix("jairouter");
        memoryManager = new MetricsMemoryManager(properties);
        registry = new SimpleMeterRegistry();
        collector = new DefaultMetricsCollector(registry, properties, memoryManager);
    }

    @AfterEach
    void tearDown() {
        memoryManager.shutdown();
    }

    @Test
    @DisplayName("记录指标后缓存大小/未命中/命中计数随真实访问增长")
    void meterLookupsAreRecordedInMemoryManagerStats() {
        collector.recordRequest("chat", "POST", 12L, "200");

        MetricsMemoryManager.MemoryStats first = memoryManager.getMemoryStats();
        assertEquals(2, first.getCacheSize(), "一次请求应缓存 requests_total 计数器与 request_duration 计时器");
        assertEquals(2L, first.getCacheMisses());
        assertEquals(0L, first.getCacheHits());

        collector.recordRequest("chat", "POST", 20L, "200");

        MetricsMemoryManager.MemoryStats second = memoryManager.getMemoryStats();
        assertEquals(2, second.getCacheSize());
        assertEquals(2L, second.getCacheMisses(), "第二次记录应命中已有缓存，不再产生未命中");
        assertEquals(2L, second.getCacheHits(), "第二次记录应产生两次命中（计数器+计时器）");
        assertEquals(0L, second.getEvictions());
        assertTrue(second.getCacheHitRatio() > 0.0);

        assertNotNull(memoryManager.getCacheEntry("counter:requests.total.chat.POST.200"));
        assertNotNull(memoryManager.getCacheEntry("timer:request.duration.chat.POST"));

        Counter counter = registry.get("jairouter_requests_total")
                .tag("service", "chat").tag("method", "POST").tag("status", "200").counter();
        assertNotNull(counter);
        assertEquals(2.0, counter.count());
        Timer timer = registry.get("jairouter_request_duration_seconds")
                .tag("service", "chat").tag("method", "POST").timer();
        assertNotNull(timer);
        assertEquals(2L, timer.count());
    }

    @Test
    @DisplayName("指标实例被 LRU 淘汰后重新注册得到同一个 Counter/Timer，累计值继续累加")
    void evictedMetersRebindToSameRegistryInstance() {
        collector.recordRequest("chat", "POST", 5L, "200");
        Counter before = registry.get("jairouter_requests_total")
                .tag("service", "chat").tag("method", "POST").tag("status", "200").counter();
        Timer beforeTimer = registry.get("jairouter_request_duration_seconds")
                .tag("service", "chat").tag("method", "POST").timer();
        assertNotNull(before);
        assertNotNull(beforeTimer);

        // 填满缓存（2 个真实指标 + dummy 条目 = 10000），再写一条触发淘汰到 80%
        int dummyIndex = 0;
        while (memoryManager.getMemoryStats().getCacheSize() < 10000) {
            memoryManager.putCacheEntry("dummy:" + dummyIndex++, "v");
        }
        memoryManager.putCacheEntry("dummy:trigger", "v");

        MetricsMemoryManager.MemoryStats afterEviction = memoryManager.getMemoryStats();
        assertTrue(afterEviction.getEvictions() > 0L, "写入超过上限后应发生淘汰");
        assertEquals(8001, afterEviction.getCacheSize());
        assertNull(memoryManager.getCacheEntry("counter:requests.total.chat.POST.200"),
                "最早写入且未再访问的计数器应被淘汰");
        assertNull(memoryManager.getCacheEntry("timer:request.duration.chat.POST"),
                "最早写入且未再访问的计时器应被淘汰");

        collector.recordRequest("chat", "POST", 7L, "200");

        assertEquals(2.0, registry.get("jairouter_requests_total")
                .tag("service", "chat").tag("method", "POST").tag("status", "200").counter().count(),
                "淘汰后重新注册的应是 Micrometer 中已存在的同一个 Counter，第一次的计数不能丢");
        assertSame(before, registry.get("jairouter_requests_total")
                .tag("service", "chat").tag("method", "POST").tag("status", "200").counter());
        assertEquals(2L, registry.get("jairouter_request_duration_seconds")
                .tag("service", "chat").tag("method", "POST").timer().count());
        assertSame(beforeTimer, registry.get("jairouter_request_duration_seconds")
                .tag("service", "chat").tag("method", "POST").timer());
        assertTrue(memoryManager.getMemoryStats().getCacheMisses() >= 4L);
    }

    @Test
    @DisplayName("TracingMetricsDelegate 的追踪与缓存指标同样走 MetricsMemoryManager")
    void delegateMetersAlsoGoThroughMemoryManager() {
        collector.recordTrace("trace-1", "span-1", "chat.complete", 30L, true);
        assertNotNull(memoryManager.getCacheEntry("counter:tracing.operations.total.chat.complete.success"));
        assertNotNull(memoryManager.getCacheEntry("timer:tracing.operation.duration.chat.complete"));

        collector.recordCacheTokenUsage("vllm", "instance-1", 300L, 100L);
        assertEquals(4, memoryManager.getMemoryStats().getCacheSize());
        assertNotNull(memoryManager.getCacheEntry("counter:cache.hit.tokens.total.vllm.instance-1"));
        assertNotNull(memoryManager.getCacheEntry("counter:cache.miss.tokens.total.vllm.instance-1"));
        assertNull(memoryManager.getCacheEntry("usage:cache.hit.ratio.vllm.instance-1"),
                "Gauge 绑定的可变对象仍由采集器本地强引用，不进入会淘汰的缓存");
        assertEquals(300.0, registry.get("jairouter_cache_hit_tokens_total")
                .tag("adapter", "vllm").tag("instance", "instance-1").counter().count());
        assertEquals(0.75, registry.get("jairouter_cache_hit_ratio")
                .tag("adapter", "vllm").tag("instance", "instance-1").gauge().value(), 1e-9);
    }

    @Test
    @DisplayName("Gauge 本地绑定对象在缓存淘汰后仍持续更新真实值")
    void gaugesKeepUpdatingAfterEviction() {
        collector.recordCircuitBreaker("chat", "CLOSED", "success");
        int dummyIndex = 0;
        while (memoryManager.getMemoryStats().getCacheSize() < 10000) {
            memoryManager.putCacheEntry("dummy:" + dummyIndex++, "v");
        }
        memoryManager.putCacheEntry("dummy:trigger", "v");
        assertNull(memoryManager.getCacheEntry("counter:circuit.breaker.events.total.chat.success"));

        collector.recordCircuitBreaker("chat", "OPEN", "failure");

        assertEquals(1.0, registry.get("jairouter_circuit_breaker_state")
                .tag("service", "chat").gauge().value(), 1e-9);
        assertEquals(1.0, registry.get("jairouter_circuit_breaker_events_total")
                .tag("service", "chat").tag("event", "failure").counter().count());
    }

    @Test
    @DisplayName("命中率用累积值：淘汰后仍取回历史计数，未记录过的方向不创建零值 Counter")
    void hitRatioUsesCumulativeCountersAfterEviction() {
        collector.recordCacheTokenUsage("vllm", "instance-2", 300L, 100L);
        assertEquals(0.75, registry.get("jairouter_cache_hit_ratio")
                .tag("adapter", "vllm").tag("instance", "instance-2").gauge().value(), 1e-9);
        Counter hitBefore = registry.get("jairouter_cache_hit_tokens_total")
                .tag("adapter", "vllm").tag("instance", "instance-2").counter();
        assertNotNull(hitBefore);

        int dummyIndex = 0;
        while (memoryManager.getMemoryStats().getCacheSize() < 10000) {
            memoryManager.putCacheEntry("dummy:" + dummyIndex++, "v");
        }
        memoryManager.putCacheEntry("dummy:trigger", "v");
        assertNull(memoryManager.getCacheEntry("counter:cache.hit.tokens.total.vllm.instance-2"));
        assertNull(memoryManager.getCacheEntry("counter:cache.miss.tokens.total.vllm.instance-2"));

        collector.recordCacheTokenUsage("vllm", "instance-2", 0L, 100L);
        assertSame(hitBefore, memoryManager.getCacheEntry("counter:cache.hit.tokens.total.vllm.instance-2").getValue(),
                "命中计数被淘汰后应恢复为注册表中同一个 Counter");
        assertEquals(0.6, registry.get("jairouter_cache_hit_ratio")
                .tag("adapter", "vllm").tag("instance", "instance-2").gauge().value(), 1e-9,
                "hit=300/(300+200)：命中 Counter 的历史值不能因淘汰被当成 0");

        collector.recordCacheTokenUsage("vllm", "instance-3", 50L, 0L);
        assertEquals(1.0, registry.get("jairouter_cache_hit_ratio")
                .tag("adapter", "vllm").tag("instance", "instance-3").gauge().value(), 1e-9);
        assertNull(registry.find("jairouter_cache_miss_tokens_total")
                .tag("adapter", "vllm").tag("instance", "instance-3").counter(),
                "从未记录 miss 的方向不应被命中率查询创建零值 Counter");
    }
}
