package org.unreal.modelrouter.auth.security.quota.budget;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 成本预算实时状态服务：读时计算，不改变任何请求准入/限流/配额逻辑。
 */
@Slf4j
@Service
public class CostBudgetStatusService {

    private final CostBudgetRepository budgetRepository;

    private final TokenUsageRepository tokenUsageRepository;

    private final Clock clock;

    @Autowired
    public CostBudgetStatusService(final CostBudgetRepository budgetRepository,
                                   final TokenUsageRepository tokenUsageRepository,
                                   final ObjectProvider<Clock> clockProvider) {
        this(budgetRepository, tokenUsageRepository,
                clockProvider.getIfAvailable(() -> Clock.systemDefaultZone()));
    }

    public CostBudgetStatusService(final CostBudgetRepository budgetRepository,
                                   final TokenUsageRepository tokenUsageRepository,
                                   final Clock clock) {
        this.budgetRepository = budgetRepository;
        this.tokenUsageRepository = tokenUsageRepository;
        this.clock = clock;
    }

    /**
     * 全部预算（含停用）的实时状态。
     */
    public List<CostBudgetStatus> list() {
        final LocalDateTime now = LocalDateTime.now(clock);
        return budgetRepository.findAllByOrderByIdAsc().stream()
                .map(budget -> calculate(budget, now))
                .toList();
    }

    /**
     * 单个预算的实时状态；不存在抛 NOT_FOUND。
     */
    public CostBudgetStatus get(final Long id) {
        final CostBudgetEntity budget = budgetRepository.findById(id)
                .orElseThrow(() -> CostBudgetException.notFound(id));
        return calculate(budget, LocalDateTime.now(clock));
    }

    /**
     * 按给定时刻计算某预算的窗口与实时状态（供巡检复用同一口径）。
     */
    public CostBudgetStatus calculate(final CostBudgetEntity budget, final LocalDateTime now) {
        final CostBudgetScopeType scopeType = CostBudgetScopeType.valueOf(budget.getScopeType());
        final CostBudgetPeriod period = CostBudgetPeriod.valueOf(budget.getPeriod());
        final CostBudgetWindow window = CostBudgetWindow.of(period, now);
        final BigDecimal spent;
        if (scopeType == CostBudgetScopeType.GLOBAL) {
            spent = tokenUsageRepository.sumCostByCurrencyAndTimeRange(
                    budget.getCurrency(), window.start(), window.end());
        } else {
            spent = tokenUsageRepository.sumCostByApiKeyIdAndCurrencyAndTimeRange(
                    budget.getScopeId(), budget.getCurrency(), window.start(), window.end());
        }
        final BigDecimal spentAmount = CostBudgetCalculator.spentOrZero(spent);
        final BigDecimal limitAmount = budget.getLimitAmount();
        return new CostBudgetStatus(
                budget.getId(),
                scopeType,
                budget.getScopeId(),
                period,
                budget.getCurrency(),
                limitAmount,
                spentAmount,
                CostBudgetCalculator.remaining(spentAmount, limitAmount),
                CostBudgetCalculator.utilizationRatio(spentAmount, limitAmount),
                CostBudgetCalculator.level(spentAmount, limitAmount),
                budget.isEnabled(),
                window.start(),
                window.end(),
                now);
    }
}
