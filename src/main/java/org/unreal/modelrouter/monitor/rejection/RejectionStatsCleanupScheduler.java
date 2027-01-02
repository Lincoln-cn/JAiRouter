package org.unreal.modelrouter.monitor.rejection;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.config.core.SchedulerConfig;

import java.time.Duration;

/**
 * 限流拒绝事件的每日保留期清理（v3.13.1 R，issue #2180）。
 *
 * <p>每日 05:00 触发（避开调用历史 02:00、Token 用量 03:00 与告警历史 04:00），
 * 挂在阻塞型调度池上；多副本排他由 {@link ScheduledTaskLock#acquire(String, Duration)} 提供，
 * 取不到锁即跳过本周期。清理失败只记日志不抛出。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RejectionStatsCleanupScheduler {

    /** 调度锁的任务名（与 {@link ScheduledTaskLock} 的 key 前缀拼接）。 */
    public static final String LOCK_NAME = "rejection-stats.cleanup";

    private static final Duration LOCK_PERIOD = Duration.ofDays(1);

    private final ScheduledTaskLock scheduledTaskLock;
    private final RejectionStatsQueryService queryService;

    @Scheduled(
            cron = "0 0 5 * * ?",
            scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void cleanup() {
        try (ScheduledTaskLock.Lease lease = scheduledTaskLock.acquire(LOCK_NAME, LOCK_PERIOD)) {
            if (lease == null) {
                return;
            }
            final int deleted = queryService.cleanupExpired();
            if (deleted > 0) {
                log.info("限流拒绝事件清理完成: deleted={}", deleted);
            }
        } catch (RuntimeException ex) {
            log.warn("限流拒绝事件清理调度执行失败: {}", ex.getMessage());
        }
    }
}
