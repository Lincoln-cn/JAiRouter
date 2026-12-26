package org.unreal.modelrouter.auth.security.quota.budget;

import org.unreal.modelrouter.common.serializer.BigDecimalPlainStringSerializer;
import tools.jackson.databind.annotation.JsonSerialize;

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
        @JsonSerialize(using = BigDecimalPlainStringSerializer.class)
        BigDecimal limitAmount,
        @JsonSerialize(using = BigDecimalPlainStringSerializer.class)
        BigDecimal spentAmount,
        @JsonSerialize(using = BigDecimalPlainStringSerializer.class)
        BigDecimal remainingAmount,
        @JsonSerialize(using = BigDecimalPlainStringSerializer.class)
        BigDecimal utilizationRatio,
        CostBudgetLevel level,
        boolean enabled,
        LocalDateTime windowStart,
        LocalDateTime windowEnd,
        LocalDateTime evaluatedAt) {
}
