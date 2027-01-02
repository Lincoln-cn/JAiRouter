package org.unreal.modelrouter.monitor.alertrules;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.config.core.SchedulerConfig;

import java.time.Duration;

/**
 * 自定义告警规则评估调度（v3.13 主题 A2，issue #2164）。
 *
 * <p>{@code jairouter.monitoring.alert-rules.enabled=false} 时整轮跳过（规则 CRUD 不受影响）。
 * 调度挂在既有的阻塞型线程池上（同步 JPA 调用），多副本排他由
 * {@link ScheduledTaskLock#acquire(String, Duration)} 提供，取不到锁即跳过本周期。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlertRuleScheduler {

    /** 调度锁的任务名（与 {@link ScheduledTaskLock} 的 key 前缀拼接）。 */
    public static final String LOCK_NAME = "alert-rule-evaluation";

    /** 评估间隔（秒）允许的范围，与设计文档 §8 一致。 */
    public static final int MIN_INTERVAL_SECONDS = 10;
    public static final int MAX_INTERVAL_SECONDS = 300;

    private final AlertRuleProperties properties;
    private final AlertRuleEvaluationService evaluationService;
    private final ScheduledTaskLock scheduledTaskLock;

    /**
     * 把配置的评估间隔（秒）钳到 [10, 300] 并换算为毫秒，供 {@code @Scheduled} 的 SpEL 与单测共用。
     */
    public static long effectiveIntervalMs(final int seconds) {
        final int clamped = Math.max(MIN_INTERVAL_SECONDS, Math.min(MAX_INTERVAL_SECONDS, seconds));
        return clamped * 1000L;
    }

    @Scheduled(
            fixedDelayString = "#{T(org.unreal.modelrouter.monitor.alertrules.AlertRuleScheduler)"
                    + ".effectiveIntervalMs(${jairouter.monitoring.alert-rules.evaluation-interval-seconds:30})}",
            initialDelayString = "#{T(org.unreal.modelrouter.monitor.alertrules.AlertRuleScheduler)"
                    + ".effectiveIntervalMs(${jairouter.monitoring.alert-rules.evaluation-interval-seconds:30})}",
            scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void evaluate() {
        if (!properties.isEnabled()) {
            return;
        }
        final Duration period = Duration.ofMillis(effectiveIntervalMs(properties.getEvaluationIntervalSeconds()));
        try (ScheduledTaskLock.Lease lease = scheduledTaskLock.acquire(LOCK_NAME, period)) {
            if (lease == null) {
                return;
            }
            evaluationService.evaluateEnabledRules();
        } catch (RuntimeException ex) {
            log.warn("告警规则评估调度执行失败: {}", ex.getMessage());
        }
    }
}
