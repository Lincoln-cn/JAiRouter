package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 自定义告警规则运行态实体（v3.13 主题 A2 起写入，A1 只读）。
 *
 * <p>一条规则一行（{@code rule_id} 即 {@code alert_rule.id}，不建外键）。
 * 评估引擎（A2）通过条件 UPDATE + {@code version} 保证状态迁移只发生一次；
 * A1 的列表/详情接口左连接本表返回 {@code state / lastValue / lastEvaluatedAt}，
 * 没有状态行时这些字段返回 null。</p>
 *
 * @author JAiRouter Team
 * @since 3.13.0
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "alert_rule_state")
public class AlertRuleStateEntity {

    /**
     * 规则 ID（{@code alert_rule.id}），手工赋值。
     */
    @Id
    @Column(name = "rule_id")
    private Long ruleId;

    /**
     * 当前状态（{@code AlertRuleState.name()}：OK / PENDING / FIRING / RESOLVED）。
     */
    @Column(name = "state", nullable = false, length = 16)
    private String state;

    @Column(name = "pending_since")
    private LocalDateTime pendingSince;

    @Column(name = "firing_since")
    private LocalDateTime firingSince;

    @Column(name = "last_evaluated_at")
    private LocalDateTime lastEvaluatedAt;

    @Column(name = "last_value", precision = 18, scale = 8)
    private BigDecimal lastValue;

    @Column(name = "firing_value", precision = 18, scale = 8)
    private BigDecimal firingValue;

    @Column(name = "last_notified_at")
    private LocalDateTime lastNotifiedAt;

    @Column(name = "last_sample_count")
    private Long lastSampleCount;

    /**
     * 状态条件更新（CAS）使用的版本号（非 JPA {@code @Version}）。
     */
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;
}
