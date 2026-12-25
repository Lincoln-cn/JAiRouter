package org.unreal.modelrouter.auth.security.quota.budget;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 预算越过提醒阈值事件（同一窗口同一级别由状态表的 CAS 保证只发布一次）。
 */
public record CostBudgetThresholdReachedEvent(
        Long budgetId,
        CostBudgetScopeType scopeType,
        String scopeId,
        CostBudgetPeriod period,
        String currency,
        BigDecimal limitAmount,
        BigDecimal spentAmount,
        CostBudgetLevel level,
        LocalDateTime windowStart,
        LocalDateTime windowEnd,
        LocalDateTime reachedAt) {
}
