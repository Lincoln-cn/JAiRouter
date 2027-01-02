package org.unreal.modelrouter.monitor.businessmetrics;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.service.TokenUsageRetentionProperties;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 业务指标统一查询服务测试（v3.13 B1，issue #2159）。
 *
 * <p>用真实 H2 库 + Flyway 跑 SQL 聚合：验证指标口径、时间分桶与空桶、时区参数、
 * 保留期裁剪、作用域过滤、breakdown 排序分页与各类参数校验。</p>
 */
class BusinessMetricsQueryServiceTest {

    private static final String H2_URL =
            "jdbc:h2:mem:business_metrics_query;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE";
    private static final String H2_USER = "sa";
    private static final String H2_PASS = "";
    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private static JdbcTemplate jdbc;
    private static BusinessMetricsProperties properties;
    private static BusinessMetricsQueryService service;
    private static CallHistoryProperties callHistoryProperties;
    private static TokenUsageRetentionProperties tokenUsageRetentionProperties;

    /** 所有测试数据相对这个"三天前的零点"构造，保证不落入保留期之外、也不在未来。 */
    private LocalDateTime base;
    private long seq;

    @BeforeAll
    static void initDatabase() {
        Flyway.configure()
                .dataSource(H2_URL, H2_USER, H2_PASS)
                .locations("classpath:db/migration/h2")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(H2_URL, H2_USER, H2_PASS));
        properties = new BusinessMetricsProperties();
        callHistoryProperties = new CallHistoryProperties();
        tokenUsageRetentionProperties = new TokenUsageRetentionProperties();
        service = new BusinessMetricsQueryService(jdbc, properties,
                callHistoryProperties, tokenUsageRetentionProperties);
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM api_call_history");
        jdbc.update("DELETE FROM token_usage");
        properties.setEnabled(true);
        properties.setQueryTimeoutMs(10000);
        properties.setMaxRangeDays(90);
        properties.setMaxMetrics(11);
        callHistoryProperties.setRetentionDays(30);
        tokenUsageRetentionProperties.setRetentionDays(90);
        seq = 0;
        base = LocalDateTime.now().truncatedTo(ChronoUnit.DAYS).minusDays(3);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void insertCall(final LocalDateTime createdAt, final String serviceType, final String model,
                            final boolean success, final Long latencyMs,
                            final String userId, final String apiKeyId) {
        seq++;
        jdbc.update("INSERT INTO api_call_history (created_at, request_date, request_hour, is_success, "
                        + "service_type, model_name, response_time_ms, total_tokens, prompt_tokens, "
                        + "completion_tokens, circuit_broken, rate_limited, request_id, trace_id, "
                        + "request_method, request_path, user_id, api_key_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                createdAt, createdAt.toLocalDate().toString(), createdAt.getHour(), success,
                serviceType, model, latencyMs, 0L, 0L, 0L, false, false,
                "req-" + seq, "trace-" + seq, "POST", "/v1/chat/completions", userId, apiKeyId);
    }

    private void insertUsage(final LocalDateTime occurredAt, final String serviceType, final String model,
                             final long prompt, final long completion, final long total,
                             final BigDecimal cost, final String currency,
                             final String userId, final String apiKeyId, final boolean estimated) {
        seq++;
        jdbc.update("INSERT INTO token_usage (occurred_at, created_at, usage_date, hour_num, total_tokens, prompt_tokens, "
                        + "completion_tokens, service_type, model_name, cost_amount, cost_currency, "
                        + "user_id, api_key_id, estimated) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                occurredAt, occurredAt, occurredAt.toLocalDate().toString(), occurredAt.getHour(), total, prompt,
                completion, serviceType, model, cost, currency, userId, apiKeyId, estimated);
    }

    private static String f(final LocalDateTime dt) {
        return dt.format(FMT);
    }

