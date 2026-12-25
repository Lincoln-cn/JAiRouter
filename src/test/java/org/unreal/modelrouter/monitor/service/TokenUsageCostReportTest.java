package org.unreal.modelrouter.monitor.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.monitor.dto.CostReportDTO;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v3.11 B3（#2058）：成本报表聚合。
 *
 * <p>口径固定为：按币种分组、不跨币种合计；已定价行同时给出金额、记录条数与 token，
 * 未定价行单独计数；全局走 SQL 聚合，受限视图只聚合本人那一批受限页行。</p>
 */
@ExtendWith(MockitoExtension.class)
class TokenUsageCostReportTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 25, 0, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 26, 0, 0);

    @Mock
    private TokenUsageRepository tokenUsageRepository;

    @InjectMocks
    private TokenUsageService tokenUsageService;

    private List<TokenUsageEntity> allRows;

    @BeforeEach
    void setUp() {
        allRows = List.of(
                row("alice", "key-a", 100L, "1.50000000", "USD"),
                row("alice", null, 50L, "2.00000000", "CNY"),
                row(null, "key-a", 30L, null, null),
                row("bob", "key-b", 900L, "9.00000000", "USD"),
                row("carol", "key-c", 700L, "7.00000000", "EUR"));
        lenient().when(tokenUsageRepository.findByTimeRangeAndScope(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> scopedSlice(invocation.getArgument(2), invocation.getArgument(3),
                        invocation.getArgument(4)));
        lenient().when(tokenUsageRepository.findByTimeRangeAndUserId(any(), any(), any(), any()))
                .thenAnswer(invocation -> scopedSlice(invocation.getArgument(2), List.of(),
                        invocation.getArgument(3)));
        lenient().when(tokenUsageRepository.findByTimeRangeAndApiKeyIds(any(), any(), any(), any()))
                .thenAnswer(invocation -> scopedSlice(null, invocation.getArgument(2),
                        invocation.getArgument(3)));
    }

    @Test
    @DisplayName("全局报表：按币种升序返回金额/条数/token，并单独给出未定价汇总")
    void globalReportGroupsByCurrencyAndReportsUnpriced() {
        when(tokenUsageRepository.costReportByTimeRange(START, END)).thenReturn(List.of(
                new Object[]{"CNY", new BigDecimal("20.00000000"), 1L, 200L},
                new Object[]{"JPY", BigDecimal.ZERO, 1L, 10L},
                new Object[]{"USD", new BigDecimal("25.75000000"), 4L, 250L}));
        when(tokenUsageRepository.unpricedUsageByTimeRange(START, END))
                .thenReturn(List.<Object[]>of(new Object[]{3L, 41L}));

        CostReportDTO report = tokenUsageService.getCostReport(START, END);

        assertNotNull(report);
        assertEquals(START, report.getStartTime());
        assertEquals(END, report.getEndTime());
        assertFalse(report.getTruncated());
        assertEquals(3, report.getByCurrency().size());

        CostReportDTO.CurrencyCost cny = report.getByCurrency().get(0);
        assertEquals("CNY", cny.getCurrency());
        assertEquals(new BigDecimal("20.00000000"), cny.getTotalCost());
        assertEquals(1L, cny.getRequestCount());
        assertEquals(200L, cny.getTotalTokens());

        CostReportDTO.CurrencyCost jpy = report.getByCurrency().get(1);
        assertEquals("JPY", jpy.getCurrency());
        assertEquals(0, jpy.getTotalCost().compareTo(BigDecimal.ZERO), "真的免费是 0，不是缺数据");
        assertEquals(10L, jpy.getTotalTokens());

        CostReportDTO.CurrencyCost usd = report.getByCurrency().get(2);
        assertEquals("USD", usd.getCurrency());
        assertEquals(new BigDecimal("25.75000000"), usd.getTotalCost());
        assertEquals(4L, usd.getRequestCount());
        assertEquals(250L, usd.getTotalTokens());

        assertEquals(3L, report.getUnpricedRequestCount());
        assertEquals(41L, report.getUnpricedTotalTokens());
    }

    @Test
    @DisplayName("全局报表：没有可定价用量时 byCurrency 为空列表而不是 null，未定价为 0")
    void globalReportHandlesEmptyResult() {
        when(tokenUsageRepository.costReportByTimeRange(START, END)).thenReturn(List.of());
        when(tokenUsageRepository.unpricedUsageByTimeRange(START, END))
                .thenReturn(List.<Object[]>of(new Object[]{0L, 0L}));

        CostReportDTO report = tokenUsageService.getCostReport(START, END);

        assertNotNull(report.getByCurrency());
        assertTrue(report.getByCurrency().isEmpty());
        assertEquals(0L, report.getUnpricedRequestCount());
        assertEquals(0L, report.getUnpricedTotalTokens());
        assertFalse(report.getTruncated());
    }

    @Test
    @DisplayName("全局报表：仓库返回 null 时也不抛异常，按空结果处理")
    void globalReportToleratesNullFromRepository() {
        when(tokenUsageRepository.costReportByTimeRange(START, END)).thenReturn(null);
        when(tokenUsageRepository.unpricedUsageByTimeRange(START, END)).thenReturn(null);

        CostReportDTO report = tokenUsageService.getCostReport(START, END);

        assertTrue(report.getByCurrency().isEmpty());
        assertEquals(0L, report.getUnpricedRequestCount());
        assertEquals(0L, report.getUnpricedTotalTokens());
    }

    @Test
    @DisplayName("缺省窗口：与现有统计一致取最近 7 天")
    void defaultWindowIsLastSevenDays() {
        when(tokenUsageRepository.costReportByTimeRange(any(), any())).thenReturn(List.of());
        when(tokenUsageRepository.unpricedUsageByTimeRange(any(), any())).thenReturn(List.of());
        LocalDateTime before = LocalDateTime.now();

        CostReportDTO report = tokenUsageService.getCostReport(null, null);

        ArgumentCaptor<LocalDateTime> startCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> endCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(tokenUsageRepository).costReportByTimeRange(startCaptor.capture(), endCaptor.capture());
        LocalDateTime usedStart = startCaptor.getValue();
        LocalDateTime usedEnd = endCaptor.getValue();
        assertNotNull(report.getStartTime());
        assertEquals(usedStart, report.getStartTime());
        assertEquals(usedEnd, report.getEndTime());
        assertTrue(!usedEnd.isBefore(before) && !usedEnd.isAfter(LocalDateTime.now().plusSeconds(1)));
        Duration span = Duration.between(usedStart, usedEnd);
        assertTrue(span.compareTo(Duration.ofDays(7)) >= 0
                && span.compareTo(Duration.ofDays(7).plusSeconds(2)) <= 0, "窗口应约等于 7 天");
    }

    @Test
    @DisplayName("null 或不受限 scope 走全局 SQL 聚合")
    void unrestrictedScopeDelegatesToGlobal() {
        when(tokenUsageRepository.costReportByTimeRange(START, END)).thenReturn(List.of());
        when(tokenUsageRepository.unpricedUsageByTimeRange(START, END)).thenReturn(List.of());

        tokenUsageService.getCostReport(START, END, null);
        tokenUsageService.getCostReport(START, END, DataScope.unrestricted());

        verify(tokenUsageRepository, org.mockito.Mockito.times(2)).costReportByTimeRange(START, END);
        verify(tokenUsageRepository, never()).findByTimeRangeAndScope(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("受限报表：只聚合本人/本人密钥那批受限行，并走受限分页查询")
    void restrictedReportAggregatesOnlyScopedRows() {
        CostReportDTO report = tokenUsageService.getCostReport(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertEquals(2, report.getByCurrency().size());
        CostReportDTO.CurrencyCost cny = report.getByCurrency().get(0);
        assertEquals("CNY", cny.getCurrency(), "币种按字典序升序");
        assertEquals(0, cny.getTotalCost().compareTo(new BigDecimal("2.00")));
        assertEquals(1L, cny.getRequestCount());
        assertEquals(50L, cny.getTotalTokens());

        CostReportDTO.CurrencyCost usd = report.getByCurrency().get(1);
        assertEquals("USD", usd.getCurrency());
        assertEquals(0, usd.getTotalCost().compareTo(new BigDecimal("1.50")));
        assertEquals(1L, usd.getRequestCount());
        assertEquals(100L, usd.getTotalTokens());

        assertEquals(1L, report.getUnpricedRequestCount());
        assertEquals(30L, report.getUnpricedTotalTokens());
        assertFalse(report.getTruncated());

        verify(tokenUsageRepository, never()).costReportByTimeRange(any(), any());
        verify(tokenUsageRepository, never()).unpricedUsageByTimeRange(any(), any());
        verify(tokenUsageRepository, never()).findByTimeRange(any(), any());
    }

    @Test
    @DisplayName("受限报表：金额或币种任一缺失都计入未定价，不混入币种桶、不静默消失")
    void restrictedReportTreatsMissingAmountOrCurrencyAsUnpriced() {
        List<TokenUsageEntity> rows = List.of(
                row("alice", "key-a", 100L, "1.50", "USD"),
                row("alice", "key-a", 40L, null, "USD"),
                row("alice", "key-a", 25L, "4.00", null),
                row("alice", "key-a", 10L, null, null));
        // 已有分页桩：用 doReturn 覆盖，避免 re-stub 时触发旧 answer（matcher 参数为 null）
        org.mockito.Mockito.doReturn(rows).when(tokenUsageRepository)
                .findByTimeRangeAndScope(any(), any(), any(), any(), any());

        CostReportDTO report = tokenUsageService.getCostReport(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertEquals(1, report.getByCurrency().size());
        CostReportDTO.CurrencyCost usd = report.getByCurrency().get(0);
        assertEquals("USD", usd.getCurrency());
        assertEquals(0, usd.getTotalCost().compareTo(new BigDecimal("1.50")));
        assertEquals(1L, usd.getRequestCount());
        assertEquals(100L, usd.getTotalTokens());
        assertEquals(3L, report.getUnpricedRequestCount());
        assertEquals(75L, report.getUnpricedTotalTokens());
        assertFalse(report.getTruncated());
    }

    @Test
    @DisplayName("受限报表：还有第 maxRows+1 条本人行时 truncated=true，只聚合最近的前 maxRows 行")
    void restrictedReportFlagsTruncationWhenMoreOwnRowsExist() {
        ReflectionTestUtils.setField(tokenUsageService, "scopedPageSize", 10);
        ReflectionTestUtils.setField(tokenUsageService, "maxScopedRows", 2);

        CostReportDTO report = tokenUsageService.getCostReport(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertTrue(report.getTruncated());
        assertEquals(2, report.getByCurrency().size(), "前两条是 alice 的 USD 与 CNY 行");
        assertEquals(0, report.getByCurrency().get(1).getTotalCost().compareTo(new BigDecimal("1.50")));
        assertEquals(0L, report.getUnpricedRequestCount(), "被截断的第三条（未定价）不在聚合里");
        assertEquals(0L, report.getUnpricedTotalTokens());
    }

    @Test
    @DisplayName("受限报表：恰好命中上限但已没有更多本人行时 truncated=false")
    void restrictedReportNotTruncatedWhenExactlyAtLimit() {
        ReflectionTestUtils.setField(tokenUsageService, "scopedPageSize", 10);
        ReflectionTestUtils.setField(tokenUsageService, "maxScopedRows", 3);

        CostReportDTO report = tokenUsageService.getCostReport(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertFalse(report.getTruncated(), "只取到 3 条且探页为空，不是截断");
        assertEquals(2, report.getByCurrency().size());
        assertEquals(1L, report.getUnpricedRequestCount());
        assertEquals(30L, report.getUnpricedTotalTokens());
    }

    @Test
    @DisplayName("受限报表：未到上限时不额外探页，只读一页")
    void restrictedReportDoesNotProbeWhenBelowLimit() {
        CostReportDTO report = tokenUsageService.getCostReport(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertFalse(report.getTruncated());
        verify(tokenUsageRepository, org.mockito.Mockito.times(1))
                .findByTimeRangeAndScope(any(), any(), any(), any(), any());
        verify(tokenUsageRepository, never()).findByTimeRange(any(), any());
    }

    @Test
    @DisplayName("受限报表：只持本人读（无密钥并集）时按 userId 查询")
    void restrictedReportWithoutApiKeysQueriesByUserId() {
        CostReportDTO report = tokenUsageService.getCostReport(START, END, DataScope.of("alice"));

        assertEquals(2, report.getByCurrency().size(), "alice 自己的两行（不含 key-a 的第三行）");
        assertEquals(0L, report.getUnpricedRequestCount());
        verify(tokenUsageRepository).findByTimeRangeAndUserId(any(), any(), any(), any());
        verify(tokenUsageRepository, never()).findByTimeRangeAndScope(any(), any(), any(), any(), any());
    }

    /**
     * 模拟数据库：按 scope 并集过滤后，再按 pageable 切片。
     */
    private List<TokenUsageEntity> scopedSlice(final String userId, final Collection<String> apiKeyIds,
                                               final Pageable pageable) {
        final List<TokenUsageEntity> matched = allRows.stream()
                .filter(row -> (userId != null && userId.equals(row.getUserId()))
                        || (row.getApiKeyId() != null && apiKeyIds.contains(row.getApiKeyId())))
                .toList();
        final int from = (int) pageable.getOffset();
        if (from >= matched.size()) {
            return List.of();
        }
        return matched.subList(from, Math.min(matched.size(), from + pageable.getPageSize()));
    }

    private static TokenUsageEntity row(final String userId, final String apiKeyId,
                                        final Long tokens, final String costAmount, final String currency) {
        return TokenUsageEntity.builder()
                .userId(userId)
                .apiKeyId(apiKeyId)
                .modelName("gpt-4o")
                .serviceType("chat")
                .provider("openai")
                .totalTokens(tokens)
                .promptTokens(tokens / 2)
                .completionTokens(tokens / 2)
                .isSuccess(true)
                .occurredAt(START.plusHours(1))
                .costAmount(costAmount == null ? null : new BigDecimal(costAmount))
                .costCurrency(currency)
                .build();
    }
}
