package org.unreal.modelrouter.monitor.alertrules;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.config.core.SchedulerConfig;

import java.time.Duration;

/**
 * 自定义告警规则历史的每日保留期清理（v3.13 主题 A3，issue #2165）。
 *
 * <p>每日 04:00 触发（避开调用历史的 02:00 与 Token 用量的 03:00），挂在阻塞型调度池上；
 * 多副本排他由 {@link ScheduledTaskLock#acquire(String, Duration)} 提供，取不到锁即跳过本周期。
 * 清理失败只记日志不抛出：定时任务的异常没有接收方。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlertRuleHistoryCleanupScheduler {

    /** 调度锁的任务名（与 {@link ScheduledTaskLock} 的 key 前缀拼接）。 */
    public static final String LOCK_NAME = "alert-rule-history.cleanup";

    private static final Duration LOCK_PERIOD = Duration.ofDays(1);

    private final ScheduledTaskLock scheduledTaskLock;
    private final AlertRuleHistoryService historyService;

    @Scheduled(
            cron = "0 0 4 * * ?",
            scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void cleanup() {
        try (ScheduledTaskLock.Lease lease = scheduledTaskLock.acquire(LOCK_NAME, LOCK_PERIOD)) {
            if (lease == null) {
                return;
            }
            final int deleted = historyService.cleanupExpired();
            if (deleted > 0) {
                log.info("告警规则历史清理完成: deleted={}", deleted);
            }
        } catch (RuntimeException ex) {
            log.warn("告警规则历史清理调度执行失败: {}", ex.getMessage());
        }
    }
}
