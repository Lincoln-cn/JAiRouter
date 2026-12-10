package org.unreal.modelrouter.auth.security.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.common.dto.SecurityAlert;
import org.unreal.modelrouter.common.dto.SecurityReport;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity.RiskLevel;
import org.unreal.modelrouter.persistence.jpa.repository.SecurityAuditEventRepository;
import org.unreal.modelrouter.persistence.jpa.repository.spec.SecurityAuditEventSpecifications;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 安全报告生成器
 * 负责生成安全报告、统计信息、清理过期日志和告警判断
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SecurityReportGenerator {

    /** #1663 第 1 条：分片清理每批行数。 */
    private static final int CLEANUP_BATCH_SIZE = 1000;

    /** #1663 第 1 条：单轮清理行数上限。 */
    private static final int CLEANUP_MAX_ROWS_PER_RUN = 200_000;


    private final SecurityAuditEventRepository auditRepository;
    private final AuditEntityMapper entityMapper;

    // JWT令牌相关事件类型
    private static final List<AuditEventType> JWT_EVENT_TYPES = Arrays.asList(
            AuditEventType.JWT_TOKEN_ISSUED,
            AuditEventType.JWT_TOKEN_REFRESHED,
            AuditEventType.JWT_TOKEN_REVOKED,
            AuditEventType.JWT_TOKEN_VALIDATED,
            AuditEventType.JWT_TOKEN_EXPIRED
    );

    // API Key相关事件类型
    private static final List<AuditEventType> API_KEY_EVENT_TYPES = Arrays.asList(
            AuditEventType.API_KEY_CREATED,
            AuditEventType.API_KEY_USED,
            AuditEventType.API_KEY_REVOKED,
            AuditEventType.API_KEY_EXPIRED,
            AuditEventType.API_KEY_UPDATED
    );

    public Mono<SecurityReport> generateSecurityReport(final LocalDateTime from, final LocalDateTime to) {
        return Mono.fromCallable(() -> {
            // 按事件类型统计
            List<Object[]> eventTypeStats = auditRepository.countByEventType(from, to);
            Map<String, Long> operationsByType = new HashMap<>();
            long jwtOps = 0;
            long apiKeyOps = 0;
            for (Object[] stat : eventTypeStats) {
                AuditEventType type = (AuditEventType) stat[0];
                Long count = (Long) stat[1];
                operationsByType.put(type.name(), count);
                if (JWT_EVENT_TYPES.contains(type)) {
                    jwtOps += count;
                }
                if (API_KEY_EVENT_TYPES.contains(type)) {
                    apiKeyOps += count;
                }
            }

            // 按用户统计
            List<Object[]> userStats = auditRepository.countByUserId(from, to, 10);
            Map<String, Long> operationsByUser = new HashMap<>();
            for (Object[] stat : userStats) {
                String userId = (String) stat[0];
                Long count = (Long) stat[1];
                operationsByUser.put(userId, count);
            }

            // Top IP地址
            List<Object[]> ipStats = auditRepository.countByClientIp(from, to, 10);
            List<String> topIpAddresses = new ArrayList<>();
            for (Object[] stat : ipStats) {
                topIpAddresses.add((String) stat[0]);
            }

            // 失败认证和可疑活动
            long failedAuth = auditRepository.countFailedEventsInTimeWindow(
                    Arrays.asList(AuditEventType.AUTHENTICATION_FAILED, AuditEventType.AUTHORIZATION_FAILED),
                    from, to
            );
            long suspiciousActivities = auditRepository.countEventsInTimeWindow(
                    AuditEventType.SUSPICIOUS_ACTIVITY, from, to
            );

            // 高风险事件作为告警
            List<SecurityAuditEventEntity> highRiskEvents = auditRepository.findHighRiskEvents(
                    Arrays.asList(RiskLevel.HIGH, RiskLevel.CRITICAL),
                    from
            );
            List<SecurityAlert> alerts = highRiskEvents.stream()
                    .map(e -> {
                        SecurityAlert alert = new SecurityAlert(
                                e.getEventType().name(),
                                e.getDetails(),
                                e.getUserId(),
                                e.getClientIp(),
                                e.getTimestamp()
                        );
                        // severity 也要由后端给（此前构造时没赋值 ⇒ 前端恒读到 null）
                        alert.setSeverity(e.getRiskLevel() != null ? e.getRiskLevel().name() : null);
                        return alert;
                    })
                    .collect(Collectors.toList());

            // 成功率与高危事件数在**后端**算好再下发（issue #459）：
            // 前端不做统计，只展示。successRate 用 0~100 百分比，与控制台展示口径一致。
            long totalEvents = auditRepository.countByTimeRange(from, to);
            long successEvents = auditRepository.countSuccessEvents(from, to);
            double successRate = totalEvents > 0
                    ? Math.round(successEvents * 10000.0 / totalEvents) / 100.0
                    : 0.0;

            SecurityReport report = new SecurityReport(
                    from, to,
                    jwtOps, apiKeyOps,
                    failedAuth, suspiciousActivities,
                    operationsByType, operationsByUser,
                    topIpAddresses, alerts
            );
            report.setSuccessRate(successRate);
            report.setHighRiskEventCount(highRiskEvents.size());
            return report;
        })
        .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Map<String, Object>> getSecurityStatistics(final LocalDateTime startTime, final LocalDateTime endTime) {
        return Mono.fromCallable(() -> {
            Map<String, Object> statistics = new HashMap<>();

            // 总事件数
            long totalEvents = auditRepository.countByTimeRange(startTime, endTime);
            statistics.put("totalEvents", totalEvents);

            // 按事件类型统计
            List<Object[]> eventTypeStats = auditRepository.countByEventType(startTime, endTime);
            Map<String, Long> eventTypeMap = new HashMap<>();
            for (Object[] stat : eventTypeStats) {
                eventTypeMap.put(((AuditEventType) stat[0]).name(), (Long) stat[1]);
            }
            statistics.put("eventTypeStatistics", eventTypeMap);

            // 成功/失败统计
            long successCount = auditRepository.countSuccessEvents(startTime, endTime);
            long failureCount = auditRepository.countFailedEvents(startTime, endTime);
            statistics.put("successCount", successCount);
            statistics.put("failureCount", failureCount);

            // 按分类统计
            List<Object[]> categoryStats = auditRepository.countByEventCategory(startTime, endTime);
            Map<String, Long> categoryMap = new HashMap<>();
            for (Object[] stat : categoryStats) {
                categoryMap.put((String) stat[0], (Long) stat[1]);
            }
            statistics.put("categoryStatistics", categoryMap);

            return statistics;
        })
        .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 按保留天数清理过期审计日志（默认仅 LOW + MEDIUM）。
     *
     * @param retentionDays 保留天数
     * @return 删除条数
     */
    public Mono<Long> cleanupExpiredLogs(final int retentionDays) {
        // 旧签名语义固定为「仅 LOW + MEDIUM」，供紧急清理与既有调用方使用
        return cleanupExpiredLogs(retentionDays, List.of(RiskLevel.LOW, RiskLevel.MEDIUM));
    }

    /**
     * 按保留天数与风险等级清理过期审计日志。
     *
     * <p>issue #1642：本方法返回 {@code Mono} 且在工作线程上执行，方法级
     * {@code @Transactional} 的边界与执行线程分离、实际不生效，故不再标注；
     * 删除动作是单条 {@code DELETE} 语句，由
     * {@code SecurityAuditEventRepository#deleteEventsBefore} 自带的
     * {@code @Transactional} 保证原子性。若将来扩展为多条写语句，需要改用
     * {@code TransactionTemplate} 或下沉到仓库层，不要重新加回方法级注解。</p>
     *
     * @param retentionDays 保留天数
     * @param riskLevels    需要清理的风险等级
     * @return 删除条数
     */
    public Mono<Long> cleanupExpiredLogs(final int retentionDays, final Collection<RiskLevel> riskLevels) {
        return Mono.fromCallable(() -> {
            LocalDateTime cutoffTime = LocalDateTime.now().minusDays(retentionDays);
            final List<RiskLevel> levels = List.copyOf(riskLevels);
            // 只删除 riskLevels 指定风险等级的过期日志，其余风险等级保留。
            // #1663 第 1 条：分页取 id → 批量删，每批一个短事务；
            // 单轮上限避免一次调度无限期占用连接，剩余部分下一轮继续。
            int deletedCount = 0;
            while (deletedCount < CLEANUP_MAX_ROWS_PER_RUN) {
                List<Long> ids = auditRepository.findIdsByTimestampBeforeAndRiskLevelIn(
                        cutoffTime, levels, PageRequest.of(0, CLEANUP_BATCH_SIZE));
                if (ids.isEmpty()) {
                    break;
                }
                auditRepository.deleteAllByIdInBatch(ids);
                deletedCount += ids.size();
                if (ids.size() < CLEANUP_BATCH_SIZE) {
                    break;
                }
            }
            if (deletedCount >= CLEANUP_MAX_ROWS_PER_RUN) {
                log.warn("审计日志清理达到单轮上限 {} 条，剩余留到下一轮", CLEANUP_MAX_ROWS_PER_RUN);
            }
            log.info("清理过期审计日志完成: deletedCount={}, retentionDays={}, riskLevels={}",
                    deletedCount, retentionDays, riskLevels);
            return (long) deletedCount;
        })
        .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 统计窗口内满足条件的事件条数（在 DB 侧计数，不受取回条数限制）。
     */
    public Mono<Long> countEvents(final LocalDateTime startTime, final LocalDateTime endTime,
                                  final List<AuditEventType> eventTypes, final String clientIp,
                                  final Boolean success) {
        return Mono.fromCallable(() -> auditRepository.count(
                        SecurityAuditEventSpecifications.of(
                                startTime, endTime, eventTypes, null, null, clientIp, success, null, null)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Boolean> shouldTriggerAlert(final String eventType, final int timeWindowMinutes, final int threshold) {
        return Mono.fromCallable(() -> {
            LocalDateTime windowEnd = LocalDateTime.now();
            LocalDateTime windowStart = windowEnd.minusMinutes(timeWindowMinutes);
            AuditEventType type = entityMapper.parseEventType(eventType);
            long count = auditRepository.countEventsInTimeWindow(type, windowStart, windowEnd);
            boolean shouldAlert = count >= threshold;
            if (shouldAlert) {
                log.warn("安全告警触发: eventType={}, timeWindow={}分钟, threshold={}, actualCount={}",
                        eventType, timeWindowMinutes, threshold, count);
            }
            return shouldAlert;
        })
        .subscribeOn(Schedulers.boundedElastic());
    }
}
