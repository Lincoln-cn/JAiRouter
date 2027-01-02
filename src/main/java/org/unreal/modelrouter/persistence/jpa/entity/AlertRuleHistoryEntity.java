package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 自定义告警规则历史实体（v3.13 主题 A1 建表，A3 起写入与查询）。
 *
 * <p>一行 = 一次状态迁移（TRIGGERED / RESOLVED / SUPPRESSED）；规则删除后历史保留，
 * {@code rule_id} 不建外键。值列命名 {@code metric_value}（{@code value} 是 H2 保留字，
 * 详见 V33 迁移头部说明）。索引与 V33 的 H2/PostgreSQL 迁移保持一致。</p>
 *
 * @author JAiRouter Team
 * @since 3.13.0
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "alert_rule_history", indexes = {
    @Index(name = "idx_alert_rule_history_rule_time", columnList = "rule_id, occurred_at"),
    @Index(name = "idx_alert_rule_history_occurred", columnList = "occurred_at")
})
public class AlertRuleHistoryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 规则 ID（{@code alert_rule.id}），不建外键。
     */
    @Column(name = "rule_id", nullable = false)
    private Long ruleId;

    /**
     * 规则名快照（规则改名/删除后仍可读）。
     */
    @Column(name = "rule_name", nullable = false, length = 128)
    private String ruleName;

    @Column(name = "severity", nullable = false, length = 16)
    private String severity;

    @Column(name = "metric", nullable = false, length = 32)
    private String metric;

    @Column(name = "operator", nullable = false, length = 8)
    private String operator;

    @Column(name = "threshold", nullable = false, precision = 18, scale = 8)
    private BigDecimal threshold;

    /**
     * 触发/恢复时的指标值（H2 保留字，列名用 metric_value）。
     */
    @Column(name = "metric_value", nullable = false, precision = 18, scale = 8)
    private BigDecimal metricValue;

    @Column(name = "window_seconds", nullable = false)
    private Integer windowSeconds;

    @Column(name = "for_seconds", nullable = false)
    private Integer forSeconds;

    @Column(name = "scope_type", nullable = false, length = 16)
    private String scopeType;

    @Column(name = "scope_value", length = 128)
    private String scopeValue;

    @Column(name = "currency", length = 8)
    private String currency;

    @Column(name = "window_start", nullable = false)
    private LocalDateTime windowStart;

    @Column(name = "window_end", nullable = false)
    private LocalDateTime windowEnd;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    @Column(name = "event_type", nullable = false, length = 16)
    private String eventType;

    @Column(name = "reason", length = 32)
    private String reason;
}
