package org.unreal.modelrouter.persistence.jpa.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 成本预算 / 成本报表的聚合查询（v3.11 B1）。
 *
 * <p>数据是手工构造的边界样本：恰在窗口起点 / 终点的行、窗口外的行、无 API Key 的行、
 * 多币种、零成本、以及三种「算不出成本」形态（金额空 / 币种空 / 两者都空）。
 * 锁定口径：预算 SUM 聚合是 {@code [start, end)}（窗口不重叠）；成本报表聚合
 * （costReportByTimeRange / unpricedUsageByTimeRange）与既有 /statistics 一致使用
 * {@code BETWEEN} 两端闭，保证同一时间窗下报表与统计卡的币种金额能直接对账。
 * 金额按币种分桶不相加；零计入、空不计入；未定价行不消失而是单独可数。</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@DisplayName("成本预算与成本报表聚合（预算半开 / 报表两端闭 / 分币种 / 未定价）")
class TokenUsageRepositoryCostBudgetTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 25, 0, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 26, 0, 0);

    @Autowired
    private TokenUsageRepository repository;

    private static TokenUsageEntity row(final LocalDateTime occurredAt, final String apiKeyId,
                                        final String currency, final String amount, final long tokens) {
        return TokenUsageEntity.builder()
                .serviceType("chat")
                .modelName("gpt-4o")
                .totalTokens(tokens)
                .promptTokens(tokens)
                .completionTokens(0L)
                .apiKeyId(apiKeyId)
                .costCurrency(currency)
                .costAmount(amount == null ? null : new BigDecimal(amount))
                .isSuccess(true)
                .occurredAt(occurredAt)
                .build();
    }

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        repository.saveAll(List.of(
                row(START, "key-a", "USD", "10.00000000", 100),                           // 恰在起点：计入
                row(LocalDateTime.of(2026, 12, 25, 10, 0), "key-a", "USD", "5.50000000", 50),
                row(LocalDateTime.of(2026, 12, 25, 12, 0), "key-b", "USD", "7.25000000", 70),
                row(LocalDateTime.of(2026, 12, 25, 13, 0), null, "USD", "3.00000000", 30), // 无 apiKey：只进 GLOBAL
                row(LocalDateTime.of(2026, 12, 25, 14, 0), "key-a", "CNY", "20.00000000", 200),
                row(LocalDateTime.of(2026, 12, 25, 15, 0), "key-a", "JPY", "0", 10),       // 零成本：计入 JPY 桶
                row(LocalDateTime.of(2026, 12, 25, 16, 0), "key-a", null, null, 11),       // 两者都空：未定价
                row(LocalDateTime.of(2026, 12, 25, 17, 0), "key-b", "USD", null, 13),      // 只有币种：未定价
                row(LocalDateTime.of(2026, 12, 25, 18, 0), "key-b", null, "4.00000000", 17), // 只有金额：未定价
                row(END, "key-a", "USD", "999.00000000", 1),                               // 恰在终点：预算排除、报表计入
                row(START.minusNanos(1_000), "key-a", "USD", "500.00000000", 1)));         // 起点前：排除
    }

    private static void assertAmount(final String expected, final Object actual) {
        assertNotNull(actual, "金额聚合不应为 null");
        assertEquals(0, new BigDecimal(expected).compareTo((BigDecimal) actual),
                "期望 " + expected + "，实际 " + actual);
    }

    @Test
    @DisplayName("GLOBAL 按币种：计入无 apiKey 的行，排除窗口外与其它币种")
    void globalScopeSumsByCurrencyWithHalfOpenWindow() {
        assertAmount("25.75000000", repository.sumCostByCurrencyAndTimeRange("USD", START, END));
        assertAmount("20.00000000", repository.sumCostByCurrencyAndTimeRange("CNY", START, END));
        assertAmount("0", repository.sumCostByCurrencyAndTimeRange("JPY", START, END));
        assertAmount("0", repository.sumCostByCurrencyAndTimeRange("EUR", START, END));
    }

    @Test
    @DisplayName("API_KEY 按币种：只计该 Key 的行，不混入无 apiKey 或其它 Key 的成本")
    void apiKeyScopeSumsByCurrency() {
        assertAmount("15.50000000",
                repository.sumCostByApiKeyIdAndCurrencyAndTimeRange("key-a", "USD", START, END));
        assertAmount("7.25000000",
                repository.sumCostByApiKeyIdAndCurrencyAndTimeRange("key-b", "USD", START, END));
        assertAmount("20.00000000",
                repository.sumCostByApiKeyIdAndCurrencyAndTimeRange("key-a", "CNY", START, END));
        assertAmount("0",
                repository.sumCostByApiKeyIdAndCurrencyAndTimeRange("key-a", "JPY", START, END));
        assertAmount("0",
                repository.sumCostByApiKeyIdAndCurrencyAndTimeRange("key-b", "CNY", START, END));
        assertAmount("0",
                repository.sumCostByApiKeyIdAndCurrencyAndTimeRange("key-missing", "USD", START, END));
    }

    @Test
    @DisplayName("空窗口：COALESCE 让 GLOBAL/API_KEY 聚合都得 0 而非 null")
    void emptyWindowReturnsZeroNotNull() {
        final LocalDateTime futureStart = LocalDateTime.of(2030, 1, 1, 0, 0);
        final LocalDateTime futureEnd = LocalDateTime.of(2030, 1, 2, 0, 0);

        final BigDecimal global = repository.sumCostByCurrencyAndTimeRange("USD", futureStart, futureEnd);
        final BigDecimal apiKey = repository.sumCostByApiKeyIdAndCurrencyAndTimeRange(
                "key-a", "USD", futureStart, futureEnd);

        assertNotNull(global);
        assertNotNull(apiKey);
        assertEquals(0, BigDecimal.ZERO.compareTo(global));
        assertEquals(0, BigDecimal.ZERO.compareTo(apiKey));
    }

    @Test
    @DisplayName("成本报表按币种升序：每桶带成本总额/请求数/token 数；零成本币种仍出现")
    void costReportGroupsByCurrencyIncludingZeroCostBucket() {
        final List<Object[]> rows = repository.costReportByTimeRange(START, END);

        assertEquals(3, rows.size(), "CNY / JPY / USD 三个已定价币种桶");
        assertEquals(List.of("CNY", "JPY", "USD"), rows.stream().map(r -> (String) r[0]).toList());

        final Map<String, Object[]> byCurrency = new LinkedHashMap<>();
        for (Object[] row : rows) {
            byCurrency.put((String) row[0], row);
        }

        assertCurrencyRow(byCurrency.get("CNY"), "20.00000000", 1L, 200L);
        assertCurrencyRow(byCurrency.get("JPY"), "0", 1L, 10L);
        assertCurrencyRow(byCurrency.get("USD"), "1024.75000000", 5L, 251L);
    }

    private static void assertCurrencyRow(final Object[] row, final String amount, final long count,
                                          final long tokens) {
        assertNotNull(row);
        assertAmount(amount, row[1]);
        assertEquals(count, ((Number) row[2]).longValue(), "请求行数");
        assertEquals(tokens, ((Number) row[3]).longValue(), "token 合计");
    }

    @Test
    @DisplayName("未定价用量：金额空或币种空都计为一笔未定价，token 合计可见")
    void unpricedUsageCoversBothMissingShapes() {
        final List<Object[]> rows = repository.unpricedUsageByTimeRange(START, END);

        assertEquals(1, rows.size(), "聚合查询返回单行汇总");
        final Object[] row = rows.get(0);
        assertEquals(3L, ((Number) row[0]).longValue(), "3 行未定价（金额空 / 币种空 / 两者都空）");
        assertEquals(41L, ((Number) row[1]).longValue(), "11 + 13 + 17");
    }

    @Test
    @DisplayName("与既有 sumCostByCurrencyByTimeRange 对账：同一 [start, end] 窗口（两端闭）逐币种金额相等")
    void reportReconcilesWithLegacySumOnSameWindow() {
        final Map<String, BigDecimal> legacy = new LinkedHashMap<>();
        for (Object[] row : repository.sumCostByCurrencyByTimeRange(START, END)) {
            legacy.put((String) row[0], (BigDecimal) row[1]);
        }
        final Map<String, BigDecimal> report = new LinkedHashMap<>();
        for (Object[] row : repository.costReportByTimeRange(START, END)) {
            report.put((String) row[0], (BigDecimal) row[1]);
        }

        assertEquals(legacy.keySet(), report.keySet(), "同一批币种桶");
        for (String currency : legacy.keySet()) {
            assertEquals(0, legacy.get(currency).compareTo(report.get(currency)),
                    currency + " 的既有聚合与新报表明细应一致");
        }
        assertTrue(legacy.containsKey("USD"));
        assertEquals(0, new BigDecimal("1024.75").compareTo(legacy.get("USD")),
                "终点 26 日 00:00 的 999 USD 行与既有统计一样计入（含边界）");
    }
}
