package org.unreal.modelrouter.auth.security.quota.budget;

import java.math.BigDecimal;

/**
 * 新建 / 更新成本预算的请求体（更新时 null 字段保持原值）。
 */
public record CostBudgetRequest(
        CostBudgetScopeType scopeType,
        String scopeId,
        CostBudgetPeriod period,
        String currency,
        BigDecimal limitAmount,
        Boolean enabled) {
}
