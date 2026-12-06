package org.unreal.modelrouter.router.circuitbreaker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveHashOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.NonBlocking;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * 熔断管理器采纳其他副本打开信号的行为（#1462）.
 *
 * <p>只验证「开关打开时，共享视图能否决本地放行」，不碰 Redis：
 * 远端快照通过 {@link CircuitBreakerManager#applySharedRemoteSnapshot} 直接注入。</p>
 *
 * @since 3.9.4
 */
@DisplayName("熔断管理器采纳其他副本打开信号（#1462）")
class CircuitBreakerManagerSharedStateTest {

    private static CircuitBreakerManager managerWithSharedState(final boolean enabled) {
        final CircuitBreakerManager manager = new CircuitBreakerManager();
        final ModelRouterProperties properties = new ModelRouterProperties();
        final ModelRouterProperties.CircuitBreakerConfig config = new ModelRouterProperties.CircuitBreakerConfig();
        config.getSharedState().setEnabled(enabled);
        properties.setCircuitBreaker(config);
        manager.initialize(properties);
        return manager;
    }

    @Test
    @DisplayName("开关打开时，其他副本打开的实例在本副本也不可执行")
    void sharedOpenVetoesLocalAllow() {
        final CircuitBreakerManager manager = managerWithSharedState(true);
        final long now = System.currentTimeMillis();

        assertTrue(manager.canExecute("inst-1", null), "本地尚未熔断时应放行");

        manager.applySharedRemoteSnapshot(Map.of("inst-1", now + 60_000), now);

        assertFalse(manager.canExecute("inst-1", null), "其他副本已打开，本副本不得继续打该实例");
        assertEquals(CircuitBreaker.State.OPEN, manager.getState("inst-1", null),
                "状态展示也要与集群一致，避免「我这里看是好的」");
    }

    @Test
    @DisplayName("共享信号过期后恢复本地判定")
    void expiredSharedSignalNoLongerVetoes() {
        final CircuitBreakerManager manager = managerWithSharedState(true);
        final long now = System.currentTimeMillis();

        manager.applySharedRemoteSnapshot(Map.of("inst-1", now + 1_000), now);
        assertFalse(manager.canExecute("inst-1", null));

        manager.applySharedRemoteSnapshot(Map.of(), now + 1_001L);
        assertTrue(manager.canExecute("inst-1", null), "过期后应回到本地判定");
    }

    @Test
    @DisplayName("开关关闭时不采纳共享信号")
    void disabledSharedStateIsIgnored() {
        final CircuitBreakerManager manager = managerWithSharedState(false);
        final long now = System.currentTimeMillis();

        manager.applySharedRemoteSnapshot(Map.of("inst-1", now + 60_000), now);

        assertTrue(manager.canExecute("inst-1", null), "默认关闭：单副本部署不应受共享视图影响");
    }

    @Test
    @DisplayName("重置熔断后不再被自己的旧打开信号挡住")
    void resetClearsOwnOpenSignal() {
        final CircuitBreakerManager manager = managerWithSharedState(true);
        final long now = System.currentTimeMillis();
        manager.applySharedRemoteSnapshot(Map.of("inst-1", now + 60_000), now);
        assertFalse(manager.canExecute("inst-1", null));

        // 重置只清本副本的信号；远端快照里仍有他人写入的条目，需等下一轮对账覆盖。
        // 这里验证的是「重置不会抛错且本地继续可用」这一路径。
        manager.resetCircuitBreaker("inst-1", null);
        manager.applySharedRemoteSnapshot(Map.of(), now + 1L);

        assertTrue(manager.canExecute("inst-1", null));
    }

    @Test
    @DisplayName("#1577：就地重置后共享打开信号一并清除，状态立即恢复 CLOSED")
    void resetInPlaceClearsSharedSignal() {
        final CircuitBreakerManager manager = managerWithSharedState(true);
        final long now = System.currentTimeMillis();
        // 先让本地熔断器存在（canExecute 会按需创建），再注入远端打开信号
        assertTrue(manager.canExecute("inst-1", null));
        manager.applySharedRemoteSnapshot(Map.of("inst-1", now + 60_000), now);
        assertFalse(manager.canExecute("inst-1", null), "共享视图打开时本副本应否决");

        manager.resetCircuitBreakerInPlace("inst-1");

        assertTrue(manager.canExecute("inst-1", null),
                "管理端重置后必须立即恢复，不能等共享信号自然过期（#1577）");
        assertEquals(CircuitBreaker.State.CLOSED, manager.getState("inst-1", null));
    }

    @Test
    @DisplayName("#1578：在 Reactor 线程重置时，共享条目删除真正执行而不是被 block 拒绝")
    void sharedDeleteRunsOnReactorThread() throws Exception {
        final CircuitBreakerManager manager = managerWithSharedState(true);
        @SuppressWarnings("unchecked")
        final ReactiveStringRedisTemplate redis = Mockito.mock(ReactiveStringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        final ReactiveHashOperations<String, Object, Object> hash = Mockito.mock(ReactiveHashOperations.class);
        final AtomicBoolean removed = new AtomicBoolean(false);
        Mockito.when(redis.opsForHash()).thenReturn(hash);
        // 模拟一次慢删除：若实现仍在调用线程上 block()，调用方会被拖住（NIO event loop 被占用）。
        Mockito.when(hash.remove(anyString(), any(Object[].class)))
                .thenAnswer(invocation -> Mono.delay(java.time.Duration.ofMillis(600))
                        .then(Mono.fromRunnable(() -> removed.set(true))));
        @SuppressWarnings("unchecked")
        final ObjectProvider<ReactiveStringRedisTemplate> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(redis);
        final Field field = CircuitBreakerManager.class.getDeclaredField("redisProvider");
        field.setAccessible(true);
        field.set(manager, provider);

        assertTrue(manager.canExecute("inst-1", null));

        final AtomicReference<Throwable> error = new AtomicReference<>();
        // 用实现了 reactor.core.scheduler.NonBlocking 的线程复现 Netty event loop 现场。
        // 注意：当前 Reactor 版本下 block() 在 NonBlocking 线程并不会抛异常（实测 Mono.empty().block()
        // 正常返回），真正的危害是它把事件循环线程阻塞到 Redis 往返完成（最长 SHARED_SYNC_TIMEOUT）。
        // 因此断言的是「调用不被阻塞」而不是「不抛异常」。
        final AtomicLong elapsedMillis = new AtomicLong();
        final Thread nonBlockingThread = new NonBlockingThread(() -> {
            final long startNanos = System.nanoTime();
            try {
                manager.resetCircuitBreaker("inst-1", null);
            } catch (Throwable t) {
                error.set(t);
            } finally {
                elapsedMillis.set((System.nanoTime() - startNanos) / 1_000_000L);
            }
        });
        nonBlockingThread.start();
        nonBlockingThread.join(5_000L);

        assertNull(error.get(), "重置路径不应向调用方抛异常（#1578）");
        assertTrue(elapsedMillis.get() < 400L,
                "重置不得在调用线程上等待 Redis 往返（实测耗时 " + elapsedMillis.get() + "ms，#1578）");
        for (int i = 0; i < 100 && !removed.get(); i++) {
            Thread.sleep(20L);
        }
        assertTrue(removed.get(), "Redis 条目的删除必须真正被订阅执行（#1578）");
    }

    /** 带 reactor NonBlocking 标记的线程，用于复现 Netty event loop 上调用 block() 的现场。 */
    private static final class NonBlockingThread extends Thread implements NonBlocking {
        NonBlockingThread(final Runnable target) {
            super(target, "test-nonblocking");
        }
    }
}