package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 成本预算配置实体（v3.11 主题 B）。
 *
 * <p>一行 = 一个预算：范围（GLOBAL / API_KEY）× 周期（DAILY / MONTHLY）× 币种，
 * 金额为原币种金额、不做跨币种折算。唯一约束防止同一维度出现两条限额互相打架。
 * 只做告警与报表，不参与请求放行决策。</p>
 *
 * @author JAiRouter Team
 * @since 3.11.0
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "cost_budget",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_cost_budget_scope",
        columnNames = {"scope_type", "scope_id", "period", "currency"}))
public class CostBudgetEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 范围类型：{@code GLOBAL} 或 {@code API_KEY}（{@code CostBudgetScopeType.name()}）。
     */
    @Column(name = "scope_type", nullable = false, length = 16)
    private String scopeType;

    /**
     * 范围对象：GLOBAL 固定为通配符 {@code *}；API_KEY 为 API Key 的 ID。
     */
    @Column(name = "scope_id", nullable = false, length = 255)
    private String scopeId;

    /**
     * 统计周期：{@code DAILY} 或 {@code MONTHLY}。
     */
    @Column(name = "period", nullable = false, length = 16)
    private String period;

    /**
     * 币种（USD / CNY / EUR / JPY / GBP），归一后大写。
     */
    @Column(name = "currency", nullable = false, length = 8)
    private String currency;

    /**
     * 限额金额（原币种，DECIMAL(18,8)，必须 &gt; 0）。
     */
    @Column(name = "limit_amount", nullable = false, precision = 18, scale = 8)
    private BigDecimal limitAmount;

    /**
     * 是否启用；停用的预算不参与越线提醒，状态查询与展示仍返回。
     */
    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = true;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
