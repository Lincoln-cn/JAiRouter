package org.unreal.modelrouter.router.circuitbreaker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.persistence.jpa.entity.CircuitBreakerMetricsEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CircuitBreakerMetricsRepository;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 自适应阈值评估的集群排他锁（#1367）。
 *
 * <p>多副本部署下 {@code evaluateAndAdjustThresholds()} 原本在每个副本各跑一遍，
 * 各自调整、互相覆盖，阈值在副本间长期不一致。本类钉住「同一时刻只有一个副本执行」：
 * 取不到锁时完全不进入评估逻辑，取到锁时才执行、并在结束时释放。</p>
 */
class AdaptiveThresholdManagerLockTest {

    private static final String TASK = "circuitbreaker.adaptive-threshold";
    private static final String INSTANCE = "inst-lock";

    private final CircuitBreakerMetricsRepository metricsRepository = mock(CircuitBreakerMetricsRepository.class);
    private final CircuitBreakerManager circuitBreakerManager = mock(CircuitBreakerManager.class);
    private final ScheduledTaskLock scheduledTaskLock = mock(ScheduledTaskLock.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    private AdaptiveThresholdManager newManager() {
        // 不 stub getIfAvailable() ⇒ 返回 null = 本副本没有 Redis ⇒ 共享阈值同步退化，
        // 这里只管排他锁，共享表相关的行为由 CircuitBreakerSharedThresholdSyncTest 钉住。
        @SuppressWarnings("unchecked")
        final ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
        return new AdaptiveThresholdManager(metricsRepository, circuitBreakerManager,
                scheduledTaskLock, transactionManager, provider);
    }

    /** 一个评估窗口的统计数据：total=100 / failure=20 / success=80 ⇒ 失败率 20%（> 10%）。 */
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

    @Test
    @DisplayName("LCK-001: 取不到锁时不执行自适应调整（updateFailureThreshold 零调用）")
    void lockNotAcquiredSkipsAdjustment() {
        when(scheduledTaskLock.acquire(eq(TASK), any())).thenReturn(null);

        final AdaptiveThresholdManager manager = newManager();
        manager.setAdaptiveEnabled(true);
        manager.evaluateAndAdjustThresholds();

        // issue 的核心断言：取不到锁就一次调整都不能发生
        verify(circuitBreakerManager, never()).updateFailureThreshold(anyString(), any(), anyInt());
        // 整条评估链（持久化 + 查询 + 聚合）都不该碰
        verifyNoInteractions(metricsRepository);
        verifyNoInteractions(circuitBreakerManager);
        // 没取到锁就没有租约句柄可关闭
        verify(scheduledTaskLock, never()).release(anyString());
    }

    @Test
    @DisplayName("LCK-002: 取到锁时执行调整，并在结束时释放")
    void lockAcquiredRunsAndReleases() {
        ScheduledTaskLock.Lease lease = mock(ScheduledTaskLock.Lease.class);
        when(scheduledTaskLock.acquire(eq(TASK), any())).thenReturn(lease);
        when(metricsRepository.findByWindowEndBetween(any(), any()))
                .thenReturn(List.of(metrics(100, 20, 80)));
        // 尚无熔断器：阈值经覆盖表落到实例创建时生效
        when(circuitBreakerManager.getCircuitBreakerDetail(anyString())).thenReturn(null);

        final AdaptiveThresholdManager manager = newManager();
        manager.setAdaptiveEnabled(true);
        manager.evaluateAndAdjustThresholds();

        // 20% 失败率 > 10% ⇒ 严重收紧：5 × 0.6 = 3
        verify(circuitBreakerManager).updateFailureThreshold(INSTANCE, null, 3);
        verify(lease).close();
    }

    @Test
    @DisplayName("LCK-005: 已有熔断器时，取到锁同样完成调整并释放")
    void lockAcquiredAdjustsExistingBreaker() {
        ScheduledTaskLock.Lease lease = mock(ScheduledTaskLock.Lease.class);
        when(scheduledTaskLock.acquire(eq(TASK), any())).thenReturn(lease);
        when(metricsRepository.findByWindowEndBetween(any(), any()))
                .thenReturn(List.of(metrics(100, 20, 80)));
        // 已有熔断器：当前阈值 5，与新阈值 3 不同才会真正写入
        when(circuitBreakerManager.getCircuitBreakerDetail(anyString()))
                .thenReturn(Map.of("failureThreshold", 5));

        final AdaptiveThresholdManager manager = newManager();
        manager.setAdaptiveEnabled(true);
        manager.evaluateAndAdjustThresholds();

        verify(circuitBreakerManager).updateFailureThreshold(INSTANCE, null, 3);
        verify(lease).close();
    }

    @Test
    @DisplayName("LCK-003: 评估抛异常时锁仍被释放，且异常不外泄给调度器")
    void exceptionStillReleasesLock() {
        ScheduledTaskLock.Lease lease = mock(ScheduledTaskLock.Lease.class);
        when(scheduledTaskLock.acquire(eq(TASK), any())).thenReturn(lease);
        when(metricsRepository.findByWindowEndBetween(any(), any()))
                .thenThrow(new IllegalStateException("评估失败"));

        final AdaptiveThresholdManager manager = newManager();
        manager.setAdaptiveEnabled(true);
        // 不能把异常抛出：@Scheduled 任务抛异常会让后续调度被 Spring 抑制
        manager.evaluateAndAdjustThresholds();

        verify(lease).close();
    }

    @Test
    @DisplayName("LCK-004: 自适应未启用时不取锁、不释放")
    void disabledDoesNotTouchLock() {
        final AdaptiveThresholdManager manager = newManager();
        manager.setAdaptiveEnabled(false);
        manager.evaluateAndAdjustThresholds();

        verify(scheduledTaskLock, never()).acquire(any(), any());
        verify(scheduledTaskLock, never()).release(anyString());
        verifyNoInteractions(metricsRepository);
    }
}
