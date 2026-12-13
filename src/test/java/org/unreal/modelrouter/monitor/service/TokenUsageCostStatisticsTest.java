package org.unreal.modelrouter.monitor.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.monitor.dto.TokenUsageStatisticsDTO;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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

    @Test
    @DisplayName("受限数据范围同样按币种汇总成本，且只算本人的行")
    void restrictedScopeAlsoAggregatesCost() {
        // #1811 之后过滤下推到 SQL：返回的已是「本人」的行
        when(tokenUsageRepository.findByTimeRangeAndScope(any(), any(), any(), any(), any())).thenReturn(List.of(
                row("alice", "key-a", "CNY", new BigDecimal("12.5")),
                row("alice", "key-a", "CNY", new BigDecimal("7.5")),
                row("alice", "key-a", null, null)));

        final TokenUsageStatisticsDTO stats = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        final List<TokenUsageStatisticsDTO.CostByCurrencyStats> costs = stats.getByCostCurrency();
        assertEquals(1, costs.size(), "只应出现本人那一行的币种，实际 " + costs.size());
        assertEquals("CNY", costs.get(0).getCurrency());
        assertEquals(0, new BigDecimal("20.0").compareTo(costs.get(0).getTotalCost()));
    }

    private static TokenUsageEntity row(final String userId, final String apiKeyId,
                                        final String currency, final BigDecimal cost) {
        return TokenUsageEntity.builder()
                .userId(userId)
                .apiKeyId(apiKeyId)
                .costAmount(cost)
                .costCurrency(currency)
                .isSuccess(true)
                .totalTokens(10L)
                .build();
    }

    @Test
    @DisplayName("issue #1817：受限视图的周/月键补零后按时间顺序排列，NULL 行不形成桶")
    void restrictedPeriodKeysSortChronologically() {
        // #1828 之后受限视图走 readScopedRows → findByTimeRangeAndScope，不再调用 findByTimeRange
        when(tokenUsageRepository.findByTimeRangeAndScope(eq(START), eq(END), eq("alice"),
                eq(Set.of("key-a")), any(Pageable.class))).thenReturn(List.of(
                periodRow(2025, 52, 10),
                periodRow(2025, 52, 11),
                periodRow(2025, 52, 12),
                periodRow(2026, 1, 1),
                periodRow(2026, 9, 2),
                periodRow(2026, 10, 3),
                periodRow(2026, 11, 12),
                TokenUsageEntity.builder()
                        .userId("alice").apiKeyId("key-a").isSuccess(true).totalTokens(1L)
                        .build()));

        final TokenUsageStatisticsDTO stats = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertEquals(List.of("2025-W52", "2026-W01", "2026-W09", "2026-W10", "2026-W11"),
                stats.getByWeek().stream().map(TokenUsageStatisticsDTO.WeeklyStats::getWeekLabel).toList(),
                "周键必须补零再排序；未补零时 \"2026-9\" 会排在 \"2026-10\" 之后");
        assertEquals(List.of("2025-10", "2025-11", "2025-12", "2026-01", "2026-02", "2026-03", "2026-12"),
                stats.getByMonth().stream().map(TokenUsageStatisticsDTO.MonthlyStats::getMonthLabel).toList(),
                "月键必须补零再排序；未补零时 \"2026-9\" 会排在 \"2026-10\" 之后");
        assertEquals(5, stats.getByWeek().size(), "year/week 为 NULL 的历史行不应形成 \"null-null\" 桶");
        assertEquals(7, stats.getByMonth().size(), "year/month 为 NULL 的历史行不应形成 \"null-null\" 桶");
    }

    private static TokenUsageEntity periodRow(final int year, final int week, final int month) {
        return TokenUsageEntity.builder()
                .userId("alice")
                .apiKeyId("key-a")
                .isSuccess(true)
                .totalTokens(10L)
                .year(year)
                .weekOfYear(week)
                .month(month)
                .build();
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
