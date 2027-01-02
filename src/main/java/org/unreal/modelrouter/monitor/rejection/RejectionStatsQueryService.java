package org.unreal.modelrouter.monitor.rejection;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 限流拒绝统计查询服务（v3.13.1 R，issue #2180）。
 *
 * <p>只读：三个查询都在 {@code rate_limit_rejection} 表上聚合；scope 与过滤条件下推到 SQL，
 * 时间分桶用表里预计算的 {@code event_date}/{@code event_hour}（服务器时区），
 * 与业务指标查询同一套窗口/裁剪/校验语义。方法同步阻塞，由控制器切到 boundedElastic。</p>
 */
@Service
public class RejectionStatsQueryService {

    private static final DateTimeFormatter OUT_FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final Map<String, String> FILTER_COLUMNS = filterColumns();
    private static final Map<String, String> GROUP_COLUMNS = groupColumns();
    private static final Set<RejectionReason> ALL_REASONS = EnumSet.allOf(RejectionReason.class);
    private static final int CLEANUP_BATCH_SIZE = 1000;
    private static final int CLEANUP_MAX_ROWS_PER_RUN = 200_000;

    private final NamedParameterJdbcTemplate jdbc;
    private final RejectionStatsProperties properties;
    private final Clock clock;

    @Autowired
    public RejectionStatsQueryService(final JdbcTemplate jdbcTemplate,
                                      final RejectionStatsProperties properties) {
        this(jdbcTemplate, properties, Clock.systemDefaultZone());
    }

