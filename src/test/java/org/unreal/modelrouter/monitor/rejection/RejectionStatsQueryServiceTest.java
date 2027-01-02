package org.unreal.modelrouter.monitor.rejection;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.common.exception.ApiException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 限流拒绝统计查询服务测试（v3.13.1 R，issue #2180）。
 *
 * <p>真实 H2 + Flyway 验证汇总/时间序列/分组分解的 SQL 聚合、作用域过滤、时间裁剪与分桶、
 * 排序分页、参数校验以及过期清理。</p>
 */
class RejectionStatsQueryServiceTest {

    private static final String H2_URL =
            "jdbc:h2:mem:rejection_stats_query;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE";
    private static final String H2_USER = "sa";
    private static final String H2_PASS = "";
    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private static JdbcTemplate jdbc;
    private static final ZoneId SERVER_ZONE = ZoneId.systemDefault();
    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 15, 12, 0, 0);

    private RejectionStatsProperties properties;
    private RejectionStatsQueryService service;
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
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM rate_limit_rejection");
        properties = new RejectionStatsProperties();
        Clock clock = Clock.fixed(NOW.atZone(SERVER_ZONE).toInstant(), SERVER_ZONE);
        service = new RejectionStatsQueryService(jdbc, properties, clock);
        seq = 0;
        base = LocalDateTime.of(2027, 1, 10, 0, 0, 0);
    }

    private void insert(final LocalDateTime occurredAt, final RejectionReason reason,
                        final String serviceType, final String model,
                        final String apiKeyId, final String userId,
                        final String quotaMetric, final String quotaWindow) {
        seq++;
        jdbc.update("INSERT INTO rate_limit_rejection (occurred_at, event_date, event_hour, reason, "
                        + "service_type, model_name, api_key_id, user_id, quota_metric, quota_window) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                occurredAt, occurredAt.toLocalDate().toString(), occurredAt.getHour(), reason.name(),
                serviceType, model, apiKeyId, userId, quotaMetric, quotaWindow);
    }

    private void insertDefault(final LocalDateTime occurredAt, final RejectionReason reason,
                               final String userId, final String apiKeyId) {
        insert(occurredAt, reason, "CHAT", "gpt-4o", apiKeyId, userId, null, null);
    }

    private static String f(final LocalDateTime dt) {
        return dt.format(FMT);
    }

    private static ApiException expectInvalid(final Executable executable, final String messageFragment) {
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
    // summary
    // ------------------------------------------------------------------

    @Test
    @DisplayName("summary：返回总数与九个原因（缺失原因补 0），meta 含时区与生成时间")
    void summaryCountsAllReasons() {
        insertDefault(base.plusHours(1), RejectionReason.GLOBAL_LIMIT, "alice", "key-1");
        insertDefault(base.plusHours(2), RejectionReason.GLOBAL_LIMIT, "bob", "key-1");
        insertDefault(base.plusHours(3), RejectionReason.SERVICE_LIMIT, "alice", null);

        RejectionStatsQueryService.QueryResult<RejectionStatsViews.Summary> result =
                service.summary(f(base), f(base.plusHours(4)), null, DataScope.unrestricted());

        RejectionStatsViews.Summary data = result.data();
        assertEquals(3L, data.total());
        assertEquals(9, data.byReason().size(), "九个拒绝原因都必须出现");
        assertEquals(2L, data.byReason().get("GLOBAL_LIMIT"));
        assertEquals(1L, data.byReason().get("SERVICE_LIMIT"));
        assertEquals(0L, data.byReason().get("CONCURRENCY_LIMIT"));
        assertEquals("2027-01-10T00:00:00", data.range().from());
        assertEquals("2027-01-10T04:00:00", data.range().to());
        assertEquals("2027-01-10T00:00:00", data.range().effectiveFrom());
        assertFalse(data.range().clamped());
        assertEquals(SERVER_ZONE.getId(), result.meta().get("serverTimezone"));
        assertEquals(SERVER_ZONE.getId(), result.meta().get("timezone"));
        assertEquals(f(NOW), result.meta().get("generatedAt"));
    }

    @Test
    @DisplayName("summary：filter 支持 serviceType/model/apiKeyId/userId/reason（reason 大小写不敏感）")
    void summaryAppliesFilters() {
        insertDefault(base.plusHours(1), RejectionReason.GLOBAL_LIMIT, "alice", "key-1");
        insertDefault(base.plusHours(2), RejectionReason.API_KEY_MINUTE_LIMIT, "alice", "key-1");
        insert(base.plusHours(3), RejectionReason.GLOBAL_LIMIT, "EMBEDDING", "text-embedding-3", "key-2",
                "bob", null, null);

        RejectionStatsViews.Summary byService = service.summary(f(base), f(base.plusHours(4)),
                List.of("serviceType:CHAT"), DataScope.unrestricted()).data();
        assertEquals(2L, byService.total());

        RejectionStatsViews.Summary byReason = service.summary(f(base), f(base.plusHours(4)),
                List.of("reason:global_limit"), DataScope.unrestricted()).data();
        assertEquals(2L, byReason.total());
        assertEquals(2L, byReason.byReason().get("GLOBAL_LIMIT"));

        RejectionStatsViews.Summary byModel = service.summary(f(base), f(base.plusHours(4)),
                List.of("model:text-embedding-3"), DataScope.unrestricted()).data();
        assertEquals(1L, byModel.total());

        RejectionStatsViews.Summary byUser = service.summary(f(base), f(base.plusHours(4)),
                List.of("userId:alice", "apiKeyId:key-1"), DataScope.unrestricted()).data();
        assertEquals(2L, byUser.total());

        RejectionStatsViews.Summary byReasonAndService = service.summary(f(base), f(base.plusHours(4)),
                List.of("reason:GLOBAL_LIMIT", "serviceType:EMBEDDING"), DataScope.unrestricted()).data();
        assertEquals(1L, byReasonAndService.total());
        assertEquals(1L, byReasonAndService.byReason().get("GLOBAL_LIMIT"));
    }

    @Test
    @DisplayName("summary：filter 非法（格式/未知维度/未知原因/重复）→ 400")
    void summaryRejectsInvalidFilters() {
        expectInvalid(() -> service.summary(f(base), f(base.plusHours(1)),
                List.of("badformat"), DataScope.unrestricted()), "维度:值");
        expectInvalid(() -> service.summary(f(base), f(base.plusHours(1)),
                List.of("unknown:x"), DataScope.unrestricted()), "不支持的 filter 维度");
        expectInvalid(() -> service.summary(f(base), f(base.plusHours(1)),
                List.of("reason:not_a_reason"), DataScope.unrestricted()), "不支持的拒绝原因");
        expectInvalid(() -> service.summary(f(base), f(base.plusHours(1)),
                List.of("serviceType:CHAT", "serviceType:EMBEDDING"), DataScope.unrestricted()), "重复");
    }

    @Test
    @DisplayName("summary：时间参数非法/跨度超限/范围落空 → 400")
    void summaryValidatesTimeWindow() {
        expectInvalid(() -> service.summary("not-a-time", f(base.plusHours(1)), null, DataScope.unrestricted()),
                "ISO-8601");
        expectInvalid(() -> service.summary(f(base.plusHours(1)), f(base), null, DataScope.unrestricted()),
                "from 必须早于 to");
        expectInvalid(() -> service.summary(f(NOW.minusDays(40)), f(NOW), null,
                DataScope.unrestricted()), "查询跨度超过上限");
        expectInvalid(() -> service.summary(f(NOW.minusDays(40)), f(NOW.minusDays(39)), null,
                DataScope.unrestricted()), "不在数据保留期内");
    }

    @Test
    @DisplayName("summary：to 晚于 now 时裁剪 effectiveTo 并标记 clamped")
    void summaryClampsFutureEnd() {
        insertDefault(NOW.minusHours(1), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(NOW.plusHours(1), RejectionReason.GLOBAL_LIMIT, "alice", null);

        RejectionStatsViews.Summary data = service.summary(f(NOW.minusHours(2)), f(NOW.plusHours(1)),
                null, DataScope.unrestricted()).data();

        assertTrue(data.range().clamped());
        assertEquals(f(NOW), data.range().effectiveTo());
        assertEquals(1L, data.total(), "未来事件不计入（effectiveTo = now 排他）");
    }

    // ------------------------------------------------------------------
    // scope
    // ------------------------------------------------------------------

    @Test
    @DisplayName("scope：restricted 按 userId 或 apiKeyId 并集过滤；空密钥集合仍按 userId")
    void scopeUnionFiltering() {
        insertDefault(base.plusHours(1), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(base.plusHours(2), RejectionReason.GLOBAL_LIMIT, "bob", "key-1");
        insertDefault(base.plusHours(3), RejectionReason.GLOBAL_LIMIT, "bob", null);
        insertDefault(base.plusHours(4), RejectionReason.GLOBAL_LIMIT, null, "key-2");

        DataScope both = DataScope.of("alice").withApiKeyIds(Set.of("key-1"));
        assertEquals(2L, service.summary(f(base), f(base.plusHours(5)), null, both).data().total(),
                "alice 的记录 + key-1 创建的记录（并集）");

        DataScope userOnly = DataScope.of("alice");
        assertEquals(1L, service.summary(f(base), f(base.plusHours(5)), null, userOnly).data().total(),
                "空密钥集合表示没有可匹配的密钥，仍只按 userId 过滤");

        DataScope nothing = new DataScope(true, null, Set.of());
        assertEquals(0L, service.summary(f(base), f(base.plusHours(5)), null, nothing).data().total(),
                "受限但没有 userId/密钥 → 1=0");

        assertEquals(4L, service.summary(f(base), f(base.plusHours(5)), null, DataScope.unrestricted()).data().total());
    }

    // ------------------------------------------------------------------
    // timeseries
    // ------------------------------------------------------------------

    @Test
    @DisplayName("timeseries：auto 在 ≤2 天时按小时分桶，空桶 count=0，区间右开")
    void timeseriesHourlyWithEmptyBuckets() {
        insertDefault(base.plusMinutes(30), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(base.plusMinutes(45), RejectionReason.SERVICE_LIMIT, "alice", null);
        insertDefault(base.plusHours(2).plusMinutes(10), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(base.plusHours(3), RejectionReason.GLOBAL_LIMIT, "alice", null);

        RejectionStatsViews.Timeseries data = service.timeseries(f(base), f(base.plusHours(3)),
                null, null, DataScope.unrestricted()).data();

        assertEquals("hour", data.bucket());
        assertEquals(3, data.points().size());
        assertEquals(new RejectionStatsViews.TimeseriesPoint(
                f(base), f(base.plusHours(1)), 2L), data.points().get(0));
        assertEquals(new RejectionStatsViews.TimeseriesPoint(
                f(base.plusHours(1)), f(base.plusHours(2)), 0L), data.points().get(1));
        assertEquals(new RejectionStatsViews.TimeseriesPoint(
                f(base.plusHours(2)), f(base.plusHours(3)), 1L), data.points().get(2));
    }

    @Test
    @DisplayName("timeseries：>2 天 auto 按天分桶；day 跨越 4 天时返回 4 个桶")
    void timeseriesDailyBuckets() {
        insertDefault(base.plusHours(5), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(base.plusDays(2).plusHours(1), RejectionReason.GLOBAL_LIMIT, "alice", null);

        RejectionStatsViews.Timeseries data = service.timeseries(f(base), f(base.plusDays(4)),
                null, "auto", DataScope.unrestricted()).data();

        assertEquals("day", data.bucket());
        assertEquals(4, data.points().size());
        assertEquals(1L, data.points().get(0).count());
        assertEquals(0L, data.points().get(1).count());
        assertEquals(1L, data.points().get(2).count());
        assertEquals(0L, data.points().get(3).count());
        assertEquals("2027-01-10T00:00:00", data.points().get(0).bucketStart());
        assertEquals("2027-01-11T00:00:00", data.points().get(0).bucketEnd());
    }

    @Test
    @DisplayName("timeseries：bucket 非法 / hour 超过 7 天 / 请求偏移与服务器时区不一致分桶 → 400")
    void timeseriesValidation() {
        expectInvalid(() -> service.timeseries(f(base), f(base.plusHours(1)), null, "week",
                DataScope.unrestricted()), "bucket 仅支持");
        expectInvalid(() -> service.timeseries(f(NOW.minusDays(9)), f(NOW.minusDays(1)), null, "hour",
                DataScope.unrestricted()), "7 天");
        expectInvalid(() -> service.timeseries(f(NOW.minusDays(35)), f(NOW.minusDays(1)), null, "day",
                DataScope.unrestricted()), "查询跨度超过上限");

        ZoneOffset serverOffset = SERVER_ZONE.getRules().getOffset(base.atZone(SERVER_ZONE).toInstant());
        ZoneOffset otherOffset = ZoneOffset.ofTotalSeconds(serverOffset.getTotalSeconds() == 0 ? 3600 : 0);
        String fromWithOtherOffset = base.minusHours(12).atOffset(otherOffset)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        expectInvalid(() -> service.timeseries(fromWithOtherOffset, f(base.plusHours(1)), null, null,
                DataScope.unrestricted()), "分桶仅支持服务器时区");

        // summary 不做时区分桶限制，仅 meta.timezone 回显请求偏移
        RejectionStatsQueryService.QueryResult<RejectionStatsViews.Summary> summary =
                service.summary(fromWithOtherOffset, f(base.plusHours(1)), null, DataScope.unrestricted());
        assertEquals(otherOffset.getId(), summary.meta().get("timezone"));
    }

    // ------------------------------------------------------------------
    // breakdown
    // ------------------------------------------------------------------

    @Test
    @DisplayName("breakdown：按 userId 分组、默认 desc、null 键恒排最后、分页与 totalPages 正确")
    void breakdownSortingAndPaging() {
        insertDefault(base.plusHours(1), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(base.plusHours(2), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(base.plusHours(3), RejectionReason.GLOBAL_LIMIT, "bob", null);
        insertDefault(base.plusHours(4), RejectionReason.GLOBAL_LIMIT, null, null);

        RejectionStatsViews.Breakdown desc = service.breakdown(f(base), f(base.plusHours(5)),
                null, "userId", null, 0, 20, DataScope.unrestricted()).data();
        assertEquals("userId", desc.groupBy());
        assertEquals(List.of(
                new RejectionStatsViews.BreakdownRow("alice", 2L),
                new RejectionStatsViews.BreakdownRow("bob", 1L),
                new RejectionStatsViews.BreakdownRow(null, 1L)), desc.rows());
        assertEquals(3L, desc.totalElements());
        assertEquals(1, desc.totalPages());

        RejectionStatsViews.Breakdown asc = service.breakdown(f(base), f(base.plusHours(5)),
                null, "userId", "asc", 0, 20, DataScope.unrestricted()).data();
        assertEquals(List.of(
                new RejectionStatsViews.BreakdownRow("bob", 1L),
                new RejectionStatsViews.BreakdownRow("alice", 2L),
                new RejectionStatsViews.BreakdownRow(null, 1L)), asc.rows(), "asc 时 null 键仍排最后");

        RejectionStatsViews.Breakdown page0 = service.breakdown(f(base), f(base.plusHours(5)),
                null, "userId", "desc", 0, 2, DataScope.unrestricted()).data();
        assertEquals(2, page0.rows().size());
        assertEquals("alice", page0.rows().get(0).key());
        assertEquals(2, page0.totalPages());

        RejectionStatsViews.Breakdown page1 = service.breakdown(f(base), f(base.plusHours(5)),
                null, "userId", "desc", 1, 2, DataScope.unrestricted()).data();
        assertEquals(1, page1.rows().size());
        assertEquals(null, page1.rows().get(0).key());

        RejectionStatsViews.Breakdown outOfRange = service.breakdown(f(base), f(base.plusHours(5)),
                null, "userId", "desc", 99, 2, DataScope.unrestricted()).data();
        assertTrue(outOfRange.rows().isEmpty());
        assertEquals(3L, outOfRange.totalElements());
    }

    @Test
    @DisplayName("breakdown：空结果 totalPages=0；按 reason/serviceType/model/apiKeyId 分组")
    void breakdownEmptyAndOtherGroups() {
        RejectionStatsViews.Breakdown empty = service.breakdown(f(base), f(base.plusHours(1)),
                null, "reason", null, 0, 20, DataScope.unrestricted()).data();
        assertTrue(empty.rows().isEmpty());
        assertEquals(0L, empty.totalElements());
        assertEquals(0, empty.totalPages());

        insert(base.plusHours(1), RejectionReason.QUOTA_LIMIT, "CHAT", "gpt-4o", "key-1", "alice",
                "dailyRequestLimit", "day");
        insert(base.plusHours(2), RejectionReason.QUOTA_LIMIT, "CHAT", "gpt-4o-mini", "key-1", "alice",
                "dailyTokenLimit", "day");

        assertEquals(2L, service.breakdown(f(base), f(base.plusHours(3)), null, "reason",
                null, 0, 20, DataScope.unrestricted()).data().rows().get(0).count());
        assertEquals("CHAT", service.breakdown(f(base), f(base.plusHours(3)), null, "serviceType",
                null, 0, 20, DataScope.unrestricted()).data().rows().get(0).key());
        assertEquals("gpt-4o", service.breakdown(f(base), f(base.plusHours(3)), null, "model",
                null, 0, 20, DataScope.unrestricted()).data().rows().get(0).key());
        assertEquals("key-1", service.breakdown(f(base), f(base.plusHours(3)), null, "apiKeyId",
                null, 0, 20, DataScope.unrestricted()).data().rows().get(0).key());
        assertEquals(2L, service.breakdown(f(base), f(base.plusHours(3)), null, "userId",
                null, 0, 20, DataScope.unrestricted()).data().rows().get(0).count());
    }

    @Test
    @DisplayName("breakdown：非法 groupBy/sortOrder/page/size → 400")
    void breakdownValidation() {
        expectInvalid(() -> service.breakdown(f(base), f(base.plusHours(1)), null, null, null,
                0, 20, DataScope.unrestricted()), "groupBy 仅支持");
        expectInvalid(() -> service.breakdown(f(base), f(base.plusHours(1)), null, "provider", null,
                0, 20, DataScope.unrestricted()), "groupBy 仅支持");
        expectInvalid(() -> service.breakdown(f(base), f(base.plusHours(1)), null, "userId", "up",
                0, 20, DataScope.unrestricted()), "sortOrder 仅支持");
        expectInvalid(() -> service.breakdown(f(base), f(base.plusHours(1)), null, "userId", null,
                -1, 20, DataScope.unrestricted()), "page");
        expectInvalid(() -> service.breakdown(f(base), f(base.plusHours(1)), null, "userId", null,
                0, 0, DataScope.unrestricted()), "size");
        expectInvalid(() -> service.breakdown(f(base), f(base.plusHours(1)), null, "userId", null,
                0, 101, DataScope.unrestricted()), "size");

        // groupBy 与 filter 都走同一套校验：breakdown 也能按 reason 过滤
        insert(base.plusHours(1), RejectionReason.QUOTA_LIMIT, "CHAT", "gpt-4o", "key-1", "alice",
                "dailyRequestLimit", "day");
        insert(base.plusHours(2), RejectionReason.GLOBAL_LIMIT, "CHAT", "gpt-4o", "key-1", "alice",
                null, null);
        RejectionStatsViews.Breakdown filtered = service.breakdown(f(base), f(base.plusHours(3)),
                List.of("reason:quota_limit"), "reason", null, 0, 20, DataScope.unrestricted()).data();
        assertEquals(1L, filtered.rows().get(0).count());
        assertEquals("QUOTA_LIMIT", filtered.rows().get(0).key());
    }

    // ------------------------------------------------------------------
    // cleanup
    // ------------------------------------------------------------------

    @Test
    @DisplayName("cleanupExpired：只删 occurred_at 早于 now-保留天数的行；retentionDays<=0 不删")
    void cleanupDeletesOnlyExpired() {
        insertDefault(NOW.minusDays(31), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(NOW.minusDays(30).minusSeconds(1), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(NOW.minusDays(29), RejectionReason.GLOBAL_LIMIT, "alice", null);
        insertDefault(NOW.minusDays(1), RejectionReason.GLOBAL_LIMIT, "alice", null);

        int deleted = service.cleanupExpired();

        assertEquals(2, deleted);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_rejection", Integer.class));

        properties.setRetentionDays(0);
        assertEquals(0, service.cleanupExpired());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_rejection", Integer.class));
    }

    // ------------------------------------------------------------------
    // meta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("meta：带偏移的时间参数被换算到服务器时区，并回显请求的偏移")
    void parsesOffsetTimeIntoServerZone() {
        ZoneOffset serverOffset = SERVER_ZONE.getRules().getOffset(base.atZone(SERVER_ZONE).toInstant());
        String fromUtc = base.atZone(SERVER_ZONE).withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime().format(FMT) + "Z";

        RejectionStatsViews.Summary data = service.summary(fromUtc, f(base.plusHours(1)), null,
                DataScope.unrestricted()).data();

        assertEquals(f(base), data.range().from(), "带偏移的 UTC 时间应换算到服务器本地时间");
        assertEquals("Z", service.summary(fromUtc, f(base.plusHours(1)), null,
                DataScope.unrestricted()).meta().get("timezone"));
        assertEquals(SERVER_ZONE.getId(), service.summary(fromUtc, f(base.plusHours(1)), null,
                DataScope.unrestricted()).meta().get("serverTimezone"));
    }

    @Test
    @DisplayName("默认时间范围：to=now、from=now-24h")
    void defaultWindowIsLast24Hours() {
        RejectionStatsViews.Summary data = service.summary(null, null, null, DataScope.unrestricted()).data();

        assertEquals(f(NOW.minusHours(24)), data.range().from());
        assertEquals(f(NOW), data.range().to());
        assertEquals(f(NOW.minusHours(24)), data.range().effectiveFrom());
        assertEquals(f(NOW), data.range().effectiveTo());
        assertFalse(data.range().clamped());
    }
}
