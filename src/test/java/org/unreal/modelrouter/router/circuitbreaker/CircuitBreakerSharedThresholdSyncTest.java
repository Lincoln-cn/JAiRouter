package org.unreal.modelrouter.router.circuitbreaker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveHashOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.persistence.jpa.entity.CircuitBreakerMetricsEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CircuitBreakerMetricsRepository;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 多副本共享的熔断阈值（#1367 后续）。
 *
 * <p>两类回归：</p>
 * <ol>
 *   <li>阈值更新就地生效 —— 不重建熔断器（重建会清零失败计数，自适应每 5 分钟一轮会每轮清一次）；</li>
 *   <li>阈值收敛到集群共享值 —— 所有副本每轮回读 {@code jairouter:circuit:adaptive:thresholds}。</li>
 * </ol>
 *
 * <p>全部为纯 mock 夹具，不起 Spring 上下文。</p>
 */
class CircuitBreakerSharedThresholdSyncTest {

    private static final String SHARED_THRESHOLD_KEY = AdaptiveThresholdManager.SHARED_THRESHOLD_KEY;
    private static final String TASK = "circuitbreaker.adaptive-threshold";
    private static final String INSTANCE = "inst-shared";

    private final CircuitBreakerMetricsRepository metricsRepository = mock(CircuitBreakerMetricsRepository.class);
    private final ScheduledTaskLock scheduledTaskLock = mock(ScheduledTaskLock.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    private static CircuitBreakerManager newManager() {
        final CircuitBreakerManager manager = new CircuitBreakerManager();
        manager.initialize(new ModelRouterProperties());
        return manager;
    }

    private AdaptiveThresholdManager newAdaptive(final CircuitBreakerManager manager,
                                                 final ReactiveStringRedisTemplate redis) {
        @SuppressWarnings("unchecked")
        final ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
        doReturn(redis).when(provider).getIfAvailable();
        return new AdaptiveThresholdManager(metricsRepository, manager,
                scheduledTaskLock, transactionManager, provider);
    }

    /**
     * 一份可变的 hash 夹具：{@code entries()} 每次读都返回 {@code backing} 的当前内容，
     * 测试里改 map 即可模拟「先写入、下一轮又读到滞后的旧值」。
     */
    private static ReactiveStringRedisTemplate redisBacking(final Map<String, String> backing) {
        final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        final ReactiveHashOperations<String, Object, Object> hashOps = mock(ReactiveHashOperations.class);
        doReturn(hashOps).when(redis).opsForHash();
        doAnswer(invocation -> {
            final List<Map.Entry<Object, Object>> snapshot = new ArrayList<>();
            backing.forEach((key, value) -> snapshot.add(new AbstractMap.SimpleEntry<>(key, value)));
            return Flux.fromIterable(snapshot);
        }).when(hashOps).entries(SHARED_THRESHOLD_KEY);
        doReturn(Mono.empty()).when(hashOps).putAll(anyString(), anyMap());
        return redis;
    }

    /** Redis 读不通的夹具：entries 直接抛运行时异常。 */
    private static ReactiveStringRedisTemplate failingRedis() {
        final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        final ReactiveHashOperations<String, Object, Object> hashOps = mock(ReactiveHashOperations.class);
        doReturn(hashOps).when(redis).opsForHash();
        doReturn(Flux.error(new IllegalStateException("redis down")))
                .when(hashOps).entries(SHARED_THRESHOLD_KEY);
        return redis;
    }

    /** 一个评估窗口的统计数据：100/20/80 ⇒ 失败率 20%（> 10%）。 */
    private static CircuitBreakerMetricsEntity metrics(final long total, final long failure, final long success) {
        return CircuitBreakerMetricsEntity.builder()
                .instanceId(INSTANCE)
                .instanceName(INSTANCE)
                .serviceType("chat")
                .totalCalls(total)
                .failureCalls(failure)
                .successCalls(success)
                .failureRate((double) failure / total)
                .build();
    }

    private static int intValueFor(final CircuitBreakerManager manager, final String key, final String field) {
        return ((Number) manager.getCircuitBreakerDetail(key).get(field)).intValue();
    }

    // ==================== ① 阈值更新不重建熔断器 ====================

    @Test
    @DisplayName("SHR-001: updateFailureThreshold 不重建熔断器——对象引用不变、失败计数保留")
    void updateKeepsBreakerInstanceAndCounters() {
        final CircuitBreakerManager manager = newManager();
        final CircuitBreaker before = manager.getCircuitBreaker(INSTANCE, null);
        before.onFailure();
        before.onFailure();

        assertTrue(manager.updateFailureThreshold(INSTANCE, null, 3));

        final CircuitBreaker after = manager.getCircuitBreaker(INSTANCE, null);
        assertSame(before, after, "阈值更新不该替换熔断器实例（旧实现会 remove 后重建）");
        assertEquals(2, intValueFor(manager, INSTANCE, "failureCount"), "失败计数不该被清零");
        assertEquals(3, intValueFor(manager, INSTANCE, "failureThreshold"), "阈值应就地换新");
    }

    @Test
    @DisplayName("SHR-002: 尚无熔断器时只记覆盖值，实例创建时按新阈值生成")
    void overrideAppliesAtCreation() {
        final CircuitBreakerManager manager = newManager();

        assertTrue(manager.updateFailureThreshold(INSTANCE, null, 7));

        manager.getCircuitBreaker(INSTANCE, null);
        assertEquals(7, intValueFor(manager, INSTANCE, "failureThreshold"));
    }

    // ==================== ② 阈值收敛到集群共享值 ====================

    @Test
    @DisplayName("SHR-003: syncThresholdsFromSharedStore 读回两个实例的共享阈值并落到本地")
    void syncAppliesSharedThresholdsLocally() {
        final CircuitBreakerManager manager = newManager();
        manager.getCircuitBreaker("inst-a", null);
        manager.getCircuitBreaker("inst-b", null);
        assertEquals(5, intValueFor(manager, "inst-a", "failureThreshold"), "本地初始阈值应为默认 5");
        assertEquals(5, intValueFor(manager, "inst-b", "failureThreshold"), "本地初始阈值应为默认 5");

        final Map<String, String> backing = new LinkedHashMap<>();
        backing.put("inst-a", "3");
        backing.put("inst-b", "8");
        newAdaptive(manager, redisBacking(backing)).syncThresholdsFromSharedStore();

        assertEquals(3, intValueFor(manager, "inst-a", "failureThreshold"), "inst-a 应收敛到共享阈值 3");
        assertEquals(8, intValueFor(manager, "inst-b", "failureThreshold"), "inst-b 应收敛到共享阈值 8");
    }

    @Test
    @DisplayName("SHR-004: 不做同步时本地阈值保持旧值（本用例是 SHR-003 的反证基线）")
    void withoutSyncLocalThresholdStaysOld() {
        final CircuitBreakerManager manager = newManager();
        manager.getCircuitBreaker("inst-a", null);
        assertEquals(5, intValueFor(manager, "inst-a", "failureThreshold"));

        // 共享表里写着 3，但同步被禁用（Redis 不可用 = 同步退化）
        newAdaptive(manager, null).syncThresholdsFromSharedStore();

        assertEquals(5, intValueFor(manager, "inst-a", "failureThreshold"),
                "同步没跑起来时本地阈值必须保持旧值 5");
    }

    @Test
    @DisplayName("SHR-005: 本副本刚写入的条目跳过一次回读，读到滞后旧值也不会把新值覆盖回去")
    void skipsRecentlyWrittenEntries() {
        final CircuitBreakerManager manager = newManager();
        manager.getCircuitBreaker(INSTANCE, null);
        assertEquals(5, intValueFor(manager, INSTANCE, "failureThreshold"));

        final Map<String, String> backing = new LinkedHashMap<>();
        final ReactiveStringRedisTemplate redis = redisBacking(backing);
        final AdaptiveThresholdManager adaptive = newAdaptive(manager, redis);
        adaptive.setAdaptiveEnabled(true);
        when(scheduledTaskLock.acquire(eq(TASK), any())).thenReturn(mock(ScheduledTaskLock.Lease.class));
        when(metricsRepository.findByWindowEndBetween(any(), any()))
                .thenReturn(List.of(metrics(100, 20, 80)));

        // 持锁评估：20% 失败率严重收紧 5 × 0.6 = 3，写进共享表
        adaptive.evaluateAndAdjustThresholds();
        assertEquals(3, intValueFor(manager, INSTANCE, "failureThreshold"), "本轮评估应把本地阈值收到 3");

        // 模拟主从延迟：回读拿到的还是写入前的旧值
        backing.put(INSTANCE, "5");
        adaptive.syncThresholdsFromSharedStore();

        assertEquals(3, intValueFor(manager, INSTANCE, "failureThreshold"),
                "刚写入的那一次回读应跳过，不许把本地阈值打回旧值 5");
    }

    @Test
    @DisplayName("SHR-006: 共享存储读异常时 fail-open，本地阈值原封不动")
    void syncFailureKeepsLocalThreshold() {
        final CircuitBreakerManager manager = newManager();
        manager.getCircuitBreaker(INSTANCE, null);

        newAdaptive(manager, failingRedis()).syncThresholdsFromSharedStore();

        assertEquals(5, intValueFor(manager, INSTANCE, "failureThreshold"), "同步失败不许动本地阈值");
    }

    @Test
    @DisplayName("SHR-007: 未开启自适应的副本同样收敛到共享阈值（同步不受 adaptiveEnabled 挡着）")
    void syncRunsEvenWhenAdaptiveDisabled() {
        final CircuitBreakerManager manager = newManager();
        manager.getCircuitBreaker("inst-a", null);

        final Map<String, String> backing = new LinkedHashMap<>();
        backing.put("inst-a", "3");
        final AdaptiveThresholdManager adaptive = newAdaptive(manager, redisBacking(backing));
        assertFalse(adaptive.isAdaptiveEnabled(), "默认未开启自适应");

        adaptive.evaluateAndAdjustThresholds();

        assertEquals(3, intValueFor(manager, "inst-a", "failureThreshold"),
                "没开自适应的副本也要跟着集群的阈值走");
        // 但不评估、不写共享存储
        verify(scheduledTaskLock, never()).acquire(anyString(), any());
        verifyNoInteractions(metricsRepository);
    }
}
