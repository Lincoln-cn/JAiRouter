package org.unreal.modelrouter.monitor.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.dto.TokenUsageStatisticsDTO;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 成本统计的聚合出口。
 *
 * <p>守两件事：① 按币种分别汇总，不把不同币种的金额加成一个数；② 没有任何算得出成本的
 * 用量时返回空列表 —— 空不等于「成本为 0」，避免前端把「没配价」显示成「免费」。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("按币种的成本统计")
class TokenUsageCostStatisticsTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 1, 0, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 12, 0, 0);

    @Mock
    private TokenUsageRepository tokenUsageRepository;

    @InjectMocks
    private TokenUsageService tokenUsageService;

    @Test
    @DisplayName("按币种分别汇总，不给跨币种的单一总额")
    void costsAreGroupedByCurrency() {
        stubEmptyBase();
        when(tokenUsageRepository.sumCostByCurrencyByTimeRange(any(), any())).thenReturn(List.of(
                new Object[]{"CNY", new BigDecimal("12.5")},
                new Object[]{"USD", new BigDecimal("3.75")}));

        final TokenUsageStatisticsDTO stats = tokenUsageService.getTokenUsageStatistics(START, END);

        final List<TokenUsageStatisticsDTO.CostByCurrencyStats> costs = stats.getByCostCurrency();
        assertEquals(2, costs.size(), "两个币种必须给出两行，实际 " + costs.size());
        assertEquals("CNY", costs.get(0).getCurrency());
        assertEquals(0, new BigDecimal("12.5").compareTo(costs.get(0).getTotalCost()));
        assertEquals("USD", costs.get(1).getCurrency());
        assertEquals(0, new BigDecimal("3.75").compareTo(costs.get(1).getTotalCost()));
    }

    @Test
    @DisplayName("没有算得出成本的用量时是空列表，不是 0")
    void emptyCostsWhenNothingPriced() {
        stubEmptyBase();
        when(tokenUsageRepository.sumCostByCurrencyByTimeRange(any(), any())).thenReturn(List.of());

        final TokenUsageStatisticsDTO stats = tokenUsageService.getTokenUsageStatistics(START, END);

        assertTrue(stats.getByCostCurrency().isEmpty(), "没有任何可算成本的用量时必须为空列表");
    }

    /**
     * 其余分组统计都给空结果：本类只关心成本这一支，其余分支保持「有返回但不是 null」。
     */
    private void stubEmptyBase() {
        when(tokenUsageRepository.countByTimeRange(any(), any())).thenReturn(10L);
        when(tokenUsageRepository.countTotalTokensByTimeRange(any(), any())).thenReturn(900L);
        when(tokenUsageRepository.countSuccessByTimeRange(any(), any())).thenReturn(9L);
        when(tokenUsageRepository.countFailedByTimeRange(any(), any())).thenReturn(1L);
        when(tokenUsageRepository.avgResponseTimeByTimeRange(any(), any())).thenReturn(120.0);
        when(tokenUsageRepository.countTokensByServiceType(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByModel(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByProvider(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByDay(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByWeek(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByMonth(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByHour(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByApiKey(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.countTokensByUser(any(), any())).thenReturn(List.of());
    }
}
