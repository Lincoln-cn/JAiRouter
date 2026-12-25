package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 成本预算越线提醒状态（v3.11 主题 B2 起使用）。
 *
 * <p>一行对应一条预算（{@code budget_id} 即 {@code cost_budget.id}，不建外键）。
 * {@code window_start} 用于窗口切换时重置已提醒级别；{@code alerted_level} 记录当前窗口已提醒到的
 * 最高级别（0 无 / 1 WARNING / 2 EXCEEDED），同一窗口同一级别只提醒一次，级别升级才再次提醒。
 * 预算删除时对应状态行随之清理。</p>
 *
 * @author JAiRouter Team
 * @since 3.11.0
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "cost_budget_state")
public class CostBudgetStateEntity {

    /**
     * 预算 ID（{@code cost_budget.id}），手工赋值，不由数据库生成。
     */
    @Id
    @Column(name = "budget_id")
    private Long budgetId;

    /**
     * 状态所属窗口的起点（对齐后的自然日 / 自然月 00:00）。
     */
    @Column(name = "window_start", nullable = false)
    private LocalDateTime windowStart;

    /**
     * 当前窗口已提醒到的最高级别：0 无、1 WARNING、2 EXCEEDED。
     */
    @Column(name = "alerted_level", nullable = false)
    @Builder.Default
    private short alertedLevel = 0;

    /**
     * 最后更新时间（由写入方显式维护）。
     */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
