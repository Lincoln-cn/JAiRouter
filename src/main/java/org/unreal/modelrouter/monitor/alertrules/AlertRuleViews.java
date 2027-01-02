package org.unreal.modelrouter.monitor.alertrules;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 自定义告警规则对外视图与指标目录（v3.13 主题 A1，issue #2163）。
 */
public final class AlertRuleViews {

    private AlertRuleViews() {
    }

    /**
     * 规则视图：规则字段 + 状态表左连接得到的 {@code state / lastValue / lastEvaluatedAt}。
     * 状态行不存在（规则尚未被评估过）时三个状态字段为 {@code null}。
     */
    public record AlertRuleView(
            Long id,
            String name,
            String description,
            String metric,
            String operator,
            BigDecimal threshold,
            Integer windowSeconds,
            Integer forSeconds,
            String severity,
            boolean enabled,
            String scopeType,
            String scopeValue,
            Integer cooldownSeconds,
            String currency,
            String createdBy,
            String updatedBy,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            Long version,
            String state,
            BigDecimal lastValue,
            LocalDateTime lastEvaluatedAt) {
    }

    /**
     * 指标目录项（GET /metrics 返回）。
     *
     * @param key              规则 metric 枚举名（REQUEST_COUNT 等）
     * @param name             指标名称
     * @param unit             单位
     * @param source           真源表名（api_call_history / token_usage）
     * @param aggregation      聚合表达式
     * @param retentionDays    数据保留天数
     * @param note             口径说明
     * @param requiresCurrency 是否需要 currency
     */
    public record MetricInfo(
            String key,
            String name,
            String unit,
            String source,
            String aggregation,
            int retentionDays,
            String note,
            boolean requiresCurrency) {
    }

    /**
     * 告警历史视图（v3.13 主题 A3，issue #2165）：一次状态迁移（FIRING / RESOLVED）的快照。
     * 规则删除后历史仍保留，{@code ruleId} 不建外键。
     */
    public record HistoryView(
            Long id,
            Long ruleId,
            String ruleName,
            String severity,
            String metric,
            String operator,
            BigDecimal threshold,
            BigDecimal metricValue,
            Integer windowSeconds,
            Integer forSeconds,
            String scopeType,
            String scopeValue,
            String currency,
            LocalDateTime windowStart,
            LocalDateTime windowEnd,
            LocalDateTime occurredAt,
            String eventType,
            String reason) {
    }
}
