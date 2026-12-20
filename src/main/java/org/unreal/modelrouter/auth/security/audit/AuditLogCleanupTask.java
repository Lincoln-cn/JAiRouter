package org.unreal.modelrouter.auth.security.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.auth.security.config.properties.AuditConfig;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity.RiskLevel;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 审计日志定时清理任务
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "jairouter.security.audit.enabled", havingValue = "true", matchIfMissing = true)
public class AuditLogCleanupTask {

    private final ExtendedSecurityAuditService auditService;
    private final AuditConfig auditConfig;
    private final ScheduledTaskLock taskLock;
    private final AuditLogStorageSizeProvider storageSizeProvider;

    /**
     * 定时清理过期审计日志
     * 默认每天凌晨2点执行
     */
    @Scheduled(cron = "${jairouter.security.audit.cleanup-schedule:0 0 2 * * *}",
            scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void cleanupExpiredAuditLogs() {
        // #1663 第 2 条：清理虽幂等，但多副本同时扫同一批行会放大锁竞争与重复工作；
        // 与同类的「存储巡检 / 日报」一致，先取跨副本排他锁，取不到直接跳过本轮。
        final ScheduledTaskLock.Lease lease = taskLock.acquire("audit.cleanup", Duration.ofDays(1));
        if (lease == null) {
            log.debug("其他副本正在执行审计日志清理，本轮跳过");
            return;
        }
        log.info("开始清理过期审计日志, 保留策略: {} 天", auditConfig.getRetentionDays());

        try {
            List<Mono<Long>> cleanups = new ArrayList<>();
            // 按风险等级分别清理
            cleanups.add(cleanupByRiskLevel("LOW", auditConfig.getRetentionDaysByRiskLevel("LOW")));
            cleanups.add(cleanupByRiskLevel("MEDIUM", auditConfig.getRetentionDaysByRiskLevel("MEDIUM")));
            
            // HIGH和CRITICAL级别的日志保留更长时间
            int highRiskRetention = auditConfig.getRetentionDaysByRiskLevel("HIGH");
            if (highRiskRetention > 0) {
                cleanups.add(cleanupByRiskLevel("HIGH", highRiskRetention));
            }
            
            // CRITICAL级别日志默认永久保留或按配置
            int criticalRetention = auditConfig.getRetentionDaysByRiskLevel("CRITICAL");
            if (criticalRetention > 0) {
                cleanups.add(cleanupByRiskLevel("CRITICAL", criticalRetention));
            }

            // 租约由看门狗续租，直到全部风险等级的清理都完成（或失败）后才释放
            Mono.when(cleanups)
                    .doOnSuccess(ignored -> log.info("审计日志清理完成"))
                    .doFinally(signal -> lease.close())
                    .subscribe();

        } catch (Exception e) {
            lease.close();
            log.error("审计日志清理失败", e);
        }
    }

    /**
     * 按风险等级清理：只删除该风险等级的过期日志，其它风险等级不受影响
     */
    private Mono<Long> cleanupByRiskLevel(final String riskLevel, final int retentionDays) {
        if (retentionDays <= 0) {
            log.debug("风险等级 {} 的日志永久保留", riskLevel);
            return Mono.empty();
        }

        // 字符串即 RiskLevel 枚举常量名，直接 valueOf
        RiskLevel level = RiskLevel.valueOf(riskLevel);
        log.debug("清理风险等级 {} 的日志, 保留 {} 天", riskLevel, retentionDays);

        return auditService.cleanupExpiredLogs(retentionDays, List.of(level))
                .doOnSuccess(count -> log.info("风险等级 {} 清理完成, 删除 {} 条记录", riskLevel, count))
                .onErrorResume(e -> {
                    log.error("风险等级 {} 清理失败", riskLevel, e);
                    return Mono.just(0L);
                });
    }

    /**
     * 每小时检查存储空间
     */
    @Scheduled(cron = "0 0 * * * *", scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void checkStorageSize() {
        long maxSizeMb = auditConfig.getMaxStorageSizeMb();
        if (maxSizeMb <= 0) {
            return;  // 未配置限制
        }

        // 0 表示「大小未知」（数据库不支持或测量失败），不能当作「0 MB 未超限」参与比较
        long currentSizeMb = getCurrentAuditLogSize();
        if (currentSizeMb <= 0) {
            return;
        }

        // 超限会触发告警，属外部可观测副作用：多副本下只让一个副本执行
        final ScheduledTaskLock.Lease lease = taskLock.acquire("audit.storage-size", Duration.ofHours(1));
        if (lease == null) {
            return;
        }

        // 已取得真实大小：如果超过限制，触发紧急清理或告警
        boolean handedOff = false;
        try {
            log.debug("检查审计日志存储空间, 当前大小: {} MB, 最大限制: {} MB", currentSizeMb, maxSizeMb);

            if (currentSizeMb > maxSizeMb) {
                log.warn("审计日志存储空间超限: {} MB / {} MB", currentSizeMb, maxSizeMb);

                // 触发紧急清理：清理更早的日志（比如保留时间减半）；
                // 旧签名语义 = 仅 LOW + MEDIUM，紧急清理不扩大删除范围
                int retentionDays = auditConfig.getRetentionDays();
                int emergencyRetentionDays = Math.max(1, retentionDays / 2);

                log.info("执行紧急清理，临时保留期限: {} 天", emergencyRetentionDays);
                auditService.cleanupExpiredLogs(emergencyRetentionDays)
                        .doOnSuccess(count -> log.info("紧急清理完成, 删除 {} 条记录", count))
                        .doOnError(e -> log.error("紧急清理失败", e))
                        .doFinally(signal -> lease.close())
                        .subscribe();
                handedOff = true;

                // 发送告警通知
                triggerStorageAlert(currentSizeMb, maxSizeMb);
            }
        } finally {
            if (!handedOff) {
                lease.close();
            }
        }
    }

    /**
     * 获取当前审计日志的存储大小
     *
     * <p>委托 {@link AuditLogStorageSizeProvider} 按实际 JDBC 数据库查询审计表占用
     * （#2007）；返回 0 表示「未知」（数据库不支持或查询失败），
     * {@link #checkStorageSize()} 据此直接跳过本次判断，不做任何超限推断。</p>
     *
     * @return 存储大小（MB）；0 表示未知
     */
    private long getCurrentAuditLogSize() {
        return storageSizeProvider.measureSizeMb();
    }

    /**
     * 触发存储空间告警
     *
     * <p>只会在 {@link #checkStorageSize()} 取得真实（正数）测量值且确认超限时被调用，
     * 因此入参是真实数值（#2007）。</p>
     *
     * @param currentSize 当前大小（MB，真实测量值）
     * @param maxSize 最大大小（MB）
     */
    private void triggerStorageAlert(final long currentSize, final long maxSize) {
        log.warn("存储空间告警: 当前 {} MB / 限制 {} MB", currentSize, maxSize);
        
        // 这里可以实现发送告警通知的逻辑，比如：
        // - 发送到监控系统
        // - 发送邮件通知
        // - 记录到专门的告警日志
    }

    /**
     * 生成审计统计报告
     */
    @Scheduled(cron = "0 0 8 * * *", scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)  // 每天早上8点
    public void generateDailyReport() {
        // 日报会被推送/投递，属外部可观测副作用：多副本下只让一个副本生成
        final ScheduledTaskLock.Lease lease = taskLock.acquire("audit.daily-report", Duration.ofDays(1));
        if (lease == null) {
            return;
        }

        log.info("生成每日审计报告");

        LocalDateTime endTime = LocalDateTime.now();
        LocalDateTime startTime = endTime.minusDays(1);

        try {
            auditService.generateSecurityReport(startTime, endTime)
                    .doOnSuccess(report -> {
                        log.info("每日审计报告生成完成: JWT操作={}, API Key操作={}, 认证失败={}, 可疑活动={}",
                                report.getTotalJwtOperations(),
                                report.getTotalApiKeyOperations(),
                                report.getFailedAuthentications(),
                                report.getSuspiciousActivities());

                        // 如果有高风险事件，记录告警
                        if (!report.getAlerts().isEmpty()) {
                            log.warn("过去24小时检测到 {} 个安全告警", report.getAlerts().size());
                        }
                    })
                    .doOnError(e -> log.error("生成每日审计报告失败", e))
                    .doFinally(signal -> lease.close())
                    .subscribe();
        } catch (RuntimeException e) {
            lease.close();
            log.error("生成每日审计报告失败", e);
        }
    }
}
