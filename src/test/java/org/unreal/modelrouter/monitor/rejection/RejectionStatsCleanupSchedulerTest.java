package org.unreal.modelrouter.monitor.rejection;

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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 限流拒绝统计每日保留期清理的调度契约（v3.13.1 R，issue #2180）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RejectionStatsCleanupScheduler：锁排他、异常隔离与调度注解")
class RejectionStatsCleanupSchedulerTest {

    @Mock
    private ScheduledTaskLock scheduledTaskLock;

    @Mock
    private ScheduledTaskLock.Lease lease;

    @Mock
    private RejectionStatsQueryService queryService;

    private RejectionStatsCleanupScheduler scheduler() {
        return new RejectionStatsCleanupScheduler(scheduledTaskLock, queryService);
    }

    @Test
    @DisplayName("拿到锁（租约 1 天）：执行清理并在结束后关闭租约")
    void executesCleanupAndReleasesLease() {
        when(scheduledTaskLock.acquire(RejectionStatsCleanupScheduler.LOCK_NAME, Duration.ofDays(1)))
                .thenReturn(lease);

        scheduler().cleanup();

        verify(queryService).cleanupExpired();
        verify(lease).close();
    }

    @Test
    @DisplayName("取不到锁（其他副本正在清理）：本周期跳过")
    void skipsWhenLockNotAcquired() {
        when(scheduledTaskLock.acquire(RejectionStatsCleanupScheduler.LOCK_NAME, Duration.ofDays(1)))
                .thenReturn(null);

        scheduler().cleanup();

        verify(queryService, never()).cleanupExpired();
        verifyNoInteractions(queryService);
    }

    @Test
    @DisplayName("清理抛 RuntimeException：调度层吞掉（只记 warn），租约仍关闭")
    void cleanupFailureSwallowedAndLeaseClosed() {
        when(scheduledTaskLock.acquire(RejectionStatsCleanupScheduler.LOCK_NAME, Duration.ofDays(1)))
                .thenReturn(lease);
        doThrow(new IllegalStateException("boom")).when(queryService).cleanupExpired();

        assertDoesNotThrow(() -> scheduler().cleanup());

        verify(lease).close();
        verify(queryService).cleanupExpired();
    }

    @Test
    @DisplayName("@Scheduled 挂在阻塞池上、每日 05:00 触发")
    void scheduledAnnotation() throws NoSuchMethodException {
        Method cleanup = RejectionStatsCleanupScheduler.class.getMethod("cleanup");
        Scheduled scheduled = cleanup.getAnnotation(Scheduled.class);
        assertNotNull(scheduled);
        assertEquals("0 0 5 * * ?", scheduled.cron());
        assertEquals(SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME, scheduled.scheduler());
        assertEquals("rejection-stats.cleanup", RejectionStatsCleanupScheduler.LOCK_NAME);
    }
}
