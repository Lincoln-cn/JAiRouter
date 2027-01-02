package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 自定义告警规则实体（v3.13 主题 A1，issue #2163）。
 *
 * <p>一行 = 一条告警规则。判定条件、时间窗与阈值均为主机端白名单枚举 + 数值，
 * 不存储任何表达式/脚本。规则新建默认停用；{@code version} 用 {@code @Version}
 * 做编辑乐观锁（PUT 冲突返回 409）。</p>
 *
 * @author JAiRouter Team
 * @since 3.13.0
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "alert_rule",
    uniqueConstraints = @UniqueConstraint(name = "uk_alert_rule_name", columnNames = "name"))
public class AlertRuleEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 展示名（唯一，去重）。
     */
    @Column(name = "name", nullable = false, length = 128)
    private String name;

    /**
     * 可选说明。
     */
    @Column(name = "description", length = 512)
    private String description;

    /**
     * 指标白名单枚举名（{@code AlertRuleMetric.name()}）。
     */
    @Column(name = "metric", nullable = false, length = 32)
    private String metric;

    /**
     * 比较操作符（{@code AlertRuleOperator.name()}）。
     */
    @Column(name = "operator", nullable = false, length = 8)
    private String operator;

    /**
     * 阈值（DECIMAL(18,8)）。
     */
    @Column(name = "threshold", nullable = false, precision = 18, scale = 8)
    private BigDecimal threshold;

    /**
     * 评估时间窗（秒，左闭右开）。
     */
    @Column(name = "window_seconds", nullable = false)
    private Integer windowSeconds;

    /**
     * 持续满足时长（秒）；0 = 立即触发。
     */
    @Column(name = "for_seconds", nullable = false)
    private Integer forSeconds;

    /**
     * 严重度（{@code AlertRuleSeverity.name()}）。
     */
    @Column(name = "severity", nullable = false, length = 16)
    private String severity;

    /**
     * 是否启用；新建默认停用。
     */
    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = false;

    /**
     * 作用范围类型（{@code AlertRuleScopeType.name()}）。
     */
    @Column(name = "scope_type", nullable = false, length = 16)
    private String scopeType;

    /**
     * 作用范围值；{@code GLOBAL} 必须为 null，其余非空。
     */
    @Column(name = "scope_value", length = 128)
    private String scopeValue;

    /**
     * 重复提醒冷却（秒）；0 = 仅在进入 FIRING 时提醒一次。
     */
    @Column(name = "cooldown_seconds", nullable = false)
    @Builder.Default
    private Integer cooldownSeconds = 0;

    /**
     * 币种；仅 {@code COST_AMOUNT} 必填，必须属于价格币种白名单。
     */
    @Column(name = "currency", length = 8)
    private String currency;

    /**
     * 创建者主体名。
     */
    @Column(name = "created_by", nullable = false, length = 64)
    private String createdBy;

    /**
     * 最后更新者主体名。
     */
    @Column(name = "updated_by", nullable = false, length = 64)
    private String updatedBy;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /**
     * 乐观锁版本号（PUT 冲突返回 409）。
     */
    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;
}
