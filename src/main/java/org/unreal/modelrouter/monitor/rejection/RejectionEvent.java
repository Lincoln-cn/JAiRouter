package org.unreal.modelrouter.monitor.rejection;

import java.time.LocalDateTime;

/**
 * 一条被拒绝请求的事件（v3.13.1 R，issue #2180）。
 *
 * @param occurredAt   发生时间（服务器时区本地时间，交给写入线程时的时间戳）
 * @param reason       拒绝原因
 * @param serviceType  服务类型（可空）
 * @param modelName    模型名（可空）
 * @param apiKeyId     API Key ID（可空）
 * @param userId       用户 ID（可空）
 * @param quotaMetric  配额指标（仅 QUOTA_LIMIT，取 QuotaLimitViolation.metric() 或认证阶段
 *                     dailyRequestLimit / dailyTokenLimit）
 * @param quotaWindow  配额窗口（仅 QUOTA_LIMIT，取 window 小写名：day / hour / month / minute）
 */
public record RejectionEvent(
        LocalDateTime occurredAt,
        RejectionReason reason,
        String serviceType,
        String modelName,
        String apiKeyId,
        String userId,
        String quotaMetric,
        String quotaWindow) {
}
