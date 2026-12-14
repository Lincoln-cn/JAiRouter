package org.unreal.modelrouter.common.scheduling;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ScheduledTaskLock} 测试。
 *
 * <p>用一个「只有同一个 key 才能被占一次」的内存假 Redis 模拟多副本：第一个取锁者成功、
 * 第二个（代表另一个副本）失败——这正是本组件要保证的语义。同时覆盖三类降级路径：
 * 未配置 Redis、Redis 抛异常、开关关闭。</p>
 *
 * @author JAiRouter Team
 * @since 3.2.3
 */
@DisplayName("定时任务排他锁测试")
class ScheduledTaskLockTest {

    /** 模拟「谁占了这个 key」的共享状态。 */
    private static final Set<String> HELD_KEYS = ConcurrentHashMap.newKeySet();

    @SuppressWarnings("unchecked")
    private ObjectProvider<ReactiveStringRedisTemplate> providerReturning(
            final ReactiveStringRedisTemplate template) {
        ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(template);
        return provider;
    }

    @SuppressWarnings("unchecked")
    private ReactiveStringRedisTemplate fakeRedisRecordingTtl(final AtomicReference<Duration> capturedTtl) {
        HELD_KEYS.clear();
        ReactiveStringRedisTemplate template = mock(ReactiveStringRedisTemplate.class);
        ReactiveValueOperations<String, String> ops = mock(ReactiveValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    capturedTtl.set(invocation.getArgument(2));
                    String key = invocation.getArgument(0);
                    return Mono.just(HELD_KEYS.add(key));
                });
        return template;
    }

    @Test
    @DisplayName("同一任务名的第二个副本取锁失败（互斥生效）")
    void tryAcquire_secondReplica_isRejected() {
        AtomicReference<Duration> ttl = new AtomicReference<>();
        ScheduledTaskLock lockA = new ScheduledTaskLock(
                providerReturning(fakeRedisRecordingTtl(ttl)), true);
        ScheduledTaskLock lockB = new ScheduledTaskLock(
                providerReturning(fakeRedisRecordingTtl(ttl)), true);

        assertTrue(lockA.tryAcquire("audit.security-alerts", Duration.ofMinutes(5)),
                "第一个副本应取得锁");
        assertFalse(lockB.tryAcquire("audit.security-alerts", Duration.ofMinutes(5)),
                "第二个副本应被拒绝，从而跳过本周期");
    }

    @Test
    @DisplayName("不同任务名各自独立取锁，互不影响")
    void tryAcquire_differentTaskNames_areIndependent() {
        AtomicReference<Duration> ttl = new AtomicReference<>();
        ScheduledTaskLock lock = new ScheduledTaskLock(
                providerReturning(fakeRedisRecordingTtl(ttl)), true);

        assertTrue(lock.tryAcquire("audit.security-alerts", Duration.ofMinutes(5)));
        assertTrue(lock.tryAcquire("security.archive", Duration.ofDays(1)),
                "另一个任务名不应被前一个任务的锁挡住");
    }

    @Test
    @DisplayName("租约取触发周期的 90%（不等于周期，避免下个周期与到期赛跑）")
    void tryAcquire_leaseIsNintyPercentOfPeriod() {
        AtomicReference<Duration> ttl = new AtomicReference<>();
        ScheduledTaskLock lock = new ScheduledTaskLock(
                providerReturning(fakeRedisRecordingTtl(ttl)), true);

        lock.tryAcquire("t", Duration.ofMinutes(10));

        assertNotNull(ttl.get(), "应向 Redis 传入租约");
        assertEquals(Duration.ofMinutes(9), ttl.get(),
                "10 分钟周期的租约应为 9 分钟");
    }

    @Test
    @DisplayName("未配置 Redis 时放行（等价单实例语义，行为与引入前一致）")
    void tryAcquire_withoutRedis_allowsExecution() {
        ScheduledTaskLock lock = new ScheduledTaskLock(providerReturning(null), true);

        assertTrue(lock.tryAcquire("audit.security-alerts", Duration.ofMinutes(5)));
        assertTrue(lock.tryAcquire("audit.security-alerts", Duration.ofMinutes(5)),
                "无 Redis 时不应互相阻塞");
    }

    @Test
    @DisplayName("Redis 抛异常时 fail-open 放行（宁可重复执行，也不让清理/巡检停摆）")
    void tryAcquire_whenRedisThrows_failsOpen() {
        ReactiveStringRedisTemplate template = mock(ReactiveStringRedisTemplate.class);
        when(template.opsForValue()).thenThrow(new IllegalStateException("redis down"));

        ScheduledTaskLock lock = new ScheduledTaskLock(providerReturning(template), true);

        assertTrue(lock.tryAcquire("audit.security-alerts", Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("开关关闭时放行，且完全不访问 Redis")
    void tryAcquire_whenDisabled_allowsAndSkipsRedis() {
        ReactiveStringRedisTemplate template = mock(ReactiveStringRedisTemplate.class);
        ScheduledTaskLock lock = new ScheduledTaskLock(providerReturning(template), false);

        assertTrue(lock.tryAcquire("audit.security-alerts", Duration.ofMinutes(5)));
        verify(template, never()).opsForValue();
    }

    @Test
    @DisplayName("多线程并发取同一把锁时只有一个成功")
    void tryAcquire_concurrentThreads_onlyOneSucceeds() throws Exception {
        AtomicReference<Duration> ttl = new AtomicReference<>();
        ScheduledTaskLock lock = new ScheduledTaskLock(
                providerReturning(fakeRedisRecordingTtl(ttl)), true);

        int threads = 16;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger acquired = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    if (lock.tryAcquire("quota.flush", Duration.ofMinutes(1))) {
                        acquired.incrementAndGet();
                    }
                } catch (Exception ignored) {
                    // 屏障中断等：不计入成功数
                } finally {
                    done.countDown();
                }
            }).start();
        }

        assertTrue(done.await(20, TimeUnit.SECONDS), "并发取锁应在超时前完成");
        assertEquals(1, acquired.get(), "同一任务名同一周期只应有一个执行者");
    }

    /**
     * 带过期时间的假 Redis：setIfAbsent 只在 key 不存在或已过期时成功；
     * execute 区分续租（args 长度 2：租约 token + 新 TTL 毫秒）与释放（args 长度 1：租约 token），
     * 并按 Redis 脚本语义校验持有者是否一致。
     */
    private ReactiveStringRedisTemplate expiringFakeRedis(final Map<String, Long> expiryMs,
                                                          final Map<String, String> values,
                                                          final AtomicInteger renewCount) {
        HELD_KEYS.clear();
        ReactiveStringRedisTemplate template = mock(ReactiveStringRedisTemplate.class);
        ReactiveValueOperations<String, String> ops = mock(ReactiveValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    String key = invocation.getArgument(0);
                    long now = System.currentTimeMillis();
                    Long expiresAt = expiryMs.get(key);
                    boolean acquired = expiresAt == null || expiresAt <= now;
                    if (acquired) {
                        expiryMs.put(key, now + ((Duration) invocation.getArgument(2)).toMillis());
                        values.put(key, invocation.getArgument(1));
                    }
                    return Mono.just(acquired);
                });
        when(template.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyList()))
                .thenAnswer(invocation -> {
                    List<?> keys = invocation.getArgument(1);
                    List<?> args = invocation.getArgument(2);
                    String key = String.valueOf(keys.get(0));
                    long now = System.currentTimeMillis();
                    if (args.size() == 2) {
                        renewCount.incrementAndGet();
                        Long expiresAt = expiryMs.get(key);
                        if (expiresAt != null && expiresAt > now
                                && String.valueOf(args.get(0)).equals(values.get(key))) {
                            expiryMs.put(key, now + Long.parseLong(String.valueOf(args.get(1))));
                            return Flux.just(1L);
                        }
                        return Flux.just(0L);
                    }
                    boolean owner = String.valueOf(args.get(0)).equals(values.get(key));
                    if (!owner) {
                        return Flux.just(0L);
                    }
                    expiryMs.remove(key);
                    values.remove(key);
                    return Flux.just(1L);
                });
        return template;
    }

    @Test
    @DisplayName("acquire：持有期间看门狗持续续租，超过原租约后其他副本仍无法获取")
    void acquire_renewsLeaseBeyondInitialLease() throws Exception {
        Map<String, Long> expiryMs = new ConcurrentHashMap<>();
        Map<String, String> values = new ConcurrentHashMap<>();
        AtomicInteger renewCount = new AtomicInteger();
        ReactiveStringRedisTemplate template = expiringFakeRedis(expiryMs, values, renewCount);
        ScheduledTaskLock lockA = new ScheduledTaskLock(providerReturning(template), true);
        ScheduledTaskLock lockB = new ScheduledTaskLock(providerReturning(template), true);

        // 周期 1s ⇒ 初始租约 1s、续租间隔约 333ms
        ScheduledTaskLock.Lease lease = lockA.acquire("long.task", Duration.ofSeconds(1));
        assertNotNull(lease, "第一个副本应取得租约");

        // 等待超过初始租约（1s），看门狗应已至少续租两次
        Thread.sleep(1400);
        assertTrue(renewCount.get() >= 2,
                "看门狗应在租约到期前续租，实际续租次数: " + renewCount.get());
        assertTrue(lockB.acquire("long.task", Duration.ofSeconds(1)) == null,
                "续租期间其他副本仍不应取得锁");

        lease.close();
        ScheduledTaskLock.Lease second = lockB.acquire("long.task", Duration.ofSeconds(1));
        assertNotNull(second, "关闭租约后锁应立即释放");
        second.close();
    }

    @Test
    @DisplayName("acquire：close 后停止续租，不再向 Redis 续租")
    void acquire_closeStopsRenewal() throws Exception {
        Map<String, Long> expiryMs = new ConcurrentHashMap<>();
        Map<String, String> values = new ConcurrentHashMap<>();
        AtomicInteger renewCount = new AtomicInteger();
        ReactiveStringRedisTemplate template = expiringFakeRedis(expiryMs, values, renewCount);
        ScheduledTaskLock lock = new ScheduledTaskLock(providerReturning(template), true);

        ScheduledTaskLock.Lease lease = lock.acquire("long.task", Duration.ofSeconds(1));
        assertNotNull(lease);
        Thread.sleep(500);
        lease.close();
        // 放行可能在 close 时已在执行的续租回调，之后不再有新的续租
        Thread.sleep(100);
        int afterClose = renewCount.get();
        Thread.sleep(900);
        assertEquals(afterClose, renewCount.get(), "close 之后不应再续租");
    }

    @Test
    @DisplayName("acquire：续租发现锁已不属于本副本时停止续租")
    void acquire_stopsRenewalWhenLockLost() throws Exception {
        Map<String, Long> expiryMs = new ConcurrentHashMap<>();
        Map<String, String> values = new ConcurrentHashMap<>();
        AtomicInteger renewCount = new AtomicInteger();
        ReactiveStringRedisTemplate template = expiringFakeRedis(expiryMs, values, renewCount);
        ScheduledTaskLock lock = new ScheduledTaskLock(providerReturning(template), true);

        ScheduledTaskLock.Lease lease = lock.acquire("long.task", Duration.ofSeconds(1));
        assertNotNull(lease);
        // 模拟租约被其他副本接管：清掉 key
        int beforeLoss = renewCount.get();
        expiryMs.clear();
        values.clear();
        long deadline = System.currentTimeMillis() + 2000;
        while (renewCount.get() <= beforeLoss && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        int afterLoss = renewCount.get();
        Thread.sleep(900);
        assertEquals(afterLoss, renewCount.get(), "续租失败（返回 0）后应停止续租");
        lease.close();
    }

    @Test
    @DisplayName("acquire：旧租约失效后同副本取得新租约，旧租约 close 不删除新锁")
    void acquire_staleLeaseCloseDoesNotDeleteNewLease() {
        Map<String, Long> expiryMs = new ConcurrentHashMap<>();
        Map<String, String> values = new ConcurrentHashMap<>();
        AtomicInteger renewCount = new AtomicInteger();
        ReactiveStringRedisTemplate template = expiringFakeRedis(expiryMs, values, renewCount);
        ScheduledTaskLock lock = new ScheduledTaskLock(providerReturning(template), true);

        ScheduledTaskLock.Lease first = lock.acquire("same.task", Duration.ofSeconds(1));
        assertNotNull(first, "第一个租约应取得锁");
        // 模拟旧租约过期/丢锁后，同副本的下一触发周期重新取得同一任务名的锁
        expiryMs.clear();
        values.clear();
        ScheduledTaskLock.Lease second = lock.acquire("same.task", Duration.ofSeconds(1));
        assertNotNull(second, "旧租约失效后应能重新取得锁");

        first.close();
        assertNull(lock.acquire("same.task", Duration.ofSeconds(1)),
                "旧租约 close 不应删除新租约持有的锁");

        second.close();
        ScheduledTaskLock.Lease third = lock.acquire("same.task", Duration.ofSeconds(1));
        assertNotNull(third, "新租约 close 后应可重新获取");
        third.close();
    }

    @Test
    @DisplayName("acquire：未配置 Redis 或开关关闭时返回空租约（不阻塞执行）")
    void acquire_degradedReturnsNoopLease() {
        ScheduledTaskLock noRedis = new ScheduledTaskLock(providerReturning(null), true);
        ScheduledTaskLock.Lease leaseA = noRedis.acquire("task", Duration.ofMinutes(5));
        assertNotNull(leaseA, "无 Redis 时应返回可执行的空租约");
        leaseA.close();

        ReactiveStringRedisTemplate template = mock(ReactiveStringRedisTemplate.class);
        ScheduledTaskLock disabled = new ScheduledTaskLock(providerReturning(template), false);
        assertNotNull(disabled.acquire("task", Duration.ofMinutes(5)));
        verify(template, never()).opsForValue();
    }
}