    /**
     * 测试用构造：可注入固定时钟。
     */
    public RejectionStatsQueryService(final JdbcTemplate jdbcTemplate,
                                      final RejectionStatsProperties properties,
                                      final Clock clock) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbcTemplate);
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 查询结果：data 进响应 data 字段，meta 进 RouterResponse.meta。
     */
    public record QueryResult<T>(T data, Map<String, Object> meta) {
    }

    /**
     * 按原因汇总：总数与九个原因的计数。
     */
    public QueryResult<RejectionStatsViews.Summary> summary(final String fromParam,
                                                            final String toParam,
                                                            final List<String> filterParams,
                                                            final DataScope scope) {
        ZoneId serverZone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(clock);
        Map<String, String> filters = parseFilters(filterParams);
        ResolvedWindow window = resolveWindow(fromParam, toParam, serverZone, now);
        StringBuilder sql = new StringBuilder(
                "SELECT reason AS grp, COUNT(*) AS cnt FROM rate_limit_rejection "
                        + "WHERE occurred_at >= :start AND occurred_at < :end");
        MapSqlParameterSource params = rangeParams(window);
        appendFilters(sql, params, filters);
        appendScope(sql, params, scope);
        sql.append(" GROUP BY reason");

        Map<String, Long> byReason = new LinkedHashMap<>();
        for (RejectionReason reason : ALL_REASONS) {
            byReason.put(reason.name(), 0L);
        }
        long total = 0L;
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params);
        for (Map<String, Object> row : rows) {
            long count = ((Number) row.get("cnt")).longValue();
            total += count;
            Object group = row.get("grp");
            if (group != null) {
                byReason.put(group.toString(), count);
            }
        }
        RejectionStatsViews.Summary data = new RejectionStatsViews.Summary(
                rangeView(window), total, byReason);
        return new QueryResult<>(data, meta(serverZone, window.requestOffset(), now));
    }

    /**
     * 时间序列：按小时/天分桶，空桶 count=0。
     */
    public QueryResult<RejectionStatsViews.Timeseries> timeseries(final String fromParam,
                                                                  final String toParam,
                                                                  final List<String> filterParams,
                                                                  final String bucketParam,
                                                                  final DataScope scope) {
        ZoneId serverZone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(clock);
        Map<String, String> filters = parseFilters(filterParams);
        ResolvedWindow window = resolveWindow(fromParam, toParam, serverZone, now);
        if (window.zoneMismatch()) {
            throw invalid("分桶仅支持服务器时区（当前 " + serverZone.getId()
                    + "），请将时间范围换算到服务器时区或不带偏移传入");
        }
        BucketUnit unit = resolveBucket(bucketParam,
                Duration.between(window.effectiveFrom(), window.effectiveTo()));
        List<LocalDateTime> buckets = bucketStarts(window.effectiveFrom(), window.effectiveTo(), unit);

        StringBuilder sql = new StringBuilder("SELECT ");
        if (unit == BucketUnit.HOUR) {
            sql.append("event_date AS d, event_hour AS h, ");
        } else {
            sql.append("event_date AS d, ");
        }
        sql.append("COUNT(*) AS cnt FROM rate_limit_rejection WHERE occurred_at >= :start AND occurred_at < :end");
        MapSqlParameterSource params = rangeParams(window);
        appendFilters(sql, params, filters);
        appendScope(sql, params, scope);
        if (unit == BucketUnit.HOUR) {
            sql.append(" GROUP BY event_date, event_hour");
        } else {
            sql.append(" GROUP BY event_date");
        }

        Map<String, Long> counts = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(sql.toString(), params)) {
            Object date = row.get("d");
            if (date == null) {
                continue;
            }
            String key = String.valueOf(date);
            if (unit == BucketUnit.HOUR) {
                Object hour = row.get("h");
                key = key + "T" + String.format(Locale.ROOT, "%02d", hour instanceof Number n ? n.intValue() : 0);
            }
            counts.put(key, ((Number) row.get("cnt")).longValue());
        }
        List<RejectionStatsViews.TimeseriesPoint> points = new ArrayList<>(buckets.size());
        for (LocalDateTime start : buckets) {
            LocalDateTime end = bucketEnd(start, unit);
            String key = unit == BucketUnit.HOUR
                    ? start.toLocalDate() + "T" + String.format(Locale.ROOT, "%02d", start.getHour())
                    : start.toLocalDate().toString();
            points.add(new RejectionStatsViews.TimeseriesPoint(
                    fmt(start), fmt(end), counts.getOrDefault(key, 0L)));
        }
        RejectionStatsViews.Timeseries data = new RejectionStatsViews.Timeseries(
                rangeView(window), unit == BucketUnit.HOUR ? "hour" : "day", points);
        return new QueryResult<>(data, meta(serverZone, window.requestOffset(), now));
    }

    /**
     * 分组分解：支持 reason/serviceType/model/apiKeyId/userId，内存排序与分页。
     */
    public QueryResult<RejectionStatsViews.Breakdown> breakdown(final String fromParam,
                                                                 final String toParam,
                                                                 final List<String> filterParams,
                                                                 final String groupByParam,
                                                                 final String sortOrderParam,
                                                                 final int page,
                                                                 final int size,
                                                                 final DataScope scope) {
        if (page < 0) {
            throw invalid("page 必须大于等于 0");
        }
        if (size < 1 || size > 100) {
            throw invalid("size 必须在 1 到 100 之间");
        }
        String groupBy = groupByParam == null ? null : groupByParam.trim();
        String groupColumn = groupBy == null ? null : GROUP_COLUMNS.get(groupBy);
        if (groupColumn == null) {
            throw invalid("groupBy 仅支持 reason/serviceType/model/apiKeyId/userId: " + groupByParam);
        }
        String sortOrder = normalizeSortOrder(sortOrderParam);
        ZoneId serverZone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(clock);
        Map<String, String> filters = parseFilters(filterParams);
        ResolvedWindow window = resolveWindow(fromParam, toParam, serverZone, now);

        StringBuilder sql = new StringBuilder("SELECT ").append(groupColumn)
                .append(" AS grp, COUNT(*) AS cnt FROM rate_limit_rejection "
                        + "WHERE occurred_at >= :start AND occurred_at < :end");
        MapSqlParameterSource params = rangeParams(window);
        appendFilters(sql, params, filters);
        appendScope(sql, params, scope);
        sql.append(" GROUP BY ").append(groupColumn);

        List<RejectionStatsViews.BreakdownRow> all = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(sql.toString(), params)) {
            Object group = row.get("grp");
            all.add(new RejectionStatsViews.BreakdownRow(
                    group == null ? null : group.toString(),
                    ((Number) row.get("cnt")).longValue()));
        }
        Comparator<RejectionStatsViews.BreakdownRow> comparator = (a, b) -> {
            boolean aNull = a.key() == null;
            boolean bNull = b.key() == null;
            if (aNull && bNull) {
                return 0;
            }
            if (aNull) {
                return 1;
            }
            if (bNull) {
                return -1;
            }
            int countCmp = Long.compare(a.count(), b.count());
            if (countCmp != 0) {
                return "asc".equals(sortOrder) ? countCmp : -countCmp;
            }
            return a.key().compareTo(b.key());
        };
        all.sort(comparator);

        long totalElements = all.size();
        int totalPages = totalElements == 0 ? 0 : (int) ((totalElements + size - 1) / size);
        long start = (long) page * size;
        List<RejectionStatsViews.BreakdownRow> rows = start >= totalElements
                ? List.of()
                : List.copyOf(all.subList((int) start, (int) Math.min(totalElements, start + size)));

        RejectionStatsViews.Breakdown data = new RejectionStatsViews.Breakdown(
                rangeView(window), groupBy, rows, totalElements, totalPages, page, size);
        return new QueryResult<>(data, meta(serverZone, window.requestOffset(), now));
    }

    /**
     * 清理超过保留期的事件：每批 1000 行、单次最多 200000 行；返回实际删除行数。
     */
    public int cleanupExpired() {
        int retentionDays = properties.getRetentionDays();
        if (retentionDays <= 0) {
            return 0;
        }
        LocalDateTime cutoff = LocalDateTime.now(clock).minusDays(retentionDays);
        int total = 0;
        while (total < CLEANUP_MAX_ROWS_PER_RUN) {
            int limit = Math.min(CLEANUP_BATCH_SIZE, CLEANUP_MAX_ROWS_PER_RUN - total);
            List<Long> ids = jdbc.queryForList(
                    "SELECT id FROM rate_limit_rejection WHERE occurred_at < :cutoff ORDER BY id LIMIT " + limit,
                    new MapSqlParameterSource("cutoff", cutoff), Long.class);
            if (ids.isEmpty()) {
                break;
            }
            int deleted = jdbc.update("DELETE FROM rate_limit_rejection WHERE id IN (:ids)",
                    new MapSqlParameterSource("ids", ids));
            total += Math.max(0, deleted);
            if (ids.size() < limit || deleted < ids.size()) {
                break;
            }
        }
        return total;
    }

    // ------------------------------------------------------------------
    // 参数解析与校验
    // ------------------------------------------------------------------

    private static Map<String, String> parseFilters(final List<String> rawFilters) {
        Map<String, String> filters = new LinkedHashMap<>();
        if (rawFilters == null) {
            return filters;
        }
        for (String raw : rawFilters) {
            if (raw == null) {
                throw invalid("filter 参数格式必须为 维度:值");
            }
            int idx = raw.indexOf(':');
            if (idx <= 0 || idx == raw.length() - 1) {
                throw invalid("filter 参数格式必须为 维度:值: " + raw);
            }
            String key = raw.substring(0, idx).trim();
            String value = raw.substring(idx + 1).trim();
            if (key.isEmpty() || value.isEmpty()) {
                throw invalid("filter 参数格式必须为 维度:值: " + raw);
            }
            if (!FILTER_COLUMNS.containsKey(key)) {
                throw invalid("不支持的 filter 维度: " + key);
            }
            if (filters.containsKey(key)) {
                throw invalid("filter 维度重复: " + key);
            }
            if ("reason".equals(key)) {
                Optional<RejectionReason> reason = RejectionReason.parse(value);
                if (reason.isEmpty()) {
                    throw invalid("不支持的拒绝原因: " + value);
                }
                value = reason.get().name();
            }
            filters.put(key, value);
        }
        return filters;
    }

    private static String normalizeSortOrder(final String raw) {
        if (raw == null || raw.isBlank()) {
            return "desc";
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (!"asc".equals(value) && !"desc".equals(value)) {
            throw invalid("sortOrder 仅支持 asc 或 desc: " + raw);
        }
        return value;
    }

    private ResolvedWindow resolveWindow(final String fromRaw,
                                         final String toRaw,
                                         final ZoneId serverZone,
                                         final LocalDateTime now) {
        ParsedTime fromParsed = parseTime(fromRaw, serverZone);
        ParsedTime toParsed = parseTime(toRaw, serverZone);
        LocalDateTime to = toParsed == null ? now : toParsed.local();
        LocalDateTime from = fromParsed == null ? to.minusHours(24) : fromParsed.local();
        if (!from.isBefore(to)) {
            throw invalid("from 必须早于 to");
        }
        int retentionDays = Math.max(1, properties.getRetentionDays());
        Duration span = Duration.between(from, to);
        if (span.compareTo(Duration.ofDays(retentionDays)) > 0) {
            throw invalid("查询跨度超过上限 " + retentionDays + " 天");
        }
        LocalDateTime retentionStart = now.minusDays(retentionDays);
        LocalDateTime effectiveFrom = from.isBefore(retentionStart) ? retentionStart : from;
        LocalDateTime effectiveTo = to.isAfter(now) ? now : to;
        if (!effectiveFrom.isBefore(effectiveTo)) {
            throw invalid("查询范围不在数据保留期内（保留期 " + retentionDays + " 天）");
        }
        boolean clamped = !effectiveFrom.equals(from) || !effectiveTo.equals(to);
        ZoneOffset requestOffset = fromParsed != null && fromParsed.offset() != null
                ? fromParsed.offset() : (toParsed == null ? null : toParsed.offset());
        boolean zoneMismatch = (fromParsed != null && fromParsed.offsetMismatch())
                || (toParsed != null && toParsed.offsetMismatch());
        return new ResolvedWindow(from, to, effectiveFrom, effectiveTo, clamped, requestOffset, zoneMismatch);
    }

    private static ParsedTime parseTime(final String raw, final ZoneId serverZone) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            OffsetDateTime odt = OffsetDateTime.parse(text);
            ZoneOffset offset = odt.getOffset();
            boolean mismatch = !offset.equals(serverZone.getRules().getOffset(odt.toInstant()));
            return new ParsedTime(LocalDateTime.ofInstant(odt.toInstant(), serverZone), offset, mismatch);
        } catch (DateTimeParseException ignored) {
            // 继续尝试无偏移的本地时间
        }
        try {
            return new ParsedTime(LocalDateTime.parse(text), null, false);
        } catch (DateTimeParseException e) {
            throw invalid("时间参数必须为 ISO-8601 格式（带或不带时区偏移）: " + raw);
        }
    }

    private BucketUnit resolveBucket(final String raw, final Duration span) {
        String bucket = raw == null || raw.isBlank() ? "auto" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (bucket) {
            case "auto" -> {
                if (span.compareTo(Duration.ofDays(2)) <= 0) {
                    yield BucketUnit.HOUR;
                }
                if (span.compareTo(Duration.ofDays(30)) > 0) {
                    throw invalid("bucket=day 仅支持 30 天以内的时间范围");
                }
                yield BucketUnit.DAY;
            }
            case "hour" -> {
                if (span.compareTo(Duration.ofDays(7)) > 0) {
                    throw invalid("bucket=hour 仅支持 7 天以内的时间范围");
                }
                yield BucketUnit.HOUR;
            }
            case "day" -> {
                if (span.compareTo(Duration.ofDays(30)) > 0) {
                    throw invalid("bucket=day 仅支持 30 天以内的时间范围");
                }
                yield BucketUnit.DAY;
            }
            default -> throw invalid("bucket 仅支持 auto/hour/day: " + raw);
        };
    }

    private static List<LocalDateTime> bucketStarts(final LocalDateTime from,
                                                    final LocalDateTime to,
                                                    final BucketUnit unit) {
        LocalDateTime current = truncate(from, unit);
        LocalDateTime last = truncate(to.minusNanos(1), unit);
        List<LocalDateTime> buckets = new ArrayList<>();
        while (!current.isAfter(last)) {
            buckets.add(current);
            current = bucketEnd(current, unit);
        }
        return buckets;
    }

    private static LocalDateTime truncate(final LocalDateTime dt, final BucketUnit unit) {
        return unit == BucketUnit.HOUR ? dt.truncatedTo(ChronoUnit.HOURS) : dt.truncatedTo(ChronoUnit.DAYS);
    }

    private static LocalDateTime bucketEnd(final LocalDateTime start, final BucketUnit unit) {
        return unit == BucketUnit.HOUR ? start.plusHours(1) : start.plusDays(1);
    }

    // ------------------------------------------------------------------
    // SQL 片段与视图
    // ------------------------------------------------------------------

    private static MapSqlParameterSource rangeParams(final ResolvedWindow window) {
        return new MapSqlParameterSource()
                .addValue("start", window.effectiveFrom())
                .addValue("end", window.effectiveTo());
    }

    private static void appendFilters(final StringBuilder sql,
                                      final MapSqlParameterSource params,
                                      final Map<String, String> filters) {
        int index = 0;
        for (Map.Entry<String, String> entry : filters.entrySet()) {
            String name = "f" + index++;
            sql.append(" AND ").append(FILTER_COLUMNS.get(entry.getKey())).append(" = :").append(name);
            params.addValue(name, entry.getValue());
        }
    }

    private static void appendScope(final StringBuilder sql,
                                    final MapSqlParameterSource params,
                                    final DataScope scope) {
        if (scope == null || !scope.restricted()) {
            return;
        }
        if (scope.filterByUser() && scope.filterByKeys()) {
            sql.append(" AND (user_id = :scopeUser OR api_key_id IN (:scopeKeys))");
            params.addValue("scopeUser", scope.userId());
            params.addValue("scopeKeys", scope.apiKeyIds());
        } else if (scope.filterByUser()) {
            sql.append(" AND user_id = :scopeUser");
            params.addValue("scopeUser", scope.userId());
        } else if (scope.filterByKeys()) {
            sql.append(" AND api_key_id IN (:scopeKeys)");
            params.addValue("scopeKeys", scope.apiKeyIds());
        } else {
            sql.append(" AND 1 = 0");
        }
    }

    private static RejectionStatsViews.Range rangeView(final ResolvedWindow window) {
        return new RejectionStatsViews.Range(
                fmt(window.from()), fmt(window.to()),
                fmt(window.effectiveFrom()), fmt(window.effectiveTo()),
                window.clamped());
    }

    private static Map<String, Object> meta(final ZoneId serverZone,
                                            final ZoneOffset requestOffset,
                                            final LocalDateTime now) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("timezone", requestOffset != null ? requestOffset.getId() : serverZone.getId());
        meta.put("serverTimezone", serverZone.getId());
        meta.put("generatedAt", fmt(now));
        return meta;
    }

    private static String fmt(final LocalDateTime dt) {
        return dt.format(OUT_FMT);
    }

    private static Map<String, String> filterColumns() {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("serviceType", "service_type");
        columns.put("model", "model_name");
        columns.put("apiKeyId", "api_key_id");
        columns.put("userId", "user_id");
        columns.put("reason", "reason");
        return java.util.Collections.unmodifiableMap(columns);
    }

    private static Map<String, String> groupColumns() {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("reason", "reason");
        columns.put("serviceType", "service_type");
        columns.put("model", "model_name");
        columns.put("apiKeyId", "api_key_id");
        columns.put("userId", "user_id");
        return java.util.Collections.unmodifiableMap(columns);
    }

    private static ApiException invalid(final String message) {
        return ApiException.of(ErrorCode.INVALID_PARAM.code(), message);
    }

    private enum BucketUnit {
        HOUR, DAY
    }

    private record ParsedTime(LocalDateTime local, ZoneOffset offset, boolean offsetMismatch) {
    }

    private record ResolvedWindow(LocalDateTime from,
                                  LocalDateTime to,
                                  LocalDateTime effectiveFrom,
                                  LocalDateTime effectiveTo,
                                  boolean clamped,
                                  ZoneOffset requestOffset,
                                  boolean zoneMismatch) {
    }
}
