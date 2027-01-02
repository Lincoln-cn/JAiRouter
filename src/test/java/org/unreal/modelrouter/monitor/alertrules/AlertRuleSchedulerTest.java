package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.config.core.SchedulerConfig;

import java.lang.reflect.Method;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 告警评估调度：开关、分布式锁排他、租约释放与间隔钳制（v3.13 主题 A2，issue #2164）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AlertRuleScheduler：开关、排他锁与调度配置")
class AlertRuleSchedulerTest {

    @Mock
    private AlertRuleEvaluationService evaluationService;

    @Mock
    private ScheduledTaskLock scheduledTaskLock;

    @Mock
    private ScheduledTaskLock.Lease lease;

    private AlertRuleScheduler scheduler(final boolean enabled) {
        AlertRuleProperties properties = new AlertRuleProperties();
        properties.setEnabled(enabled);
        properties.setEvaluationIntervalSeconds(30);
        return new AlertRuleScheduler(properties, evaluationService, scheduledTaskLock);
    }

    @Test
    @DisplayName("enabled=false：整轮跳过，不取锁也不评估")
    void disabledSkipsEverything() {
        scheduler(false).evaluate();

        verifyNoInteractions(scheduledTaskLock, evaluationService);
    }

    @Test
    @DisplayName("取不到锁（另一副本执行中）：本周期跳过，不评估")
    void cannotAcquireLockSkipsRound() {
        when(scheduledTaskLock.acquire(AlertRuleScheduler.LOCK_NAME, Duration.ofSeconds(30))).thenReturn(null);

        scheduler(true).evaluate();

        verifyNoInteractions(evaluationService);
    }

    @Test
    @DisplayName("拿到锁：执行评估并在结束时释放租约（try-with-resources 调用 close）")
    void executesAndReleasesLease() {
        when(scheduledTaskLock.acquire(AlertRuleScheduler.LOCK_NAME, Duration.ofSeconds(30))).thenReturn(lease);

        scheduler(true).evaluate();

        verify(evaluationService).evaluateEnabledRules();
        verify(lease).close();
    }

    @Test
    @DisplayName("评估抛 RuntimeException：调度层吞掉（只记 warn），租约仍释放")
    void evaluationFailureStillReleasesLease() {
        when(scheduledTaskLock.acquire(AlertRuleScheduler.LOCK_NAME, Duration.ofSeconds(30))).thenReturn(lease);
        doThrow(new IllegalStateException("boom")).when(evaluationService).evaluateEnabledRules();

        scheduler(true).evaluate();

        verify(evaluationService).evaluateEnabledRules();
        verify(lease).close();
    }

    @Test
    @DisplayName("effectiveIntervalMs 把间隔钳到 [10s, 300s]")
    void intervalClamped() {
        assertEquals(10_000L, AlertRuleScheduler.effectiveIntervalMs(0));
        assertEquals(10_000L, AlertRuleScheduler.effectiveIntervalMs(10));
        assertEquals(30_000L, AlertRuleScheduler.effectiveIntervalMs(30));
        assertEquals(300_000L, AlertRuleScheduler.effectiveIntervalMs(300));
        assertEquals(300_000L, AlertRuleScheduler.effectiveIntervalMs(1000));
    }

    @Test
    @DisplayName("@Scheduled 挂在阻塞池上且间隔经 effectiveIntervalMs 钳制")
    void scheduledAnnotationUsesBlockingPoolAndClamp() throws NoSuchMethodException {
        Method evaluate = AlertRuleScheduler.class.getMethod("evaluate");
        Scheduled scheduled = evaluate.getAnnotation(Scheduled.class);
        assertNotNull(scheduled);
        assertEquals(SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME, scheduled.scheduler());
        assertTrue(scheduled.fixedDelayString().contains("effectiveIntervalMs"));
        assertTrue(scheduled.initialDelayString().contains("effectiveIntervalMs"));
        assertTrue(scheduled.fixedDelayString().contains("evaluation-interval-seconds"));
    }

    @Test
    @DisplayName("取锁租约周期与调度间隔一致（同样经 10–300 秒钳制）")
    void acquireUsesConfiguredInterval() {
        when(scheduledTaskLock.acquire(anyString(), any(Duration.class))).thenReturn(null);

        scheduler(true).evaluate();

        verify(scheduledTaskLock).acquire(AlertRuleScheduler.LOCK_NAME, Duration.ofSeconds(30));
        verify(evaluationService, never()).evaluateEnabledRules();
    }
}
