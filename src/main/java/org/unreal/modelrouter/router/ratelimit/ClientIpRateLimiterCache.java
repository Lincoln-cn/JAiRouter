package org.unreal.modelrouter.router.ratelimit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 客户端 IP 限流器缓存
 *
 * 使用 Caffeine 替代 ConcurrentHashMap，解决内存泄漏风险：
 * - 自动过期清理：30 分钟无访问自动移除
 * - 内存上限：最多 10000 条目
 * - 统计功能：命中率、淘汰数
 *
 * @author JAiRouter Team
 * @since v2.7.10
 */
public final class ClientIpRateLimiterCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(ClientIpRateLimiterCache.class);

    // 缓存配置
    private static final int MAX_SIZE = 10000;
    private static final int EXPIRE_MINUTES = 30;

    // 统计信息
    private final AtomicLong hitCount = new AtomicLong(0);
    private final AtomicLong missCount = new AtomicLong(0);
    private final AtomicLong evictionCount = new AtomicLong(0);

    // Caffeine 缓存：serviceType:dimension:keyValue -> RateLimiter
    private final Cache<String, RateLimiter> cache;

    /**
     * 默认构造：容量 10000、30 分钟无访问过期（#1267 之前的硬编码值）。
     */
    public ClientIpRateLimiterCache() {
        this(MAX_SIZE, EXPIRE_MINUTES);
    }

    /**
     * 可配置构造（#1267）：容量与过期时间由调用方传入，避免硬编码。
     *
     * @param maxSize       最大条目数
     * @param expireMinutes 无访问过期时间（分钟）
     */
    public ClientIpRateLimiterCache(final int maxSize, final int expireMinutes) {
        this.cache = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterAccess(expireMinutes, TimeUnit.MINUTES)
                .removalListener((String key, RateLimiter value, RemovalCause cause) -> {
                    if (cause.wasEvicted()) {
                        evictionCount.incrementAndGet();
                        LOGGER.debug("Rate limiter evicted: key={}, cause={}", key, cause);
                    }
                })
                .recordStats()
                .build();

        LOGGER.info("ClientIpRateLimiterCache initialized: maxSize={}, expireAfterAccess={}min",
                maxSize, expireMinutes);
    }

    /**
     * 获取限流器
     *
     * @param serviceType 服务类型
     * @param dimension   限流键维度（#161）
     * @param keyValue    维度对应的键值（客户端 IP / API Key ID / 租户）
     * @param loader      加载器（缓存未命中时调用）；接收生成的缓存键，
     *                    分布式实现需要它作为 Redis key 的一部分（#161）
     * @return 限流器
     */
    public RateLimiter get(final ServiceType serviceType, final RateLimitKeyDimension dimension,
                           final String keyValue,
                           final java.util.function.Function<String, RateLimiter> loader) {
        return get(serviceType, dimension, keyValue, null, loader);
    }

    /**
     * 获取限流器（带限流参数签名，见 {@link #get(ServiceType, RateLimitKeyDimension, String, String, java.util.function.Function)}）。
     *
     * @param configSignature 当前生效的限流参数签名（算法/容量/速率）#1459：
     *                    控制台改限流参数后键随之变化，旧限流器不再被复用，新参数立即生效
     */
    public RateLimiter get(final ServiceType serviceType, final RateLimitKeyDimension dimension,
                           final String keyValue, final String configSignature,
                           final java.util.function.Function<String, RateLimiter> loader) {
        final String key = generateKey(serviceType, dimension, keyValue, configSignature);
        final RateLimiter existing = cache.getIfPresent(key);

        if (existing != null) {
            hitCount.incrementAndGet();
            return existing;
        }

        // #878：用 Caffeine 的原子 get(key, loader) 装载。旧实现是「getIfPresent 为 null 后各线程
        // 自己 new 一个再 put」，并发首次访问同一键时会造出多个限流器，各自持有独立令牌桶，
        // 于是同一个客户端在窗口内能拿到 N 倍的配额（N = 并发数）。
        return cache.get(key, ignored -> {
            missCount.incrementAndGet();
            return loader.apply(key);
        });
    }

    /**
     * 获取已存在的限流器（不创建）
     */
    public RateLimiter getIfPresent(final ServiceType serviceType, final RateLimitKeyDimension dimension,
                                    final String keyValue) {
        String key = generateKey(serviceType, dimension, keyValue);
        RateLimiter limiter = cache.getIfPresent(key);
        if (limiter != null) {
            hitCount.incrementAndGet();
        } else {
            missCount.incrementAndGet();
        }
        return limiter;
    }

    /**
     * 放入限流器
     */
    public void put(final ServiceType serviceType, final RateLimitKeyDimension dimension,
                    final String keyValue, final RateLimiter limiter) {
        String key = generateKey(serviceType, dimension, keyValue);
        cache.put(key, limiter);
    }

    /**
     * 移除限流器
     */
    public void invalidate(final ServiceType serviceType, final RateLimitKeyDimension dimension,
                           final String keyValue) {
        String key = generateKey(serviceType, dimension, keyValue);
        cache.invalidate(key);
    }

    /**
     * 只失效指定服务类型的限流器（#1594）。
     *
     * <p>配置刷新按服务触发；整体清空会让其余服务的现存限流器一起被重建，
     * 丢掉它们本轮窗口已累计的配额消耗。</p>
     *
     * @param serviceType 服务类型
     */
    public void invalidateByServiceType(final ServiceType serviceType) {
        if (serviceType == null) {
            invalidateAll();
            return;
        }
        final String prefix = serviceType.name() + ":";
        cache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    }

    /**
     * 清空缓存
     */
    public void invalidateAll() {
        cache.invalidateAll();
        LOGGER.info("ClientIpRateLimiterCache cleared");
    }
    /**
     * 获取缓存大小
     */
    public long size() {
        return cache.estimatedSize();
    }

    /**
     * 获取缓存统计信息
     */
    public CacheStats getStats() {
        com.github.benmanes.caffeine.cache.stats.CacheStats stats = cache.stats();
        return new CacheStats(
                hitCount.get(),
                missCount.get(),
                evictionCount.get(),
                size(),
                stats.hitRate()
        );
    }

    /**
     * 生成缓存键。
     *
     * <p>带维度前缀：同一服务在切换维度（如 {@code client-ip} → {@code api-key}）后，
     * 即使键值字面相同也不会复用彼此的限流器状态（#161）。</p>
     */
    private String generateKey(final ServiceType serviceType, final RateLimitKeyDimension dimension,
                               final String keyValue) {
        return generateKey(serviceType, dimension, keyValue, null);
    }

    /**
     * 生成缓存键（含限流参数签名）。
     *
     * <p>#1459：签名参与键，控制台修改限流参数后新键未命中 → 用新参数重建限流器，
     * 不必等 Caffeine 的 {@code expireAfterAccess}（默认 30 分钟）自然过期。
     * 旧签名对应的限流器会按访问过期被淘汰。</p>
     */
    private String generateKey(final ServiceType serviceType, final RateLimitKeyDimension dimension,
                               final String keyValue, final String configSignature) {
        final RateLimitKeyDimension dim =
                dimension != null ? dimension : RateLimitKeyDimension.CLIENT_IP;
        final String base = serviceType.name() + ":" + dim.configValue() + ":" + keyValue;
        if (configSignature == null || configSignature.isBlank()) {
            return base;
        }
        return base + ":" + configSignature;
    }

    /**
     * 缓存统计信息
     */
    public static final class CacheStats {
        private final long hitCount;
        private final long missCount;
        private final long evictionCount;
        private final long size;
        private final double hitRate;

        public CacheStats(final long hitCount, final long missCount, final long evictionCount,
                          final long size, final double hitRate) {
            this.hitCount = hitCount;
            this.missCount = missCount;
            this.evictionCount = evictionCount;
            this.size = size;
            this.hitRate = hitRate;
        }

        public long getHitCount() {
            return hitCount;
        }

        public long getMissCount() {
            return missCount;
        }

        public long getEvictionCount() {
            return evictionCount;
        }

        public long getSize() {
            return size;
        }

        public double getHitRate() {
            return hitRate;
        }

        @Override
        public String toString() {
            return String.format("CacheStats{hits=%d, misses=%d, evictions=%d, size=%d, hitRate=%.2f%%}",
                    hitCount, missCount, evictionCount, size, hitRate * 100);
        }
    }
}
