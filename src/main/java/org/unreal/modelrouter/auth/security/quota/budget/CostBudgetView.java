package org.unreal.modelrouter.auth.security.quota.budget;

import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.common.serializer.BigDecimalPlainStringSerializer;
import tools.jackson.databind.annotation.JsonSerialize;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 成本预算配置视图（管理 API 返回值）。
 */
public record CostBudgetView(
        Long id,
        CostBudgetScopeType scopeType,
        String scopeId,
        CostBudgetPeriod period,
        String currency,
        @JsonSerialize(using = BigDecimalPlainStringSerializer.class)
        BigDecimal limitAmount,
        boolean enabled,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {

    public static CostBudgetView from(final CostBudgetEntity entity) {
        return new CostBudgetView(
                entity.getId(),
                CostBudgetScopeType.valueOf(entity.getScopeType()),
                entity.getScopeId(),
                CostBudgetPeriod.valueOf(entity.getPeriod()),
                entity.getCurrency(),
                entity.getLimitAmount(),
                entity.isEnabled(),
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }
}
