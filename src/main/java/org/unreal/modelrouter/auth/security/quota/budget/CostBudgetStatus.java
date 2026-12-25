package org.unreal.modelrouter.auth.security.quota.budget;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 预算实时状态（读时计算；停用预算同样返回）。
 */
public record CostBudgetStatus(
        Long budgetId,
        CostBudgetScopeType scopeType,
        String scopeId,
        CostBudgetPeriod period,
        String currency,
        BigDecimal limitAmount,
        BigDecimal spentAmount,
        BigDecimal remainingAmount,
        BigDecimal utilizationRatio,
        CostBudgetLevel level,
        boolean enabled,
        LocalDateTime windowStart,
        LocalDateTime windowEnd,
        LocalDateTime evaluatedAt) {
}