    private static String text(final Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static double num(final Object value) {
        assertNotNull(value, "期望数值，实际为 null");
        return ((Number) value).doubleValue();
    }

    private static ApiException expectInvalid(final org.junit.jupiter.api.function.Executable executable,
                                              final String messageFragment) {
        ApiException ex = assertThrows(ApiException.class, executable);
        assertEquals(400, ex.getStatus().value(), "应为 400 参数错误");
        assertEquals("INVALID_PARAM", ex.getErrorCode());
        if (messageFragment != null) {
            assertTrue(ex.getMessage() != null && ex.getMessage().contains(messageFragment),
                    "错误消息应包含「" + messageFragment + "」，实际: " + ex.getMessage());
        }
        return ex;
    }

    // ------------------------------------------------------------------
    // 指标口径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("summary：调用历史指标口径（成功/失败/延迟均值）且过滤条件与时间范围生效")
    void summaryAggregatesCallHistoryMetrics() {
        insertCall(base.plusHours(10), "chat", "gpt-4o", true, 100L, "alice", "k1");
        insertCall(base.plusHours(11), "chat", "gpt-4o", false, 300L, "alice", "k1");
        insertCall(base.plusHours(12), "images", "gpt-4o", true, 500L, "alice", "k1");
        insertCall(base.plusHours(13), "chat", "gpt-4o", true, null, "alice", "k1");
        insertCall(base.minusDays(2), "chat", "gpt-4o", true, 50L, "alice", "k1");

        BusinessMetricsQueryService.QueryResult<BusinessMetricsViews.Summary> result = service.summary(
                "request_count,success_rate,error_rate,error_count,latency_avg_ms",
                f(base), f(base.plusDays(1)), List.of("serviceType:chat"), null, DataScope.unrestricted());
        BusinessMetricsViews.Summary data = result.data();

        assertEquals(3L, num(data.metrics().get("request_count").value()));
        assertEquals(3L, data.metrics().get("request_count").sampleCount());
        assertEquals(66.6667d, num(data.metrics().get("success_rate").value()), 1e-9);
        assertEquals(33.3333d, num(data.metrics().get("error_rate").value()), 1e-9);
        assertEquals(1L, num(data.metrics().get("error_count").value()));
        // 延迟均值只统计有耗时值的行：(100 + 300) / 2
        assertEquals(200.0d, num(data.metrics().get("latency_avg_ms").value()), 1e-9);
        assertFalse(data.range().clamped());
        assertEquals(f(base), data.range().from());
        assertEquals(f(base.plusDays(1)), data.range().to());
        assertNotNull(result.meta().get("timezone"));
        assertNotNull(result.meta().get("serverTimezone"));
        assertNotNull(result.meta().get("generatedAt"));
    }

    @Test
    @DisplayName("summary：成本类指标只统计指定币种且 cost_amount 非空的行，未定价行仍计入 token 总量")
    void summaryCostMetricsFilterByCurrencyAndSkipUnpricedRows() {
        insertUsage(base.plusHours(10), "chat", "m", 400, 600, 1000, new BigDecimal("0.50"), "USD", "a", "k1", false);
        insertUsage(base.plusHours(11), "chat", "m", 1000, 2000, 3000, new BigDecimal("1.50"), "USD", "a", "k1", false);
        insertUsage(base.plusHours(12), "chat", "m", 500, 1500, 2000, new BigDecimal("2.00"), "USD", "a", "k1", true);
        insertUsage(base.plusHours(13), "chat", "m", 300, 200, 500, new BigDecimal("99.00"), "CNY", "a", "k1", false);
        insertUsage(base.plusHours(14), "chat", "m", 400, 300, 700, null, "USD", "a", "k1", false);
        insertUsage(base.plusHours(15), "chat", "m", 300, 300, 600, null, null, "a", "k1", false);

        BusinessMetricsViews.Summary data = service.summary(
                "total_tokens,cost_amount,cost_per_request,cost_per_1k_tokens",
                f(base), f(base.plusDays(1)), null, "usd", DataScope.unrestricted()).data();

        assertEquals("USD", data.currency());
        assertEquals(7800L, num(data.metrics().get("total_tokens").value()));
        assertEquals(6L, data.metrics().get("total_tokens").sampleCount());
        // 成本只统计 USD 且金额非空的 3 行：0.50 + 1.50 + 2.00 = 4.00
        assertEquals(0, new BigDecimal("4.00000000").compareTo((BigDecimal) data.metrics().get("cost_amount").value()));
        assertEquals(3L, data.metrics().get("cost_amount").sampleCount());
        assertEquals(0, new BigDecimal("1.33333333").compareTo((BigDecimal) data.metrics().get("cost_per_request").value()));
        // 单位成本分母只含同币种已定价行的 token：1000 + 3000 + 2000 = 6000 → 4.00 / 6000 * 1000
        assertEquals(0, new BigDecimal("0.66666667").compareTo((BigDecimal) data.metrics().get("cost_per_1k_tokens").value()));
    }

    @Test
    @DisplayName("summary：成本类指标缺少 currency 或币种非法时返回 400")
    void summaryCostMetricsRequireValidCurrency() {
        expectInvalid(() -> service.summary("cost_amount", f(base), f(base.plusDays(1)),
                null, null, DataScope.unrestricted()), "currency");
        expectInvalid(() -> service.summary("cost_amount", f(base), f(base.plusDays(1)),
                null, "XYZ", DataScope.unrestricted()), "currency");
    }

    // ------------------------------------------------------------------
    // 分桶
    // ------------------------------------------------------------------

    @Test
    @DisplayName("timeseries：auto 在 2 天内按小时分桶，空桶 value=null 且 sampleCount=0")
    void timeseriesAutoHourBucketsAndEmptyBuckets() {
        insertCall(base.plusHours(10), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.plusHours(10).plusMinutes(30), "chat", "m", true, 20L, "a", "k1");

        BusinessMetricsViews.Timeseries data = service.timeseries("request_count",
                f(base.plusHours(9)), f(base.plusHours(12)), null, null, "auto", DataScope.unrestricted()).data();

        assertEquals("hour", data.bucket());
        List<BusinessMetricsViews.TimeseriesPoint> points = data.series().get("request_count");
        assertEquals(3, points.size());
        assertEquals(f(base.plusHours(9)), points.get(0).bucketStart());
        assertEquals(f(base.plusHours(10)), points.get(0).bucketEnd());
        assertNull(points.get(0).value());
        assertEquals(0L, points.get(0).sampleCount());
        assertEquals(2L, num(points.get(1).value()));
        assertEquals(2L, points.get(1).sampleCount());
        assertNull(points.get(2).value());
        assertEquals(0L, points.get(2).sampleCount());
    }

    @Test
    @DisplayName("timeseries：auto 超过 2 天按天分桶，并覆盖窗口首尾所在桶")
    void timeseriesAutoDayBuckets() {
        insertCall(base.plusHours(10), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.plusDays(1).plusHours(10), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Timeseries data = service.timeseries("request_count",
                f(base), f(base.plusDays(3)), null, null, "auto", DataScope.unrestricted()).data();

        assertEquals("day", data.bucket());
        List<BusinessMetricsViews.TimeseriesPoint> points = data.series().get("request_count");
        assertEquals(3, points.size());
        assertEquals(f(base), points.get(0).bucketStart());
        assertNull(points.get(2).value());
        assertEquals(1L, num(points.get(0).value()));
        assertEquals(1L, num(points.get(1).value()));
    }

    @Test
    @DisplayName("timeseries：带偏移且与服务器时区不同时拒绝分桶；summary 允许带偏移并换算到服务器时区")
    void timeseriesRejectsTimezoneMismatch() {
        ZoneId serverZone = ZoneId.systemDefault();
        ZoneOffset serverOffset = serverZone.getRules().getOffset(base);
        ZoneOffset otherOffset = serverOffset.equals(ZoneOffset.UTC) ? ZoneOffset.ofHours(8) : ZoneOffset.UTC;
        String offsetFrom = base.atOffset(serverOffset).withOffsetSameInstant(otherOffset).toString();

        expectInvalid(() -> service.timeseries("request_count", offsetFrom, f(base.plusHours(3)),
                null, null, "auto", DataScope.unrestricted()), "分桶仅支持服务器时区");

        // summary 不做分桶，带偏移的时间应换算为服务器时区后正常查询
        BusinessMetricsViews.Summary summary = service.summary("request_count", offsetFrom, f(base.plusHours(3)),
                null, null, DataScope.unrestricted()).data();
        assertEquals(f(base), summary.range().from());
        assertNull(summary.metrics().get("request_count").value());
        assertEquals(0L, summary.metrics().get("request_count").sampleCount());
    }

    @Test
    @DisplayName("timeseries：显式 bucket=hour 超过 7 天、bucket 非法均返回 400")
    void timeseriesRejectsInvalidBucketRange() {
        expectInvalid(() -> service.timeseries("request_count", f(base.minusDays(7)), f(base.plusDays(1)),
                null, null, "hour", DataScope.unrestricted()), "7 天");
        expectInvalid(() -> service.timeseries("request_count", f(base), f(base.plusDays(1)),
                null, null, "week", DataScope.unrestricted()), "bucket");
    }

    // ------------------------------------------------------------------
    // 作用域
    // ------------------------------------------------------------------

    @Test
    @DisplayName("作用域过滤下推到 SQL：命中本人 userId 或本人创建的 API Key")
    void scopeFiltersRows() {
        insertCall(base.plusHours(10), "chat", "m", true, 10L, "alice", "k1");
        insertCall(base.plusHours(11), "chat", "m", true, 10L, "bob", "k2");
        insertCall(base.plusHours(12), "chat", "m", true, 10L, "carol", "k3");
        insertCall(base.plusHours(13), "chat", "m", true, 10L, "alice", "k9");

        DataScope scope = DataScope.of("alice").withApiKeyIds(Set.of("k2"));
        BusinessMetricsViews.Summary data = service.summary("request_count",
                f(base), f(base.plusDays(1)), null, null, scope).data();
        assertEquals(3L, num(data.metrics().get("request_count").value()));
    }

    @Test
    @DisplayName("空作用域短路：summary 返回 null/0，timeseries 全空桶，breakdown 无行")
    void emptyScopeShortCircuits() {
        insertCall(base.plusHours(10), "chat", "m", true, 10L, "alice", "k1");
        DataScope empty = DataScope.of("nobody");

        BusinessMetricsViews.Summary summary = service.summary("request_count",
                f(base), f(base.plusDays(1)), null, null, empty).data();
        assertNull(summary.metrics().get("request_count").value());
        assertEquals(0L, summary.metrics().get("request_count").sampleCount());

        BusinessMetricsViews.Timeseries ts = service.timeseries("request_count",
                f(base), f(base.plusHours(3)), null, null, "auto", empty).data();
        assertTrue(ts.series().get("request_count").stream()
                .allMatch(p -> p.value() == null && p.sampleCount() == 0));

        BusinessMetricsViews.Breakdown bd = service.breakdown("request_count",
                f(base), f(base.plusDays(1)), null, null, "model", "value", "desc", 0, 20, empty).data();
        assertTrue(bd.rows().isEmpty());
        assertEquals(0, bd.totalElements());
        assertEquals(0, bd.totalPages());
    }

    // ------------------------------------------------------------------
    // breakdown
    // ------------------------------------------------------------------

    @Test
    @DisplayName("breakdown：按模型分组、按值降序并分页")
    void breakdownGroupsSortsAndPaginates() {
        for (int i = 0; i < 2; i++) {
            insertCall(base.plusHours(10), "chat", "modelA", true, 10L, "a", "k1");
        }
        for (int i = 0; i < 5; i++) {
            insertCall(base.plusHours(10), "chat", "modelB", true, 10L, "a", "k1");
        }
        insertCall(base.plusHours(10), "chat", "modelC", true, 10L, "a", "k1");

        BusinessMetricsViews.Breakdown first = service.breakdown("request_count,success_rate",
                f(base), f(base.plusDays(1)), null, null, "model", "value", "desc", 0, 2,
                DataScope.unrestricted()).data();
        assertEquals(3, first.totalElements());
        assertEquals(2, first.totalPages());
        assertEquals(0, first.page());
        assertEquals(2, first.size());
        assertEquals(2, first.rows().size());
        assertEquals("modelB", first.rows().get(0).key());
        assertEquals(5L, num(first.rows().get(0).values().get("request_count").value()));
        assertEquals(100.0d, num(first.rows().get(0).values().get("success_rate").value()), 1e-9);
        assertEquals("modelA", first.rows().get(1).key());

        BusinessMetricsViews.Breakdown second = service.breakdown("request_count",
                f(base), f(base.plusDays(1)), null, null, "model", "value", "desc", 1, 2,
                DataScope.unrestricted()).data();
        assertEquals(1, second.rows().size());
        assertEquals("modelC", second.rows().get(0).key());

        BusinessMetricsViews.Breakdown byName = service.breakdown("request_count",
                f(base), f(base.plusDays(1)), null, null, "model", "name", "asc", 0, 10,
                DataScope.unrestricted()).data();
        assertEquals(List.of("modelA", "modelB", "modelC"),
                byName.rows().stream().map(BusinessMetricsViews.BreakdownRow::key).toList());
    }

    // ------------------------------------------------------------------
    // 保留期裁剪与参数校验
    // ------------------------------------------------------------------

    @Test
    @DisplayName("窗口裁剪：超出保留期的起点被裁到保留期边界并标记 clamped；完全过期返回 400")
    void windowClampsToRetention() {
        LocalDateTime now = LocalDateTime.now();
        // 调用历史保留 30 天：40 天前到 1 天前 → effectiveFrom 被裁到 now-30d
        BusinessMetricsViews.Summary callHistory = service.summary("request_count",
                f(now.minusDays(40)), f(now.minusDays(1)), null, null, DataScope.unrestricted()).data();
        assertTrue(callHistory.range().clamped());
        assertEquals(f(now.minusDays(40)), callHistory.range().from());
        LocalDateTime effectiveFrom = LocalDateTime.parse(callHistory.range().effectiveFrom());
        assertTrue(Math.abs(Duration.between(effectiveFrom, now.minusDays(30)).toSeconds()) <= 5,
                "effectiveFrom 应为 now-30d，实际 " + effectiveFrom);

        // 完全在保留期之外 → 400
        expectInvalid(() -> service.summary("request_count", f(now.minusDays(120)), f(now.minusDays(100)),
                null, null, DataScope.unrestricted()), "保留期");

        // 未来终点被裁到 now
        BusinessMetricsViews.Summary future = service.summary("request_count",
                f(now.minusDays(1)), f(now.plusDays(1)), null, null, DataScope.unrestricted()).data();
        assertTrue(future.range().clamped());
        assertTrue(Math.abs(Duration.between(LocalDateTime.parse(future.range().effectiveTo()), now).toSeconds()) <= 5);
    }

    @Test
    @DisplayName("窗口默认值：缺省 from/to 为最近 24 小时")
    void defaultWindowIsLast24Hours() {
        BusinessMetricsViews.Summary data = service.summary("request_count",
                null, null, null, null, DataScope.unrestricted()).data();
        assertFalse(data.range().clamped());
        assertEquals(Duration.ofHours(24).toSeconds(),
                Duration.between(LocalDateTime.parse(data.range().from()), LocalDateTime.parse(data.range().to())).toSeconds());
    }

    @Test
    @DisplayName("保留期取所请求指标涉及真源的最小值（混合请求 = 30 天）")
    void retentionUsesMinimumOfRequestedSources() {
        LocalDateTime now = LocalDateTime.now();
        BusinessMetricsViews.Summary mixed = service.summary("request_count,total_tokens",
                f(now.minusDays(40)), f(now.minusDays(1)), null, null, DataScope.unrestricted()).data();
        assertTrue(mixed.range().clamped());
        assertTrue(Math.abs(Duration.between(LocalDateTime.parse(mixed.range().effectiveFrom()),
                now.minusDays(30)).toSeconds()) <= 5);

        BusinessMetricsViews.Summary tokenOnly = service.summary("total_tokens",
                f(now.minusDays(40)), f(now.minusDays(1)), null, null, DataScope.unrestricted()).data();
        assertFalse(tokenOnly.range().clamped());
    }

    @Test
    @DisplayName("参数校验：未知指标、空 metrics、非法时间、from>=to、非法/重复 filter、超 maxMetrics 均 400")
    void validationErrors() {
        expectInvalid(() -> service.summary("nope", f(base), f(base.plusDays(1)),
                null, null, DataScope.unrestricted()), "未知指标");
        expectInvalid(() -> service.summary("  ", f(base), f(base.plusDays(1)),
                null, null, DataScope.unrestricted()), "metrics");
        expectInvalid(() -> service.summary("request_count", "not-a-time", f(base.plusDays(1)),
                null, null, DataScope.unrestricted()), "ISO-8601");
        expectInvalid(() -> service.summary("request_count", f(base.plusDays(1)), f(base),
                null, null, DataScope.unrestricted()), "from");
        expectInvalid(() -> service.summary("request_count", f(base), f(base.plusDays(1)),
                List.of("bad"), null, DataScope.unrestricted()), "filter");
        expectInvalid(() -> service.summary("request_count", f(base), f(base.plusDays(1)),
                List.of("unknownDim:x"), null, DataScope.unrestricted()), "filter");
        expectInvalid(() -> service.summary("request_count", f(base), f(base.plusDays(1)),
                List.of("serviceType:a", "serviceType:b"), null, DataScope.unrestricted()), "重复");

        properties.setMaxMetrics(1);
        expectInvalid(() -> service.summary("request_count,error_count", f(base), f(base.plusDays(1)),
                null, null, DataScope.unrestricted()), "最多");
    }

    @Test
    @DisplayName("breakdown 参数校验：groupBy 必填且在字典内；sortOrder/page/size/sortBy 非法均 400")
    void breakdownValidationErrors() {
        expectInvalid(() -> service.breakdown("request_count", f(base), f(base.plusDays(1)),
                null, null, null, "value", "desc", 0, 20, DataScope.unrestricted()), "groupBy");
        expectInvalid(() -> service.breakdown("request_count", f(base), f(base.plusDays(1)),
                null, null, "badDim", "value", "desc", 0, 20, DataScope.unrestricted()), "groupBy");
        expectInvalid(() -> service.breakdown("request_count", f(base), f(base.plusDays(1)),
                null, null, "model", "value", "sideways", 0, 20, DataScope.unrestricted()), "sortOrder");
        expectInvalid(() -> service.breakdown("request_count", f(base), f(base.plusDays(1)),
                null, null, "model", "value", "desc", -1, 20, DataScope.unrestricted()), "page");
        expectInvalid(() -> service.breakdown("request_count", f(base), f(base.plusDays(1)),
                null, null, "model", "value", "desc", 0, 101, DataScope.unrestricted()), "size");
        expectInvalid(() -> service.breakdown("request_count", f(base), f(base.plusDays(1)),
                null, null, "model", "total_tokens", "desc", 0, 20, DataScope.unrestricted()), "sortBy");
    }

    @Test
    @DisplayName("catalog：返回 11 个指标及真源/保留期/币种需求/派生标记")
    void catalogListsAllMetrics() {
        BusinessMetricsQueryService.QueryResult<BusinessMetricsViews.Catalog> result = service.catalog();
        assertEquals(11, result.data().items().size());
        BusinessMetricsViews.MetricInfo requestCount = result.data().items().stream()
                .filter(i -> "request_count".equals(i.key())).findFirst().orElseThrow();
        assertEquals("api_call_history", requestCount.source());
        assertEquals(30, requestCount.retentionDays());
        assertFalse(requestCount.requiresCurrency());
        assertFalse(requestCount.derived());

        BusinessMetricsViews.MetricInfo totalTokens = result.data().items().stream()
                .filter(i -> "total_tokens".equals(i.key())).findFirst().orElseThrow();
        assertEquals("token_usage", totalTokens.source());
        assertEquals(90, totalTokens.retentionDays());

        BusinessMetricsViews.MetricInfo costAmount = result.data().items().stream()
                .filter(i -> "cost_amount".equals(i.key())).findFirst().orElseThrow();
        assertTrue(costAmount.requiresCurrency());
        BusinessMetricsViews.MetricInfo derived = result.data().items().stream()
                .filter(i -> "cost_per_1k_tokens".equals(i.key())).findFirst().orElseThrow();
        assertTrue(derived.derived());
        assertEquals(90, derived.retentionDays());
        assertNotNull(result.meta().get("generatedAt"));
    }

    // ------------------------------------------------------------------
    // 环比 / 同比（v3.13 B2，issue #2160）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("summary 环比：上一等长窗口基线与 changePct（3 vs 2 → 50.0）")
    void summaryPrevPeriodBaselineAndChangePct() {
        insertCall(base.plusHours(10), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.plusHours(11), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.plusHours(12), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.minusDays(1).plusHours(10), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.minusDays(1).plusHours(11), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Summary data = service.summary("request_count",
                f(base), f(base.plusDays(1)), null, null, "prev_period", DataScope.unrestricted()).data();

        assertEquals(3L, num(data.metrics().get("request_count").value()));
        assertNotNull(data.comparison());
        assertEquals("prev_period", data.comparison().compare());
        assertEquals(f(base.minusDays(1)), data.comparison().range().from());
        assertEquals(f(base), data.comparison().range().to());
        assertEquals(f(base.minusDays(1)), data.comparison().range().effectiveFrom());
        assertEquals(f(base), data.comparison().range().effectiveTo());
        assertFalse(data.comparison().range().clamped());
        assertFalse(data.baselineClamped());
        assertFalse(data.baselineUnavailable());

        BusinessMetricsViews.ComparedMetric compared = data.comparison().metrics().get("request_count");
        assertEquals(2L, num(compared.baseline().value()));
        assertEquals(2L, compared.baseline().sampleCount());
        assertEquals("requests", compared.baseline().unit());
        assertEquals(50.0d, compared.changePct(), 1e-9);
    }

    @Test
    @DisplayName("summary 环比：基线窗口被保留期裁剪到边界（只统计裁剪后区间内的数据）")
    void summaryPrevPeriodBaselineClampedToRetention() {
        LocalDateTime now = LocalDateTime.now();
        insertCall(now.minusDays(12), "chat", "m", true, 10L, "a", "k1");
        insertCall(now.minusDays(28), "chat", "m", true, 10L, "a", "k1");
        insertCall(now.minusDays(35), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Summary data = service.summary("request_count",
                f(now.minusDays(25)), f(now.minusDays(10)), null, null, "prev_period",
                DataScope.unrestricted()).data();

        assertNotNull(data.comparison());
        assertTrue(data.baselineClamped(), "基线被保留期裁剪后 baselineClamped 应为 true");
        assertFalse(data.baselineUnavailable());
        assertTrue(data.comparison().range().clamped());
        assertEquals(f(now.minusDays(40)), data.comparison().range().from());
        assertEquals(f(now.minusDays(25)), data.comparison().range().to());
        LocalDateTime effectiveFrom = LocalDateTime.parse(data.comparison().range().effectiveFrom());
        assertTrue(Math.abs(Duration.between(effectiveFrom, now.minusDays(30)).toSeconds()) <= 5,
                "基线 effectiveFrom 应为 now-30d，实际 " + effectiveFrom);
        assertEquals(f(now.minusDays(25)), data.comparison().range().effectiveTo());

        BusinessMetricsViews.ComparedMetric compared = data.comparison().metrics().get("request_count");
        assertEquals(1L, num(compared.baseline().value()), "保留期外的基线行不应计入");
        assertEquals(1L, compared.baseline().sampleCount());
        assertEquals(0.0d, compared.changePct(), 1e-9);
    }

    @Test
    @DisplayName("summary 同比：基线完全超出保留期时 comparison=null 且 baselineUnavailable=true")
    void summaryPrevYearBaselineUnavailableByDefaultRetention() {
        insertCall(base.plusHours(10), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Summary data = service.summary("request_count",
                f(base), f(base.plusDays(1)), null, null, "prev_year", DataScope.unrestricted()).data();

        assertNull(data.comparison());
        assertTrue(data.baselineUnavailable());
        assertFalse(data.baselineClamped());
        assertEquals(1L, num(data.metrics().get("request_count").value()));
    }

    @Test
    @DisplayName("timeseries 同比：基线完全超出保留期时 comparison=null 且各桶 baselineValue/changePct 为 null")
    void timeseriesCompareUnavailableMarksBaselineUnavailable() {
        insertCall(base.plusHours(1), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Timeseries data = service.timeseries("request_count",
                f(base), f(base.plusHours(3)), null, null, "hour", "prev_year", DataScope.unrestricted()).data();

        assertNull(data.comparison());
        assertTrue(data.baselineUnavailable());
        assertFalse(data.baselineClamped());
        assertTrue(data.series().get("request_count").stream()
                .allMatch(p -> p.baselineValue() == null && p.changePct() == null));
    }

    @Test
    @DisplayName("summary 对比：基线为 0 或当前为 null 时 changePct=null")
    void summaryChangePctNullWhenBaselineZero() {
        insertCall(base.plusHours(1), "chat", "m", false, 10L, "a", "k1");
        insertCall(base.minusDays(1).plusHours(1), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.minusDays(1).plusHours(2), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Summary data = service.summary("error_count,success_rate",
                f(base), f(base.plusDays(1)), null, null, "prev_period", DataScope.unrestricted()).data();

        assertNotNull(data.comparison());
        BusinessMetricsViews.ComparedMetric errorCount = data.comparison().metrics().get("error_count");
        assertEquals(0L, num(errorCount.baseline().value()));
        assertEquals(2L, errorCount.baseline().sampleCount());
        assertNull(errorCount.changePct(), "基线为 0 时 changePct 必须为 null");

        BusinessMetricsViews.ComparedMetric successRate = data.comparison().metrics().get("success_rate");
        assertEquals(100.0d, num(successRate.baseline().value()), 1e-9);
        assertEquals(-100.0d, successRate.changePct(), 1e-9);
    }

    @Test
    @DisplayName("summary 对比：成本类指标基线值与 changePct（1.0 vs 0.5 → 100.0）")
    void summaryCostMetricsCompareWithCurrency() {
        insertUsage(base.plusHours(1), "chat", "m", 400, 600, 1000, new BigDecimal("1.00"), "USD", "a", "k1", false);
        insertUsage(base.minusDays(1).plusHours(1), "chat", "m", 400, 600, 1000,
                new BigDecimal("0.50"), "USD", "a", "k1", false);

        BusinessMetricsViews.Summary data = service.summary("cost_amount,cost_per_request",
                f(base), f(base.plusDays(1)), null, "USD", "prev_period", DataScope.unrestricted()).data();

        assertEquals("USD", data.currency());
        assertNotNull(data.comparison());
        BusinessMetricsViews.ComparedMetric costAmount = data.comparison().metrics().get("cost_amount");
        assertEquals(0, new BigDecimal("0.50").compareTo((BigDecimal) costAmount.baseline().value()));
        assertEquals(1L, costAmount.baseline().sampleCount());
        assertEquals(100.0d, costAmount.changePct(), 1e-9);
        BusinessMetricsViews.ComparedMetric perRequest = data.comparison().metrics().get("cost_per_request");
        assertEquals(100.0d, perRequest.changePct(), 1e-9);
    }

    @Test
    @DisplayName("timeseries 环比：逐桶对齐上一周期（2 vs 1 → 100%，1 vs 2 → -50%，空桶 null）")
    void timeseriesPrevPeriodBucketsAligned() {
        insertCall(base.plusMinutes(10), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.plusMinutes(20), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.plusHours(1).plusMinutes(5), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.minusHours(3).plusMinutes(10), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.minusHours(2).plusMinutes(5), "chat", "m", true, 10L, "a", "k1");
        insertCall(base.minusHours(2).plusMinutes(15), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Timeseries data = service.timeseries("request_count",
                f(base), f(base.plusHours(3)), null, null, "hour", "prev_period",
                DataScope.unrestricted()).data();

        assertNotNull(data.comparison());
        assertEquals("prev_period", data.comparison().compare());
        assertEquals(f(base.minusHours(3)), data.comparison().range().from());
        assertEquals(f(base), data.comparison().range().to());
        assertFalse(data.comparison().range().clamped());
        assertFalse(data.baselineClamped());
        assertFalse(data.baselineUnavailable());

        List<BusinessMetricsViews.TimeseriesPoint> points = data.series().get("request_count");
        assertEquals(3, points.size());
        assertEquals(1L, num(points.get(0).baselineValue()));
        assertEquals(100.0d, points.get(0).changePct(), 1e-9);
        assertEquals(2L, num(points.get(1).baselineValue()));
        assertEquals(-50.0d, points.get(1).changePct(), 1e-9);
        assertNull(points.get(2).baselineValue());
        assertNull(points.get(2).changePct());
    }

    @Test
    @DisplayName("timeseries 同比：闰年 2 月 29 日对齐到基线年 2 月 28 日（桶数不等时按时间对齐）")
    void timeseriesPrevYearLeapDayAlignment() {
        callHistoryProperties.setRetentionDays(2000);
        insertCall(LocalDateTime.of(2024, 2, 28, 10, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2024, 2, 29, 10, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2024, 2, 29, 11, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2024, 3, 1, 10, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2024, 3, 1, 11, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2024, 3, 1, 12, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2023, 2, 28, 10, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2023, 2, 28, 11, 0), "chat", "m", true, 10L, "a", "k1");
        insertCall(LocalDateTime.of(2023, 3, 1, 10, 0), "chat", "m", true, 10L, "a", "k1");

        BusinessMetricsViews.Timeseries data = service.timeseries("request_count",
                "2024-02-28T00:00:00", "2024-03-02T00:00:00", null, null, "day", "prev_year",
                DataScope.unrestricted()).data();

        assertNotNull(data.comparison());
        assertEquals("prev_year", data.comparison().compare());
        assertEquals("2023-02-28T00:00:00", data.comparison().range().from());
        assertEquals("2023-03-02T00:00:00", data.comparison().range().to());
        assertFalse(data.comparison().range().clamped());

        List<BusinessMetricsViews.TimeseriesPoint> points = data.series().get("request_count");
        assertEquals(3, points.size());
        assertEquals("2024-02-28T00:00:00", points.get(0).bucketStart());
        assertEquals(2L, num(points.get(0).baselineValue()));
        assertEquals(-50.0d, points.get(0).changePct(), 1e-9);
        assertEquals("2024-02-29T00:00:00", points.get(1).bucketStart());
        assertEquals(2L, num(points.get(1).baselineValue()), "闰日应对齐到基线年 2 月 28 日");
        assertEquals(0.0d, points.get(1).changePct(), 1e-9);
        assertEquals("2024-03-01T00:00:00", points.get(2).bucketStart());
        assertEquals(1L, num(points.get(2).baselineValue()));
        assertEquals(200.0d, points.get(2).changePct(), 1e-9);
    }

    @Test
    @DisplayName("compare 参数非法（非 prev_period/prev_year）返回 400")
    void invalidCompareParamRejected() {
        expectInvalid(() -> service.summary("request_count", f(base), f(base.plusDays(1)),
                null, null, "last_week", DataScope.unrestricted()), "compare");
        expectInvalid(() -> service.timeseries("request_count", f(base), f(base.plusHours(3)),
                null, null, "hour", "last_week", DataScope.unrestricted()), "compare");
    }
}
