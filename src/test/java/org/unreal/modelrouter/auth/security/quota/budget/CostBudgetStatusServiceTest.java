package org.unreal.modelrouter.auth.security.quota.budget;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("B2 预算实时状态：GLOBAL 含无 Key 行、API_KEY 按 Key 过滤、停用预算仍可查询（#2057）")
class CostBudgetStatusServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 12, 30);
    private static final LocalDateTime DAY_START = LocalDateTime.of(2026, 12, 25, 0, 0);
    private static final LocalDateTime DAY_END = LocalDateTime.of(2026, 12, 26, 0, 0);

    @Mock
    private CostBudgetRepository budgetRepository;

    @Mock
    private TokenUsageRepository tokenUsageRepository;

    private CostBudgetStatusService service;

    @BeforeEach
    void setUp() {
        final Clock fixedClock = Clock.fixed(NOW.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());
        service = new CostBudgetStatusService(budgetRepository, tokenUsageRepository, fixedClock);
    }

    @Test
    @DisplayName("GLOBAL 每日：用币种+窗口聚合（自然包含所有 Key 与无 apiKeyId 行），80% 为 WARNING")
    void globalDailyStatus() {
        final CostBudgetEntity budget = budget(1L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(1L)).thenReturn(Optional.of(budget));
        when(tokenUsageRepository.sumCostByCurrencyAndTimeRange("USD", DAY_START, DAY_END))
                .thenReturn(new BigDecimal("80.00000000"));

        final CostBudgetStatus status = service.get(1L);

        assertEquals(1L, status.budgetId());
        assertEquals(CostBudgetScopeType.GLOBAL, status.scopeType());
        assertEquals("*", status.scopeId());
        assertEquals(CostBudgetPeriod.DAILY, status.period());
        assertEquals("USD", status.currency());
        assertEquals(0, new BigDecimal("100").compareTo(status.limitAmount()));
        assertEquals(0, new BigDecimal("80").compareTo(status.spentAmount()));
        assertEquals(0, new BigDecimal("20").compareTo(status.remainingAmount()));
        assertEquals(0, new BigDecimal("0.800000").compareTo(status.utilizationRatio()));
        assertEquals(CostBudgetLevel.WARNING, status.level());
        assertTrue(status.enabled());
        assertEquals(DAY_START, status.windowStart());
        assertEquals(DAY_END, status.windowEnd());
        assertEquals(NOW, status.evaluatedAt());
        verify(tokenUsageRepository, never()).sumCostByApiKeyIdAndCurrencyAndTimeRange(anyString(), anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("API_KEY 每月：按 Key+币种+自然月聚合，超支 remaining 为 0")
    void apiKeyMonthlyStatus() {
        final CostBudgetEntity budget = budget(2L, "API_KEY", "kid-1", "MONTHLY", "CNY", "50", true);
        when(budgetRepository.findById(2L)).thenReturn(Optional.of(budget));
        final LocalDateTime monthStart = LocalDateTime.of(2026, 12, 1, 0, 0);
        final LocalDateTime monthEnd = LocalDateTime.of(2027, 1, 1, 0, 0);
        when(tokenUsageRepository.sumCostByApiKeyIdAndCurrencyAndTimeRange("kid-1", "CNY", monthStart, monthEnd))
                .thenReturn(new BigDecimal("120.00"));

        final CostBudgetStatus status = service.get(2L);

        assertEquals(CostBudgetLevel.EXCEEDED, status.level());
        assertEquals(0, new BigDecimal("120").compareTo(status.spentAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(status.remainingAmount()));
        assertEquals(0, new BigDecimal("2.400000").compareTo(status.utilizationRatio()));
        assertEquals(monthStart, status.windowStart());
        assertEquals(monthEnd, status.windowEnd());
    }

    @Test
    @DisplayName("窗口内没有已定价用量（SUM 返回 null）→ spent 为 0、OK、ratio 0.000000")
    void nullSpentBecomesZero() {
        final CostBudgetEntity budget = budget(3L, "GLOBAL", "*", "DAILY", "EUR", "10", true);
        when(budgetRepository.findById(3L)).thenReturn(Optional.of(budget));
        when(tokenUsageRepository.sumCostByCurrencyAndTimeRange("EUR", DAY_START, DAY_END)).thenReturn(null);

        final CostBudgetStatus status = service.get(3L);

        assertEquals(0, BigDecimal.ZERO.compareTo(status.spentAmount()));
        assertEquals(0, new BigDecimal("10").compareTo(status.remainingAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(status.utilizationRatio()));
        assertEquals(CostBudgetLevel.OK, status.level());
    }

    @Test
    @DisplayName("状态列表包含停用预算：enabled=false 仍计算并返回 spent/level")
    void listIncludesDisabledBudgets() {
        final CostBudgetEntity enabled = budget(1L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        final CostBudgetEntity disabled = budget(2L, "GLOBAL", "*", "DAILY", "CNY", "100", false);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(enabled, disabled));
        when(tokenUsageRepository.sumCostByCurrencyAndTimeRange("USD", DAY_START, DAY_END)).thenReturn(new BigDecimal("5"));
        when(tokenUsageRepository.sumCostByCurrencyAndTimeRange("CNY", DAY_START, DAY_END)).thenReturn(new BigDecimal("100"));

        final List<CostBudgetStatus> statuses = service.list();

        assertEquals(2, statuses.size());
        assertTrue(statuses.get(0).enabled());
        assertFalse(statuses.get(1).enabled());
        assertEquals(CostBudgetLevel.OK, statuses.get(0).level());
        assertEquals(CostBudgetLevel.EXCEEDED, statuses.get(1).level());
    }

    @Test
    @DisplayName("查不存在的预算 → NOT_FOUND")
    void unknownBudgetNotFound() {
        when(budgetRepository.findById(99L)).thenReturn(Optional.empty());

        final CostBudgetException ex = assertThrows(CostBudgetException.class, () -> service.get(99L));
        assertEquals(CostBudgetException.Kind.NOT_FOUND, ex.getKind());
    }

    private static CostBudgetEntity budget(final Long id, final String scopeType, final String scopeId,
                                           final String period, final String currency,
                                           final String limit, final boolean enabled) {
        return CostBudgetEntity.builder()
                .id(id)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .period(period)
                .currency(currency)
                .limitAmount(new BigDecimal(limit))
                .enabled(enabled)
                .build();
    }
}
