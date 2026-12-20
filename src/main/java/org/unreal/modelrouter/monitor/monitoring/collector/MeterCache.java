package org.unreal.modelrouter.monitor.monitoring.collector;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Timer;
import org.unreal.modelrouter.monitor.monitoring.MetricsMemoryManager;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Micrometer 指标实例的缓存入口（issue #2011）。
 *
 * <p>此前 {@link DefaultMetricsCollector} 与 {@link TracingMetricsDelegate} 各自维护无界的
 * {@code ConcurrentHashMap<String, Meter>}，而 {@link MetricsMemoryManager} 里的缓存
 * 从未有写入方，导致 LRU 淘汰、命中/未命中统计全部空转。现在所有 Counter/Timer/
 * DistributionSummary 实例的创建与查找都委托给 {@link MetricsMemoryManager}：
 * 缓存 key 带上类型前缀避免同名冲突，命中即复用同一 Micrometer meter；被淘汰后再次调用
 * 会重新 {@code register}，Micrometer 对相同 id 返回已注册的同一个实例，因此累计值不会丢失。
 *
 * <p>Gauge 绑定的可变对象（AtomicLong/AtomicReference）不在这里缓存：Micrometer 的
 * Gauge 注册后始终持有首次绑定的对象，重新注册不会替换绑定，缓存被淘汰后更新新对象
 * 不会反映到指标上，所以 Gauge 的持有对象仍由采集器本地强引用。
 */
final class MeterCache {

    private final MetricsMemoryManager memoryManager;
    // 记录曾注册过的 key（只存字符串，不持有 meter 引用）：用于区分「从未创建」与「已创建但被淘汰」，
    // 前者按原语义返回 null，后者可按相同 id 重新注册取回 Micrometer 中累计值仍在的同一个 Counter。
    private final Set<String> everRegistered = ConcurrentHashMap.newKeySet();

    MeterCache(final MetricsMemoryManager memoryManager) {
        this.memoryManager = memoryManager;
    }

    Counter counter(final String key, final Supplier<Counter> creator) {
        return getOrCreate("counter:" + key, Counter.class, creator);
    }

    Timer timer(final String key, final Supplier<Timer> creator) {
        return getOrCreate("timer:" + key, Timer.class, creator);
    }

    DistributionSummary summary(final String key, final Supplier<DistributionSummary> creator) {
        return getOrCreate("summary:" + key, DistributionSummary.class, creator);
    }

    /**
     * 取回已注册过的 Counter；从未注册过时返回 null（不创建零值 Counter）。
     * 缓存条目被淘汰时会按相同 id 重新注册——Micrometer 返回注册表中已存在的同一个实例，累计值不丢。
     */
    Counter restoreCounterIfRegistered(final String key, final Supplier<Counter> creator) {
        final String cacheKey = "counter:" + key;
        final MetricsMemoryManager.CacheEntry entry = memoryManager.getCacheEntry(cacheKey);
        if (entry != null && Counter.class.isInstance(entry.getValue())) {
            return Counter.class.cast(entry.getValue());
        }
        if (!everRegistered.contains(cacheKey)) {
            return null;
        }
        final Counter created = creator.get();
        memoryManager.putCacheEntry(cacheKey, created);
        everRegistered.add(cacheKey);
        return created;
    }

    private <T> T getOrCreate(final String cacheKey, final Class<T> type, final Supplier<T> creator) {
        final MetricsMemoryManager.CacheEntry entry = memoryManager.getCacheEntry(cacheKey);
        if (entry != null && type.isInstance(entry.getValue())) {
            return type.cast(entry.getValue());
        }
        final T created = creator.get();
        memoryManager.putCacheEntry(cacheKey, created);
        everRegistered.add(cacheKey);
        return created;
    }
}
