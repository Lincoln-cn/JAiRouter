package org.unreal.modelrouter.router.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import org.unreal.modelrouter.router.ratelimit.impl.TokenBucketRateLimiter;

/**
 * #1459：客户端维度限流器的缓存键必须包含限流参数。
 *
 * <p>修复前缓存键是「服务:维度:键值」，控制台改算法/容量/速率后键不变，旧限流器继续用旧参数，
 * 最长要等 {@code expireAfterAccess}（默认 30 分钟）自然过期。修复后签名参与键，参数一变即重建。</p>
 */
@DisplayName("#1459 客户端限流缓存的参数签名")
class ClientIpRateLimiterCacheSignatureTest {

    @Test
    @DisplayName("1459-001 同一签名复用同一个限流器，loader 只执行一次")
    void sameSignatureReusesLimiter() {
        final ClientIpRateLimiterCache cache = new ClientIpRateLimiterCache();
        final AtomicInteger loads = new AtomicInteger();

        final RateLimiter first = cache.get(ServiceType.chat, RateLimitKeyDimension.CLIENT_IP,
                "203.0.113.7", "token-bucket|100|10", key -> {
                    loads.incrementAndGet();
                    return new TokenBucketRateLimiter(new RateLimitConfig("token-bucket", 10, 100, "client"));
                });
        final RateLimiter second = cache.get(ServiceType.chat, RateLimitKeyDimension.CLIENT_IP,
                "203.0.113.7", "token-bucket|100|10", key -> {
                    loads.incrementAndGet();
                    return new TokenBucketRateLimiter(new RateLimitConfig("token-bucket", 10, 100, "client"));
                });

        assertSame(first, second, "同一签名必须命中同一个限流器");
        assertEquals(1, loads.get(), "同一签名不能重复装载");
    }

    @Test
    @DisplayName("1459-002 参数变化后签名不同，重新装载限流器")
    void changedSignatureCreatesNewLimiter() {
        final ClientIpRateLimiterCache cache = new ClientIpRateLimiterCache();

        final RateLimiter before = cache.get(ServiceType.chat, RateLimitKeyDimension.CLIENT_IP,
                "203.0.113.7", "token-bucket|100|10",
                key -> new TokenBucketRateLimiter(new RateLimitConfig("token-bucket", 10, 100, "client")));
        final RateLimiter after = cache.get(ServiceType.chat, RateLimitKeyDimension.CLIENT_IP,
                "203.0.113.7", "token-bucket|100|50",
                key -> new TokenBucketRateLimiter(new RateLimitConfig("token-bucket", 50, 100, "client")));

        assertNotSame(before, after, "参数变化后必须换用新的限流器");
    }

    @Test
    @DisplayName("1459-003 带签名与不带签名的键互不影响")
    void signedAndUnsignedKeysAreIsolated() {
        final ClientIpRateLimiterCache cache = new ClientIpRateLimiterCache();

        final RateLimiter unsigned = cache.get(ServiceType.chat, RateLimitKeyDimension.CLIENT_IP,
                "203.0.113.7",
                key -> new TokenBucketRateLimiter(new RateLimitConfig("token-bucket", 10, 100, "client")));
        final RateLimiter signed = cache.get(ServiceType.chat, RateLimitKeyDimension.CLIENT_IP,
                "203.0.113.7", "leaky-bucket|100|10",
                key -> new TokenBucketRateLimiter(new RateLimitConfig("leaky-bucket", 10, 100, "client")));

        assertNotSame(unsigned, signed, "签名参与键后不应复用无签名时期的限流器");
    }
}
