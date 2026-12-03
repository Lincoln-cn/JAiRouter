package org.unreal.modelrouter.config.sync.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * issue #1373: 配置存储「读-改-写」并发丢更新的守护。
 *
 * <p>缺陷形态：{@code save} / {@code delete} / {@code saveRateLimitRaw} 各自「读当前配置 → 改 →
 * saveConfig」三步无互斥，并发调用时后写者的快照覆盖先写者的修改 —— 丢失更新。</p>
 *
 * <p>确定性反证手法（不靠调度运气）：假 {@code StoreManager.getConfig} 在返回快照前先在
 * {@link CyclicBarrier} 上等齐全部读者（带超时）。无锁时所有读者都拿到同一旧快照，
 * 各自基于它写回 ⇒ 只剩最后写者的内容（必红）；有锁时第一个读者持锁超时后完成写入，
 * 其余读者在 broken barrier 上立即放行、拿到前序写者的快照，更新被串行累积（必绿）。</p>
 *
 * <p>快照必须两层深拷贝（外层 + {@code services}）：真实存储每次 {@code getConfig} 反序列化出
 * 独立对象，若假存储共享同一 map，线程间修改互相可见，丢更新会被掩盖。</p>
 *
 * <p>用 A/B 反证：去掉 {@code mutateCurrentConfig} 的 {@code synchronized} 后本类转红。</p>
 */
@DisplayName("StoreConfigRepository 读-改-写并发保护")
class StoreConfigRepositoryConcurrentWriteTest {

    private static final String CONFIG_KEY = "model-router-config";
    private static final int THREADS = 16;

