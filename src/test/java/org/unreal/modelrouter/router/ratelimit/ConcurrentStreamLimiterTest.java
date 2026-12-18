package org.unreal.modelrouter.router.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link ConcurrentStreamLimiter} 的行为测试（issue #1246）。
 *
 * <p>只测限制器本身：名额的占用、归还、幂等与主体隔离。请求链路上的挂载由
 * {@code ServiceRequestHandlerConcurrencyLeaseTest} 覆盖。</p>
 */
@DisplayName("ConcurrentStreamLimiter（单主体并发上限）")
class ConcurrentStreamLimiterTest {

    @Test
    @DisplayName("配置为 0 时不限制，租约恒放行且计数不变")
    void zeroThresholdDisablesLimiting() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(0);

        for (int i = 0; i < 100; i++) {
            final ConcurrentStreamLimiter.Lease lease = limiter.acquire("key-a");
            assertTrue(lease.granted(), "不限时第 " + i + " 次申请也必须放行");
            lease.close();
        }

        assertEquals(0, limiter.activeCount("key-a"));
        assertEquals(0, limiter.rejectedTotal());
    }

    @Test
    @DisplayName("超过上限的申请被拒绝，且不把计数抬上去")
    void rejectsBeyondThreshold() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(2);

        assertTrue(limiter.acquire("key-a").granted());
        assertTrue(limiter.acquire("key-a").granted());

        final ConcurrentStreamLimiter.Lease rejected = limiter.acquire("key-a");
        assertFalse(rejected.granted(), "第三个并发请求必须被拒绝");
        assertEquals(2, limiter.activeCount("key-a"), "被拒绝的申请不能留下占位");
        assertEquals(1, limiter.rejectedTotal());
    }

    @Test
    @DisplayName("归还名额后可以再次申请")
    void releasedSlotIsReusable() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(1);

        final ConcurrentStreamLimiter.Lease first = limiter.acquire("key-a");
        assertTrue(first.granted());
        assertFalse(limiter.acquire("key-a").granted());

        first.close();
        assertEquals(0, limiter.activeCount("key-a"));

        final ConcurrentStreamLimiter.Lease second = limiter.acquire("key-a");
        assertTrue(second.granted(), "归还之后应能重新申请到名额");
        second.close();
    }

    @Test
    @DisplayName("重复关闭不重复扣减")
    void closeIsIdempotent() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(1);

        final ConcurrentStreamLimiter.Lease lease = limiter.acquire("key-a");
        assertTrue(lease.granted());

        lease.close();
        lease.close();
        lease.close();

        assertEquals(0, limiter.activeCount("key-a"), "重复关闭不能把计数减到负数");
        assertTrue(limiter.acquire("key-a").granted());
    }

    @Test
    @DisplayName("不同调用主体的名额互不影响")
    void differentCallersAreIndependent() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(1);

        assertTrue(limiter.acquire("key-a").granted());
        assertFalse(limiter.acquire("key-a").granted());
        assertTrue(limiter.acquire("key-b").granted(), "另一个主体的名额不该被占用");
        assertTrue(limiter.acquire("jwt:alice").granted());
    }

    @Test
    @DisplayName("调用主体为空时不做限制（无法归属的请求不该被误伤）")
    void blankCallerIsNotLimited() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(1);

        assertTrue(limiter.acquire(null).granted());
        assertTrue(limiter.acquire(null).granted());
        assertTrue(limiter.acquire("  ").granted());
        assertEquals(0, limiter.rejectedTotal());
    }

    @Test
    @DisplayName("被拒绝的租约关闭时不影响在途计数")
    void rejectingDoesNotReleaseSomeoneElsesSlot() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(1);

        final ConcurrentStreamLimiter.Lease granted = limiter.acquire("key-a");
        final ConcurrentStreamLimiter.Lease rejected = limiter.acquire("key-a");
        assertFalse(rejected.granted());
        assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.PER_CALLER, rejected.rejectReason(),
                "单调用方超限的拒绝来源必须是 PER_CALLER（issue #1717）");

        rejected.close();

        assertEquals(1, limiter.activeCount("key-a"), "关闭一个被拒绝的租约不能释放别人的名额");
        granted.close();
        assertEquals(0, limiter.activeCount("key-a"));
    }

    @Test
    @DisplayName("全站名额用尽时，其它主体同样被拒绝（issue #1654 第 6 条）")
    void globalCapRejectsAcrossKeys() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(5);
        ReflectionTestUtils.setField(limiter, "maxConcurrentStreams", 1);

        final ConcurrentStreamLimiter.Lease first = limiter.acquire("key-a");
        assertTrue(first.granted());

        final ConcurrentStreamLimiter.Lease second = limiter.acquire("key-b");
        assertFalse(second.granted(), "全站名额已满时必须拒绝，即使该主体自己的名额还空着");
        assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.GLOBAL, second.rejectReason(),
                "全站名额拒绝的拒绝来源必须是 GLOBAL（issue #1717）");
        assertEquals(0, limiter.activeCount("key-b"), "被拒绝的申请不能留下主体占位");
        assertEquals(1, limiter.rejectedTotal());

        first.close();
        assertTrue(limiter.acquire("key-b").granted(), "归还全站名额后应能再次放行");
    }

    @Test
    @DisplayName("全站上限为 0 时不限制")
    void zeroGlobalThresholdDisablesGlobalCap() {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(5);
        ReflectionTestUtils.setField(limiter, "maxConcurrentStreams", 0);

        for (int i = 0; i < 50; i++) {
            assertTrue(limiter.acquire("key-" + i).granted());
        }
        assertEquals(0, limiter.rejectedTotal());
    }

    @Test
    @DisplayName("归还名额后 activeByKey 回收该主体的计数条目（issue #1928）")
    void releasedCallerEntryIsRemovedFromActiveMap() throws Exception {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(2);
        final ConcurrentStreamLimiter.Lease lease = limiter.acquire("key-a");
        assertTrue(lease.granted());
        assertEquals(1, activeByKey(limiter).size());

        lease.close();

        assertEquals(0, limiter.activeCount("key-a"));
        assertTrue(activeByKey(limiter).isEmpty(), "计数归零后不能残留在 activeByKey 中");
    }

    @Test
    @DisplayName("大量主体申请并归还后 activeByKey 不累积条目")
    void manyCallersLeaveNoActiveEntries() throws Exception {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(1);
        for (int i = 0; i < 2_000; i++) {
            final ConcurrentStreamLimiter.Lease lease = limiter.acquire("caller-" + i);
            assertTrue(lease.granted());
            lease.close();
        }

        assertTrue(activeByKey(limiter).isEmpty(), "所有租约关闭后 activeByKey 应为空");
        assertEquals(0, limiter.rejectedTotal());
    }

    @Test
    @DisplayName("全站名额拒绝时，刚占用的主体计数条目也要回收")
    void globalRejectionCleansUpCallerEntry() throws Exception {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(5);
        ReflectionTestUtils.setField(limiter, "maxConcurrentStreams", 1);

        final ConcurrentStreamLimiter.Lease first = limiter.acquire("key-a");
        assertTrue(first.granted());
        final ConcurrentStreamLimiter.Lease second = limiter.acquire("key-b");
        assertFalse(second.granted());
        assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.GLOBAL, second.rejectReason());

        assertEquals(0, limiter.activeCount("key-b"));
        assertFalse(activeByKey(limiter).containsKey("key-b"),
                "全站拒绝时被退回的主体名额不能留下 key-b 的计数条目");

        first.close();
        assertTrue(activeByKey(limiter).isEmpty());
    }

    @Test
    @DisplayName("并发申请/归还不丢失计数，结束后 activeByKey 为空")
    void concurrentAcquireAndReleaseKeepsConsistentMap() throws Exception {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(2);
        final int threads = 8;
        final int iterations = 2_000;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicBoolean broken = new AtomicBoolean(false);
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        final ConcurrentStreamLimiter.Lease lease = limiter.acquire("shared");
                        if (lease.granted()) {
                            try {
                                Thread.onSpinWait();
                            } finally {
                                lease.close();
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    broken.set(true);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "并发测试应在限定时间内结束");
        pool.shutdownNow();

        assertFalse(broken.get(), "并发申请/归还过程中不应抛出异常");
        assertEquals(0, limiter.activeCount("shared"));
        assertTrue(activeByKey(limiter).isEmpty(), "所有租约归还后计数条目必须被移除");
    }

    @Test
    @DisplayName("告警抑制表超过阈值时清理旧条目（issue #1928）")
    void warnThrottleEntriesAreBounded() throws Exception {
        final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(1);
        final Map<String, Long> warnMap = lastWarnAt(limiter);
        for (int i = 0; i < 10_050; i++) {
            final String caller = "warn-caller-" + i;
            final ConcurrentStreamLimiter.Lease first = limiter.acquire(caller);
            final ConcurrentStreamLimiter.Lease rejected = limiter.acquire(caller);
            assertTrue(first.granted());
            assertFalse(rejected.granted());
            first.close();
        }

        assertTrue(warnMap.size() <= 10_001,
                "告警抑制表必须有界（实际 " + warnMap.size() + "）");
        assertTrue(activeByKey(limiter).isEmpty(), "告警路径结束后活动计数表应为空");
    }

    @Test
    @DisplayName("#1962 单主体上限关闭时同步申请仍受全站并发上限约束")
    void zeroPerCallerThresholdStillEnforcesGlobalCap() {
        for (final int perCallerLimit : new int[] {0, -1}) {
            final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(perCallerLimit);
            ReflectionTestUtils.setField(limiter, "maxConcurrentStreams", 1);

            final ConcurrentStreamLimiter.Lease first = limiter.acquire("key-a");
            assertTrue(first.granted(), "per-key=" + perCallerLimit + " 时首个请求应取得全站名额");

            final ConcurrentStreamLimiter.Lease rejected = limiter.acquire("key-b");
            assertFalse(rejected.granted(), "per-key=" + perCallerLimit + " 时第二个请求应被全站上限拒绝");
            assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.GLOBAL, rejected.rejectReason());
            assertEquals(1, limiter.rejectedTotal());

            first.close();
            final ConcurrentStreamLimiter.Lease acceptedAgain = limiter.acquire("key-c");
            assertTrue(acceptedAgain.granted(), "归还全站名额后应可再次获准");
            acceptedAgain.close();
        }
    }

    @Test
    @DisplayName("#1962 单主体上限关闭时响应式申请在 local/cluster 下都受全站并发上限约束")
    void zeroPerCallerThresholdStillEnforcesGlobalCapOnAcquireMono() {
        for (final String scope : new String[] {
                ConcurrentStreamLimiter.SCOPE_LOCAL, ConcurrentStreamLimiter.SCOPE_CLUSTER}) {
            final ConcurrentStreamLimiter limiter = new ConcurrentStreamLimiter(0);
            ReflectionTestUtils.setField(limiter, "maxConcurrentStreams", 1);
            ReflectionTestUtils.setField(limiter, "concurrentScope", scope);

            final ConcurrentStreamLimiter.Lease first = limiter.acquireMono("key-a").block();
            assertNotNull(first);
            assertTrue(first.granted(), scope + " 首个请求应取得全站名额");

            final ConcurrentStreamLimiter.Lease rejected = limiter.acquireMono("key-b").block();
            assertNotNull(rejected);
            assertFalse(rejected.granted(), scope + " 第二个请求应被全站上限拒绝");
            assertEquals(ConcurrentStreamLimiter.Lease.RejectReason.GLOBAL, rejected.rejectReason());
            assertEquals(1, limiter.rejectedTotal());

            first.close();
            final ConcurrentStreamLimiter.Lease acceptedAgain = limiter.acquireMono("key-c").block();
            assertNotNull(acceptedAgain);
            assertTrue(acceptedAgain.granted(), scope + " 归还全站名额后应可再次获准");
            acceptedAgain.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, java.util.concurrent.atomic.AtomicInteger> activeByKey(
            final ConcurrentStreamLimiter limiter) throws Exception {
        final Field field = ConcurrentStreamLimiter.class.getDeclaredField("activeByKey");
        field.setAccessible(true);
        return (ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>) field.get(limiter);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> lastWarnAt(final ConcurrentStreamLimiter limiter) throws Exception {
        final Field field = ConcurrentStreamLimiter.class.getDeclaredField("lastWarnAt");
        field.setAccessible(true);
        return (ConcurrentHashMap<String, Long>) field.get(limiter);
    }
}
