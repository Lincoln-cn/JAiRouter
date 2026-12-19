package org.unreal.modelrouter.router.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;

/**
 * {@link ConcurrentStreamLimiter} 的跨副本计数路径（{@code concurrent-scope=cluster}）。
 *
 * <p>issue #1246 的补充：默认按副本计数已能守住各自的出站连接池，但多副本部署若希望
 * 「全集群总共只允许 N 条在途」，需要把计数放到 Redis。这里覆盖四条边界：Redis 判超限、
 * Redis 放行并归还、Redis 故障降级本地、没有 Redis 时的行为。</p>
 *
 * <p>只验证限制器与 Redis 的交互口径，真机多副本行为由部署验证覆盖。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ConcurrentStreamLimiter 跨副本计数")
class ConcurrentStreamLimiterClusterTest {

    @Mock
    private ReactiveRedisTemplate<String, String> redisTemplate;

    @Mock
    private ObjectProvider<ReactiveRedisTemplate<String, String>> provider;

    private ConcurrentStreamLimiter limiter;

    @BeforeEach
    void setUp() throws Exception {
        limiter = new ConcurrentStreamLimiter(2);
        setField("concurrentScope", ConcurrentStreamLimiter.SCOPE_CLUSTER);
        setField("keyTtlSeconds", 700L);
        limiter.setReactiveRedisTemplateProvider(provider);
    }

    private void setField(final String name, final Object value) throws Exception {
        final Field field = ConcurrentStreamLimiter.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(limiter, value);
    }

    @Test
    @DisplayName("Redis 判超限时返回拒绝租约，且不再归还")
    void clusterRejectsWhenRedisReportsOverLimit() {
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.execute(anyRedisScript(), anyList(), anyList())).thenReturn(Flux.just(-1L));

        final ConcurrentStreamLimiter.Lease lease = limiter.acquireMono("key-a").block();

        assertFalse(lease.granted(), "Redis 返回 -1 必须当成超限");
        assertEquals(1, limiter.rejectedTotal());
    }

    @Test
    @DisplayName("Redis 放行后，租约关闭时通过 Redis 归还名额")
    void clusterGrantsAndReleasesThroughRedis() throws Exception {
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.execute(anyRedisScript(), anyList(), anyList()))
                .thenReturn(Flux.just(1L))
                .thenReturn(Flux.just(0L));

        final ConcurrentStreamLimiter.Lease lease = limiter.acquireMono("key-a").block();

        assertTrue(lease.granted());
        lease.close();
        Thread.sleep(200);

        // 一次申请 + 一次归还
        verify(redisTemplate, atLeastOnce()).execute(anyRedisScript(), anyList(), anyList());
    }

    @Test
    @DisplayName("Redis 报错时降级为本地计数，请求照常放行")
    void clusterFallsBackToLocalOnRedisFailure() {
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.execute(anyRedisScript(), anyList(), anyList()))
                .thenReturn(Flux.error(new IllegalStateException("redis down")));

        final ConcurrentStreamLimiter.Lease first = limiter.acquireMono("key-a").block();
        final ConcurrentStreamLimiter.Lease second = limiter.acquireMono("key-a").block();
        final ConcurrentStreamLimiter.Lease third = limiter.acquireMono("key-a").block();

        assertTrue(first.granted(), "Redis 故障不能把请求全拒了");
        assertTrue(second.granted());
        assertFalse(third.granted(), "降级之后仍按本地上限 2 生效");
        assertEquals(2, limiter.activeCount("key-a"), "降级路径的计数落在本地");

        first.close();
        second.close();
        assertEquals(0, limiter.activeCount("key-a"));
    }

    @Test
    @DisplayName("容器里没有 Redis 时 cluster 配置退化为本地计数")
    void clusterWithoutRedisUsesLocalCounting() {
        when(provider.getIfAvailable()).thenReturn(null);

        assertTrue(limiter.acquireMono("key-a").block().granted());
        assertTrue(limiter.acquireMono("key-a").block().granted());
        assertFalse(limiter.acquireMono("key-a").block().granted());
        verifyNoInteractions(redisTemplate);
    }

    @Test
    @DisplayName("无 Redis 降级到本地计数时仍执行全站并发上限")
    void clusterWithoutRedisStillEnforcesGlobalConcurrencyLimit() throws Exception {
        setField("maxConcurrentStreams", 1);
        when(provider.getIfAvailable()).thenReturn(null);

        final ConcurrentStreamLimiter.Lease first = limiter.acquireMono("key-a").block();
        final ConcurrentStreamLimiter.Lease rejected = limiter.acquireMono("key-b").block();

        assertTrue(first.granted());
        assertFalse(rejected.granted(), "本地降级路径不能绕过全站并发上限");
        assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.GLOBAL, rejected.rejectReason());
        assertEquals(0, limiter.activeCount("key-b"), "全站拒绝后必须归还刚取得的主体名额");
        assertEquals(1, limiter.activeCount("key-a"));
        assertEquals(1, limiter.rejectedTotal());

        first.close();
        rejected.close();
        final ConcurrentStreamLimiter.Lease retried = limiter.acquireMono("key-b").block();
        assertTrue(retried.granted(), "释放全站名额后其它主体应可重新获准");
        assertEquals(1, limiter.activeCount("key-b"));

        retried.close();
        assertEquals(0, limiter.activeCount("key-a"));
        assertEquals(0, limiter.activeCount("key-b"));
        verifyNoInteractions(redisTemplate);
    }

    @Test
    @DisplayName("Redis 空结果降级到本地计数时仍执行全站并发上限")
    void clusterEmptyRedisResultStillEnforcesGlobalConcurrencyLimit() throws Exception {
        setField("maxConcurrentStreams", 1);
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.execute(anyRedisScript(), anyList(), anyList())).thenReturn(Flux.empty());

        final ConcurrentStreamLimiter.Lease first = limiter.acquireMono("key-a").block();
        final ConcurrentStreamLimiter.Lease rejected = limiter.acquireMono("key-b").block();

        assertTrue(first.granted());
        assertFalse(rejected.granted(), "Redis 空结果降级路径不能绕过全站并发上限");
        assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.GLOBAL, rejected.rejectReason());
        assertEquals(0, limiter.activeCount("key-b"), "全站拒绝后必须归还刚取得的主体名额");
        assertEquals(1, limiter.activeCount("key-a"));
        assertEquals(1, limiter.rejectedTotal());

        first.close();
        final ConcurrentStreamLimiter.Lease retried = limiter.acquireMono("key-b").block();
        assertTrue(retried.granted(), "释放全站名额后其它主体应可重新获准");

        retried.close();
        assertEquals(0, limiter.activeCount("key-a"));
        assertEquals(0, limiter.activeCount("key-b"));
        verify(redisTemplate, atLeastOnce()).execute(anyRedisScript(), anyList(), anyList());
    }

    @Test
    @DisplayName("默认 local 范围完全不碰 Redis")
    void localScopeNeverTouchesRedis() throws Exception {
        setField("concurrentScope", ConcurrentStreamLimiter.SCOPE_LOCAL);

        assertTrue(limiter.acquireMono("key-a").block().granted());
        assertTrue(limiter.acquireMono("key-a").block().granted());
        assertFalse(limiter.acquireMono("key-a").block().granted(), "本地上限仍是 2");
        verifyNoInteractions(redisTemplate);
        verifyNoInteractions(provider);
    }

    @Test
    @DisplayName("Redis 无响应时在申请超时内降级本地计数，不再等满命令超时")
    void clusterRedisHangFallsBackToLocalWithinAcquireTimeout() throws Exception {
        setField("redisAcquireTimeoutMs", 50L);
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.execute(anyRedisScript(), anyList(), anyList())).thenReturn(Flux.never());

        final long startedAt = System.nanoTime();
        final ConcurrentStreamLimiter.Lease lease = limiter.acquireMono("key-a").block(Duration.ofSeconds(2));
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertTrue(lease.granted(), "Redis 无响应时按降级放行，不能把请求挂死");
        assertEquals(1, limiter.activeCount("key-a"), "降级路径的计数落在本地");
        assertTrue(elapsedMs < 1500, "申请等待应被限制在毫秒级，实际 " + elapsedMs + "ms");

        lease.close();
        assertEquals(0, limiter.activeCount("key-a"));
    }

    @Test
    @DisplayName("Redis 无响应降级本地后仍受主体上限约束")
    void clusterRedisHangFallbackStillEnforcesLocalLimit() throws Exception {
        setField("redisAcquireTimeoutMs", 50L);
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.execute(anyRedisScript(), anyList(), anyList())).thenReturn(Flux.never());

        final ConcurrentStreamLimiter.Lease first = limiter.acquireMono("key-a").block(Duration.ofSeconds(2));
        final ConcurrentStreamLimiter.Lease second = limiter.acquireMono("key-a").block(Duration.ofSeconds(2));
        final ConcurrentStreamLimiter.Lease third = limiter.acquireMono("key-a").block(Duration.ofSeconds(2));

        assertTrue(first.granted());
        assertTrue(second.granted());
        assertFalse(third.granted(), "降级本地后仍按本地上限 2 拒绝");
        assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.PER_CALLER, third.rejectReason());
        assertEquals(2, limiter.activeCount("key-a"));

        first.close();
        second.close();
        assertEquals(0, limiter.activeCount("key-a"));
    }

    @Test
    @DisplayName("申请超时配置为非正数时回落到默认上限")
    void clusterRedisHangFallsBackToDefaultWhenTimeoutNonPositive() throws Exception {
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.execute(anyRedisScript(), anyList(), anyList())).thenReturn(Flux.never());

        for (final long configured : new long[] {0L, -5L}) {
            setField("redisAcquireTimeoutMs", configured);
            final ConcurrentStreamLimiter.Lease lease =
                    limiter.acquireMono("key-a").block(Duration.ofSeconds(2));

            assertTrue(lease.granted(), "超时配置非正数必须回落默认上限，而不是无限等待（配置值 " + configured + "）");
            lease.close();
        }
        assertEquals(0, limiter.activeCount("key-a"));
    }

    @SuppressWarnings("unchecked")
    private static RedisScript<Long> anyRedisScript() {
        return (RedisScript<Long>) any(RedisScript.class);
    }
}