    private StoreManager storeManager;
    private StoreConfigRepository repository;
    private final AtomicReference<Map<String, Object>> stored = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        stored.set(null);
        storeManager = mock(StoreManager.class);
        repository = new StoreConfigRepository(storeManager);
    }

    /**
     * 假存储：getConfig 返回两层深拷贝快照（先在闸门上等齐全部读者，超时即 broken）；
     * saveConfig 记录写入内容。
     */
    private void stubStore(final CyclicBarrier allReaders) {
        when(storeManager.getConfig(anyString())).thenAnswer(inv -> {
            try {
                allReaders.await(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException | BrokenBarrierException | TimeoutException ignored) {
                // 超时/broken（有锁形态下其余读者在此放行）：继续返回当前快照
            }
            return deepCopy(stored.get());
        });
        doAnswer(inv -> {
            stored.set(inv.getArgument(1));
            return null;
        }).when(storeManager).saveConfig(eq(CONFIG_KEY), any());
    }

    /** 两层深拷贝：外层 + services map（内层 value 复用引用，测试里不再修改它们）。 */
    private static Map<String, Object> deepCopy(final Map<String, Object> current) {
        if (current == null) {
            return null;
        }
        final Map<String, Object> copy = new HashMap<>(current);
        if (current.get("services") instanceof Map<?, ?> services) {
            final Map<String, Object> servicesCopy = new HashMap<>();
            for (Map.Entry<?, ?> entry : services.entrySet()) {
                servicesCopy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            copy.put("services", servicesCopy);
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> servicesOf(final Map<String, Object> storedConfig) {
        return (Map<String, Object>) (storedConfig == null ? Map.of() : storedConfig.get("services"));
    }

    /** 起跑闸：让 THREADS 个线程同时进入被测方法，放大「读-改-写」交错窗口。 */
    private void runConcurrently(final java.util.function.Consumer<Integer> task) throws Exception {
        final CyclicBarrier startGate = new CyclicBarrier(THREADS);
        final ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            final CountDownLatch done = new CountDownLatch(THREADS);
            for (int i = 0; i < THREADS; i++) {
                final int index = i;
                pool.execute(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        task.accept(index);
                    } catch (Exception e) {
                        throw new IllegalStateException("并发写入异常：index=" + index, e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(30, TimeUnit.SECONDS), "并发任务应在限时内全部完成");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("#1373: 并发 save 不同服务，全部保留（无锁时后写覆盖先写、丢更新）")
    void concurrentSaveKeepsAllServices() throws Exception {
        stubStore(new CyclicBarrier(THREADS));

        runConcurrently(index -> repository.save("svc" + index, ServiceConfiguration.defaultConfig()));

        final Map<String, Object> services = servicesOf(stored.get());
        for (int i = 0; i < THREADS; i++) {
            assertTrue(services.containsKey("svc" + i),
                    "并发保存不得丢更新：svc" + i + " 缺失，最终只剩 " + services.keySet());
        }
        assertEquals(THREADS, services.size(), "每个并发写入者的服务都必须在最终配置里");
    }

    @Test
    @DisplayName("#1373: 并发 saveRateLimitRaw 不同服务，限流配置全部保留")
    void concurrentSaveRateLimitRawKeepsAll() throws Exception {
        stubStore(new CyclicBarrier(THREADS));

        runConcurrently(index -> repository.saveRateLimitRaw("svc" + index,
                Map.of("enabled", true, "capacity", index)));

        final Map<String, Object> services = servicesOf(stored.get());
        for (int i = 0; i < THREADS; i++) {
            final Object svc = services.get("svc" + i);
            assertTrue(svc instanceof Map, "并发保存限流不得丢更新：svc" + i + " 缺失");
            assertTrue(((Map<?, ?>) svc).containsKey("rateLimit"), "svc" + i + " 的限流配置缺失");
        }
    }

    @Test
    @DisplayName("#1373: 并发 delete 不同服务，全部删除且互不复活")
    void concurrentDeleteRemovesAll() throws Exception {
        // 预置 THREADS 个服务
        final Map<String, Object> services = new HashMap<>();
        for (int i = 0; i < THREADS; i++) {
            services.put("svc" + i, new HashMap<String, Object>());
        }
        final Map<String, Object> initial = new HashMap<>();
        initial.put("services", services);
        stored.set(initial);
        stubStore(new CyclicBarrier(THREADS));

        runConcurrently(index -> repository.delete("svc" + index));

        final Map<String, Object> after = servicesOf(stored.get());
        for (int i = 0; i < THREADS; i++) {
            assertFalse(after.containsKey("svc" + i),
                    "并发删除不得丢更新：svc" + i + " 被并发写回（最终剩 " + after.keySet() + "）");
        }
    }

    @Test
    @DisplayName("#1373: 锁粒度 —— 同 key 同锁互斥，不同 key 不互相阻塞")
    void lockIsPerConfigKeyNotGlobal() throws Exception {
        assertSame(repository.configLock("k"), repository.configLock("k"), "同 key 必须是同一把锁");
        assertNotSame(repository.configLock("k1"), repository.configLock("k2"), "不同 key 必须是不同锁");

        // 同 key 互斥：A 持锁期间 B 不得进入
        final CountDownLatch aHolding = new CountDownLatch(1);
        final CountDownLatch releaseA = new CountDownLatch(1);
        final CountDownLatch bEntered = new CountDownLatch(1);
        final Thread holderA = new Thread(() -> {
            synchronized (repository.configLock("same-key")) {
                aHolding.countDown();
                await(releaseA);
            }
        });
        final Thread contenderB = new Thread(() -> {
            synchronized (repository.configLock("same-key")) {
                bEntered.countDown();
            }
        });
        holderA.start();
        assertTrue(aHolding.await(5, TimeUnit.SECONDS));
        contenderB.start();
        assertFalse(bEntered.await(300, TimeUnit.MILLISECONDS), "同 key 的第二把锁持有者不得进入临界区");
        releaseA.countDown();
        assertTrue(bEntered.await(5, TimeUnit.SECONDS), "释放后等待者必须进入");
        holderA.join(5000);
        contenderB.join(5000);

        // 跨 key 并发：A 持 k1 锁期间，k2 的临界区必须能进入（不是全局锁）
        final CountDownLatch a2Holding = new CountDownLatch(1);
        final CountDownLatch releaseA2 = new CountDownLatch(1);
        final CountDownLatch cEntered = new CountDownLatch(1);
        final Thread holderA2 = new Thread(() -> {
            synchronized (repository.configLock("k1")) {
                a2Holding.countDown();
                await(releaseA2);
            }
        });
        final Thread otherKeyC = new Thread(() -> {
            synchronized (repository.configLock("k2")) {
                cEntered.countDown();
            }
        });
        holderA2.start();
        assertTrue(a2Holding.await(5, TimeUnit.SECONDS));
        otherKeyC.start();
        assertTrue(cEntered.await(5, TimeUnit.SECONDS), "不同 configKey 的锁不得互相阻塞（避免全局锁降吞吐）");
        releaseA2.countDown();
        holderA2.join(5000);
        otherKeyC.join(5000);
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
